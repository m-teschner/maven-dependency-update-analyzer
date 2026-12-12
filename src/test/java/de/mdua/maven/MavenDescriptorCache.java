package de.mdua.maven;

import de.mdua.domain.ArtifactVersion;
import de.mdua.domain.DependencyDeclaration;
import java.io.IOException;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.regex.Pattern;
import org.apache.maven.execution.MavenExecutionRequest;
import org.apache.maven.model.building.FileModelSource;
import org.apache.maven.model.io.xpp3.MavenXpp3Writer;
import org.apache.maven.settings.Settings;
import org.apache.maven.settings.io.xpp3.SettingsXpp3Writer;
import org.eclipse.aether.DefaultRepositorySystemSession;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.repository.ArtifactRepository;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.resolution.ArtifactRequest;
import org.eclipse.aether.resolution.ArtifactResolutionException;
import org.eclipse.aether.resolution.ArtifactResult;

/** Cache for immutable declaration results. All contributing source files must pass validation on a hit. */
final class MavenDescriptorCache {
    private static final int MAX_ENTRIES = 2_048;
    static final int MAX_DECLARATIONS = 512;
    private static final Pattern NESTED_EXPRESSION = Pattern.compile("\\$\\{[^{}]*\\$\\{");
    private final LinkedHashMap<Key, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);

    synchronized Optional<Entry> get(Key key) {
        return Optional.ofNullable(entries.get(key));
    }

    synchronized void discard(Key key, Entry entry) {
        entries.remove(key, entry);
    }

    synchronized void put(Key key, Entry entry) {
        if (entry.dependencies().size() <= MAX_DECLARATIONS) {
            entries.put(key, entry);
            if (entries.size() > MAX_ENTRIES) {
                entries.pollFirstEntry();
            }
        }
    }

    static Optional<String> context(Settings settings, MavenExecutionRequest request) {
        if (request.isUpdateSnapshots() || settings.getProfiles().stream().anyMatch(profile ->
                profile.getActivation() != null && profile.getActivation().getFile() != null)) {
            return Optional.empty();
        }
        var xml = new StringWriter();
        try {
            new SettingsXpp3Writer().write(xml, settings);
        } catch (IOException exception) {
            return Optional.empty();
        }
        var values = new ArrayList<String>();
        values.add(xml.toString());
        values.addAll(request.getActiveProfiles());
        values.add("");
        values.addAll(request.getInactiveProfiles());
        values.add("");
        addProperties(values, request.getSystemProperties());
        values.add("");
        addProperties(values, request.getUserProperties());
        if (values.stream().anyMatch(MavenDescriptorCache::unstableExpression)) {
            return Optional.empty();
        }
        return Optional.of(digest(values));
    }

    private static void addProperties(List<String> values, Properties properties) {
        properties.stringPropertyNames().stream().sorted().forEach(key -> {
            values.add(key);
            values.add(properties.getProperty(key));
        });
    }

    static List<String> repositories(List<RemoteRepository> ordered) {
        return ordered.stream().map(MavenDescriptorCache::repository).toList();
    }

    private static String repository(RemoteRepository repo) {
        // Only the digest is retained. A configured URL may contain credentials.
        List<String> values = new ArrayList<>(List.of(repo.getId(), repo.getUrl(), repo.getContentType(),
                repo.getPolicy(false).toString(), repo.getPolicy(true).toString(), Boolean.toString(repo.isBlocked()),
                Boolean.toString(repo.isRepositoryManager())));
        values.addAll(repositories(repo.getMirroredRepositories()));
        return digest(values);
    }

    static boolean stableModel(RawPomCatalog.RawPom raw) throws IOException {
        var model = raw.model();
        if (!raw.issues().isEmpty() || !"4.0.0".equals(raw.modelVersion()) || model.getProfiles().stream()
                .anyMatch(profile -> profile.getActivation() != null && profile.getActivation().getFile() != null)) {
            return false;
        }
        var xml = new StringWriter();
        new MavenXpp3Writer().write(xml, model);
        return !unstableExpression(xml.toString());
    }

    private static boolean unstableExpression(String text) {
        return text.contains("build.timestamp") || NESTED_EXPRESSION.matcher(text).find();
    }

    private static String digest(List<String> values) {
        var text = new StringBuilder();
        values.forEach(value -> text.append(value.length()).append(':').append(value));
        return SharedPomFiles.digest(text.toString().getBytes(StandardCharsets.UTF_8));
    }

    record Key(ArtifactVersion artifact, Path localRepository, boolean offline, String invocation,
               List<String> repositories) {
        Key {
            repositories = List.copyOf(repositories);
        }
    }

    record Entry(PomInput root, List<CheckedModelInput> inputs, List<DependencyDeclaration> dependencies,
                 Optional<ArtifactVersion> relocation, long builtAt) {
        Entry {
            inputs = List.copyOf(inputs);
            dependencies = List.copyOf(dependencies);
        }

        boolean matches(PomInput currentRoot, RepositorySystem resolver, RepositorySystemSession session,
                List<RemoteRepository> repositories) {
            if (!root.equals(currentRoot) || !root.currentPolicyAllowsReuse(session, repositories, builtAt)) {
                return false;
            }
            if (inputs.isEmpty()) {
                return true;
            }
            var localOnly = new DefaultRepositorySystemSession(session).setOffline(true)
                    .setConfigProperty("aether.offline.protocols", "")
                    .setConfigProperty("aether.offline.hosts", "");
            localOnly.setReadOnly();
            for (var input : inputs) {
                var pom = input.pom();
                if (!input.hasNoRelativeParent() || !pom.currentPolicyAllowsReuse(session, repositories, builtAt)) {
                    return false;
                }
                try {
                    var current = resolver.resolveArtifact(localOnly, new ArtifactRequest(
                            new DefaultArtifact(pom.group(), pom.artifact(), "pom", pom.version()),
                            repositories, "project"));
                    if (PomInput.from(current).filter(pom::equals).isEmpty()) {
                        return false;
                    }
                } catch (ArtifactResolutionException exception) {
                    return false;
                }
            }
            return true;
        }
    }

    record CheckedModelInput(PomInput pom, Optional<String> relativeParent) {
        boolean hasNoRelativeParent() {
            return relativeParent.isEmpty() || new FileModelSource(pom.path().toFile())
                    .getRelatedSource(relativeParent.orElseThrow()) == null;
        }
    }

    record PomInput(String group, String artifact, String version, Path path, String source, String content) {
        static Optional<PomInput> from(ArtifactResult result) {
            return from(result.getArtifact(), result.getRepository());
        }

        static Optional<PomInput> from(Artifact artifact, ArtifactRepository repository) {
            if (!(repository instanceof RemoteRepository remote) || artifact == null || artifact.getFile() == null
                    || !SharedPomFiles.fixedReleasePom(artifact)) {
                return Optional.empty();
            }
            var path = artifact.getFile().toPath().toAbsolutePath().normalize();
            var source = repository(remote);
            return SharedPomFiles.fingerprint(path).map(content -> new PomInput(artifact.getGroupId(),
                    artifact.getArtifactId(), artifact.getVersion(), path, source, content));
        }

        boolean isUnchanged() {
            return SharedPomFiles.fingerprint(path).filter(content::equals).isPresent();
        }

        boolean currentPolicyAllowsReuse(RepositorySystemSession session, List<RemoteRepository> ordered, long builtAt) {
            return ordered.stream().filter(repo -> repository(repo).equals(source)).anyMatch(repo -> !repo.isBlocked()
                    && repo.getPolicy(false).isEnabled() && !SharedPomFiles.updateRequired(session, repo, builtAt));
        }
    }
}
