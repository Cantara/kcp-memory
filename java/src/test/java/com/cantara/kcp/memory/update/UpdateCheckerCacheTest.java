package com.cantara.kcp.memory.update;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A check that cannot reach GitHub must not read as "up to date". It used to cache the INSTALLED
 * version as the latest, and the 24h window then hid a real release for a day. Same rule as
 * kcp-commands, which writes the same ~/.kcp/last-update-check.
 */
class UpdateCheckerCacheTest {

    @TempDir
    Path dir;

    private final ObjectMapper mapper = new ObjectMapper();

    private UpdateChecker checker(Path cache, Map<String, String> answers) {
        return new UpdateChecker(cache, answers::get); // a repo missing from the map = unreachable
    }

    @Test
    void aSuccessfulCheckCachesBothVersions() throws Exception {
        Path cache = dir.resolve("last-update-check");
        var v = checker(cache, Map.of(UpdateChecker.CMD_REPO, "0.30.2", UpdateChecker.MEM_REPO, "0.41.2"))
                .checkNow("0.41.1", "0.30.1");
        assertTrue(v.memoryOutdated());
        assertTrue(v.commandsOutdated());
        var c = mapper.readTree(cache.toFile());
        assertEquals("0.41.2", c.path("latestMemory").asText());
        assertEquals("0.30.2", c.path("latestCommands").asText());
    }

    @Test
    void anUnreachableGithubNeverCachesTheInstalledVersionAsTheLatest() throws Exception {
        Path cache = dir.resolve("last-update-check");
        var v = checker(cache, Map.of()).checkNow("0.41.1", "0.30.1");
        assertNull(v.latestMemory(), "unknown, not the installed 0.41.1");
        assertNull(v.latestCommands());
        assertFalse(v.anyOutdated());
        var c = mapper.readTree(cache.toFile());
        assertTrue(c.path("latestMemory").isMissingNode(), "no version is written when none is known: " + c);
        assertTrue(c.path("latestCommands").isMissingNode());
    }

    @Test
    void aFailedFetchKeepsWhatAnEarlierCheckFound() throws Exception {
        Path cache = dir.resolve("last-update-check");
        Files.writeString(cache, "{\"checkedAt\":\"2026-12-01T00:00:00Z\",\"latestCommands\":\"0.30.2\",\"latestMemory\":\"0.41.2\"}");
        var v = checker(cache, Map.of(UpdateChecker.CMD_REPO, "0.30.3")).checkNow("0.41.1", "0.30.1");
        assertEquals("0.41.2", v.latestMemory(), "kept from the earlier check");
        assertTrue(v.memoryOutdated(), "so the real update is still reported");
        assertEquals("0.30.3", v.latestCommands(), "the fetch that worked is used");
    }

    @Test
    void afterAPartialFailureTheNextCheckComesWithinTheRetryNotADay() throws Exception {
        Path cache = dir.resolve("last-update-check");
        checker(cache, Map.of(UpdateChecker.CMD_REPO, "0.30.2")).checkNow("0.41.1", "0.30.1");
        Instant checkedAt = Instant.parse(mapper.readTree(cache.toFile()).path("checkedAt").asText());
        Instant nextDue = checkedAt.plus(Duration.ofHours(24));
        Instant now = Instant.now();
        assertTrue(nextDue.isAfter(now.plus(UpdateChecker.RETRY).minusSeconds(60))
                        && nextDue.isBefore(now.plus(UpdateChecker.RETRY).plusSeconds(60)),
                "due again after about " + UpdateChecker.RETRY + ", got " + Duration.between(now, nextDue));
        var asked = new int[1];
        new UpdateChecker(cache, r -> { asked[0]++; return null; }).checkIfDue("0.41.1", "0.30.1");
        assertEquals(0, asked[0], "within the retry window the cache is used");
    }
}
