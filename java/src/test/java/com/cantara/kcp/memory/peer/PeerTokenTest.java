package com.cantara.kcp.memory.peer;

import com.cantara.kcp.memory.handler.IngestHandler;
import com.cantara.kcp.memory.handler.ListHandler;
import com.cantara.kcp.memory.model.Session;
import com.cantara.kcp.memory.server.LocalAuth;
import com.cantara.kcp.memory.server.TcpHttpServer;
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
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * #108: once a peer's daemon requires its token, peer sync must send it. The remote here
 * is a real listener in REQUIRED mode.
 */
class PeerTokenTest {

    private static final String REMOTE_TOKEN = "c".repeat(64);

    @TempDir Path tmp;
    private MemoryDatabase remoteDb;
    private MemoryDatabase localDb;
    private TcpHttpServer server;
    private PeerSyncService sync;

    @BeforeEach
    void setUp() throws Exception {
        remoteDb = new MemoryDatabase(tmp.resolve("remote.db"));
        localDb = new MemoryDatabase(tmp.resolve("local.db"));
        int port;
        try (ServerSocket ss = new ServerSocket(0)) {
            port = ss.getLocalPort();
        }
        server = new TcpHttpServer(port);
        server.createContext("/sessions", new ListHandler(remoteDb));
        server.createContext("/ingest", new IngestHandler(remoteDb));
        server.setAuth(LocalAuth.of(LocalAuth.Mode.REQUIRED, REMOTE_TOKEN, w -> { }));
        server.start();
        sync = new PeerSyncService(localDb, "tcp://127.0.0.1:" + port, "laptop");
        sync.useForTest("http://127.0.0.1:" + port, "hub");

        new SessionStore(remoteDb).upsert(session("remote-1"));
        new SessionStore(localDb).upsert(session("local-1"));
    }

    @AfterEach
    void tearDown() throws Exception {
        server.stop();
        remoteDb.close();
        localDb.close();
    }

    private static Session session(String id) {
        Session s = new Session();
        s.setSessionId(id);
        s.setProjectDir("/src/app");
        s.setFirstMessage("first " + id);
        s.setAllUserText("first " + id);
        s.setStartedAt("2026-01-01T10:00:00Z");
        s.setScannedAt("2026-01-01T10:00:00Z");
        s.setToolNames(List.of());
        s.setFiles(List.of());
        return s;
    }

    private static boolean has(MemoryDatabase db, String id) throws Exception {
        try (Statement st = db.getConnection().createStatement();
             ResultSet rs = st.executeQuery("SELECT 1 FROM sessions WHERE session_id = '" + id + "'")) {
            return rs.next();
        }
    }

    @Test
    void withoutTheTokenNothingIsPulledOrPushed() throws Exception {
        sync.pullSessions();
        sync.pushSessions();
        assertFalse(has(localDb, "remote-1"));
        assertFalse(has(remoteDb, "local-1"));
    }

    @Test
    void withThePeersTokenSessionsArePulledAndPushed() throws Exception {
        sync.usePeerTokenForTest(REMOTE_TOKEN);
        sync.pullSessions();
        sync.pushSessions();
        assertTrue(has(localDb, "remote-1"), "pull must send the token");
        assertTrue(has(remoteDb, "local-1"), "push must send the token");
    }

    @Test
    void aWrongTokenIsRefused() throws Exception {
        sync.usePeerTokenForTest("d".repeat(64));
        sync.pullSessions();
        assertFalse(has(localDb, "remote-1"));
    }
}
