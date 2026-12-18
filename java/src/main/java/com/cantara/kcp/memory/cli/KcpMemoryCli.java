package com.cantara.kcp.memory.cli;

import com.cantara.kcp.memory.KcpMemoryDaemon;
import com.cantara.kcp.memory.mcp.McpServer;
import com.cantara.kcp.memory.mcp.UsageLogger;
import com.cantara.kcp.memory.model.AgentSession;
import com.cantara.kcp.memory.model.CommandPattern;
import com.cantara.kcp.memory.model.ManifestEditProposal;
import com.cantara.kcp.memory.model.ManifestQualityRecord;
import com.cantara.kcp.memory.model.ManifestVersionRecord;
import com.cantara.kcp.memory.model.SearchResult;
import com.cantara.kcp.memory.model.ToolEvent;
import com.cantara.kcp.memory.scanner.AgentSessionScanner;
import com.cantara.kcp.memory.scanner.EventLogScanner;
import com.cantara.kcp.memory.scanner.SessionScanner;
import com.cantara.kcp.memory.store.AgentSessionStore;
import com.cantara.kcp.memory.store.EventStore;
import com.cantara.kcp.memory.store.ManifestEditProposalStore;
import com.cantara.kcp.memory.store.ManifestQualityStore;
import com.cantara.kcp.memory.store.MemoryDatabase;
import com.cantara.kcp.memory.store.PatternStore;
import com.cantara.kcp.memory.store.SessionStore;
import com.cantara.kcp.memory.store.ToolUsageStore;
import com.cantara.kcp.memory.update.InstalledVersions;
import com.cantara.kcp.memory.update.UpdateChecker;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import picocli.CommandLine;
import picocli.CommandLine.*;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;

/**
 * kcp-memory CLI — subcommands: daemon, scan, search, list, stats, analyze, events, agents, mcp
 */
@Command(
        name = "kcp-memory",
        mixinStandardHelpOptions = true,
        versionProvider = KcpMemoryCli.BuildVersion.class,
        description = "Episodic memory for Claude Code — index and query session history",
        subcommands = {
                KcpMemoryCli.DaemonCmd.class,
                KcpMemoryCli.StatusCmd.class,
                KcpMemoryCli.ScanCmd.class,
                KcpMemoryCli.SearchCmd.class,
                KcpMemoryCli.ListCmd.class,
                KcpMemoryCli.StatsCmd.class,
                KcpMemoryCli.AnalyzeCmd.class,
                KcpMemoryCli.SuggestSkillCmd.class,
                KcpMemoryCli.EventsCmd.class,
                KcpMemoryCli.AgentsCmd.class,
                KcpMemoryCli.McpCmd.class,
                KcpMemoryCli.UpdateCmd.class
        }
)
public class KcpMemoryCli implements Callable<Integer> {

    /** --version prints the version the jar was built as (a provider, since it is read at run time). */
    static class BuildVersion implements IVersionProvider {
        @Override
        public String[] getVersion() {
            return new String[] { McpServer.SERVER_VERSION };
        }
    }

    @Override
    public Integer call() {
        CommandLine.usage(this, System.out);
        return 0;
    }

    // ------------------------------------------------------------------
    // shared options (#46) — reused across every subcommand that opens the
    // DB or talks to the daemon, so they always agree on port/db-path with
    // each other and with whatever KCP_MEMORY_PORT/KCP_MEMORY_DB is set to.
    // ------------------------------------------------------------------
    static class DbPathMixin {
        @Option(names = "--db-path",
                description = "Path to the kcp-memory SQLite database (default: ~/.kcp/memory.db, or KCP_MEMORY_DB env)",
                defaultValue = "${KCP_MEMORY_DB}")
        String dbPath;

        MemoryDatabase open() throws java.sql.SQLException {
            if (dbPath == null || dbPath.isBlank() || dbPath.equals("${KCP_MEMORY_DB}")) {
                return new MemoryDatabase();
            }
            return new MemoryDatabase(Path.of(dbPath.replace("~", System.getProperty("user.home"))));
        }
    }

    static class PortMixin {
        @Option(names = "--port",
                description = "Daemon HTTP port (default: 7735, or KCP_MEMORY_PORT env)",
                defaultValue = "${KCP_MEMORY_PORT}")
        String port;

        int resolve() {
            if (port == null || port.isBlank() || port.equals("${KCP_MEMORY_PORT}")) {
                return KcpMemoryDaemon.DEFAULT_PORT;
            }
            try {
                return Integer.parseInt(port.trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Invalid --port value: " + port);
            }
        }
    }

    // ------------------------------------------------------------------
    // daemon — start the HTTP daemon
    // ------------------------------------------------------------------
    @Command(name = "daemon", description = "Start the kcp-memory HTTP daemon")
    static class DaemonCmd implements Callable<Integer> {

        @Mixin
        DbPathMixin dbOpt = new DbPathMixin();

        @Mixin
        PortMixin portOpt = new PortMixin();

        @Option(names = "--peer", arity = "0..*",
                description = "Peer URI(s) for bidirectional sync (repeatable: ssh://user@host[:sshport][?port=remoteHttpPort], or tcp://host:port)")
        private List<String> peerUris;

        @Option(names = "--serve",
                description = "Bind address for external mobile API (e.g., 0.0.0.0:8443)")
        private String serveAddress;

        @Option(names = "--tls-cert",
                description = "Path to TLS certificate (PEM or PKCS12)")
        private String tlsCert;

        @Option(names = "--tls-key",
                description = "Path to TLS private key (PEM or password)")
        private String tlsKey;

