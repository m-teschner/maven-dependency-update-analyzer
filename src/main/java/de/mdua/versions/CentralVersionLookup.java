package de.mdua.versions;

import de.mdua.domain.ArtifactKey;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;

@FunctionalInterface
public interface CentralVersionLookup {
    Result load(ArtifactKey artifact) throws InterruptedException;

    default Result loadCached(ArtifactKey artifact) {
        return new Result(Status.OFFLINE, Set.of());
    }

    record Result(Status status, Set<String> versions, Optional<Instant> retrievedAt) {
        public Result(Status status, Set<String> versions) {
            this(status, versions, Optional.empty());
        }

        public Result {
            versions = Set.copyOf(versions);
        }
    }

    enum Status {
        LOADED, CACHED, OFFLINE, NOT_FOUND, UNAVAILABLE, INVALID_METADATA, UNSUPPORTED_COORDINATES
    }
}
