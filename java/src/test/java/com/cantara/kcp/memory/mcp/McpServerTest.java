package com.cantara.kcp.memory.mcp;

import com.cantara.kcp.memory.model.AgentSession;
import com.cantara.kcp.memory.model.Session;
import com.cantara.kcp.memory.model.ToolEvent;
import com.cantara.kcp.memory.model.ToolUsage;
import com.cantara.kcp.memory.store.AgentSessionStore;
import com.cantara.kcp.memory.store.EventStore;
import com.cantara.kcp.memory.store.MemoryDatabase;
import com.cantara.kcp.memory.store.SessionStore;
import com.cantara.kcp.memory.store.ToolUsageStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Drives McpServer the way an MCP client does: one JSON-RPC line in, one line out.
 * Covers the protocol envelope and the tools McpServer implements itself (the
 * navigation tools have NavigationToolsTest, the decisions formatter DecisionsOutputTest).
 * <p>
 * The test JVM runs with an empty user.home (see the surefire config), so the scans some
 * tools start against ~/.claude and ~/.kcp find nothing.
 */
class McpServerTest {

    @TempDir Path tmp;
    private MemoryDatabase db;
    private McpServer server;
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void setUp() throws Exception {
        db = new MemoryDatabase(tmp.resolve("memory.db"));
        server = new McpServer(db);
        UsageLogger.dbPath = tmp.resolve("usage.db");

        session("sess-aaa111", "/src/proj-a", "2026-01-01T10:00:00Z", "Investigate the OAuth token refresh", 3, 5);
        session("sess-bbb222", "/src/proj-b", "2026-02-01T09:00:00Z", "Plan the flyway migration", 1, 0);

        ToolUsageStore usages = new ToolUsageStore(db);
        usages.insertBatch(List.of(
                usage("sess-aaa111", "Read"), usage("sess-aaa111", "Read"), usage("sess-aaa111", "Bash")));

        AgentSession a = new AgentSession();
        a.setAgentId("agent-0001-xyz");
        a.setParentSessionId("sess-aaa111");
        a.setCwd("/src/proj-a");
        a.setProjectDir("/src/proj-a");
        a.setFirstMessage("Subtask: locate the refresh endpoint");
        a.setAllUserText("Subtask: locate the refresh endpoint");
        a.setTurnCount(2);
        a.setToolCallCount(4);
        a.setToolNames(List.of("Grep"));
        a.setFirstSeenAt("2026-01-01T10:05:00Z");
        a.setLastUpdatedAt("2026-01-01T10:10:00Z");
        a.setMessageCount(6);
        a.setScannedAt("2026-01-01T10:11:00Z");
        new AgentSessionStore(db).upsert(a);

        new EventStore(db).insert(new ToolEvent(
                0, "2026-01-01T10:00:00Z", "sess-aaa111", "/src/proj-a",
                "Bash", "kubectl apply -f deploy.yaml", "kubectl-apply", null, null,
                "2026-01-01T10:00:01Z"));
        // insert() does not store the preview; it arrives later, as a separate output event.
        new EventStore(db).updateOutputPreview("sess-aaa111", "kubectl apply -f deploy.yaml", "deployment configured");
    }

    @AfterEach
    void tearDown() throws Exception {
        db.close();
    }

    private void session(String id, String project, String startedAt, String firstMessage, int turns, int toolCalls)
            throws Exception {
        Session s = new Session();
        s.setSessionId(id);
        s.setProjectDir(project);
        s.setStartedAt(startedAt);
        s.setTurnCount(turns);
        s.setToolCallCount(toolCalls);
        s.setToolNames(List.of("Read", "Bash"));
        s.setFiles(List.of("src/Auth.java"));
        s.setFirstMessage(firstMessage);
        s.setAllUserText(firstMessage);
        s.setScannedAt(startedAt);
        new SessionStore(db).upsert(s);
    }

    private static ToolUsage usage(String sessionId, String tool) {
        ToolUsage u = new ToolUsage();
        u.setSessionId(sessionId);
        u.setToolName(tool);
        u.setToolInput("{}");
        u.setOccurredAt("2026-01-01T10:00:00Z");
        return u;
    }

