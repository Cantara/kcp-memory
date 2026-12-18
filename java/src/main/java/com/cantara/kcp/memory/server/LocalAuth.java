package com.cantara.kcp.memory.server;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Shared-secret check for the local listener (#108). The listener binds 127.0.0.1, which
 * any user account on the machine can reach, so a request must carry a token that only
 * the daemon's owner can read: {@code Authorization: Bearer <token>}, with the token kept
 * in {@code ~/.kcp/daemon-token} (mode 0600).
 * <p>
 * {@code /health} is always open: clients use it to see whether the daemon is running.
 */
public final class LocalAuth {

    /** OFF: no check. WARN: accept every request, log the ones without a valid token. REQUIRED: refuse them. */
    public enum Mode { OFF, WARN, REQUIRED }

    public static final String TOKEN_FILE = "daemon-token";
    public static final String ENV_MODE = "KCP_MEMORY_LOCAL_AUTH";

    private static final String OPEN_PATH = "/health";
    /** WARN logs each path once; stop after this many so a scanner cannot fill the log. */
    private static final int MAX_WARNED_PATHS = 50;

    private final Mode mode;
    private final byte[] expectedHeader;
    private final Consumer<String> warn;
    private final Set<String> warned = ConcurrentHashMap.newKeySet();

    private LocalAuth(Mode mode, String token, Consumer<String> warn) {
        this.mode = mode;
        this.expectedHeader = ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
        this.warn = warn;
    }

    /** {@code off}, {@code warn} or {@code required}, any case; anything else, or nothing, is WARN. */
    public static Mode parseMode(String value) {
        if (value == null) return Mode.WARN;
        return switch (value.strip().toLowerCase()) {
            case "off" -> Mode.OFF;
            case "required" -> Mode.REQUIRED;
            default -> Mode.WARN;
        };
    }

    /** Read the token from {@code file}, creating it (owner-only, 32 random bytes as hex) if it is missing. */
    public static String loadOrCreateToken(Path file) throws IOException {
        String existing = readToken(file);
        if (existing != null) return existing;

        byte[] random = new byte[32];
        new SecureRandom().nextBytes(random);
        String token = HexFormat.of().formatHex(random);

        if (file.getParent() != null) Files.createDirectories(file.getParent());
        // Write a file that is owner-only from the moment it exists, then move it into place.
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.deleteIfExists(tmp);
        try {
            Files.createFile(tmp, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } catch (UnsupportedOperationException notPosix) {
            // Windows: the file inherits the ACL of the user's .kcp directory.
            try {
                Files.createFile(tmp);
            } catch (FileAlreadyExistsException ignored) {
                // raced with another start; overwritten below
            }
        }
        Files.writeString(tmp, token + "\n");
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        return token;
    }

    /** The token in {@code file}, or null when there is none or it cannot be read. Never creates it. */
    public static String readToken(Path file) {
        try {
            if (!Files.isRegularFile(file)) return null;
            String token = Files.readString(file).strip();
            return token.isEmpty() ? null : token;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * @param warn where WARN mode reports a request without a valid token (once per path)
     */
    public static LocalAuth of(Mode mode, String token, Consumer<String> warn) {
        if (token == null || token.isBlank()) throw new IllegalArgumentException("token is required");
        return new LocalAuth(mode, token, warn);
    }

    /**
     * The check the daemon installs on its local listener, or null for none.
     * OFF gives null. If the token file cannot be read or created, WARN gives null (the
     * daemon runs as before and says so) and REQUIRED fails, so a daemon that was told to
     * require the token never runs without it.
     */
    public static LocalAuth forDaemon(Mode mode, Path tokenFile, Consumer<String> warn) throws IOException {
        if (mode == Mode.OFF) return null;
        try {
            return of(mode, loadOrCreateToken(tokenFile), warn);
        } catch (IOException | RuntimeException e) {
            if (mode == Mode.REQUIRED) {
                throw new IOException("Cannot read or create the daemon token " + tokenFile + ": " + e.getMessage(), e);
            }
            warn.accept("Cannot read or create the daemon token " + tokenFile + " (" + e.getMessage()
                    + "): the local listener is running without it.");
            return null;
        }
    }

    public Mode mode() {
        return mode;
    }

    /** True if the request may be handled. */
    public boolean allows(String path, String authorizationHeader) {
        if (mode == Mode.OFF || OPEN_PATH.equals(path)) return true;
        boolean valid = authorizationHeader != null && MessageDigest.isEqual(
                expectedHeader, authorizationHeader.getBytes(StandardCharsets.UTF_8));
        if (valid) return true;
        if (mode == Mode.REQUIRED) return false;

        if (warned.size() < MAX_WARNED_PATHS && warned.add(path)) {
            warn.accept("Request to " + path + " without the daemon token. It was answered, but a later release "
                    + "will refuse it. Clients must send 'Authorization: Bearer <token>' with the token from ~/.kcp/"
                    + TOKEN_FILE + ". Set " + ENV_MODE + "=required to refuse such requests now, or =off to silence this.");
        }
        return true;
    }
}
