package de.mdua.versions;

import de.mdua.domain.ArtifactKey;
import java.util.List;

/** Metadata access for the repository configuration of a single analyzed project POM. */
@FunctionalInterface
public interface VersionSource {
    ReadResult read(ArtifactKey artifact);

    default ReadResult refresh(ArtifactKey artifact) {
        return read(artifact);
    }

    record ReadResult(boolean offline, boolean incompleteContext, List<RepositoryListing> repositories) {
        public ReadResult {
            repositories = List.copyOf(repositories);
        }
    }

    record Repository(String id, boolean local, boolean publicRegistry) {
        public Repository(String id, boolean local) {
            this(id, local, false);
        }
    }

    record RepositoryListing(Repository repository, State state, List<String> versions) {
        public RepositoryListing {
            versions = List.copyOf(versions);
        }
    }

    enum State {
        READ,
        NOT_FOUND,
        UNAVAILABLE,
        STALE_CACHE,
        INVALID_METADATA,
        OFFLINE_CACHE,
        OFFLINE_UNAVAILABLE
    }
}