    private JsonNode rpc(String method, ObjectNode params) throws Exception {
        ObjectNode req = mapper.createObjectNode();
        req.put("jsonrpc", "2.0");
        req.put("id", 7);
        req.put("method", method);
        if (params != null) req.set("params", params);
        return mapper.readTree(server.handle(mapper.writeValueAsString(req)));
    }

    private ObjectNode args() {
        return mapper.createObjectNode();
    }

    private JsonNode callResult(String tool, ObjectNode arguments) throws Exception {
        ObjectNode params = mapper.createObjectNode();
        params.put("name", tool);
        if (arguments != null) params.set("arguments", arguments);
        return rpc("tools/call", params).path("result");
    }

    private String call(String tool, ObjectNode arguments) throws Exception {
        JsonNode result = callResult(tool, arguments);
        assertEquals("text", result.path("content").path(0).path("type").asText());
        return result.path("content").path(0).path("text").asText();
    }

    // ------------------------------------------------------------------
    // Protocol envelope
    // ------------------------------------------------------------------

    @Test
    void initializeReportsProtocolServerNameAndVersion() throws Exception {
        JsonNode res = rpc("initialize", null);
        assertEquals("2.0", res.path("jsonrpc").asText());
        assertEquals(7, res.path("id").asInt());
        assertEquals("2024-11-05", res.path("result").path("protocolVersion").asText());
        assertEquals("kcp-memory", res.path("result").path("serverInfo").path("name").asText());
        assertEquals(McpServer.SERVER_VERSION, res.path("result").path("serverInfo").path("version").asText());
        assertTrue(res.path("result").path("capabilities").has("tools"));
    }

    @Test
    void pingAnswersWithAnEmptyResult() throws Exception {
        JsonNode res = rpc("ping", null);
        assertTrue(res.path("result").isObject());
        assertEquals(0, res.path("result").size());
    }

    @Test
    void aNotificationGetsNoResponse() throws Exception {
        assertNull(server.handle("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"));
        assertNull(server.handle("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/whatever\"}"));
    }

    @Test
    void anUnknownMethodWithAnIdIsAMethodNotFoundError() throws Exception {
        JsonNode res = rpc("resources/list", null);
        assertEquals(-32601, res.path("error").path("code").asInt());
        assertTrue(res.path("error").path("message").asText().contains("resources/list"));
        assertFalse(res.has("result"));
    }

    // ------------------------------------------------------------------
    // tools/list
    // ------------------------------------------------------------------

    private List<String> listedToolNames() throws Exception {
        List<String> names = new ArrayList<>();
        rpc("tools/list", null).path("result").path("tools").forEach(t -> names.add(t.path("name").asText()));
        return names;
    }

    @Test
    void everyListedToolHasANameADescriptionAndAnObjectSchema() throws Exception {
        JsonNode tools = rpc("tools/list", null).path("result").path("tools");
        assertEquals(16, tools.size());
        for (JsonNode t : tools) {
            String name = t.path("name").asText();
            assertTrue(name.startsWith("kcp_memory_"), name);
            assertFalse(t.path("description").asText().isBlank(), name);
            assertEquals("object", t.path("inputSchema").path("type").asText(), name);
            for (JsonNode required : t.path("inputSchema").path("required")) {
                assertTrue(t.path("inputSchema").path("properties").has(required.asText()),
                        name + " requires an undeclared property " + required.asText());
            }
        }
        assertEquals(listedToolNames().size(), listedToolNames().stream().distinct().count(), "duplicate tool name");
    }

    @Test
    void everyListedToolCanBeCalled() throws Exception {
        for (String name : listedToolNames()) {
            String text = call(name, args());
            assertFalse(text.startsWith("Unknown tool"), name + " is listed but not dispatched");
        }
    }

    @Test
    void anUnknownToolSaysSo() throws Exception {
        assertEquals("Unknown tool: kcp_memory_nope", call("kcp_memory_nope", args()));
    }

    @Test
    void aToolThatThrowsIsReportedAsAnErrorResultNotAProtocolError() throws Exception {
        db.close();
        JsonNode res = callResult("kcp_memory_stats", args());
        assertTrue(res.path("isError").asBoolean());
        assertTrue(res.path("content").path(0).path("text").asText().startsWith("Error: "));
        db = new MemoryDatabase(tmp.resolve("memory.db")); // for tearDown
    }

