package de.mdua.maven;

import de.mdua.app.AnalysisMetrics;
import de.mdua.app.AnalysisMetrics.Phase;
import de.mdua.domain.ArtifactKey;
import de.mdua.versions.VersionSource;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import org.apache.maven.artifact.ArtifactUtils;
import org.apache.maven.artifact.repository.metadata.io.xpp3.MetadataXpp3Reader;
import org.apache.maven.execution.DefaultMavenExecutionRequest;
import org.apache.maven.execution.MavenExecutionRequest;
import org.codehaus.plexus.PlexusContainerException;
import org.codehaus.plexus.component.repository.exception.ComponentLookupException;
import org.codehaus.plexus.util.xml.pull.XmlPullParserException;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.metadata.DefaultMetadata;
import org.eclipse.aether.metadata.Metadata;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.resolution.MetadataRequest;
import org.eclipse.aether.resolution.MetadataResult;
import org.eclipse.aether.transfer.MetadataNotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Retains the module's Maven repository configuration without retaining its live Resolver. */
final class MavenMetadataSource implements VersionSource {
    private static final Logger LOG = LoggerFactory.getLogger(MavenMetadataSource.class);
    private static final Repository LOCAL = new Repository("local", true);

    private final MavenExecutionRequest executionRequest;
    private final List<RemoteRepository> repositories;
    private final boolean incompleteContext;

    MavenMetadataSource(
            MavenExecutionRequest executionRequest, List<RemoteRepository> repositories, boolean incompleteContext) {
        this.executionRequest = executionRequest;
        this.repositories = List.copyOf(repositories);
        this.incompleteContext = incompleteContext;
    }

    @Override
    public ReadResult read(ArtifactKey artifact) {
        return read(artifact, false);
    }

    @Override
    public ReadResult refresh(ArtifactKey artifact) {
        return read(artifact, true);
    }

    private ReadResult read(ArtifactKey artifact, boolean refresh) {
        if (!MavenCoordinates.validKey(artifact)) {
            return new ReadResult(executionRequest.isOffline(), true, List.of());
        }
        // Version history is GA-level in the Maven repository layout. Type and classifier stay part
        // of the selected dependency's identity, but are not asserted to exist for every version.
        var metadata = new DefaultMetadata(artifact.groupId(), artifact.artifactId(),
                "maven-metadata.xml", Metadata.Nature.RELEASE_OR_SNAPSHOT);
        List<MetadataRequest> requests = new ArrayList<>();
        requests.add(new MetadataRequest(metadata, null, "project"));
        for (RemoteRepository repository : repositories) {
            if (repository.getPolicy(false).isEnabled() || repository.getPolicy(true).isEnabled()) {
                requests.add(new MetadataRequest(metadata, repository, "project"));
            }
        }
        var metrics = new AnalysisMetrics();
        try {
            return metrics.measure(Phase.VERSION_LOOKUP, () -> {
                try {
                    return resolve(artifact, requests, refresh, metrics);
                } catch (PlexusContainerException | ComponentLookupException exception) {
                    return new ReadResult(executionRequest.isOffline(), true, List.of());
                }
            });
        } finally {
            if (LOG.isInfoEnabled()) {
                LOG.info("Maven metadata lookup: {}", metrics.snapshot());
            }
        }
    }

    private ReadResult resolve(ArtifactKey artifact, List<MetadataRequest> requests, boolean refresh,
            AnalysisMetrics metrics)
            throws PlexusContainerException, ComponentLookupException {
        var container = MavenContext.newContainer();
        try {
            var resolver = container.lookup(RepositorySystem.class);
            try {
                Thread worker = Thread.currentThread();
                var request = DefaultMavenExecutionRequest.copy(executionRequest);
                if (refresh) {
                    request.setUpdateSnapshots(true);
                }
                var session = MavenContext.newSession(container, request, worker::isInterrupted, metrics, ignored -> {});
                var results = resolver.resolveMetadata(session, requests);
                return new ReadResult(session.isOffline(), incompleteContext,
                        results.stream().map(result -> listing(artifact, result, session.isOffline())).toList());
            } finally {
                resolver.shutdown();
            }
        } finally {
            container.dispose();
        }
    }

    private static RepositoryListing listing(ArtifactKey artifact, MetadataResult result, boolean offline) {
        RemoteRepository remote = result.getRequest().getRepository();
        Repository repository = remote == null ? LOCAL
                : new Repository(remote.getId(), false, isPublicCentral(remote.getUrl()));
        if (!result.isResolved()) {
            State state;
            if (offline) {
                state = State.OFFLINE_UNAVAILABLE;
            } else if (result.getException() instanceof MetadataNotFoundException) {
                state = State.NOT_FOUND;
            } else {
                state = State.UNAVAILABLE;
            }
            return new RepositoryListing(repository, state, List.of());
        }

        try (var input = Files.newInputStream(result.getMetadata().getFile().toPath())) {
            var model = new MetadataXpp3Reader().read(input, true);
            if (model.getVersioning() == null
                    || (model.getGroupId() != null && !artifact.groupId().equals(model.getGroupId()))
                    || (model.getArtifactId() != null && !artifact.artifactId().equals(model.getArtifactId()))) {
                return new RepositoryListing(repository, State.INVALID_METADATA, List.of());
            }
            var versions = new LinkedHashSet<String>();
            boolean malformed = false;
            for (String version : model.getVersioning().getVersions()) {
                if (!validVersion(version)) {
                    malformed = true;
                } else if (remote == null || remote.getPolicy(ArtifactUtils.isSnapshot(version)).isEnabled()) {
                    versions.add(version);
                }
            }
            State state = result.getException() == null ? State.READ : State.STALE_CACHE;
            if (malformed) {
                state = State.INVALID_METADATA;
            } else if (offline) {
                state = State.OFFLINE_CACHE;
            }
            return new RepositoryListing(repository, state, List.copyOf(versions));
        } catch (IOException | XmlPullParserException exception) {
            return new RepositoryListing(repository, State.INVALID_METADATA, List.of());
        }
    }

    private static boolean validVersion(String version) {
        return MavenCoordinates.safeVersion(version) && !version.equals("LATEST") && !version.equals("RELEASE");
    }

    static boolean isPublicCentral(String url) {
        return switch (url.endsWith("/") ? url.substring(0, url.length() - 1) : url) {
            case "https://repo.maven.apache.org/maven2", "https://repo1.maven.org/maven2" -> true;
            default -> false;
        };
    }
}
