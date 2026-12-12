package de.mdua.versions;

import de.mdua.domain.ArtifactKey;
import java.util.Set;

@FunctionalInterface
public interface CentralVersionLookup {
    Result load(ArtifactKey artifact) throws InterruptedException;

    record Result(Status status, Set<String> versions) {
        public Result {
            versions = Set.copyOf(versions);
        }
    }

    enum Status {
        LOADED, NOT_FOUND, UNAVAILABLE, INVALID_METADATA, UNSUPPORTED_COORDINATES
    }
}