    // ------------------------------------------------------------------
    // search / list / stats
    // ------------------------------------------------------------------

    @Test
    void searchRequiresAQuery() throws Exception {
        assertEquals("Error: query is required", call("kcp_memory_search", args()));
        assertEquals("Error: query is required", call("kcp_memory_search", args().put("query", "   ")));
    }

    @Test
    void searchFindsTheMatchingSessionOnly() throws Exception {
        String text = call("kcp_memory_search", args().put("query", "OAuth"));
        assertTrue(text.startsWith("1 session(s) for \"OAuth\""), text);
        assertTrue(text.contains("2026-01-01  /src/proj-a"), text);
        assertTrue(text.contains("sess-aaa  turns=3  tools=5"), text);
        assertTrue(text.contains("\"Investigate the OAuth token refresh\""), text);
        assertFalse(text.contains("proj-b"), text);
    }

    @Test
    void searchSaysWhenNothingMatches() throws Exception {
        assertEquals("No sessions found for: kubernetes", call("kcp_memory_search", args().put("query", "kubernetes")));
    }

    @Test
    void listReturnsAllSessionsOrOneProject() throws Exception {
        String all = call("kcp_memory_list", args());
        assertTrue(all.startsWith("2 session(s):"), all);
        assertTrue(all.indexOf("proj-b") < all.indexOf("proj-a"), "newest first: " + all);

        String one = call("kcp_memory_list", args().put("project", "/src/proj-b"));
        assertTrue(one.startsWith("1 session(s) in /src/proj-b:"), one);
        assertFalse(one.contains("proj-a"), one);

        assertTrue(call("kcp_memory_list", args().put("limit", 1)).startsWith("1 session(s):"));
    }

    @Test
    void listOnAnEmptyIndexPointsAtScan() throws Exception {
        db.close();
        db = new MemoryDatabase(tmp.resolve("empty.db"));
        server = new McpServer(db);
        assertEquals("No sessions indexed yet. Run: kcp-memory scan", call("kcp_memory_list", args()));
    }

    @Test
    void statsCountsSessionsTurnsToolCallsAndTopTools() throws Exception {
        String text = call("kcp_memory_stats", args());
        assertTrue(text.contains("Sessions:    2"), text);
        assertTrue(text.contains("Turns:       4"), text);
        assertTrue(text.contains("Tool calls:  5"), text);
        assertTrue(text.contains("Oldest:      2026-01-01"), text);
        assertTrue(text.contains("Newest:      2026-02-01"), text);
        assertTrue(text.indexOf("Read") < text.indexOf("Bash"), "most used tool first: " + text);
        assertTrue(text.matches("(?s).*Read\\s+2\\n.*Bash\\s+1\\n.*"), text);
    }

    // ------------------------------------------------------------------
    // session_detail
    // ------------------------------------------------------------------

    @Test
    void sessionDetailRequiresAnIdAndReportsAnUnknownOne() throws Exception {
        assertEquals("Error: session_id is required", call("kcp_memory_session_detail", args()));
        assertEquals("Session not found: nope", call("kcp_memory_session_detail", args().put("session_id", "nope")));
    }

    @Test
    void sessionDetailResolvesAPrefixAndShowsTheSession() throws Exception {
        String text = call("kcp_memory_session_detail", args().put("session_id", "sess-aaa"));
        assertTrue(text.contains("Session: sess-aaa111"), text);
        assertTrue(text.contains("Project: /src/proj-a"), text);
        assertTrue(text.contains("Date:    2026-01-01"), text);
        assertTrue(text.contains("Turns:   3  Tool calls: 5"), text);
        assertTrue(text.contains("Tools used: Read, Bash"), text);
        assertTrue(text.contains("Files touched (1):\n  src/Auth.java"), text);
        assertTrue(text.contains("User messages:\nInvestigate the OAuth token refresh"), text);
    }

