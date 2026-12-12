package de.mdua.maven;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.maven.project.MavenProject;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.repository.WorkspaceReader;
import org.eclipse.aether.repository.WorkspaceRepository;

/** POM-only workspace overlay. Ambiguous coordinates never select an arbitrary checkout. */
final class MavenWorkspace implements WorkspaceReader {
    private final WorkspaceRepository repository = new WorkspaceRepository();
    private final Map<Gav, List<Path>> poms = new HashMap<>();

    MavenWorkspace(Map<Path, MavenProject> models) {
        models.forEach((path, model) -> {
            var key = new Gav(model.getGroupId(), model.getArtifactId(), model.getVersion());
            poms.computeIfAbsent(key, unused -> new ArrayList<>()).add(path);
        });
    }

    boolean isAmbiguous(String group, String artifact, String version) {
        return poms.getOrDefault(new Gav(group, artifact, version), List.of()).size() > 1;
    }

    @Override
    public WorkspaceRepository getRepository() {
        return repository;
    }

    @Override
    public File findArtifact(Artifact artifact) {
        if (!isPom(artifact)) {
            return null;
        }
        var paths = poms.getOrDefault(new Gav(artifact.getGroupId(), artifact.getArtifactId(), artifact.getVersion()),
                List.of());
        return paths.size() == 1 ? paths.getFirst().toFile() : null;
    }

    @Override
    public List<String> findVersions(Artifact artifact) {
        if (!isPom(artifact)) {
            return List.of();
        }
        return poms.entrySet().stream().filter(entry -> entry.getValue().size() == 1)
                .map(Map.Entry::getKey)
                .filter(key -> key.group().equals(artifact.getGroupId()) && key.artifact().equals(artifact.getArtifactId()))
                .map(Gav::version).toList();
    }

    private static boolean isPom(Artifact artifact) {
        return "pom".equals(artifact.getExtension()) && artifact.getClassifier().isEmpty();
    }

    private record Gav(String group, String artifact, String version) {
    }
}
