package com.cantara.kcp.memory.mcp;

import com.cantara.kcp.memory.model.AgentSession;
import com.cantara.kcp.memory.model.Session;
import com.cantara.kcp.memory.model.ToolEvent;
import com.cantara.kcp.memory.store.AgentSessionStore;
import com.cantara.kcp.memory.store.EventStore;
import com.cantara.kcp.memory.store.MemoryDatabase;
import com.cantara.kcp.memory.store.SessionStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * #112: forgetting a session (or letting its retention date pass) hid the session but
 * not its subagents or its tool-call events. Every tool that returns either must leave
 * them out, and must keep returning the content of other sessions.
 */
class ForgottenSessionContentTest {

    private static final String SECRET_TASK = "Subtask: rotate the acme credential";
    private static final String SECRET_COMMAND = "vault read secret/acme";
    private static final String SECRET_OUTPUT = "token s.hunter2";
    private static final String OTHER_TASK = "Subtask: tidy the changelog";
    private static final String OTHER_COMMAND = "vault status";
    private static final String ORPHAN_COMMAND = "vault version";

    @TempDir Path tmp;
    private MemoryDatabase db;
    private McpServer server;
    private long secretEventId;
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void setUp() throws Exception {
        db = new MemoryDatabase(tmp.resolve("memory.db"));
        server = new McpServer(db);
        UsageLogger.dbPath = tmp.resolve("usage.db");

        session("sess-secret1", "Handle the acme incident");
        session("sess-other22", "Write release notes");
        agent("agent-secret", "sess-secret1", SECRET_TASK);
        agent("agent-other2", "sess-other22", OTHER_TASK);

        EventStore events = new EventStore(db);
        events.insert(event("2026-01-01T10:00:00Z", "sess-secret1", SECRET_COMMAND));
        events.updateOutputPreview("sess-secret1", SECRET_COMMAND, SECRET_OUTPUT);
        events.insert(event("2026-01-01T11:00:00Z", "sess-other22", OTHER_COMMAND));
        // An event whose session was never indexed: there is nothing to forget, it stays visible.
        events.insert(event("2026-01-01T12:00:00Z", "sess-unindexed", ORPHAN_COMMAND));
        secretEventId = events.search("acme", 10).get(0).id();
    }

    @AfterEach
    void tearDown() throws Exception {
        db.close();
    }

    private void session(String id, String firstMessage) throws Exception {
        Session s = new Session();
        s.setSessionId(id);
        s.setProjectDir("/src/proj");
        s.setStartedAt("2026-01-01T10:00:00Z");
        s.setFirstMessage(firstMessage);
        s.setAllUserText(firstMessage);
        s.setScannedAt("2026-01-01T10:00:00Z");
        new SessionStore(db).upsert(s);
    }

    private void agent(String id, String parent, String task) throws Exception {
        AgentSession a = new AgentSession();
        a.setAgentId(id);
        a.setParentSessionId(parent);
        a.setCwd("/src/proj");
        a.setProjectDir("/src/proj");
        a.setFirstMessage(task);
        a.setAllUserText(task);
        a.setToolNames(List.of("Bash"));
        a.setFirstSeenAt("2026-01-01T10:05:00Z");
        a.setLastUpdatedAt("2026-01-01T10:10:00Z");
        a.setScannedAt("2026-01-01T10:11:00Z");
        new AgentSessionStore(db).upsert(a);
    }

    private static ToolEvent event(String ts, String sessionId, String command) {
        return new ToolEvent(0, ts, sessionId, "/src/proj", "Bash", command, null, null, null, ts);
    }

    private ObjectNode args() {
        return mapper.createObjectNode();
    }

    private String call(String tool, ObjectNode arguments) throws Exception {
        ObjectNode req = mapper.createObjectNode();
        req.put("jsonrpc", "2.0");
        req.put("id", 1);
        req.put("method", "tools/call");
        ObjectNode params = req.putObject("params");
        params.put("name", tool);
        params.set("arguments", arguments);
        return mapper.readTree(server.handle(mapper.writeValueAsString(req)))
                .path("result").path("content").path(0).path("text").asText();
    }

    private void forget() throws Exception {
        assertTrue(new SessionStore(db).forget("sess-secret1", "incident data"));
    }

    private void expire() throws Exception {
        assertTrue(new SessionStore(db).setRetention("sess-secret1", "2020-01-01T00:00:00Z"));
    }

    private static void assertNoSecret(String text) {
        assertFalse(text.contains("acme"), text);
        assertFalse(text.contains("hunter2"), text);
        assertFalse(text.contains("agent-se"), text);
    }

    // ------------------------------------------------------------------
    // Before forgetting: everything is returned (guards the assertions below)
    // ------------------------------------------------------------------