        @Option(names = "--api-key",
                description = "API key for external access (or KCP_API_KEY env)",
                defaultValue = "${KCP_API_KEY}")
        private String apiKey;

        @Option(names = "--capture-dir",
                description = "Directory for mobile knowledge captures",
                defaultValue = "~/.kcp/captures")
        private String captureDir;

        @Option(names = "--synthesis-cmd",
                description = "Command to query Synthesis",
                defaultValue = "synthesis search")
        private String synthesisCmd;

        @Override
        public Integer call() throws Exception {
            int port = portOpt.resolve();
            MemoryDatabase db = dbOpt.open();
            KcpMemoryDaemon daemon = new KcpMemoryDaemon(db, port);
            daemon.start();
            System.out.printf("[kcp-memory] daemon running on port %d — press Ctrl+C to stop%n", port);

            // Start peer sync if --peer specified
            String localId = java.net.InetAddress.getLocalHost().getHostName();
            if (peerUris != null) {
                for (String uri : peerUris) {
                    System.out.printf("[kcp-memory] starting peer sync with %s%n", uri);
                    daemon.startPeerSync(uri, localId);
                }
            }

            // Start external server if --serve specified
            if (serveAddress != null) {
                if (apiKey == null || apiKey.isBlank() || apiKey.equals("${KCP_API_KEY}")) {
                    System.err.println("ERROR: --api-key (or KCP_API_KEY env) required with --serve");
                    return 1;
                }
                String[] parts = serveAddress.split(":");
                String host = parts.length > 1 ? parts[0] : "0.0.0.0";
                int externalPort = Integer.parseInt(parts[parts.length - 1]);

                // Expand ~ in capture-dir
                String expandedCaptureDir = captureDir.replace("~", System.getProperty("user.home"));

                daemon.startExternalServer(host, externalPort, tlsCert, tlsKey, apiKey, expandedCaptureDir, synthesisCmd);
                System.out.printf("[kcp-memory] external API serving on %s:%d%n", host, externalPort);
            }

            Thread.currentThread().join(); // block until killed
            return 0;
        }
    }

    // ------------------------------------------------------------------
    // status — health, uptime, freshness, process-supervision state (#32)
    // ------------------------------------------------------------------
    @Command(name = "status", description = "Show daemon health, uptime, freshness, and process-supervision state")
    static class StatusCmd implements Callable<Integer> {

        @Mixin
        PortMixin portOpt = new PortMixin();

        @Override
        public Integer call() {
            int port = portOpt.resolve();
            JsonNode health = fetchHealth(port);
            if (health == null) {
                System.out.println("  daemon:      NOT RUNNING (or unreachable on port " + port + ")");
                printSupervision();
                return 1;
            }
            System.out.println("  daemon:      running");
            System.out.printf("  version:     %s%n", health.path("version").asText("?"));
            System.out.printf("  sessions:    %,d%n", health.path("sessions").asLong(0));
            System.out.printf("  uptime:      %s%n", formatDuration(health.path("uptimeSeconds").asLong(-1)));
            System.out.printf("  last scan:   %s (%s ago)%n",
                    health.path("lastScannedAt").asText("never"),
                    health.hasNonNull("freshnessSeconds") ? formatDuration(health.path("freshnessSeconds").asLong()) : "unknown");
            printSupervision();
            return 0;
        }

        private JsonNode fetchHealth(int port) {
            try {
                HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create("http://127.0.0.1:" + port + "/health"))
                        .timeout(Duration.ofSeconds(2)).GET().build();
                HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
                return resp.statusCode() == 200 ? new ObjectMapper().readTree(resp.body()) : null;
            } catch (Exception e) {
                return null;
            }
        }

        private void printSupervision() {
            String os = System.getProperty("os.name", "").toLowerCase();
            if (os.contains("mac")) {
                String out = runQuiet("launchctl", "list", "com.cantara.kcp-memory");
                System.out.printf("  supervision: launchd — %s%n", out != null && !out.isBlank() ? "loaded" : "not loaded");
            } else if (os.contains("linux")) {
                String out = runQuiet("systemctl", "--user", "is-active", "kcp-memory");
                System.out.printf("  supervision: systemd (--user) — %s%n", out != null ? out.trim() : "unknown (systemctl unavailable)");
            } else {
                System.out.println("  supervision: unmanaged (unsupported OS for auto-detection)");
            }
        }

        private static String runQuiet(String... cmd) {
            try {
                Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
                String out = new String(p.getInputStream().readAllBytes());
                p.waitFor(3, TimeUnit.SECONDS);
                return out;
            } catch (Exception e) {
                return null;
            }
        }

        private static String formatDuration(long s) {
            if (s < 0) return "?";
            long h = s / 3600, m = (s % 3600) / 60, sec = s % 60;
            return h > 0 ? String.format("%dh%dm", h, m) : m > 0 ? String.format("%dm%ds", m, sec) : sec + "s";
        }
    }

    // ------------------------------------------------------------------
    // scan — index session transcripts
    // ------------------------------------------------------------------
    @Command(name = "scan", description = "Scan ~/.claude/projects/ and index new/changed sessions")
    static class ScanCmd implements Callable<Integer> {

        @Mixin
        DbPathMixin dbOpt = new DbPathMixin();

        @Option(names = {"--force", "-f"}, description = "Re-index all sessions, not just new ones")
        boolean force;

        @Option(names = {"--include-agents"}, description = "Also scan subagent transcripts (default: true)",
                defaultValue = "true", negatable = true)
        boolean includeAgents;

