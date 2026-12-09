package de.mdua.app;

import de.mdua.domain.ArtifactVersion;
import de.mdua.graph.DependencyTreeGraph;
import de.mdua.graph.ReferenceGraph;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

public final class SelectedDependencies {
    private SelectedDependencies() {
    }

    public static Map<Coordinate, List<Use>> from(List<DependencyTreeGraph.Module> modules) {
        Map<Coordinate, List<Use>> selected = new LinkedHashMap<>();
        for (int moduleIndex = 0; moduleIndex < modules.size(); moduleIndex++) {
            var module = modules.get(moduleIndex);
            var entries = module.entries();
            var paths = new ArrayList<Use>(entries.size());
            for (var entry : entries) {
                var parent = entry.parent() < 0 ? null : paths.get(entry.parent());
                if ((entry.omitted() && !entry.duplicate()) || (entry.parent() >= 0 && parent == null)) {
                    paths.add(null);
                    continue;
                }
                var artifact = entry.artifact();
                // Keep occurrence IDs aligned with DependencyTreeGraph, including positions of omitted entries.
                var node = new ReferenceGraph.Node(artifact, moduleIndex, paths.size());
                var use = new Use(module.pom(), entry.scope(), node, parent);
                paths.add(use);
                selected.computeIfAbsent(Coordinate.from(artifact), unused -> new ArrayList<>()).add(use);
            }
        }
        return selected.entrySet().stream().collect(Collectors.toUnmodifiableMap(
                Map.Entry::getKey, item -> List.copyOf(item.getValue())));
    }

    public record Coordinate(String groupId, String artifactId, String version) {
        public static Coordinate from(ArtifactVersion artifact) {
            return new Coordinate(artifact.key().groupId(), artifact.key().artifactId(), artifact.version());
        }

        public String packageName() {
            return groupId + ":" + artifactId;
        }
    }

    public record Use(Path module, String scope, ReferenceGraph.Node node, Use parent) {
        public ArtifactVersion artifact() {
            return node.artifact();
        }

        public boolean direct() {
            return parent == null;
        }

        public List<ArtifactVersion> path() {
            var result = new ArrayList<ArtifactVersion>();
            for (Use current = this; current != null; current = current.parent()) {
                result.add(current.artifact());
            }
            Collections.reverse(result);
            return List.copyOf(result);
        }
    }
}
