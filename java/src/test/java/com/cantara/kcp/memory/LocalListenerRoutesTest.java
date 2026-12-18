package com.cantara.kcp.memory;

import com.cantara.kcp.memory.server.TcpHttpServer;
import com.cantara.kcp.memory.store.MemoryDatabase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * #108: the local listener has no authentication, so any local user can call it. It must
 * not serve the file browser or process control, which exist for the mobile client on
 * the authenticated external listener.
 */
class LocalListenerRoutesTest {

    @TempDir Path tmp;
    private MemoryDatabase db;
    private TcpHttpServer server;
    private String base;
    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void setUp() throws Exception {
        db = new MemoryDatabase(tmp.resolve("memory.db"));
        int port;
        try (ServerSocket ss = new ServerSocket(0)) {
            port = ss.getLocalPort();
        }
        server = new TcpHttpServer(port);
        new KcpMemoryDaemon(db, port).registerLocalRoutes(server);
        server.start();
        base = "http://127.0.0.1:" + port;
    }

    @AfterEach
    void tearDown() throws Exception {
        server.stop();
        db.close();
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base + path))
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void theFileBrowserIsNotServedLocally() throws Exception {
        Path home = Path.of(System.getProperty("user.home"));
        Files.createDirectories(home);
        Files.writeString(home.resolve("local-listener-probe.txt"), "private-content-7f3a");

        HttpResponse<String> listing = get("/files");
        assertEquals(404, listing.statusCode(), listing.body());
        assertFalse(listing.body().contains("local-listener-probe"), listing.body());

        HttpResponse<String> content = get("/files/content?path="
                + home.resolve("local-listener-probe.txt").toString().replace(" ", "%20"));
        assertEquals(404, content.statusCode(), content.body());
        assertFalse(content.body().contains("private-content-7f3a"), content.body());
    }

    @Test
    void processControlIsNotServedLocally() throws Exception {
        HttpResponse<String> res = post("/process", "{\"service\":\"cron\",\"action\":\"status\"}");
        assertEquals(404, res.statusCode(), res.body());
    }

    @Test
    void theRoutesLocalClientsUseAreStillServed() throws Exception {
        assertEquals(200, get("/health").statusCode());
        assertEquals(200, get("/sessions").statusCode());
        assertEquals(200, get("/stats").statusCode());
        assertEquals(200, get("/search?q=anything").statusCode());
        assertEquals(200, get("/events/search?q=anything").statusCode());
        assertEquals(200, get("/nodes").statusCode());
        assertNotEquals(404, get("/pending?peer=laptop").statusCode());
        assertEquals(202, post("/scan", "").statusCode());
    }
}