    @Test
    void sessionDetailTruncatesVeryLongUserText() throws Exception {
        Session s = new SessionStore(db).getByIdOrPrefix("sess-bbb222");
        s.setAllUserText("x".repeat(4500));
        s.setScannedAt("2026-02-01T09:00:00Z");
        new SessionStore(db).upsert(s);
        String text = call("kcp_memory_session_detail", args().put("session_id", "sess-bbb222"));
        assertTrue(text.contains("x".repeat(4000) + "\n… [truncated — 500 more chars]"), "tail: "
                + text.substring(Math.max(0, text.length() - 80)));
        assertFalse(text.contains("x".repeat(4001)));
    }

    // ------------------------------------------------------------------
    // forget / retention, and what they hide
    // ------------------------------------------------------------------

    @Test
    void forgetRequiresAnIdAndReportsAnUnknownOne() throws Exception {
        assertEquals("Error: session_id is required", call("kcp_memory_forget", args()));
        assertEquals("Session not found: nope", call("kcp_memory_forget", args().put("session_id", "nope")));
    }

    @Test
    void aForgottenSessionIsHiddenFromSearchListAndDetail() throws Exception {
        String forgot = call("kcp_memory_forget",
                args().put("session_id", "sess-aaa").put("reason", "contains a customer name"));
        assertTrue(forgot.startsWith("Forgotten: sess-aaa111"), forgot);
        assertTrue(forgot.endsWith("Reason: contains a customer name"), forgot);

        assertEquals("No sessions found for: OAuth", call("kcp_memory_search", args().put("query", "OAuth")));
        assertFalse(call("kcp_memory_list", args()).contains("proj-a"));

        String detail = call("kcp_memory_session_detail", args().put("session_id", "sess-aaa111"));
        assertTrue(detail.startsWith("Session sess-aaa111 is not accessible: "), detail);
        assertFalse(detail.contains("OAuth"), detail);
    }

    @Test
    void aSessionPastItsRetentionDateIsNotAccessibleUntilRetentionIsCleared() throws Exception {
        assertEquals("Error: session_id is required", call("kcp_memory_retention", args()));
        assertEquals("Session not found: nope", call("kcp_memory_retention", args().put("session_id", "nope")));

        String set = call("kcp_memory_retention",
                args().put("session_id", "sess-bbb").put("valid_until", "2020-01-01T00:00:00Z"));
        assertEquals("Retention set for sess-bbb222 — expires 2020-01-01T00:00:00Z.", set);
        String expired = call("kcp_memory_session_detail", args().put("session_id", "sess-bbb222"));
        assertTrue(expired.startsWith("Session sess-bbb222 is not accessible: "), expired);
        assertEquals("No sessions found for: flyway", call("kcp_memory_search", args().put("query", "flyway")));

        String cleared = call("kcp_memory_retention", args().put("session_id", "sess-bbb222"));
        assertEquals("Retention cleared for sess-bbb222 — memory no longer expires.", cleared);
        assertTrue(call("kcp_memory_session_detail", args().put("session_id", "sess-bbb222"))
                .contains("Plan the flyway migration"));
    }

    @Test
    void aFutureRetentionDateIsShownAndDoesNotHideTheSession() throws Exception {
        call("kcp_memory_retention", args().put("session_id", "sess-bbb222").put("valid_until", "2999-01-01T00:00:00Z"));
        String text = call("kcp_memory_search", args().put("query", "flyway"));
        assertTrue(text.contains("(valid until 2999-01-01T00:00:00Z)"), text);
    }

    // ------------------------------------------------------------------
    // events / project context
    // ------------------------------------------------------------------

    @Test
    void eventsSearchRequiresAQueryFindsACommandAndSaysWhenNothingMatches() throws Exception {
        assertEquals("Error: query is required", call("kcp_memory_events_search", args()));

        String text = call("kcp_memory_events_search", args().put("query", "kubectl"));
        assertTrue(text.startsWith("1 event(s) for \"kubectl\""), text);
        assertTrue(text.contains("2026-01-01 10:00:00  /src/proj-a"), text);
        assertTrue(text.contains("sess-aaa  [kubectl-apply]"), text);
        assertTrue(text.contains("$ kubectl apply -f deploy.yaml"), text);
        assertTrue(text.contains("→ deployment configured"), text);

        assertTrue(call("kcp_memory_events_search", args().put("query", "terraform"))
                .startsWith("No events found for: terraform"));
    }