        @Override
        public Integer call() throws Exception {
            try (MemoryDatabase db = dbOpt.open()) {
                // Main session scan
                SessionScanner scanner = new SessionScanner(db);
                System.out.println("[kcp-memory] scanning sessions...");
                SessionScanner.ScanResult result = scanner.scan(force);
                System.out.printf("[kcp-memory] sessions: %d indexed, %d skipped, %d errors%n",
                        result.indexed(), result.skipped(), result.errors());
                if (result.deferred() > 0) {
                    System.out.printf("[kcp-memory] %d large changed file(s) left for a later scan (parsed recently, due in %d s); use --force to index now%n",
                            result.deferred(), (result.retryAfterMs() + 999) / 1000);
                }
                if (result.hasErrors()) {
                    result.errorMessages().forEach(e -> System.err.println("  ERROR: " + e));
                }

                // Agent session scan
                if (includeAgents) {
                    AgentSessionScanner agentScanner = new AgentSessionScanner(db);
                    System.out.println("[kcp-memory] scanning agent sessions...");
                    AgentSessionScanner.ScanResult agentResult = agentScanner.scan(force);
                    System.out.printf("[kcp-memory] agents:   %d indexed, %d skipped, %d errors%n",
                            agentResult.indexed(), agentResult.skipped(), agentResult.errors());
                    if (agentResult.hasErrors()) {
                        agentResult.errorMessages().forEach(e -> System.err.println("  ERROR: " + e));
                    }
                }

                return result.hasErrors() ? 1 : 0;
            }
        }
    }

    // ------------------------------------------------------------------
    // search — full-text search
    // ------------------------------------------------------------------
    @Command(name = "search", description = "Search session transcripts using full-text search")
    static class SearchCmd implements Callable<Integer> {

        @Mixin
        DbPathMixin dbOpt = new DbPathMixin();

        @Parameters(arity = "1..*", description = "Search query")
        List<String> queryWords;

        @Option(names = {"--limit", "-n"}, description = "Max results (default: 10)", defaultValue = "10")
        int limit;

        @Override
        public Integer call() throws Exception {
            String query = String.join(" ", queryWords);
            try (MemoryDatabase db = dbOpt.open()) {
                SessionStore store = new SessionStore(db);
                List<SearchResult> results = store.search(query, limit);
                UsageLogger.logSearchSync(query, results.size());
                if (results.isEmpty()) {
                    System.out.println("[kcp-memory] no results for: " + query);
                    return 0;
                }
                System.out.printf("[kcp-memory] %d result(s) for \"%s\"%n%n", results.size(), query);
                for (SearchResult r : results) {
                    printSession(r);
                }
                return 0;
            }
        }
    }

    // ------------------------------------------------------------------
    // list — list recent sessions
    // ------------------------------------------------------------------
    @Command(name = "list", description = "List recent Claude Code sessions")
    static class ListCmd implements Callable<Integer> {

        @Mixin
        DbPathMixin dbOpt = new DbPathMixin();

        @Option(names = {"--project", "-p"}, description = "Filter by project directory")
        String project;

        @Option(names = {"--limit", "-n"}, description = "Max results (default: 20)", defaultValue = "20")
        int limit;

        @Override
        public Integer call() throws Exception {
            try (MemoryDatabase db = dbOpt.open()) {
                SessionStore store = new SessionStore(db);
                List<SearchResult> sessions = store.list(project, limit);
                if (sessions.isEmpty()) {
                    System.out.println("[kcp-memory] no sessions indexed yet. Run: kcp-memory scan");
                    return 0;
                }
                System.out.printf("[kcp-memory] %d session(s)%s%n%n",
                        sessions.size(),
                        project != null ? " in " + project : "");
                for (SearchResult r : sessions) {
                    printSession(r);
                }
                return 0;
            }
        }
    }

    // ------------------------------------------------------------------
    // stats — aggregate statistics
    // ------------------------------------------------------------------
    @Command(name = "stats", description = "Show aggregate statistics across all indexed sessions")
    static class StatsCmd implements Callable<Integer> {

        @Mixin
        DbPathMixin dbOpt = new DbPathMixin();

        @Override
        public Integer call() throws Exception {
            try (MemoryDatabase db = dbOpt.open()) {
                SessionStore sessionStore = new SessionStore(db);
                ToolUsageStore toolStore  = new ToolUsageStore(db);
                AgentSessionStore agentStore = new AgentSessionStore(db);

                SessionStore.Stats stats = sessionStore.stats();
                AgentSessionStore.Stats agentStats = agentStore.stats();
                var topTools = toolStore.topTools(10);

                System.out.println("[kcp-memory] statistics");
                System.out.println("─────────────────────────────────");
                System.out.printf("  Sessions:    %,d%n", stats.totalSessions());
                System.out.printf("  Turns:       %,d%n", stats.totalTurns());
                System.out.printf("  Tool calls:  %,d%n", stats.totalToolCalls());
                System.out.printf("  Oldest:      %s%n", nullSafe(stats.oldest()));
                System.out.printf("  Newest:      %s%n", nullSafe(stats.newest()));
                System.out.println();
                System.out.println("  Subagents:");
                System.out.printf("    Agents:          %,d%n", agentStats.totalAgents());
                System.out.printf("    Parent sessions: %,d%n", agentStats.parentSessions());
                System.out.printf("    Agent turns:     %,d%n", agentStats.totalTurns());
                System.out.printf("    Agent tool calls:%,d%n", agentStats.totalToolCalls());
                System.out.printf("    Agent messages:  %,d%n", agentStats.totalMessages());
                System.out.println();
                System.out.println("  Top tools:");
                topTools.forEach(t ->
                        System.out.printf("    %-25s %,d%n", t.toolName(), t.count()));
                return 0;
            }
        }

