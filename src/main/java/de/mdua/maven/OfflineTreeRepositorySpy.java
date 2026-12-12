package de.mdua.maven;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import org.apache.maven.eventspy.EventSpy;
import org.apache.maven.execution.MavenExecutionResult;
import org.apache.maven.model.ActivationFile;
import org.apache.maven.model.Model;
import org.apache.maven.model.io.xpp3.MavenXpp3Reader;
import org.apache.maven.model.path.DefaultPathTranslator;
import org.apache.maven.model.path.ProfileActivationFilePathInterpolator;
import org.apache.maven.model.profile.DefaultProfileActivationContext;
import org.eclipse.aether.RepositoryEvent;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.artifact.ArtifactProperties;
import org.eclipse.aether.resolution.ArtifactRequest;
import org.eclipse.aether.resolution.MetadataRequest;

/** Runs in the pinned Maven CLI. Observes resolver candidates before they are read, including absent files. */
public final class OfflineTreeRepositorySpy implements EventSpy {
    static final String PROPERTY = "mdua.internal.tree.trace";
    static final String FORMAT = "mdua-repository-inputs-1";
    static final int MAX_INPUTS = 12_000;
    private static final long MAX_BYTES = 256L * 1024 * 1024;
    private final Properties files = new Properties();
    private final Set<Path> models = new HashSet<>();
    private final List<Path> moduleDirectories = new ArrayList<>();
    private Path output;
    private long bytes;
    private boolean failed;
    private boolean goal;
    private boolean finished;

    @Override
    public void init(Context context) {
        try {
            output = Path.of(System.getProperty(PROPERTY));
            Files.createFile(output.resolveSibling("inputs.started"));
            for (String line : Files.readAllLines(output.resolveSibling("modules.txt"))) {
                moduleDirectories.add(Path.of(line));
            }
        } catch (IOException | RuntimeException exception) {
            failed = true;
        }
    }

    @Override
    public synchronized void onEvent(Object value) {
        if (failed) {
            return;
        }
        try {
            if (value instanceof RepositoryEvent event) {
                observe(event);
            } else if (value instanceof MavenExecutionResult result) {
                finished = !result.hasExceptions();
            }
        } catch (Exception | LinkageError exception) {
            // An unrecognized event or unreadable input disables caching for this run.
            failed = true;
        }
    }

    private void observe(RepositoryEvent event) throws Exception {
        var type = event.getType();
        if (type != RepositoryEvent.EventType.ARTIFACT_RESOLVING && type != RepositoryEvent.EventType.ARTIFACT_RESOLVED
                && type != RepositoryEvent.EventType.METADATA_RESOLVING
                && type != RepositoryEvent.EventType.METADATA_RESOLVED) {
            return;
        }
        var session = event.getSession();
        var manager = session.getLocalRepositoryManager();
        Path root = manager.getRepository().getBasedir().toPath();
        requireStandardOffline(session);
        var request = event.getTrace().getData();
        if (type == RepositoryEvent.EventType.ARTIFACT_RESOLVING && request instanceof ArtifactRequest artifactRequest) {
            var artifact = event.getArtifact();
            String localPath = artifact.getProperty(ArtifactProperties.LOCAL_PATH, null);
            if (localPath != null) {
                watch(Path.of(localPath), false);
                return;
            }
            artifactCandidates(root, artifact, artifactRequest, session);
        } else if (type == RepositoryEvent.EventType.METADATA_RESOLVING && request instanceof MetadataRequest metadataRequest) {
            var remote = metadataRequest.getRepository();
            var metadata = event.getMetadata();
            watch(root.resolve(remote == null ? manager.getPathForLocalMetadata(metadata)
                    : manager.getPathForRemoteMetadata(metadata, remote, metadataRequest.getRequestContext())), false);
        } else if (type == RepositoryEvent.EventType.ARTIFACT_RESOLVED && event.getFile() != null) {
            Path file = event.getFile().toPath();
            artifact(root, file, session);
            var artifact = event.getArtifact();
            if (artifact.isSnapshot() && !artifact.getVersion().equals(artifact.getBaseVersion())) {
                if (!(request instanceof ArtifactRequest artifactRequest)) {
                    throw new IOException("Unverifiable timestamped snapshot");
                }
                // Maven can return the normalized SNAPSHOT alias instead of the timestamped source file.
                artifactCandidates(root, artifact, artifactRequest, session);
            }
            if ("pom".equals(artifact.getExtension())) {
                model(file, session);
            } else if ("maven-dependency-plugin".equals(artifact.getArtifactId())
                    && "org.apache.maven.plugins".equals(artifact.getGroupId()) && "jar".equals(artifact.getExtension())) {
                goal = true;
            }
        } else if (type == RepositoryEvent.EventType.METADATA_RESOLVED && event.getFile() != null) {
            watch(event.getFile().toPath(), false);
        } else if (type == RepositoryEvent.EventType.ARTIFACT_RESOLVING
                || type == RepositoryEvent.EventType.METADATA_RESOLVING) {
            failed = true;
        } else if (type == RepositoryEvent.EventType.ARTIFACT_RESOLVED && event.getArtifact().isSnapshot()) {
            // With a failed timestamped snapshot lookup the resolver reports the original request,
            // so the missing timestamp-specific filename may be unavailable to the observer.
            failed = true;
        }
    }

