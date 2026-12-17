package com.cantara.kcp.memory.peer;

import com.cantara.kcp.memory.handler.IngestHandler;
import com.cantara.kcp.memory.model.Session;
import com.cantara.kcp.memory.model.ToolEvent;
import com.cantara.kcp.memory.server.TcpHttpServer;
import com.cantara.kcp.memory.store.EventStore;
import com.cantara.kcp.memory.store.MemoryDatabase;
import com.cantara.kcp.memory.store.SessionStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.ServerSocket;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * #113: a node must not send out what it has itself forgotten. The session push ran with
 * the recall gate off and the event push read tool_events directly, so a forgotten or
 * expired session, and its commands, still went to the peer. Runs the real ingest
 * handler behind a real HTTP server.
 */
class PeerPushForgetTest {

    @TempDir Path tmp;
    private MemoryDatabase remoteDb;
    private MemoryDatabase localDb;
    private SessionStore local;
    private TcpHttpServer server;
    private PeerSyncService sync;

    @BeforeEach
    void setUp() throws Exception {
        remoteDb = new MemoryDatabase(tmp.resolve("remote.db"));
        localDb = new MemoryDatabase(tmp.resolve("local.db"));
        local = new SessionStore(localDb);

        int port;
        try (ServerSocket ss = new ServerSocket(0)) {
            port = ss.getLocalPort();
        }
        server = new TcpHttpServer(port);
        server.createContext("/ingest", new IngestHandler(remoteDb));
        server.start();
        sync = new PeerSyncService(localDb, "tcp://127.0.0.1:" + port, "laptop");
        sync.useForTest("http://127.0.0.1:" + port, "hub");

        local.upsert(session("sess-secret", "Handle the acme incident"));
        local.upsert(session("sess-other", "Write release notes"));
        EventStore events = new EventStore(localDb);
        events.insert(event("2026-01-01T10:00:00Z", "sess-secret", "vault read secret/acme"));
        events.insert(event("2026-01-01T11:00:00Z", "sess-other", "git log"));
        // No indexed session behind this one: nothing to forget, it is pushed.
        events.insert(event("2026-01-01T12:00:00Z", "sess-unindexed", "ls"));
    }

    @AfterEach
    void tearDown() throws Exception {
        server.stop();
        remoteDb.close();
        localDb.close();
    }

    private static Session session(String id, String firstMessage) {
        Session s = new Session();
        s.setSessionId(id);
        s.setProjectDir("/src/app");
        s.setFirstMessage(firstMessage);
        s.setAllUserText(firstMessage);
        s.setStartedAt("2026-01-01T10:00:00Z");
        s.setScannedAt("2026-01-01T10:00:00Z");
        s.setToolNames(List.of("Bash"));
        s.setFiles(List.of());
        return s;
    }

    private static ToolEvent event(String ts, String sessionId, String command) {
        return new ToolEvent(0, ts, sessionId, "/src/app", "Bash", command, null, null, null, ts);
    }

    private List<String> remote(String sql) throws Exception {
        List<String> out = new ArrayList<>();
        try (Statement st = remoteDb.getConnection().createStatement(); ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) out.add(rs.getString(1));
        }
        return out;
    }

    private List<String> remoteSessions() throws Exception {
        return remote("SELECT session_id FROM sessions ORDER BY session_id");
    }

    private List<String> remoteCommands() throws Exception {
        return remote("SELECT command FROM tool_events ORDER BY event_ts");
    }

    @Test
    void withoutAForgetEverythingIsPushed() throws Exception {
        sync.pushSessions();
        sync.pushEvents();
        assertEquals(List.of("sess-other", "sess-secret"), remoteSessions());
        assertEquals(List.of("vault read secret/acme", "git log", "ls"), remoteCommands());
    }

    @Test
    void aForgottenSessionIsNotPushed() throws Exception {
        assertTrue(local.forget("sess-secret", "incident data"));
        sync.pushSessions();
        assertEquals(List.of("sess-other"), remoteSessions());
    }

    @Test
    void theEventsOfAForgottenSessionAreNotPushed() throws Exception {
        assertTrue(local.forget("sess-secret", "incident data"));
        sync.pushEvents();
        assertEquals(List.of("git log", "ls"), remoteCommands());
    }

    @Test
    void anExpiredSessionAndItsEventsAreNotPushed() throws Exception {
        assertTrue(local.setRetention("sess-secret", "2020-01-01T00:00:00Z"));
        sync.pushSessions();
        sync.pushEvents();
        assertEquals(List.of("sess-other"), remoteSessions());
        assertEquals(List.of("git log", "ls"), remoteCommands());
    }

    @Test
    void aRetentionDateInTheFutureDoesNotStopThePush() throws Exception {
        assertTrue(local.setRetention("sess-secret", "2999-01-01T00:00:00Z"));
        sync.pushSessions();
        sync.pushEvents();
        assertEquals(List.of("sess-other", "sess-secret"), remoteSessions());
        assertEquals(3, remoteCommands().size());
    }

    @Test
    void eventsAfterAForgottenSessionsEventsAreStillPushedOnLaterCycles() throws Exception {
        assertTrue(local.forget("sess-secret", "incident data"));
        sync.pushEvents();
        new EventStore(localDb).insert(event("2026-01-01T13:00:00Z", "sess-other", "git status"));
        new EventStore(localDb).insert(event("2026-01-01T14:00:00Z", "sess-secret", "vault read secret/acme2"));
        sync.pushEvents();
        assertEquals(List.of("git log", "ls", "git status"), remoteCommands());
    }
}