        private String nullSafe(String s) { return s != null ? s : "—"; }
    }

    // ------------------------------------------------------------------
    // analyze — manifest quality feedback loop
    // ------------------------------------------------------------------
    @Command(name = "analyze", description = "Analyze manifest quality — surface manifests that correlate with retries, errors, and help lookups")
    static class AnalyzeCmd implements Callable<Integer> {

        @Mixin
        DbPathMixin dbOpt = new DbPathMixin();

        @Option(names = {"--top"}, description = "Number of manifests to show (default: 20)", defaultValue = "20")
        int top;

        @Option(names = {"--since"}, description = "Only consider events from the last N days (default: 30)", defaultValue = "30")
        int sinceDays;

        @Option(names = {"--min-calls"}, description = "Exclude manifests with fewer than N calls (default: 5)", defaultValue = "5")
        int minCalls;

        @Option(names = {"--by-version"}, description = "Group results by manifest version (content hash) to compare before/after improvements")
        boolean byVersion;

        @Option(names = {"--propose"}, description = "Mine evidence-backed edit proposals instead of the summary table (#64) — inert output for human review, never an automatic edit")
        boolean propose;

        @Option(names = {"--propose-threshold"}, description = "Minimum quality score to propose a manifest for review (0-1, higher = worse; default: 0.15)", defaultValue = "0.15")
        double proposeThreshold;

        @Option(names = {"--propose-evidence"}, description = "Max session IDs to attach as evidence per proposal (default: 5)", defaultValue = "5")
        int proposeEvidence;

        @Option(names = {"--out"}, description = "With --propose: directory to write one <manifest-key>.yaml proposal file into (default: print to stdout)")
        String outDir;

        @Override
        public Integer call() throws Exception {
            try (MemoryDatabase db = dbOpt.open()) {
                // Ingest any new events before analyzing
                new EventLogScanner(db).scan();

                ManifestQualityStore store = new ManifestQualityStore(db);
                int  totalManifests = store.countManifests();
                long totalCalls     = store.countManifestCalls();

                if (propose) {
                    return callPropose(db);
                }

                if (byVersion) {
                    return callByVersion(store, totalManifests, totalCalls);
                }

                List<ManifestQualityRecord> records = store.analyze(sinceDays, minCalls, top);

                if (records.isEmpty()) {
                    System.out.printf("[kcp-memory] manifest quality analysis — %d manifests, %,d total calls%n",
                            totalManifests, totalCalls);
                    System.out.println("  No manifests with enough data (min " + minCalls + " calls in last " + sinceDays + " days).");
                    return 0;
                }

                System.out.printf("[kcp-memory] manifest quality analysis — %d manifests, %,d total calls%n%n",
                        totalManifests, totalCalls);

                // Header
                System.out.printf("  %-25s %5s   %7s  %13s  %6s   %5s%n",
                        "MANIFEST KEY", "CALLS", "RETRIES", "HELP-FOLLOWUP", "ERRORS", "SCORE");
                System.out.println("  " + "─".repeat(70));

                // Rows
                for (ManifestQualityRecord r : records) {
                    String indicator = r.qualityScore() >= 0.20 ? " <- needs attention"
                                     : r.qualityScore() <= 0.05 ? " ok" : "";
                    System.out.printf("  %-25s %5d   %5.0f%%  %11.0f%%  %4.0f%%   %.2f%s%n",
                            truncate(r.manifestKey(), 25),
                            r.totalCalls(),
                            r.retryRate() * 100,
                            r.helpFollowupRate() * 100,
                            r.errorRate() * 100,
                            r.qualityScore(),
                            indicator);
                }

                // Summary: top 3 needing attention
                List<ManifestQualityRecord> needsAttention = records.stream()
                        .filter(r -> r.qualityScore() >= 0.15)
                        .limit(3)
                        .toList();

                if (!needsAttention.isEmpty()) {
                    System.out.println();
                    System.out.println("  Top " + needsAttention.size() + " needing attention:");
                    for (ManifestQualityRecord r : needsAttention) {
                        StringBuilder reason = new StringBuilder();
                        if (r.retryRate() >= 0.20) reason.append("high retry rate (").append(String.format("%.0f%%", r.retryRate() * 100)).append(")");
                        if (r.helpFollowupRate() >= 0.10) {
                            if (!reason.isEmpty()) reason.append(" + ");
                            reason.append("high help-followup (").append(String.format("%.0f%%", r.helpFollowupRate() * 100)).append(")");
                        }
                        if (r.errorRate() >= 0.15) {
                            if (!reason.isEmpty()) reason.append(" + ");
                            reason.append("error rate (").append(String.format("%.0f%%", r.errorRate() * 100)).append(")");
                        }
                        if (reason.isEmpty()) reason.append("composite score ").append(String.format("%.2f", r.qualityScore()));
                        System.out.printf("    %-25s — %s%n", r.manifestKey(), reason);
                    }
                }

                System.out.println();
                System.out.println("  Tip: improve manifests at ~/.kcp/commands/<key>.yaml or submit a PR.");

                return 0;
            }
        }

