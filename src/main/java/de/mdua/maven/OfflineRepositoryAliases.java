package de.mdua.maven;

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
import org.eclipse.aether.repository.NoLocalRepositoryManagerException;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.spi.localrepo.LocalRepositoryManagerFactory;
import org.eclipse.aether.util.StringDigestUtil;

/** Lets Resolver 1.x recognize the URL-bound origin of a release cached by Resolver 2.x. */
record OfflineRepositoryAliases(LocalRepositoryManager delegate) implements LocalRepositoryManager {
    @Override
    public LocalArtifactResult find(RepositorySystemSession session, LocalArtifactRequest request) {
        var result = delegate.find(session, request);
        if (!session.isOffline() || result.isAvailable() || result.getFile() == null
                || request.getArtifact().isSnapshot()) {
            return result;
        }
        for (var remote : request.getRepositories()) {
            if (remote.isBlocked() || remote.isRepositoryManager() || !remote.getPolicy(false).isEnabled()
                    || !remote.getId().matches("[A-Za-z0-9_.-]+")) {
                continue;
            }
            // Resolver 2's default tracking key is the repository ID plus the SHA-1 of its exact URL.
            var alias = new RemoteRepository.Builder(remote)
                    .setId(remote.getId() + "-" + StringDigestUtil.sha1(remote.getUrl())).build();
            var artifact = request.getArtifact();
            var context = request.getContext();
            if (!delegate.getPathForRemoteArtifact(artifact, remote, context)
                    .equals(delegate.getPathForRemoteArtifact(artifact, alias, context))) {
                continue;
            }
            var compatible = delegate.find(session, new LocalArtifactRequest(artifact, List.of(alias), context));
            if (compatible.isAvailable() && alias.equals(compatible.getRepository())
                    && result.getFile().equals(compatible.getFile())) {
                return result.setAvailable(true).setRepository(remote);
            }
        }
        return result;
    }

    @Override
    public LocalRepository getRepository() {
        return delegate.getRepository();
    }

    @Override
    public String getPathForLocalArtifact(Artifact artifact) {
        return delegate.getPathForLocalArtifact(artifact);
    }

    @Override
    public String getPathForRemoteArtifact(Artifact artifact, RemoteRepository repository, String context) {
        return delegate.getPathForRemoteArtifact(artifact, repository, context);
    }

    @Override
    public String getPathForLocalMetadata(Metadata metadata) {
        return delegate.getPathForLocalMetadata(metadata);
    }

    @Override
    public String getPathForRemoteMetadata(Metadata metadata, RemoteRepository repository, String context) {
        return delegate.getPathForRemoteMetadata(metadata, repository, context);
    }

    @Override
    public void add(RepositorySystemSession session, LocalArtifactRegistration request) {
        delegate.add(session, request);
    }

    @Override
    public LocalMetadataResult find(RepositorySystemSession session, LocalMetadataRequest request) {
        return delegate.find(session, request);
    }

    @Override
    public void add(RepositorySystemSession session, LocalMetadataRegistration request) {
        delegate.add(session, request);
    }

    /** Instantiated in the isolated Maven 3.9 process by its component container. */
    public static final class Factory implements LocalRepositoryManagerFactory {
        private LocalRepositoryManagerFactory enhanced;

        @Override
        public LocalRepositoryManager newInstance(RepositorySystemSession session, LocalRepository repository)
                throws NoLocalRepositoryManagerException {
            if (!session.isOffline()) {
                throw new NoLocalRepositoryManagerException(repository);
            }
            return new OfflineRepositoryAliases(enhanced.newInstance(session, repository));
        }

        @Override
        public float getPriority() {
            return enhanced.getPriority() + 1;
        }
    }
}