    @Test
    void projectContextShowsTheProjectsSessionsAndEvents() throws Exception {
        String text = call("kcp_memory_project_context", args().put("project", "/src/proj-a"));
        assertTrue(text.startsWith("Project context: /src/proj-a"), text);
        assertTrue(text.contains("Recent sessions (1):"), text);
        assertTrue(text.contains("Investigate the OAuth token refresh"), text);
        assertTrue(text.contains("Recent tool-call events (1):"), text);
        assertTrue(text.contains("$ kubectl apply -f deploy.yaml"), text);
        assertFalse(text.contains("flyway"), text);
    }

    @Test
    void projectContextForAnUnknownProjectExplainsHowToIndexIt() throws Exception {
        String text = call("kcp_memory_project_context", args().put("project", "/src/never-seen"));
        assertTrue(text.startsWith("No history found for: /src/never-seen"), text);
        assertTrue(text.contains("kcp-memory scan"), text);
    }

    // ------------------------------------------------------------------
    // subagents
    // ------------------------------------------------------------------

    @Test
    void subagentSearchRequiresAQueryAndFindsByTextAndParent() throws Exception {
        assertEquals("Error: query is required", call("kcp_memory_subagent_search", args()));

        String text = call("kcp_memory_subagent_search", args().put("query", "endpoint"));
        assertTrue(text.startsWith("1 subagent session(s) for \"endpoint\""), text);
        assertTrue(text.contains("agent-00  [sub of sess-aaa]  /src/proj-a"), text);
        assertTrue(text.contains("turns=2  tools=4"), text);

        assertEquals("No subagent sessions found for: endpoint", call("kcp_memory_subagent_search",
                args().put("query", "endpoint").put("parent_session_id", "sess-bbb222")));
    }

    @Test
    void sessionTreeShowsTheParentAndItsSubagents() throws Exception {
        assertEquals("Error: session_id is required", call("kcp_memory_session_tree", args()));

        String text = call("kcp_memory_session_tree", args().put("session_id", "sess-aaa"));
        assertTrue(text.contains("Session: sess-aaa111"), text);
        assertTrue(text.contains("Task:    \"Investigate the OAuth token refresh\""), text);
        assertTrue(text.contains("Subagents (1):"), text);
        assertTrue(text.contains("├─ agent-00  [/src/proj-a]"), text);
        assertTrue(text.contains("turns=2  tools=4  (Grep)"), text);
        assertTrue(text.contains("\"Subtask: locate the refresh endpoint\""), text);
    }

    @Test
    void sessionTreeForASessionWithoutSubagentsOrNotIndexed() throws Exception {
        String none = call("kcp_memory_session_tree", args().put("session_id", "sess-bbb222"));
        assertTrue(none.contains("Subagents (0):"), none);
        assertTrue(none.contains("(none indexed"), none);

        String unknown = call("kcp_memory_session_tree", args().put("session_id", "ghost"));
        assertTrue(unknown.startsWith("Session: ghost (not indexed as main session)"), unknown);
    }

    // ------------------------------------------------------------------
    // analyze / decisions
    // ------------------------------------------------------------------

    @Test
    void analyzeWithoutEnoughDataSaysSoInBothModes() throws Exception {
        String plain = call("kcp_memory_analyze", args());
        assertTrue(plain.startsWith("Manifest quality — "), plain);
        assertTrue(plain.contains("(last 30 days, min 5 calls)"), plain);
        assertTrue(plain.endsWith("No manifests with enough data. Needs kcp-commands v0.9.0+ generating events."), plain);

        String byVersion = call("kcp_memory_analyze", args().put("by_version", true).put("since_days", 7));
        assertTrue(byVersion.contains("(last 7 days, min 5 calls)"), byVersion);
        assertTrue(byVersion.endsWith("No data. Run kcp-commands v0.16.0+ to generate manifest_version events."), byVersion);
    }

    @Test
    void decisionsNeedAQueryTypeOrDomainAndSayWhenNothingMatches() throws Exception {
        assertEquals("Error: query, type, or domain required", call("kcp_memory_decisions", args()));
        assertEquals("No decisions found for: query='sharding' type='' domain=''",
                call("kcp_memory_decisions", args().put("query", "sharding")));
    }
}