        private int callByVersion(ManifestQualityStore store, int totalManifests, long totalCalls) throws Exception {
            List<ManifestVersionRecord> records = store.analyzeByVersion(sinceDays, minCalls);

            System.out.printf("[kcp-memory] manifest quality by version — %d manifests, %,d total calls%n%n",
                    totalManifests, totalCalls);

            if (records.isEmpty()) {
                System.out.println("  No manifests with enough data (min " + minCalls + " calls in last " + sinceDays + " days).");
                return 0;
            }

            String today = java.time.LocalDate.now().toString();
            String currentKey = null;
            double prevScore  = Double.NaN;

            for (ManifestVersionRecord r : records) {
                if (!r.manifestKey().equals(currentKey)) {
                    if (currentKey != null) System.out.println();
                    System.out.println(r.manifestKey() + ":");
                    currentKey = r.manifestKey();
                    prevScore  = Double.NaN;
                }

                String dateTo = r.lastSeen().equals(today) ? "present" : r.lastSeen();
                String diff   = "";
                if (!Double.isNaN(prevScore)) {
                    double delta = r.qualityScore() - prevScore;
                    diff = String.format("  %s %.2f", delta <= 0 ? "↓" : "↑", Math.abs(delta));
                } else {
                    diff = "  ← before";
                }

                System.out.printf("  [%s]  %s → %-10s  calls=%d  retry=%.0f%%  score=%.2f%s%n",
                        r.manifestVersion(),
                        r.firstSeen(), dateTo,
                        r.totalCalls(),
                        r.retryRate() * 100,
                        r.qualityScore(),
                        diff);

                prevScore = r.qualityScore();
            }
            System.out.println();
            return 0;
        }

        private int callPropose(MemoryDatabase db) throws Exception {
            ManifestEditProposalStore proposalStore = new ManifestEditProposalStore(db);
            List<ManifestEditProposal> proposals = proposalStore.proposeEdits(
                    sinceDays, minCalls, proposeThreshold, proposeEvidence);

            if (proposals.isEmpty()) {
                System.out.printf("[kcp-memory] no manifests at or above quality score %.2f in the last %d days " +
                        "(min %d calls).%n", proposeThreshold, sinceDays, minCalls);
                return 0;
            }

            System.out.printf("[kcp-memory] %d evidence-backed proposal(s) — last %d days, score >= %.2f%n%n",
                    proposals.size(), sinceDays, proposeThreshold);

            java.nio.file.Path outPath = null;
            if (outDir != null && !outDir.isBlank()) {
                outPath = Path.of(outDir.replace("~", System.getProperty("user.home")));
                Files.createDirectories(outPath);
            }

            for (ManifestEditProposal p : proposals) {
                String yaml = proposalYaml(p);
                if (outPath != null) {
                    java.nio.file.Path file = outPath.resolve(p.manifestKey() + ".yaml");
                    Files.writeString(file, yaml);
                    System.out.printf("  %-25s  score=%.2f  %2d/%d sessions  -> %s%n",
                            truncate(p.manifestKey(), 25), p.qualityScore(),
                            p.affectedSessions(), p.totalSessions(), file);
                } else {
                    System.out.println(yaml);
                }
            }

            if (outPath == null) {
                System.out.println("Inert proposals — review each, edit the real skill/manifest YAML, and commit a new signed version.");
            } else {
                System.out.println();
                System.out.println("Inert proposals in " + outPath + " — review each, edit the real skill/manifest YAML, and commit a new signed version.");
            }
            return 0;
        }

        private String proposalYaml(ManifestEditProposal p) {
            StringBuilder sb = new StringBuilder();
            sb.append("# Draft edit proposal generated by kcp-memory analyze --propose (#64)\n");
            sb.append(String.format("# Evidence: manifest \"%s\" showed %s in %d of %d sessions (last %d days)%n",
                    p.manifestKey(), p.reason(), p.affectedSessions(), p.totalSessions(), sinceDays));
            sb.append("manifest_key: ").append(p.manifestKey()).append('\n');
            sb.append("proposal: |\n");
            sb.append("  TODO: describe the specific change to make to this manifest/skill.\n");
            sb.append("evidence:\n");
            sb.append("  reason: \"").append(p.reason()).append("\"\n");
            sb.append("  quality_score: ").append(String.format("%.2f", p.qualityScore())).append('\n');
            sb.append("  total_calls: ").append(p.totalCalls()).append('\n');
            sb.append("  total_sessions: ").append(p.totalSessions()).append('\n');
            sb.append("  affected_sessions: ").append(p.affectedSessions()).append('\n');
            sb.append("  retry_sessions: ").append(p.retrySessions()).append('\n');
            sb.append("  help_sessions: ").append(p.helpSessions()).append('\n');
            sb.append("  error_sessions: ").append(p.errorSessions()).append('\n');
            sb.append("  sessions:\n");
            for (String sid : p.evidenceSessionIds()) {
                sb.append("    - ").append(sid).append('\n');
            }
            sb.append("generated_at: ").append(p.generatedAt()).append('\n');
            sb.append("status: proposed  # never auto-applied — human review required, see knowledge-context-protocol#199\n");
            return sb.toString();
        }

        private static String truncate(String s, int max) {
            if (s == null) return "?";
            return s.length() <= max ? s : s.substring(0, max - 1) + "…";
        }
    }

    // ------------------------------------------------------------------
    // suggest-skill — mine recurring command patterns as draft skill YAML
    // ------------------------------------------------------------------
    @Command(name = "suggest-skill",
             description = "Mine recurring command patterns across sessions as draft skill YAML (#19)")
    static class SuggestSkillCmd implements Callable<Integer> {

        @Mixin
        DbPathMixin dbOpt = new DbPathMixin();

        @Option(names = {"--since"}, description = "Only consider events from the last N days (default: 30)", defaultValue = "30")
        int sinceDays;