    @Test
    void beforeForgettingTheContentIsReturned() throws Exception {
        assertTrue(call("kcp_memory_session_tree", args().put("session_id", "sess-secret1")).contains(SECRET_TASK));
        assertTrue(call("kcp_memory_subagent_search", args().put("query", "acme")).contains(SECRET_TASK));
        String events = call("kcp_memory_events_search", args().put("query", "vault"));
        assertTrue(events.contains(SECRET_COMMAND) && events.contains(SECRET_OUTPUT), events);
        assertTrue(call("kcp_memory_project_context", args().put("project", "/src/proj")).contains(SECRET_COMMAND));
        assertTrue(call("kcp_memory_ls", args().put("path", "/events")).contains(SECRET_COMMAND));
        assertTrue(call("kcp_memory_read", args().put("path", "/events/" + secretEventId)).contains(SECRET_OUTPUT));
        assertTrue(call("kcp_memory_ls", args().put("path", "/subagents")).contains("agent-secret"));
    }

    // ------------------------------------------------------------------
    // Subagents
    // ------------------------------------------------------------------

    @Test
    void sessionTreeOfAForgottenSessionListsNoSubagents() throws Exception {
        forget();
        String text = call("kcp_memory_session_tree", args().put("session_id", "sess-secret1"));
        assertTrue(text.contains("is not accessible"), text);
        assertNoSecret(text);
    }

    @Test
    void subagentSearchLeavesOutAForgottenSessionsSubagents() throws Exception {
        forget();
        assertEquals("No subagent sessions found for: acme",
                call("kcp_memory_subagent_search", args().put("query", "acme")));
        assertEquals("No subagent sessions found for: acme", call("kcp_memory_subagent_search",
                args().put("query", "acme").put("parent_session_id", "sess-secret1")));
        assertTrue(call("kcp_memory_subagent_search", args().put("query", "changelog")).contains(OTHER_TASK));
    }

    @Test
    void lsSubagentsLeavesOutAForgottenSessionsSubagents() throws Exception {
        forget();
        String text = call("kcp_memory_ls", args().put("path", "/subagents"));
        assertNoSecret(text);
        assertTrue(text.contains("agent-other2"), text);
    }

    // ------------------------------------------------------------------
    // Events
    // ------------------------------------------------------------------

    @Test
    void eventsSearchLeavesOutAForgottenSessionsEvents() throws Exception {
        forget();
        String text = call("kcp_memory_events_search", args().put("query", "vault"));
        assertNoSecret(text);
        assertTrue(text.startsWith("2 event(s)"), text);
        assertTrue(text.contains(OTHER_COMMAND), text);
        assertTrue(text.contains(ORPHAN_COMMAND), "an event with no indexed session stays visible: " + text);
    }

    @Test
    void projectContextLeavesOutAForgottenSessionsEvents() throws Exception {
        forget();
        String text = call("kcp_memory_project_context", args().put("project", "/src/proj"));
        assertNoSecret(text);
        assertTrue(text.contains(OTHER_COMMAND), text);
    }

    @Test
    void lsAndReadOfEventsLeaveOutAForgottenSessionsEvents() throws Exception {
        forget();
        String ls = call("kcp_memory_ls", args().put("path", "/events"));
        assertNoSecret(ls);
        assertTrue(ls.contains(OTHER_COMMAND), ls);

        assertNoSecret(call("kcp_memory_ls", args().put("path", "/events/" + secretEventId)));
        String read = call("kcp_memory_read", args().put("path", "/events/" + secretEventId));
        assertNoSecret(read);
        assertTrue(read.contains("No such event"), read);
    }

    // ------------------------------------------------------------------
    // Retention
    // ------------------------------------------------------------------

    @Test
    void anExpiredRetentionDateHidesSubagentsAndEventsToo() throws Exception {
        expire();
        assertNoSecret(call("kcp_memory_session_tree", args().put("session_id", "sess-secret1")));
        // The "nothing found" message repeats the query, so compare it whole.
        assertEquals("No subagent sessions found for: acme",
                call("kcp_memory_subagent_search", args().put("query", "acme")));
        assertNoSecret(call("kcp_memory_events_search", args().put("query", "vault")));
        assertNoSecret(call("kcp_memory_project_context", args().put("project", "/src/proj")));
        assertNoSecret(call("kcp_memory_ls", args().put("path", "/events")));
        assertNoSecret(call("kcp_memory_ls", args().put("path", "/subagents")));
    }

    @Test
    void clearingRetentionBringsSubagentsAndEventsBack() throws Exception {
        expire();
        assertTrue(new SessionStore(db).setRetention("sess-secret1", null));
        assertTrue(call("kcp_memory_subagent_search", args().put("query", "acme")).contains(SECRET_TASK));
        assertTrue(call("kcp_memory_events_search", args().put("query", "vault")).contains(SECRET_COMMAND));
    }

    @Test
    void aRetentionDateInTheFutureHidesNothing() throws Exception {
        assertTrue(new SessionStore(db).setRetention("sess-secret1", "2999-01-01T00:00:00Z"));
        assertTrue(call("kcp_memory_subagent_search", args().put("query", "acme")).contains(SECRET_TASK));
        assertTrue(call("kcp_memory_events_search", args().put("query", "vault")).contains(SECRET_COMMAND));
    }
}
