package de.mdua.versions;

import de.mdua.domain.ArtifactKey;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public final class VersionCatalogService {
    private static final int MAX_ENTRIES = 256;
    private final Clock clock;
    private final Duration ttl;
    private final Map<CacheKey, VersionCatalogResult> cache = new LinkedHashMap<>(16, 0.75f, true);

    public VersionCatalogService() {
        this(Clock.systemUTC(), Duration.ofMinutes(2));
    }

    VersionCatalogService(Clock clock, Duration ttl) {
        this.clock = clock;
        this.ttl = ttl;
    }

    public VersionCatalogResult load(Optional<VersionSource> source, ArtifactKey artifact) {
        return load(source, artifact, false);
    }

    public VersionCatalogResult refresh(Optional<VersionSource> source, ArtifactKey artifact) {
        return load(source, artifact, true);
    }

    private VersionCatalogResult load(Optional<VersionSource> source, ArtifactKey artifact, boolean refresh) {
        if (Thread.currentThread().isInterrupted()) {
            return new VersionCatalogResult(RepositoryResultStatus.CANCELLED, List.of(), List.of(), clock.instant());
        }
        if (source.isEmpty()) {
            return new VersionCatalogResult(RepositoryResultStatus.FAILED, List.of(), List.of(), clock.instant());
        }
        var metadata = source.orElseThrow();
        var key = new CacheKey(metadata, artifact);
        synchronized (cache) {
            var previous = cache.get(key);
            if (!refresh && previous != null && clock.instant().isBefore(previous.fetchedAt().plus(ttl))) {
                return previous;
            }
            cache.remove(key);
        }
        var read = refresh ? metadata.refresh(artifact) : metadata.read(artifact);
        Map<String, Set<VersionSource.Repository>> allVersions = new LinkedHashMap<>();
        for (var repository : read.repositories()) {
            for (String version : repository.versions()) {
                allVersions.computeIfAbsent(version, ignored -> new LinkedHashSet<>()).add(repository.repository());
            }
        }
        var versions = allVersions.entrySet().stream().map(entry -> new PublishedVersion(
                entry.getKey(), ReleaseType.classify(entry.getKey()), List.copyOf(entry.getValue()))).toList();
        var result = new VersionCatalogResult(status(read, !versions.isEmpty()), versions,
                read.repositories(), clock.instant());
        if (result.status() == RepositoryResultStatus.COMPLETE) {
            synchronized (cache) {
                cache.put(key, result);
                if (cache.size() > MAX_ENTRIES) {
                    cache.remove(cache.keySet().iterator().next());
                }
            }
        }
        return result;
    }

    private static RepositoryResultStatus status(VersionSource.ReadResult read, boolean hasVersions) {
        if (Thread.currentThread().isInterrupted()) {
            return RepositoryResultStatus.CANCELLED;
        }
        if (read.offline()) {
            return RepositoryResultStatus.OFFLINE_LOCAL_ONLY;
        }
        boolean readable = hasVersions;
        boolean incomplete = read.incompleteContext();
        for (var listing : read.repositories()) {
            if (listing.state() == VersionSource.State.READ) {
                readable = true;
            } else if (!listing.repository().local() || listing.state() != VersionSource.State.NOT_FOUND) {
                incomplete = true;
            }
        }
        if (!readable) {
            return RepositoryResultStatus.FAILED;
        }
        return incomplete ? RepositoryResultStatus.PARTIAL : RepositoryResultStatus.COMPLETE;
    }

    private record CacheKey(VersionSource source, ArtifactKey artifact) {
        @Override
        public boolean equals(Object other) {
            return other instanceof CacheKey key && source == key.source && artifact.equals(key.artifact);
        }

        @Override
        public int hashCode() {
            return 31 * System.identityHashCode(source) + artifact.hashCode();
        }
    }
}