        @Option(names = {"--min-occurrences"}, description = "Exclude patterns seen in fewer than N distinct sessions (default: 3)", defaultValue = "3")
        int minSessions;

        @Option(names = {"--limit"}, description = "Max candidate patterns to return (default: 20)", defaultValue = "20")
        int limit;

        @Option(names = {"--out"}, description = "Directory to write one <name>.yaml file per candidate into (default: print to stdout)")
        String outDir;

        @Override
        public Integer call() throws Exception {
            try (MemoryDatabase db = dbOpt.open()) {
                // Ingest any new events before mining
                new EventLogScanner(db).scan();

                PatternStore store = new PatternStore(db);
                List<CommandPattern> patterns = store.findRecurringCommands(sinceDays, minSessions, limit);

                if (patterns.isEmpty()) {
                    System.out.printf("[kcp-memory] no recurring command patterns in the last %d days " +
                            "(min %d distinct sessions).%n", sinceDays, minSessions);
                    return 0;
                }

                System.out.printf("[kcp-memory] %d candidate pattern(s) — last %d days, min %d sessions%n%n",
                        patterns.size(), sinceDays, minSessions);

                java.nio.file.Path outPath = null;
                if (outDir != null && !outDir.isBlank()) {
                    outPath = Path.of(outDir.replace("~", System.getProperty("user.home")));
                    Files.createDirectories(outPath);
                }

                java.util.Set<String> usedNames = new java.util.HashSet<>();
                for (CommandPattern p : patterns) {
                    String name = uniqueSlug(p.command(), usedNames);
                    String yaml = draftSkillYaml(name, p);

                    if (outPath != null) {
                        java.nio.file.Path file = outPath.resolve(name + ".yaml");
                        Files.writeString(file, yaml);
                        System.out.printf("  %-45s  %2dx across %d sessions  -> %s%n",
                                truncate(p.command(), 45), p.occurrenceCount(), p.sessionCount(), file);
                    } else {
                        System.out.println(yaml);
                    }
                }

                if (outPath == null) {
                    System.out.println("Review each draft above, edit description/instructions, then commit as a skill.");
                } else {
                    System.out.println();
                    System.out.println("Review each draft in " + outPath + ", edit description/instructions, then commit.");
                }
                return 0;
            }
        }

        private String draftSkillYaml(String name, CommandPattern p) {
            StringBuilder sb = new StringBuilder();
            sb.append("# Draft generated by kcp-memory suggest-skill\n");
            sb.append(String.format("# Pattern: \"%s\" appeared %d time%s across %d session%s%n",
                    truncate(p.command(), 60),
                    p.occurrenceCount(), p.occurrenceCount() == 1 ? "" : "s",
                    p.sessionCount(), p.sessionCount() == 1 ? "" : "s"));
            sb.append("name: ").append(name).append('\n');
            sb.append("description: \"TODO — recurring command pattern, seen ")
              .append(p.occurrenceCount()).append(" times across ").append(p.sessionCount())
              .append(" sessions. Describe when an agent should reach for this.\"\n");
            sb.append("instructions: |\n");
            sb.append("  TODO: explain when/why to use this pattern.\n");
            sb.append("\n");
            sb.append("  ```bash\n");
            sb.append("  ").append(p.command()).append('\n');
            sb.append("  ```\n");
            sb.append('\n');
            List<String> ids = p.sessionIds();
            String shownIds = ids.size() <= 3
                    ? String.join(", ", ids)
                    : String.join(", ", ids.subList(0, 3)) + ", +" + (ids.size() - 3) + " more";
            sb.append("  Seen in sessions: ").append(shownIds).append('\n');
            sb.append("  First seen: ").append(p.firstSeen()).append("   Last seen: ").append(p.lastSeen()).append('\n');
            return sb.toString();
        }

        /** Slugify a command into a skill name; disambiguate collisions with -2, -3, etc. */
        private String uniqueSlug(String command, java.util.Set<String> used) {
            String base = slugify(command);
            String candidate = base;
            int n = 2;
            while (!used.add(candidate)) {
                candidate = base + "-" + n++;
            }
            return candidate;
        }

        private String slugify(String command) {
            List<String> significant = new ArrayList<>();
            for (String token : command.trim().split("\\s+")) {
                if (significant.size() >= 5) break;
                if (token.matches("^[A-Za-z_][A-Za-z0-9_]*=.*")) continue; // skip FOO=bar env assignments
                significant.add(token);
            }
            String joined = significant.isEmpty() ? command : String.join(" ", significant);
            String slug = joined.toLowerCase()
                    .replaceAll("[^a-z0-9]+", "-")
                    .replaceAll("^-+|-+$", "");
            if (slug.length() > 40) {
                slug = slug.substring(0, 40).replaceAll("-+$", "");
            }
            if (slug.isBlank()) slug = "recurring-command";
            return slug + "-pattern";
        }

        private static String truncate(String s, int max) {
            if (s == null) return "?";
            return s.length() <= max ? s : s.substring(0, max - 1) + "…";
        }
    }

    // ------------------------------------------------------------------
    // events — search tool-call events from ~/.kcp/events.jsonl
    // ------------------------------------------------------------------
    @Command(name = "events", description = "Search tool-call events indexed from ~/.kcp/events.jsonl",
             subcommands = { KcpMemoryCli.EventsCmd.EventsSearchCmd.class })
    static class EventsCmd implements Callable<Integer> {
        @Override
        public Integer call() {
            CommandLine.usage(this, System.out);
            return 0;
        }

