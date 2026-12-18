package com.cantara.kcp.memory.server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * #108: the local listener answered any user account on the machine. A request must now
 * carry the daemon token, which only the daemon's owner can read.
 */
class LocalAuthTest {

    private static final String TOKEN = "a".repeat(64);

    @TempDir Path tmp;
    private final List<String> warnings = new ArrayList<>();
    private TcpHttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) server.stop();
    }

    private LocalAuth auth(LocalAuth.Mode mode) {
        return LocalAuth.of(mode, TOKEN, warnings::add);
    }

    // ------------------------------------------------------------------
    // Token file
    // ------------------------------------------------------------------

    @Test
    void theTokenFileIsCreatedOwnerOnlyAndReused() throws Exception {
        Path file = tmp.resolve("kcp").resolve(LocalAuth.TOKEN_FILE);
        String token = LocalAuth.loadOrCreateToken(file);

        assertTrue(token.matches("[0-9a-f]{64}"), token);
        assertEquals(token, Files.readString(file).strip());
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
        assertEquals(token, LocalAuth.loadOrCreateToken(file), "a second start must keep the token");
        assertEquals(token, LocalAuth.readToken(file));
    }

    @Test
    void twoTokensAreNotTheSame() throws Exception {
        assertNotEquals(LocalAuth.loadOrCreateToken(tmp.resolve("a")), LocalAuth.loadOrCreateToken(tmp.resolve("b")));
    }

    @Test
    void anExistingTokenIsReadWithoutItsNewline() throws Exception {
        Path file = tmp.resolve(LocalAuth.TOKEN_FILE);
        Files.writeString(file, TOKEN + "\n");
        assertEquals(TOKEN, LocalAuth.loadOrCreateToken(file));
        assertEquals(TOKEN, LocalAuth.readToken(file));
    }

    @Test
    void anEmptyTokenFileIsReplacedNotUsed() throws Exception {
        Path file = tmp.resolve(LocalAuth.TOKEN_FILE);
        Files.writeString(file, "\n");
        assertNull(LocalAuth.readToken(file));
        assertTrue(LocalAuth.loadOrCreateToken(file).matches("[0-9a-f]{64}"));
    }

    @Test
    void readingAMissingTokenGivesNullAndDoesNotCreateIt() {
        Path file = tmp.resolve("nope");
        assertNull(LocalAuth.readToken(file));
        assertFalse(Files.exists(file));
    }

    // ------------------------------------------------------------------
    // Mode
    // ------------------------------------------------------------------

    @Test
    void theModeDefaultsToWarn() {
        assertEquals(LocalAuth.Mode.WARN, LocalAuth.parseMode(null));
        assertEquals(LocalAuth.Mode.WARN, LocalAuth.parseMode(""));
        assertEquals(LocalAuth.Mode.WARN, LocalAuth.parseMode("warn"));
        assertEquals(LocalAuth.Mode.WARN, LocalAuth.parseMode("something-else"));
        assertEquals(LocalAuth.Mode.OFF, LocalAuth.parseMode("off"));
        assertEquals(LocalAuth.Mode.REQUIRED, LocalAuth.parseMode("required"));
        assertEquals(LocalAuth.Mode.REQUIRED, LocalAuth.parseMode(" REQUIRED "));
    }

    // ------------------------------------------------------------------
    // Decision
    // ------------------------------------------------------------------

    @Test
    void requiredRefusesARequestWithoutTheToken() {
        LocalAuth a = auth(LocalAuth.Mode.REQUIRED);
        assertFalse(a.allows("/search", null));
        assertFalse(a.allows("/search", ""));
        assertFalse(a.allows("/search", "Bearer " + "b".repeat(64)));
        assertFalse(a.allows("/search", "Bearer " + TOKEN + "x"));
        assertFalse(a.allows("/search", TOKEN), "the bare token without the Bearer scheme");
        assertFalse(a.allows("/healthcheck", null), "only /health itself is open");
        assertFalse(a.allows("/health/../search", null));
    }

    @Test
    void requiredAcceptsTheTokenAndLeavesHealthOpen() {
        LocalAuth a = auth(LocalAuth.Mode.REQUIRED);
        assertTrue(a.allows("/search", "Bearer " + TOKEN));
        assertTrue(a.allows("/health", null));
        assertTrue(warnings.isEmpty(), warnings.toString());
    }

    @Test
    void warnAcceptsEverythingAndWarnsOncePerPath() {
        LocalAuth a = auth(LocalAuth.Mode.WARN);
        assertTrue(a.allows("/scan", null));
        assertTrue(a.allows("/scan", null));
        assertTrue(a.allows("/search", "Bearer wrong"));
        assertTrue(a.allows("/search", "Bearer " + TOKEN));
        assertTrue(a.allows("/health", null));

        assertEquals(2, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).contains("/scan"), warnings.get(0));
        assertTrue(warnings.get(0).contains(LocalAuth.TOKEN_FILE), warnings.get(0));
        assertTrue(warnings.get(1).contains("/search"), warnings.get(1));
        assertFalse(String.join(" ", warnings).contains(TOKEN), "the token must never be logged");
    }

    @Test
    void warningsDoNotGrowWithoutBoundForManyDistinctPaths() {
        LocalAuth a = auth(LocalAuth.Mode.WARN);
        for (int i = 0; i < 500; i++) assertTrue(a.allows("/x" + i, null));
        assertTrue(warnings.size() <= 50, "got " + warnings.size());
    }

    @Test
    void offChecksNothingAndSaysNothing() {
        LocalAuth a = auth(LocalAuth.Mode.OFF);
        assertTrue(a.allows("/search", null));
        assertTrue(warnings.isEmpty());
    }

    // ------------------------------------------------------------------
    // What the daemon installs
    // ------------------------------------------------------------------

    @Test
    void theDaemonInstallsNoCheckWhenOffAndCreatesNoTokenFile() throws Exception {
        Path file = tmp.resolve(LocalAuth.TOKEN_FILE);
        assertNull(LocalAuth.forDaemon(LocalAuth.Mode.OFF, file, warnings::add));
        assertFalse(Files.exists(file));
    }

    @Test
    void theDaemonCreatesTheTokenAndChecksWithIt() throws Exception {
        Path file = tmp.resolve(LocalAuth.TOKEN_FILE);
        LocalAuth a = LocalAuth.forDaemon(LocalAuth.Mode.REQUIRED, file, warnings::add);
        assertTrue(a.allows("/search", "Bearer " + LocalAuth.readToken(file)));
        assertFalse(a.allows("/search", null));
    }

    @Test
    void aTokenFileThatCannotBeCreatedStopsARequiredDaemonButNotAWarnOne() throws Exception {
        Path blocker = Files.writeString(tmp.resolve("not-a-directory"), "x");
        Path file = blocker.resolve(LocalAuth.TOKEN_FILE); // its parent is a regular file

        assertThrows(java.io.IOException.class,
                () -> LocalAuth.forDaemon(LocalAuth.Mode.REQUIRED, file, warnings::add));

        assertNull(LocalAuth.forDaemon(LocalAuth.Mode.WARN, file, warnings::add));
        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0).contains("running without it"), warnings.get(0));
    }

    // ------------------------------------------------------------------
    // On the listener
    // ------------------------------------------------------------------

    private String startServer(LocalAuth.Mode mode) throws Exception {
        int port;
        try (ServerSocket ss = new ServerSocket(0)) {
            port = ss.getLocalPort();
        }
        server = new TcpHttpServer(port);
        KcpHandler ok = ex -> ex.sendResponse(200, "text/plain", "ok".getBytes());
        server.createContext("/health", ok);
        server.createContext("/search", ok);
        server.setAuth(auth(mode));
        server.start();
        return "http://127.0.0.1:" + port;
    }

    private static int status(String url, String token) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).GET();
        if (token != null) b.header("Authorization", "Bearer " + token);
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    @Test
    void theListenerRefusesWithoutTheTokenWhenRequired() throws Exception {
        String base = startServer(LocalAuth.Mode.REQUIRED);
        assertEquals(401, status(base + "/search?q=x", null));
        assertEquals(401, status(base + "/search?q=x", "wrong"));
        assertEquals(200, status(base + "/search?q=x", TOKEN));
        assertEquals(200, status(base + "/health", null));
        assertEquals(401, status(base + "/nothing-here", null), "no route information without the token");
    }

    @Test
    void theListenerStillAnswersWithoutTheTokenInWarnMode() throws Exception {
        String base = startServer(LocalAuth.Mode.WARN);
        assertEquals(200, status(base + "/search?q=x", null));
        assertEquals(1, warnings.size(), warnings.toString());
    }
}
