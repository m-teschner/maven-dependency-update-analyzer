package de.mdua.maven;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.impl.UpdatePolicyAnalyzer;
import org.eclipse.aether.internal.impl.DefaultUpdatePolicyAnalyzer;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.resolution.ArtifactRequest;
import org.eclipse.aether.transfer.TransferEvent;

/** In-memory provenance of successful POM downloads across analyses in this application instance. */
final class SharedPomFiles {
    private static final int MAX_ENTRIES = 8_192;
    private static final int MAX_POM_BYTES = 2 * 1024 * 1024;
    private final LinkedHashMap<Path, Download> recent = new LinkedHashMap<>(16, 0.75f, true);
    private static final UpdatePolicyAnalyzer UPDATES = new DefaultUpdatePolicyAnalyzer();

    void observe(TransferEvent event) {
        var resource = event.getResource();
        if (event.getSession().getLocalRepositoryManager() instanceof SplitPomRepositoryManager
                || event.getRequestType() != TransferEvent.RequestType.GET || resource.getResumeOffset() != 0
                || event.getTransferredBytes() <= 0 || event.getTransferredBytes() > MAX_POM_BYTES
                || resource.getFile() == null || resource.getTrace() == null
                || !(resource.getTrace().getData() instanceof ArtifactRequest request)
                || !fixedReleasePom(request.getArtifact())) {
            return;
        }
        var source = sourceOf(event.getSession(), request.getRepositories(), resource.getRepositoryId(),
                resource.getRepositoryUrl());
        if (source.isEmpty()) {
            return;
        }
        var path = resource.getFile().toPath().toAbsolutePath().normalize();
        var contents = fingerprint(path);
        if (contents.isPresent()) {
            var repo = source.orElseThrow();
            var download = new Download(identity(repo), checksumPolicy(event.getSession(), repo),
                    contents.orElseThrow(), System.currentTimeMillis());
            synchronized (recent) {
                recent.put(path, download);
                if (recent.size() > MAX_ENTRIES) {
                    recent.pollFirstEntry();
                }
            }
        }
    }

    boolean verifies(RepositorySystemSession session, Path path, RemoteRepository source) {
        final Download download;
        synchronized (recent) {
            download = recent.get(path);
        }
        return download != null && eligible(session, source) && download.source().equals(identity(source))
                && download.checksumPolicy().equals(checksumPolicy(session, source))
                && !updateRequired(session, source, download.timestamp())
                && fingerprint(path).filter(download.contents()::equals).isPresent();
    }

    static boolean fixedReleasePom(Artifact artifact) {
        String version = artifact.getVersion();
        return "pom".equals(artifact.getExtension()) && artifact.getClassifier().isEmpty() && !artifact.isSnapshot()
                && MavenCoordinates.safeVersion(version) && !version.equals("RELEASE") && !version.equals("LATEST");
    }

    static boolean updateRequired(RepositorySystemSession session, RemoteRepository source, long since) {
        return UPDATES.isUpdatedRequired(session, since,
                override(session.getUpdatePolicy(), source.getPolicy(false).getUpdatePolicy()));
    }

    private static Optional<RemoteRepository> sourceOf(RepositorySystemSession session,
            List<RemoteRepository> repositories, String id, String url) {
        return repositories.stream().filter(repo -> repo.getId().equals(id) && baseUrl(repo).equals(url)
                && eligible(session, repo)).findFirst();
    }

    private static boolean eligible(RepositorySystemSession session, RemoteRepository repo) {
        return !repo.isBlocked() && !repo.isRepositoryManager() && repo.getPolicy(false).isEnabled()
                && repo.getAuthentication() == null && session.getAuthenticationSelector().getAuthentication(repo) == null
                && repo.getProxy() == null && session.getProxySelector().getProxy(repo) == null;
    }

    private static String baseUrl(RemoteRepository repository) {
        String url = repository.getUrl();
        return url.endsWith("/") ? url : url + "/";
    }

    private static String checksumPolicy(RepositorySystemSession session, RemoteRepository source) {
        return override(session.getChecksumPolicy(), source.getPolicy(false).getChecksumPolicy());
    }

    private static String override(String sessionValue, String repositoryValue) {
        return sessionValue == null || sessionValue.isEmpty() ? repositoryValue : sessionValue;
    }

    private static RepositoryIdentity identity(RemoteRepository source) {
        // URLs may embed tokens. Only the digest stays in the application cache.
        return new RepositoryIdentity(source.getId(), source.getContentType(),
                digest(baseUrl(source).getBytes(StandardCharsets.UTF_8)));
    }

    static Optional<String> fingerprint(Path file) {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(MAX_POM_BYTES + 1);
            return bytes.length > MAX_POM_BYTES ? Optional.empty() : Optional.of(digest(bytes));
        } catch (IOException exception) {
            return Optional.empty();
        }
    }

    static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 required by the Java platform", exception);
        }
    }

    private record RepositoryIdentity(String id, String layout, String urlDigest) {
    }

    private record Download(RepositoryIdentity source, String checksumPolicy, String contents, long timestamp) {
    }
}