        @Command(name = "search", description = "Full-text search over indexed tool-call events")
        static class EventsSearchCmd implements Callable<Integer> {

            @Mixin
            DbPathMixin dbOpt = new DbPathMixin();

            @Parameters(arity = "1..*", description = "Search query")
            List<String> queryWords;

            @Option(names = {"--limit", "-n"}, description = "Max results (default: 20)", defaultValue = "20")
            int limit;

            @Override
            public Integer call() throws Exception {
                String query = String.join(" ", queryWords);
                try (MemoryDatabase db = dbOpt.open()) {
                    // Ingest any new events before searching
                    new EventLogScanner(db).scan();

                    EventStore store = new EventStore(db);
                    List<ToolEvent> results = store.search(query, limit);
                    UsageLogger.logSearch(query, results.size());
                    Thread.sleep(400); // let virtual thread flush to DB before JVM exit (daemon thread)
                    if (results.isEmpty()) {
                        System.out.println("[kcp-memory] no events for: " + query);
                        return 0;
                    }
                    System.out.printf("[kcp-memory] %d event(s) for \"%s\"%n%n", results.size(), query);
                    for (ToolEvent e : results) {
                        printEvent(e);
                    }
                    return 0;
                }
            }
        }
    }

    private static void printEvent(ToolEvent e) {
        System.out.printf("  %s  %s%n",
                e.eventTs() != null ? e.eventTs().substring(0, 19).replace('T', ' ') : "?",
                e.projectDir());
        System.out.printf("  %s  [%s]%n",
                e.sessionId().length() > 8 ? e.sessionId().substring(0, 8) : e.sessionId(),
                e.manifestKey() != null ? e.manifestKey() : "no-manifest");
        String cmd = e.command();
        if (cmd.length() > 120) cmd = cmd.substring(0, 120) + "…";
        System.out.printf("  $ %s%n%n", cmd);
    }

    // ------------------------------------------------------------------
    // agents — list and search subagent sessions
    // ------------------------------------------------------------------
    @Command(name = "agents", description = "List and search subagent sessions",
             subcommands = {
                     KcpMemoryCli.AgentsCmd.AgentsListCmd.class,
                     KcpMemoryCli.AgentsCmd.AgentsSearchCmd.class
             })
    static class AgentsCmd implements Callable<Integer> {
        @Override
        public Integer call() {
            CommandLine.usage(this, System.out);
            return 0;
        }

        @Command(name = "list", description = "List subagent sessions, optionally filtered by parent session")
        static class AgentsListCmd implements Callable<Integer> {

            @Mixin
            DbPathMixin dbOpt = new DbPathMixin();

            @Option(names = {"--session", "-s"}, description = "Filter by parent session ID")
            String sessionId;

            @Option(names = {"--limit", "-n"}, description = "Max results (default: 20)", defaultValue = "20")
            int limit;

            @Override
            public Integer call() throws Exception {
                try (MemoryDatabase db = dbOpt.open()) {
                    AgentSessionStore store = new AgentSessionStore(db);
                    List<AgentSession> agents;
                    if (sessionId != null && !sessionId.isBlank()) {
                        agents = store.listByParent(sessionId, limit);
                    } else {
                        agents = store.list(null, limit);
                    }
                    if (agents.isEmpty()) {
                        System.out.println("[kcp-memory] no agent sessions found. Run: kcp-memory scan");
                        return 0;
                    }
                    System.out.printf("[kcp-memory] %d agent session(s)%s%n%n",
                            agents.size(),
                            sessionId != null ? " for session " + sessionId.substring(0, Math.min(8, sessionId.length())) : "");
                    for (AgentSession a : agents) {
                        printAgent(a);
                    }
                    return 0;
                }
            }
        }

        @Command(name = "search", description = "Search subagent transcripts using full-text search")
        static class AgentsSearchCmd implements Callable<Integer> {

            @Mixin
            DbPathMixin dbOpt = new DbPathMixin();

            @Parameters(arity = "1..*", description = "Search query")
            List<String> queryWords;

            @Option(names = {"--limit", "-n"}, description = "Max results (default: 10)", defaultValue = "10")
            int limit;

            @Override
            public Integer call() throws Exception {
                String query = String.join(" ", queryWords);
                try (MemoryDatabase db = dbOpt.open()) {
                    AgentSessionStore store = new AgentSessionStore(db);
                    List<AgentSession> results = store.search(query, limit);
                    if (results.isEmpty()) {
                        System.out.println("[kcp-memory] no agent sessions for: " + query);
                        return 0;
                    }
                    System.out.printf("[kcp-memory] %d agent session(s) for \"%s\"%n%n",
                            results.size(), query);
                    for (AgentSession a : results) {
                        printAgent(a);
                    }
                    return 0;
                }
            }
        }
    }

    private static void printAgent(AgentSession a) {
        String date = a.getFirstSeenAt() != null ? a.getFirstSeenAt().substring(0, 10) : "?";
        System.out.printf("  %s  %s%n", date,
                a.getAgentSlug() != null ? a.getAgentSlug() : a.getAgentId());
        System.out.printf("  agent=%s  parent=%s  turns=%d  tools=%d  msgs=%d%n",
                a.getAgentId().substring(0, Math.min(8, a.getAgentId().length())),
                a.getParentSessionId().substring(0, Math.min(8, a.getParentSessionId().length())),
                a.getTurnCount(), a.getToolCallCount(), a.getMessageCount());
        if (a.getCwd() != null) {
            System.out.printf("  cwd=%s%n", a.getCwd());
        }
        if (a.getFirstMessage() != null) {
            String msg = a.getFirstMessage();
            if (msg.length() > 120) msg = msg.substring(0, 120) + "…";
            System.out.printf("  \"%s\"%n", msg);
        }
        System.out.println();
    }

