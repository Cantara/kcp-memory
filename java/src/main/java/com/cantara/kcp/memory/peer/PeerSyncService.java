package com.cantara.kcp.memory.peer;

import com.cantara.kcp.memory.store.MemoryDatabase;
import com.cantara.kcp.memory.store.PeerCursorStore;
import com.cantara.kcp.memory.store.ProvenanceFormat;
import com.cantara.kcp.memory.store.SessionStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * Bidirectional sync service between kcp-memory instances.
 *
 * <p>Each sync cycle does two things:
 * <ol>
 *   <li><b>Pull</b> — fetch new sessions/events from the remote peer's HTTP API</li>
 *   <li><b>Push</b> — POST local sessions/events to the remote peer's {@code /ingest} endpoint</li>
 * </ol>
 *
 * <p>This enables hub-and-spoke topology: a laptop behind NAT initiates an outbound
 * SSH tunnel and both pulls and pushes through it. The hub (EC2-A) never needs
 * to reach the laptop directly.
 *
 * <p><b>Transitive sync:</b> events received from one peer carry their original
 * {@code source_instance} tag. When served to another peer, they flow through
 * unchanged. The {@code event_hash} unique index prevents duplicates regardless
 * of which path an event arrives through.
 *
 * <p>Supports two transport modes:
 * <ul>
 *   <li>{@code ssh://user@host} — managed SSH tunnel (via {@link SshTunnel})</li>
 *   <li>{@code tcp://host:port} — direct TCP (trusted network)</li>
 * </ul>
 */
public class PeerSyncService {

    private static final Logger LOG = Logger.getLogger(PeerSyncService.class.getName());
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final int SYNC_INTERVAL_SECONDS = 30;

    private final MemoryDatabase db;
    private final PeerCursorStore cursorStore;
    private final String peerUri;
    private final String localInstanceId;

    private SshTunnel tunnel;
    private String baseUrl;
    private String peerId;
    private HttpClient httpClient;
    private ScheduledExecutorService scheduler;
    private NodeRegistry nodeRegistry;
    private TaskExecutor taskExecutor;
    /** The peer daemon's local-listener token (#108), or null while unknown. */
    private volatile String peerToken;

    /**
     * @param db              local database
     * @param peerUri         ssh://user@host or tcp://host:port
     * @param localInstanceId identifier for this instance (e.g., hostname)
     */
    public PeerSyncService(MemoryDatabase db, String peerUri, String localInstanceId) {
        this.db = db;
        this.cursorStore = new PeerCursorStore(db);
        this.peerUri = peerUri;
        this.localInstanceId = localInstanceId;
    }

    /** Start the sync service. Establishes tunnel if SSH, then starts polling. */
    public void start() {
        httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();

        if (peerUri.startsWith("ssh://")) {
            tunnel = SshTunnel.fromUri(peerUri);
            tunnel.start();
            baseUrl = "http://127.0.0.1:" + tunnel.getLocalPort();
            peerId = tunnel.getPeerId();
            LOG.info("Peer sync via SSH tunnel: " + peerId + " -> " + baseUrl);
        } else if (peerUri.startsWith("tcp://")) {
            String hostPort = peerUri.substring("tcp://".length());
            baseUrl = "http://" + hostPort;
            peerId = hostPort;
            LOG.info("Peer sync via direct TCP: " + baseUrl);
        } else {
            throw new IllegalArgumentException(
                    "Unsupported peer URI scheme. Use ssh://user@host or tcp://host:port");
        }

        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "kcp-peer-sync-" + peerId);
            t.setDaemon(true);
            return t;
        });

        // Initial sync after 5s (let tunnel establish), then every 30s
        scheduler.scheduleAtFixedRate(this::syncOnce, 5, SYNC_INTERVAL_SECONDS, TimeUnit.SECONDS);
        LOG.info("Peer sync scheduled every " + SYNC_INTERVAL_SECONDS + "s with " + peerId);
    }

    /** Test seam: talk to a peer at {@code baseUrl} without a tunnel or the scheduler. */
    void useForTest(String baseUrl, String peerId) {
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        this.baseUrl = baseUrl;
        this.peerId = peerId;
    }

    /** Test seam: the peer daemon's token, as if it had been resolved. */
    void usePeerTokenForTest(String token) {
        this.peerToken = token;
    }

    /** Stop the sync service and close the tunnel. */
    public void stop() {
        if (scheduler != null) scheduler.shutdownNow();
        if (tunnel != null) tunnel.stop();
        LOG.info("Peer sync stopped for " + peerId);
    }

    public boolean isConnected() {
        return tunnel == null || tunnel.isConnected();
    }

    public String getPeerId() {
        return peerId;
    }

    /**
     * Set a NodeRegistry to track peer health and presence.
     * After each successful sync cycle, the peer is marked as seen and
     * health metrics are updated.
     */
    public void setNodeRegistry(NodeRegistry registry) {
        this.nodeRegistry = registry;
    }

    /**
     * Set a TaskExecutor for executing pending tasks polled from the hub.
     * Default: {@link ClaudeTaskExecutor}. Override in tests.
     */
    public void setTaskExecutor(TaskExecutor executor) {
        this.taskExecutor = executor;
    }

    /** This instance's identifier (hostname or configured ID). */
    public String getLocalInstanceId() {
        return localInstanceId;
    }

    // --- sync cycle ---

    private void syncOnce() {
        try {
            pullSessions();
            pullEvents();
            pushSessions();
            pushEvents();
            pollPendingTasks();

            // Update node registry after successful sync
            if (nodeRegistry != null && peerId != null) {
                nodeRegistry.register(peerId, peerUri);
                nodeRegistry.markSeen(peerId);
                // Fetch peer health stats
                try {
                    JsonNode health = fetchJson(baseUrl + "/health");
                    if (health != null) {
                        long sessions = health.path("sessions").asLong(0);
                        // Use sessions as sessionCount; eventCount from stats if available
                        nodeRegistry.updateHealth(peerId, sessions, 0);
                    }
                } catch (Exception e) {
                    LOG.fine("Could not fetch peer health for registry: " + e.getMessage());
                }
            }
        } catch (Exception e) {
            LOG.warning("Peer sync failed for " + peerId + ": " + e.getMessage());
        }
    }

    // --- PENDING TASKS: poll hub for tasks assigned to this peer ---

    private void pollPendingTasks() {
        try {
            String url = baseUrl + "/pending?peer=" + localInstanceId;
            HttpRequest request = authorized(HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(15))
                    .GET())
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 204) {
                // Nothing pending
                return;
            }
            if (response.statusCode() != 200) {
                LOG.fine("Pending task poll returned " + response.statusCode());
                return;
            }

            JsonNode task = JSON.readTree(response.body());
            String taskId = task.path("taskId").asText(null);
            String prompt = task.path("prompt").asText(null);

            if (taskId == null || prompt == null) return;

            LOG.info("Claimed pending task " + taskId + ": " + prompt.substring(0, Math.min(prompt.length(), 80)));

            // Execute the task
            TaskExecutor executor = this.taskExecutor != null ? this.taskExecutor : new ClaudeTaskExecutor();
            String result;
            try {
                result = executor.execute(prompt);
            } catch (IOException e) {
                LOG.warning("Task " + taskId + " failed: " + e.getMessage());
                // Push error back
                String errorPayload = JSON.writeValueAsString(
                        JSON.createObjectNode().put("taskId", taskId).put("error", e.getMessage()));
                postJson(baseUrl + "/pending/result", errorPayload);
                return;
            }

            // Push result back
            String resultPayload = JSON.writeValueAsString(
                    JSON.createObjectNode().put("taskId", taskId).put("result", result));
            postJson(baseUrl + "/pending/result", resultPayload);
            LOG.info("Task " + taskId + " completed successfully");

        } catch (Exception e) {
            LOG.fine("Pending task poll error: " + e.getMessage());
        }
    }

    // --- PULL: fetch from remote, merge locally ---

    /**
     * Cursor values written by the change feed start with this marker. Anything else in the
     * cursor columns is an older started_at timestamp, which means nothing to the feed: it is
     * ignored, so the first cycle after an upgrade refreshes every session once.
     */
    private static final String FEED_PREFIX = "u1:";
    private static final int PAGE = 100;
    /** Bounds one cycle (about 5,000 sessions); the cursor is kept, so the next cycle goes on. */
    private static final int MAX_PAGES_PER_CYCLE = 50;

    private static String feedCursor(String stored) {
        return stored != null && stored.startsWith(FEED_PREFIX) ? stored.substring(FEED_PREFIX.length()) : "";
    }

    /**
     * Pull the sessions that changed on the peer since the stored cursor, a page at a time.
     * A session is merged when it is new and refreshed when it grew, so a session that was
     * first seen early in its life catches up to what the peer holds now.
     */
    void pullSessions() throws IOException, InterruptedException, SQLException {
        String cursor = feedCursor(cursorStore.getLastSessionTs(peerId));
        int merged = 0;
        for (int page = 0; page < MAX_PAGES_PER_CYCLE; page++) {
            String url = baseUrl + "/sessions?limit=" + PAGE + "&updated_since="
                    + URLEncoder.encode(cursor, StandardCharsets.UTF_8);
            JsonNode response = fetchJson(url);
            if (response == null) return;

            JsonNode sessions = response.get("sessions");
            if (sessions == null || !sessions.isArray() || sessions.isEmpty()) return;
            for (JsonNode session : sessions) {
                mergePulledSession(session);
                merged++;
            }

            String next = response.path("next").asText("");
            // No "next": the peer predates the change feed and ignored the cursor. It sent its
            // newest sessions, which are merged above; there is no cursor to keep.
            if (next.isEmpty()) return;
            cursor = next;
            cursorStore.updateSessionCursor(peerId, FEED_PREFIX + cursor);
            if (sessions.size() < PAGE) break;
        }
        LOG.fine("Pulled " + merged + " sessions from " + peerId);
    }

    private void mergePulledSession(JsonNode session) throws SQLException {
        // Jackson serializes SearchResult as camelCase (getSessionId -> sessionId)
        String sessionId = session.path("sessionId").asText(
                session.path("session_id").asText(null));
        String startedAt = session.path("startedAt").asText(
                session.path("started_at").asText(null));
        String projectDir = session.path("projectDir").asText(
                session.path("project_dir").asText(""));
        String firstMessage = session.path("firstMessage").asText(
                session.path("first_message").asText(""));
        int turnCount = session.has("turnCount") ? session.path("turnCount").asInt(0)
                : session.path("turn_count").asInt(0);
        int toolCallCount = session.has("toolCallCount") ? session.path("toolCallCount").asInt(0)
                : session.path("tool_call_count").asInt(0);
        // Preserve original source — enables transitive sync
        String source = session.path("source_instance").asText(peerId);
        if ("local".equals(source)) source = peerId;

        if (sessionId == null || startedAt == null) return;

        // Every memory carries provenance (#47) — same distinguishable format the
        // /ingest/sessions push path uses, so pulled sessions aren't left null.
        String provenance = ProvenanceFormat.peer(source, projectDir, sessionId);

        int inserted;
        try (PreparedStatement ps = db.getConnection().prepareStatement("""
                INSERT OR IGNORE INTO sessions
                    (session_id, project_dir, first_message, started_at,
                     turn_count, tool_call_count, scanned_at, source_instance, provenance, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, datetime('now'), ?, ?, ?)
                """)) {
            ps.setString(1, sessionId);
            ps.setString(2, projectDir);
            ps.setString(3, firstMessage);
            ps.setString(4, startedAt);
            ps.setInt(5, turnCount);
            ps.setInt(6, toolCallCount);
            ps.setString(7, source);
            ps.setString(8, provenance);
            ps.setString(9, SessionStore.stamp());
            inserted = ps.executeUpdate();
        }

        if (inserted == 0) {
            try (PreparedStatement ps = db.getConnection().prepareStatement("""
                    UPDATE sessions SET provenance = ?
                    WHERE session_id = ? AND (provenance IS NULL OR provenance = '')
                    """)) {
                ps.setString(1, provenance);
                ps.setString(2, sessionId);
                ps.executeUpdate();
            }
            // Already here: its counts grow while the session runs. Raise them, never lower.
            new SessionStore(db).raiseCounts(sessionId, turnCount, toolCallCount);
        }
    }

    private void pullEvents() throws IOException, InterruptedException, SQLException {
        String since = cursorStore.getLastEventTs(peerId);
        String url = baseUrl + "/events/search?q=*&limit=200"
                + (since != null ? "&since=" + since : "");

        JsonNode response = fetchJson(url);
        if (response == null) return;

        // EventsHandler returns a JSON array directly (not wrapped in "events")
        JsonNode events = response;
        if (!events.isArray()) {
            events = response.get("events");
            if (events == null) events = response.get("results");
        }
        if (events == null || !events.isArray() || events.isEmpty()) return;

        String latestTs = null;
        int count = 0;

        for (JsonNode event : events) {
            // Jackson record serialization uses camelCase (eventTs, sessionId, projectDir)
            String eventTs = event.path("eventTs").asText(
                    event.path("event_ts").asText(null));
            String tool = event.path("tool").asText("Bash");
            String command = event.path("command").asText("");
            String sessionId = event.path("sessionId").asText(
                    event.path("session_id").asText(""));
            String projectDir = event.path("projectDir").asText(
                    event.path("project_dir").asText(""));
            String outputPreview = event.path("outputPreview").asText(
                    event.path("output_preview").asText(null));
            String source = event.path("source_instance").asText(peerId);
            if ("local".equals(source)) source = peerId;

            // Use provided hash or compute it — deduplicates across any sync path
            String hash = event.path("event_hash").asText(
                    event.path("eventHash").asText(null));
            if (hash == null) hash = computeEventHash(eventTs, tool, command, sessionId);

            if (eventTs == null) continue;

            try (PreparedStatement ps = db.getConnection().prepareStatement("""
                    INSERT OR IGNORE INTO tool_events
                        (event_ts, session_id, project_dir, tool, command,
                         output_preview, ingested_at, source_instance, event_hash)
                    VALUES (?, ?, ?, ?, ?, ?, datetime('now'), ?, ?)
                    """)) {
                ps.setString(1, eventTs);
                ps.setString(2, sessionId);
                ps.setString(3, projectDir);
                ps.setString(4, tool);
                ps.setString(5, command);
                ps.setString(6, outputPreview);
                ps.setString(7, source);
                ps.setString(8, hash);
                ps.executeUpdate();
            }

            latestTs = eventTs;
            count++;
        }

        if (latestTs != null) {
            cursorStore.updateEventCursor(peerId, latestTs);
            LOG.fine("Pulled " + count + " events from " + peerId);
        }
    }

    // --- PUSH: send local data to remote ---

    /**
     * Push the sessions that changed locally since the stored cursor, a page at a time, so a
     * session that kept growing after its first push reaches the peer again with its new counts.
     */
    void pushSessions() throws IOException, InterruptedException, SQLException {
        SessionStore sessionStore = new SessionStore(db);
        String cursor = feedCursor(cursorStore.getLastPushSessionTs(peerId));
        int pushed = 0;
        for (int page = 0; page < MAX_PAGES_PER_CYCLE; page++) {
            // Recall gate on (#113): a node does not send out a session it has forgotten
            // or whose retention date has passed.
            SessionStore.ChangePage changes = sessionStore.changesSince(cursor, PAGE, true);
            if (changes.sessions().isEmpty()) break;

            List<JsonNode> localSessions = new ArrayList<>();
            for (SessionStore.Changed c : changes.sessions()) {
                var r = c.session();
                localSessions.add(JSON.createObjectNode()
                        .put("session_id", r.getSessionId())
                        .put("project_dir", r.getProjectDir())
                        .put("first_message", r.getFirstMessage())
                        .put("started_at", r.getStartedAt())
                        .put("turn_count", r.getTurnCount())
                        .put("tool_call_count", r.getToolCallCount())
                        .put("source_instance", c.sourceInstance()));
            }

            String payload = JSON.writeValueAsString(
                    JSON.createObjectNode().set("sessions", JSON.valueToTree(localSessions)));
            HttpResponse<String> response = postJson(baseUrl + "/ingest/sessions", payload);
            if (response == null) return;   // not delivered: keep the cursor, try again next cycle

            cursor = changes.next();
            cursorStore.updatePushSessionCursor(peerId, FEED_PREFIX + cursor);
            pushed += localSessions.size();
            if (localSessions.size() < PAGE) break;
        }
        if (pushed > 0) LOG.fine("Pushed " + pushed + " sessions to " + peerId);
    }

    void pushEvents() throws IOException, InterruptedException, SQLException {
        String since = cursorStore.getLastPushEventTs(peerId);
        // #113: leave out the events of a session this node has forgotten or that has expired.
        String whereClause = " WHERE" + (since != null ? " te.event_ts > ? AND" : "")
                + SessionStore.ownerRecallGate("te.session_id");

        List<JsonNode> localEvents = new ArrayList<>();
        try (PreparedStatement ps = db.getConnection().prepareStatement(
                "SELECT event_ts, tool, command, session_id, project_dir, " +
                "output_preview, source_instance, event_hash FROM tool_events te" +
                whereClause + "ORDER BY te.event_ts ASC LIMIT 200")) {
            int i = 1;
            if (since != null) ps.setString(i++, since);
            ps.setString(i, SessionStore.nowIsoForGate());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ObjectNode node = JSON.createObjectNode()
                            .put("event_ts", rs.getString("event_ts"))
                            .put("tool", rs.getString("tool"))
                            .put("command", rs.getString("command"))
                            .put("session_id", rs.getString("session_id"))
                            .put("project_dir", rs.getString("project_dir"))
                            .put("output_preview", rs.getString("output_preview"))
                            .put("source_instance", rs.getString("source_instance"))
                            .put("event_hash", rs.getString("event_hash"));
                    localEvents.add(node);
                }
            }
        }

        if (localEvents.isEmpty()) return;

        String payload = JSON.writeValueAsString(
                JSON.createObjectNode().set("events", JSON.valueToTree(localEvents)));

        HttpResponse<String> response = postJson(baseUrl + "/ingest/events", payload);
        if (response != null && response.statusCode() == 200) {
            String lastTs = localEvents.get(localEvents.size() - 1).path("event_ts").asText();
            cursorStore.updatePushEventCursor(peerId, lastTs);
            LOG.fine("Pushed " + localEvents.size() + " events to " + peerId);
        }
    }

    // --- HTTP helpers ---

    /** How long to wait before asking an SSH peer for its token again after a failed attempt. */
    private static final long TOKEN_RETRY_MS = 5 * 60_000L;
    private volatile long peerTokenTriedAt;

    /** Add the peer daemon's token (#108) when it is known; a peer that does not require one ignores it. */
    private HttpRequest.Builder authorized(HttpRequest.Builder request) {
        String token = resolvePeerToken();
        return token != null ? request.header("Authorization", "Bearer " + token) : request;
    }

    /**
     * The token of the daemon at the other end, or null while it is unknown.
     * KCP_MEMORY_PEER_TOKEN wins. Otherwise an SSH peer is asked for its ~/.kcp/daemon-token
     * over SSH. A tcp:// peer needs KCP_MEMORY_PEER_TOKEN.
     */
    private String resolvePeerToken() {
        if (peerToken != null) return peerToken;
        String fromEnv = System.getenv("KCP_MEMORY_PEER_TOKEN");
        if (fromEnv != null && !fromEnv.isBlank()) return peerToken = fromEnv.strip();

        long now = System.currentTimeMillis();
        if (peerTokenTriedAt != 0 && now - peerTokenTriedAt < TOKEN_RETRY_MS) return null;
        peerTokenTriedAt = now;

        // A tcp:// peer gets no token unless KCP_MEMORY_PEER_TOKEN is set: this node's own token
        // must not be sent to whatever happens to listen on a configured port.
        String found = tunnel != null ? tunnel.readRemoteToken() : null;
        if (found != null) LOG.info("Using the daemon token of peer " + peerId);
        return peerToken = found;
    }

    private JsonNode fetchJson(String url) throws IOException, InterruptedException {
        HttpRequest request = authorized(HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .GET())
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        if (response.statusCode() != 200) {
            LOG.warning("Peer API returned " + response.statusCode() + " for " + url
                    + (response.statusCode() == 401 ? " (the peer requires its daemon token: set KCP_MEMORY_PEER_TOKEN)" : ""));
            if (response.statusCode() == 401) peerToken = null;
            return null;
        }
        return JSON.readTree(response.body());
    }

    private HttpResponse<String> postJson(String url, String body)
            throws IOException, InterruptedException {
        HttpRequest request = authorized(HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        if (response.statusCode() != 200) {
            LOG.warning("Peer ingest returned " + response.statusCode() + " for " + url);
            return null;
        }
        return response;
    }

    // --- hashing ---

    /**
     * Compute a SHA-256 hash for event deduplication.
     * Public so IngestHandler can reuse it.
     */
    public static String computeEventHash(String timestamp, String tool, String command, String sessionId) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update((timestamp + "|" + tool + "|" + command + "|" + sessionId)
                    .getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException("SHA-256 not available", e);
        }
    }
}
