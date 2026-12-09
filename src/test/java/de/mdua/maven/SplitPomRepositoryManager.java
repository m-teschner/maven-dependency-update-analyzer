package de.mdua.maven;

import de.mdua.app.AnalysisMetrics;
import java.util.List;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.metadata.Metadata;
import org.eclipse.aether.repository.LocalArtifactRegistration;
import org.eclipse.aether.repository.LocalArtifactRequest;
import org.eclipse.aether.repository.LocalArtifactResult;
import org.eclipse.aether.repository.LocalMetadataRegistration;
import org.eclipse.aether.repository.LocalMetadataRequest;
import org.eclipse.aether.repository.LocalMetadataResult;
import org.eclipse.aether.repository.LocalRepository;
import org.eclipse.aether.repository.LocalRepositoryManager;
import org.eclipse.aether.repository.RemoteRepository;

/** Keeps Resolver's split layout authoritative and offers proven existing files on a cache miss. */
record SplitPomRepositoryManager(LocalRepositoryManager split, LocalRepositoryManager standard,
                                 SharedPomFiles files, AnalysisMetrics metrics) implements LocalRepositoryManager {
    @Override
    public LocalArtifactResult find(RepositorySystemSession session, LocalArtifactRequest request) {
        var local = split.find(session, request);
        if (local.isAvailable() && local.getRepository() == null) {
            return local;
        }
        // A standard-layout local install keeps its Maven precedence over remote downloads.
        var installed = standard.find(session, new LocalArtifactRequest(
                request.getArtifact(), List.of(), request.getContext()));
        if (installed.isAvailable()) {
            return new LocalArtifactResult(request).setAvailable(true).setFile(installed.getFile());
        }
        if (local.isAvailable() || local.getFile() != null || request.getRepositories().isEmpty()
                || !SharedPomFiles.fixedReleasePom(request.getArtifact())) {
            return local;
        }
        // Only the first repository can replace the initial download without changing precedence.
        var source = request.getRepositories().getFirst();
        var relative = standard.getPathForRemoteArtifact(request.getArtifact(), source, request.getContext());
        var path = standard.getRepository().getBasedir().toPath().resolve(relative).toAbsolutePath().normalize();
        if (!files.verifies(session, path, source)) {
            return local;
        }
        var cached = standard.find(session,
                new LocalArtifactRequest(request.getArtifact(), List.of(source), request.getContext()));
        if (!cached.isAvailable() || !source.equals(cached.getRepository()) || cached.getFile() == null
                || !path.equals(cached.getFile().toPath().toAbsolutePath().normalize())) {
            return local;
        }
        metrics.reusePomFile();
        return local.setAvailable(true).setFile(cached.getFile()).setRepository(source);
    }

    @Override
    public LocalRepository getRepository() {
        return split.getRepository();
    }

    @Override
    public String getPathForLocalArtifact(Artifact artifact) {
        return split.getPathForLocalArtifact(artifact);
    }

    @Override
    public String getPathForRemoteArtifact(Artifact artifact, RemoteRepository repository, String context) {
        return split.getPathForRemoteArtifact(artifact, repository, context);
    }

    @Override
    public String getPathForLocalMetadata(Metadata metadata) {
        return split.getPathForLocalMetadata(metadata);
    }

    @Override
    public String getPathForRemoteMetadata(Metadata metadata, RemoteRepository repository, String context) {
        return split.getPathForRemoteMetadata(metadata, repository, context);
    }

    @Override
    public void add(RepositorySystemSession session, LocalArtifactRegistration request) {
        split.add(session, request);
    }

    @Override
    public LocalMetadataResult find(RepositorySystemSession session, LocalMetadataRequest request) {
        var result = split.find(session, request);
        return result.getFile() == null && request.getRepository() == null ? standard.find(session, request) : result;
    }

    @Override
    public void add(RepositorySystemSession session, LocalMetadataRegistration request) {
        split.add(session, request);
    }
}
