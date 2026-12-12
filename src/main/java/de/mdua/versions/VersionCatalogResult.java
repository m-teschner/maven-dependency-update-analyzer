package de.mdua.versions;

import java.time.Instant;
import java.util.List;

public record VersionCatalogResult(
        RepositoryResultStatus status,
        List<PublishedVersion> versions,
        List<VersionSource.RepositoryListing> repositories,
        Instant fetchedAt) {
    public VersionCatalogResult {
        versions = List.copyOf(versions);
        repositories = List.copyOf(repositories);
    }

    public boolean confirmsPublicVersion(String version) {
        return status != RepositoryResultStatus.OFFLINE_LOCAL_ONLY
                && status != RepositoryResultStatus.CANCELLED && repositories.stream().anyMatch(listing ->
                        listing.repository().publicRegistry() && listing.state() == VersionSource.State.READ
                        && listing.versions().contains(version));
    }
}
