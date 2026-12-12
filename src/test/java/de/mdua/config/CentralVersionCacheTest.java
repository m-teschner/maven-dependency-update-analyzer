package de.mdua.config;

import static org.junit.jupiter.api.Assertions.assertEquals;

import de.mdua.domain.ArtifactKey;
import de.mdua.versions.CentralVersionLookup;
import de.mdua.versions.CentralVersionLookup.Result;
import de.mdua.versions.CentralVersionLookup.Status;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CentralVersionCacheTest {
    private static final ArtifactKey LIBRARY = new ArtifactKey("example", "library", "jar", Optional.empty());
    private static final Instant FIRST = Instant.parse("2026-12-10T09:00:00Z");
    private static final Instant SECOND = FIRST.plusSeconds(60);

    @TempDir Path directory;

    @Test
    void sharesStoredVersionsAcrossInstancesAndReplacesThemOnSuccessfulRefresh() throws Exception {
        var first = cacheReturning(new Result(Status.LOADED, Set.of("1", "2")), FIRST);
        assertEquals(new Result(Status.OFFLINE, Set.of()), first.loadCached(LIBRARY));
        assertEquals(new Result(Status.LOADED, Set.of("1", "2"), Optional.of(FIRST)), first.load(LIBRARY));

        var second = cacheReturning(new Result(Status.LOADED, Set.of("2", "3")), SECOND);
        var classifier = new ArtifactKey("example", "library", "test-jar", Optional.of("tests"));
        assertEquals(new Result(Status.CACHED, Set.of("1", "2"), Optional.of(FIRST)), second.loadCached(classifier));
        assertEquals(new Result(Status.OFFLINE, Set.of()),
                second.loadCached(new ArtifactKey("another", "library", "jar", Optional.empty())));
        assertEquals(new Result(Status.LOADED, Set.of("2", "3"), Optional.of(SECOND)), second.load(LIBRARY));

        var offline = new CentralVersionCache(artifact -> {
            throw new AssertionError("Offline lookup called Maven Central");
        }, directory, Clock.systemUTC());
        assertEquals(new Result(Status.CACHED, Set.of("2", "3"), Optional.of(SECOND)), offline.loadCached(LIBRARY));
    }

    @Test
    void preservesLastSuccessfulResponseOnFailureAndIgnoresUnreadableEntries() throws Exception {
        cacheReturning(new Result(Status.LOADED, Set.of("1")), FIRST).load(LIBRARY);
        var failure = new Result(Status.UNAVAILABLE, Set.of());
        var cache = cacheReturning(failure, SECOND);
        assertEquals(failure, cache.load(LIBRARY));
        assertEquals(new Result(Status.CACHED, Set.of("1"), Optional.of(FIRST)), cache.loadCached(LIBRARY));

        try (var files = Files.list(directory)) {
            Files.writeString(files.findFirst().orElseThrow(), "retrievedAt=invalid");
        }
        assertEquals(new Result(Status.OFFLINE, Set.of()), cache.loadCached(LIBRARY));
    }

    private CentralVersionLookup cacheReturning(Result result, Instant now) {
        return new CentralVersionCache(artifact -> result, directory, Clock.fixed(now, ZoneOffset.UTC));
    }
}
