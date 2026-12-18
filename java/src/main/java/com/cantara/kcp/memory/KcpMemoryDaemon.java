package com.cantara.kcp.memory;

import com.cantara.kcp.memory.handler.*;
import com.cantara.kcp.memory.mcp.McpServer;
import com.cantara.kcp.memory.peer.NodeRegistry;
import com.cantara.kcp.memory.peer.PeerSyncService;
import com.cantara.kcp.memory.scanner.AgentSessionScanner;
import com.cantara.kcp.memory.scanner.EventLogScanner;
import com.cantara.kcp.memory.scanner.SessionScanner;
import com.cantara.kcp.memory.server.EventBroadcaster;
import com.cantara.kcp.memory.server.ExternalHttpServer;
import com.cantara.kcp.memory.server.LocalAuth;
import com.cantara.kcp.memory.server.TcpHttpServer;
import com.cantara.kcp.memory.store.MemoryDatabase;
import com.cantara.kcp.memory.store.PendingTaskStore;
import com.cantara.kcp.memory.update.InstalledVersions;
import com.cantara.kcp.memory.update.UpdateChecker;

import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * HTTP daemon — listens on localhost, port {@link #DEFAULT_PORT} (7735) unless configured otherwise.
 *
 * <p>Uses a plain {@link TcpHttpServer} (ServerSocket + virtual threads) instead of
 * {@code com.sun.net.httpserver.HttpServer}, avoiding the NIO selector dependency
 * ({@code WEPollSelectorImpl} / AF_UNIX pipes) that fails inside Windows MSIX sandboxes.
 *
 * <p>Endpoints:
 * <pre>
 *   GET  /health              — liveness + session count
 *   GET  /search?q=...        — FTS5 full-text search
 *   GET  /sessions            — list recent sessions
 *   GET  /stats               — aggregate statistics
 *   POST /scan                — trigger incremental scan (fire-and-forget)
 *   GET  /events/search       — tool-call event search
 * </pre>
 * The file browser ({@code /files}) and process control ({@code /process}) are served only by
 * the external listener ({@code --serve}), which requires an API key.
 */
public class KcpMemoryDaemon {

    private static final Logger LOG = Logger.getLogger(KcpMemoryDaemon.class.getName());
    public  static final int    DEFAULT_PORT = 7735;
    /** @deprecated use {@link #DEFAULT_PORT} — kept for source compatibility with embedders. */
    @Deprecated
    public  static final int    PORT = DEFAULT_PORT;

    private final MemoryDatabase db;
    private final int port;
    private final NodeRegistry nodeRegistry = new NodeRegistry();
    private final EventBroadcaster broadcaster = new EventBroadcaster();
    private TcpHttpServer server;
    private ScheduledExecutorService scheduler;
    private final List<PeerSyncService> peerSyncServices = new ArrayList<>();
    private ExternalHttpServer externalServer;
    private volatile Instant startTime;

    public KcpMemoryDaemon(MemoryDatabase db) {
        this(db, DEFAULT_PORT);
    }

    public KcpMemoryDaemon(MemoryDatabase db, int port) {
        this.db = db;
        this.port = port;
    }

    /**
     * Routes of the local listener (127.0.0.1). It has no authentication yet (#108), so
     * any local user can reach whatever is registered here.
     */
    void registerLocalRoutes(TcpHttpServer server) {
        IngestHandler ingestHandler = new IngestHandler(db);
        ingestHandler.setBroadcaster(broadcaster);

        server.createContext("/health",        new HealthHandler(db, startTime));
        server.createContext("/search",        new SearchHandler(db));
        server.createContext("/sessions",      new ListHandler(db));
        server.createContext("/stats",         new StatsHandler(db));
        server.createContext("/scan",          new ScanHandler(db));
        server.createContext("/events/search", new EventsHandler(db));
        server.createContext("/governance",    new GovernanceHandler(db));
        server.createContext("/ingest",        ingestHandler);
        server.createContext("/nodes",         new NodesHandler(nodeRegistry));

        // The file browser (/files) and process control (/process) are NOT registered here
        // (#108): they read the owner's home directory and run systemctl, and this listener
        // answers any local user. They are served by the external listener, behind its API key.

        // Pending task queue (peer dispatch)
        PendingTaskStore pendingStore = new PendingTaskStore(db);
        PendingDispatchHandler pendingHandler = new PendingDispatchHandler(pendingStore);
        server.createContext("/dispatch/queue", pendingHandler);
        server.createContext("/pending", pendingHandler);
    }

    public void start() throws Exception {
        startTime = Instant.now();
        server = new TcpHttpServer(port);

        registerLocalRoutes(server);
        // #108: the local listener answers any user account on this machine, so requests must
        // carry the token from ~/.kcp/daemon-token. Default for now: accept and warn.
        LocalAuth.Mode authMode = LocalAuth.parseMode(System.getenv(LocalAuth.ENV_MODE));
        server.setAuth(LocalAuth.forDaemon(authMode,
                Path.of(System.getProperty("user.home"), ".kcp", LocalAuth.TOKEN_FILE), LOG::warning));
        LOG.info("Local listener token check: " + authMode.name().toLowerCase()
                + " (" + LocalAuth.ENV_MODE + "=off|warn|required)");

        server.start();
        LOG.info("kcp-memory daemon started on port " + port);

        // Startup update check — non-blocking, once per 24h
        Thread.ofVirtual().start(() -> {
            try {
                String currentMem = McpServer.SERVER_VERSION;
                // The installed kcp-commands version, or null when it is not installed here. It used to be
                // currentMem, which compared kcp-commands' latest release with kcp-memory's own version (#96).
                String currentCmd = InstalledVersions.kcpCommands();
                UpdateChecker.Versions v = new UpdateChecker().checkIfDue(currentMem, currentCmd);
                if (v.memoryOutdated())
                    LOG.warning("[kcp-memory] Update available: " + currentMem + " → " + v.latestMemory()
                            + "  (run: java -jar ~/.kcp/kcp-memory-daemon.jar update)");
                if (v.commandsOutdated())
                    LOG.warning("[kcp-memory] kcp-commands update available: " + v.currentCommands()
                            + " → " + v.latestCommands());
            } catch (Exception e) {
                LOG.fine("Update check failed: " + e.getMessage());
            }
        });

        // Initial scans on startup (includes agent sessions)
        Thread.ofVirtual().start(() -> {
            LOG.info("Running initial session scan on startup...");
            new SessionScanner(db).scan(false);
            LOG.info("Running initial agent session scan on startup...");
            new AgentSessionScanner(db).scan(false);
            LOG.info("Running initial event log scan on startup...");
            new EventLogScanner(db).scan();
        });

        // Background scan every 30 minutes
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "kcp-memory-scheduler");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleAtFixedRate(() -> {
            new SessionScanner(db).scan(false);
            new AgentSessionScanner(db).scan(false);
            new EventLogScanner(db).scan();
        }, 30, 30, TimeUnit.MINUTES);

        // Shutdown hook
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            LOG.info("Shutting down kcp-memory daemon...");
            scheduler.shutdownNow();
            peerSyncServices.forEach(PeerSyncService::stop);
            if (externalServer != null) externalServer.stop();
            server.stop();
            try { db.close(); } catch (SQLException ignored) {}
        }));
    }

    /**
     * Start bidirectional peer sync. Call after start(). Repeatable.
     * @param peerUri ssh://user@host or tcp://host:port
     * @param localInstanceId this instance's identifier (hostname)
     */
    public void startPeerSync(String peerUri, String localInstanceId) {
        PeerSyncService sync = new PeerSyncService(db, peerUri, localInstanceId);
        sync.setNodeRegistry(nodeRegistry);
        sync.start();
        peerSyncServices.add(sync);
    }

    /**
     * Start the external API server for mobile access. Call after start().
     */
    public void startExternalServer(String bindAddress, int port,
                                     String tlsCert, String tlsKey,
                                     String apiKey, String captureDir,
                                     String synthesisCmd) throws Exception {
        externalServer = new ExternalHttpServer(bindAddress, port, tlsCert, tlsKey, apiKey);

        // Register all internal endpoints (same data, external auth)
        externalServer.createContext("/health", new HealthHandler(db, startTime));
        externalServer.createContext("/search", new SearchHandler(db));
        externalServer.createContext("/sessions", new ListHandler(db));
        externalServer.createContext("/stats", new StatsHandler(db));
        externalServer.createContext("/events/search", new EventsHandler(db));

        // Control plane endpoints
        externalServer.createContext("/nodes", new NodesHandler(nodeRegistry));
        externalServer.createContext("/ws", new WsHandler(broadcaster));

        // File browser + process control: only here, behind the API key (#108)
        externalServer.createContext("/files", new FileHandler());
        externalServer.createContext("/process", new ProcessHandler());

        // Pending task queue (peer dispatch — available externally for mobile)
        PendingTaskStore pendingStore = new PendingTaskStore(db);
        PendingDispatchHandler pendingHandler = new PendingDispatchHandler(pendingStore);
        externalServer.createContext("/dispatch/queue", pendingHandler);
        externalServer.createContext("/pending", pendingHandler);

        // Mobile-specific endpoints
        externalServer.createContext("/dispatch", new DispatchHandler());
        externalServer.createContext("/capture",
                new CaptureHandler(Path.of(captureDir != null ? captureDir : System.getProperty("user.home") + "/.kcp/captures")));
        externalServer.createContext("/synthesis/search",
                new SynthesisProxyHandler(synthesisCmd != null ? synthesisCmd : "synthesis search"));

        externalServer.start();
    }

    public void stop() {
        if (scheduler != null) scheduler.shutdownNow();
        peerSyncServices.forEach(PeerSyncService::stop);
        if (externalServer != null) externalServer.stop();
        if (server    != null) server.stop();
    }
}