    private void artifactCandidates(Path root, Artifact artifact, ArtifactRequest request, RepositorySystemSession session)
            throws IOException {
        var manager = session.getLocalRepositoryManager();
        artifact(root, root.resolve(manager.getPathForLocalArtifact(artifact)), session);
        for (var remote : request.getRepositories()) {
            artifact(root, root.resolve(manager.getPathForRemoteArtifact(artifact, remote, request.getRequestContext())), session);
        }
    }

    static void requireStandardOffline(RepositorySystemSession session) throws IOException {
        var config = session.getConfigProperties();
        if (!session.isOffline() || !String.valueOf(config.getOrDefault("aether.offline.protocols", "")).isBlank()
                || !String.valueOf(config.getOrDefault("aether.offline.hosts", "")).isBlank()
                || config.keySet().stream().anyMatch(key -> key.startsWith("aether.remoteRepositoryFilter.")
                        && !key.endsWith(".skipped")
                        && Boolean.parseBoolean(String.valueOf(config.get(key)))
                        && !Boolean.parseBoolean(String.valueOf(config.get(key + ".skipped"))))) {
            throw new IOException("Unverifiable offline resolver policy");
        }
    }

    private void artifact(Path root, Path path, RepositorySystemSession session) throws IOException {
        watch(path, false);
        if (path.toAbsolutePath().normalize().startsWith(root.toAbsolutePath().normalize())) {
            String name = String.valueOf(session.getConfigProperties()
                    .getOrDefault("aether.enhancedLocalRepository.trackingFilename", ""));
            if (name.isEmpty() || name.contains("/") || name.contains("\\") || name.contains("..")) {
                name = "_remote.repositories";
            }
            watch(path.resolveSibling(name), false);
        }
    }

    private void model(Path path, RepositorySystemSession session) throws Exception {
        path = path.toAbsolutePath().normalize();
        while (models.add(path) && Files.isRegularFile(path)) {
            Model model;
            try (var stream = Files.newInputStream(path)) {
                model = new MavenXpp3Reader().read(stream, false);
            }
            for (var profile : model.getProfiles()) {
                if (profile.getActivation() != null && profile.getActivation().getFile() != null) {
                    var activation = profile.getActivation().getFile();
                    profileFile(activation, model, session, null);
                    profileFile(activation, model, session, path.getParent());
                    for (Path module : moduleDirectories) {
                        profileFile(activation, model, session, module);
                    }
                }
            }
            String relative = model.getParent() == null ? null : model.getParent().getRelativePath();
            if (relative == null || relative.isBlank()) {
                return;
            }
            path = path.getParent().resolve(relative).normalize();
            watch(path, false);
            if (Files.isDirectory(path)) {
                path = path.resolve("pom.xml");
                watch(path, false);
            }
        }
    }

    private void profileFile(ActivationFile activation, Model model, RepositorySystemSession session, Path basedir)
            throws Exception {
        String expression = activation.getExists();
        if (expression == null || expression.isEmpty()) {
            expression = activation.getMissing();
        }
        if (expression == null || expression.isEmpty()) {
            return;
        }
        var user = new HashMap<>(session.getUserProperties());
        user.putIfAbsent("packaging", model.getPackaging());
        var context = new DefaultProfileActivationContext().setSystemProperties(session.getSystemProperties())
                .setUserProperties(user).setProjectProperties(model.getProperties())
                .setProjectDirectory(basedir == null ? null : basedir.toFile());
        var interpolator = new ProfileActivationFilePathInterpolator().setPathTranslator(new DefaultPathTranslator());
        String value = interpolator.interpolate(expression, context);
        if (value != null && Path.of(value).isAbsolute()) {
            if (value.contains("${") || value.contains(output.getParent().toString())) {
                throw new IOException("Unverifiable file activation");
            }
            watch(Path.of(value), true);
        }
    }

    private void watch(Path path, boolean existenceOnly) throws IOException {
        String key = (existenceOnly ? "e" : "f") + path.toAbsolutePath().normalize();
        if (files.containsKey(key)) {
            return;
        }
        if (files.size() >= MAX_INPUTS) {
            throw new IOException("Too many Maven inputs");
        }
        if (!existenceOnly && Files.isRegularFile(path)) {
            bytes += Files.size(path);
            if (bytes > MAX_BYTES) {
                throw new IOException("Maven inputs exceed trace limit");
            }
        }
        files.setProperty(key, fingerprint(path, existenceOnly));
    }

    static String fingerprint(Path path, boolean existenceOnly) throws IOException {
        try {
            var attrs = Files.readAttributes(path, BasicFileAttributes.class);
            if (existenceOnly) {
                return "present";
            }
            if (attrs.isDirectory()) {
                return "directory";
            }
            if (!attrs.isRegularFile() || attrs.size() > MAX_BYTES) {
                throw new IOException("Unsupported Maven input");
            }
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (var stream = new DigestInputStream(Files.newInputStream(path), digest)) {
                long count = stream.transferTo(java.io.OutputStream.nullOutputStream());
                if (count != attrs.size()) {
                    throw new IOException("Maven input changed while reading");
                }
            }
            return HexFormat.of().formatHex(digest.digest()) + ":" + attrs.lastModifiedTime();
        } catch (NoSuchFileException exception) {
            return "absent";
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    @Override
    public synchronized void close() {
        if (!failed && goal && finished) {
            try (var writer = Files.newBufferedWriter(output)) {
                files.store(writer, FORMAT);
            } catch (IOException ignored) {
                // A failed observation cannot publish a valid cache entry.
            }
        }
    }
}
