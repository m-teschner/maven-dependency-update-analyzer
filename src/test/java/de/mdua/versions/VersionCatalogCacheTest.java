package de.mdua.versions;

import static org.junit.jupiter.api.Assertions.assertEquals;

import de.mdua.domain.ArtifactKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class VersionCatalogCacheTest {
    private static final ArtifactKey ARTIFACT = new ArtifactKey("fixture", "a", "jar", Optional.empty());

    @Test
    void explicitlyRefreshesTheExistingSourceDespiteAnUnexpiredEntry() {
        var cached = source(new AtomicInteger(), "1", VersionSource.State.READ);
        var updated = source(new AtomicInteger(), "2", VersionSource.State.READ);
        VersionSource source = new VersionSource() {
            @Override
            public ReadResult read(ArtifactKey artifact) {
                return cached.read(artifact);
            }

            @Override
            public ReadResult refresh(ArtifactKey artifact) {
                return updated.read(artifact);
            }
        };
        var catalog = new VersionCatalogService();
        assertEquals("1", load(catalog, source));
        assertEquals("2", catalog.refresh(Optional.of(source), ARTIFACT).versions().getFirst().version());
        assertEquals("2", load(catalog, source));
    }

    @Test
    void scopesHitsToRepositoryCapabilitiesAndRechecksAfterRefresh() {
        var first = new AtomicInteger();
        var second = new AtomicInteger();
        var catalog = new VersionCatalogService();
        var moduleA = source(first, "1", VersionSource.State.READ);
        var moduleB = source(second, "2", VersionSource.State.READ);

        assertEquals("1", load(catalog, moduleA));
        assertEquals("1", load(catalog, moduleA));
        assertEquals("2", load(catalog, moduleB));
        assertEquals(1, first.get());
        assertEquals(1, second.get());
        assertEquals("1", load(new VersionCatalogService(), moduleA));
        assertEquals(2, first.get());
    }

    @Test
    void retriesExpiredOrPartialResults() {
        var reads = new AtomicInteger();
        var expired = new VersionCatalogService(Clock.fixed(Instant.EPOCH, ZoneOffset.UTC), Duration.ZERO);
        var complete = source(reads, "1", VersionSource.State.READ);
        load(expired, complete);
        load(expired, complete);
        assertEquals(2, reads.get());

        var partial = source(reads, "1", VersionSource.State.STALE_CACHE);
        var catalog = new VersionCatalogService();
        load(catalog, partial);
        load(catalog, partial);
        assertEquals(4, reads.get());
    }

    private static String load(VersionCatalogService catalog, VersionSource source) {
        return catalog.load(Optional.of(source), ARTIFACT).versions().getFirst().version();
    }

    private static VersionSource source(AtomicInteger reads, String version, VersionSource.State state) {
        return artifact -> {
            reads.incrementAndGet();
            return new VersionSource.ReadResult(false, false, List.of(new VersionSource.RepositoryListing(
                    new VersionSource.Repository("fixture", false), state, List.of(version))));
        };
    }
}