    // ------------------------------------------------------------------
    // mcp — stdio MCP server for Claude Code integration
    // ------------------------------------------------------------------
    @Command(name = "mcp", description = "Start the kcp-memory MCP stdio server (for ~/.claude/settings.json mcpServers)")
    static class McpCmd implements Callable<Integer> {

        @Mixin
        DbPathMixin dbOpt = new DbPathMixin();

        @Override
        public Integer call() throws Exception {
            // JUL ConsoleHandler already writes to System.err by default —
            // stdout is the MCP protocol channel and must not be polluted.
            MemoryDatabase db = dbOpt.open();
            new McpServer(db).run();
            db.close();
            return 0;
        }
    }

    // ------------------------------------------------------------------
    // update — check for and install updates
    // ------------------------------------------------------------------
    @Command(name = "update", description = "Check for kcp-memory and kcp-commands updates and optionally install them")
    static class UpdateCmd implements Callable<Integer> {

        @Option(names = {"--check"}, description = "Only check; exit 1 if updates are available (scriptable)")
        boolean checkOnly;

        @Option(names = {"--yes", "-y"}, description = "Install without confirmation prompt")
        boolean yes;

        @Override
        public Integer call() throws Exception {
            UpdateChecker checker = new UpdateChecker();
            String currentMem = McpServer.SERVER_VERSION;
            String currentCmd = InstalledVersions.kcpCommands();   // null when kcp-commands is not installed

            System.out.println("Checking for updates...");
            UpdateChecker.Versions v = checker.checkNow(currentMem, currentCmd);

            // A latest of null means GitHub could not be asked and no earlier check knew: say so,
            // never "up to date" (that is what a failed check used to look like).
            System.out.printf("  kcp-memory    installed: %-10s  latest: %-10s  %s%n",
                    v.currentMemory(), v.latestMemory() != null ? v.latestMemory() : "unknown",
                    v.memoryOutdated() ? "<-- UPDATE AVAILABLE"
                            : v.latestMemory() == null ? "could not check (GitHub unreachable)" : "up to date");
            System.out.printf("  kcp-commands  installed: %-10s  latest: %-10s  %s%n",
                    v.currentCommands() != null ? v.currentCommands() : "not found",
                    v.latestCommands() != null ? v.latestCommands() : "unknown",
                    v.currentCommands() == null ? "not installed here, not compared"
                            : v.commandsOutdated() ? "<-- UPDATE AVAILABLE"
                            : v.latestCommands() == null ? "could not check (GitHub unreachable)" : "up to date");
            System.out.println();

            if (!v.anyOutdated()) {
                boolean unknown = v.latestMemory() == null || (v.currentCommands() != null && v.latestCommands() == null);
                if (unknown) {
                    System.out.println("Could not check everything: try again later.");
                    return checkOnly ? 2 : 0; // 2 = could not tell (1 = update available)
                }
                System.out.println("Everything up to date.");
                return 0;
            }
            if (checkOnly) {
                return 1;
            }

            if (!yes) {
                System.out.print("Download and install? [y/N] ");
                String answer = new BufferedReader(new InputStreamReader(System.in)).readLine();
                if (answer == null || !answer.strip().equalsIgnoreCase("y")) {
                    System.out.println("Cancelled.");
                    return 0;
                }
            }

            Path kcpDir = Path.of(System.getProperty("user.home"), ".kcp");

            if (v.memoryOutdated()) {
                System.out.printf("Downloading kcp-memory-daemon.jar v%s...%n", v.latestMemory());
                checker.downloadJar(UpdateChecker.MEM_REPO, UpdateChecker.MEM_JAR);
                System.out.println("  done.");
            }
            if (v.commandsOutdated() && Files.exists(kcpDir.resolve(UpdateChecker.CMD_JAR))) {
                System.out.printf("Downloading kcp-commands-daemon.jar v%s...%n", v.latestCommands());
                checker.downloadJar(UpdateChecker.CMD_REPO, UpdateChecker.CMD_JAR);
                System.out.println("  done.");
            }

            System.out.println("\nUpdated. Restart daemons to apply:");
            System.out.println("  pkill -f 'kcp-memory.*daemon'; nohup java -jar ~/.kcp/kcp-memory-daemon.jar daemon > /tmp/kcp-memory-daemon.log 2>&1 &");
            if (v.commandsOutdated() && Files.exists(kcpDir.resolve(UpdateChecker.CMD_JAR)))
                System.out.println("  pkill -f kcp-commands-daemon; nohup java -jar ~/.kcp/kcp-commands-daemon.jar > /tmp/kcp-commands.log 2>&1 &");
            return 0;
        }
    }

    // ------------------------------------------------------------------
    // Shared formatting
    // ------------------------------------------------------------------
    private static void printSession(SearchResult r) {
        System.out.printf("  %s  %s%n", r.getStartedAt() != null ? r.getStartedAt().substring(0, 10) : "?",
                r.getProjectDir());
        System.out.printf("  %s  turns=%d  tools=%d%n",
                r.getSessionId().substring(0, Math.min(8, r.getSessionId().length())),
                r.getTurnCount(), r.getToolCallCount());
        if (r.getFirstMessage() != null) {
            String msg = r.getFirstMessage();
            if (msg.length() > 120) msg = msg.substring(0, 120) + "…";
            System.out.printf("  \"%s\"%n", msg);
        }
        System.out.println();
    }
}
