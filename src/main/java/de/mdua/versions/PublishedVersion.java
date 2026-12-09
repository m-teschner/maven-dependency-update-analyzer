package de.mdua.versions;

import java.util.List;

public record PublishedVersion(String version, ReleaseType releaseType, List<VersionSource.Repository> repositories) {
    public PublishedVersion {
        repositories = List.copyOf(repositories);
    }
}
