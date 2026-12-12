package de.mdua.graph;

import de.mdua.domain.ArtifactKey;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

public final class ReverseReferenceIndex {
    private final Map<ArtifactKey, List<ReferenceGraph.Edge>> index;
    private final Map<ArtifactKey, Map<String, List<ReferenceGraph.Edge>>> exact;
    private final Map<ArtifactKey, List<ReferenceGraph.Edge>> unresolved;

    ReverseReferenceIndex(List<ReferenceGraph.Edge> edges) {
        index = edges.stream().collect(Collectors.groupingBy(
                edge -> edge.declaration().artifactKey(), Collectors.toUnmodifiableList()));
        Map<ArtifactKey, Map<String, List<ReferenceGraph.Edge>>> versions = new LinkedHashMap<>();
        Map<ArtifactKey, List<ReferenceGraph.Edge>> unresolvedVersions = new LinkedHashMap<>();
        index.forEach((key, references) -> {
            versions.put(key, references.stream().filter(edge -> edge.version().concreteReference().isPresent())
                    .collect(Collectors.groupingBy(edge -> edge.version().concreteReference().orElseThrow(),
                            Collectors.toUnmodifiableList())));
            unresolvedVersions.put(key, references.stream()
                    .filter(edge -> edge.version().concreteReference().isEmpty()).toList());
        });
        exact = Map.copyOf(versions);
        unresolved = Map.copyOf(unresolvedVersions);
    }

    public List<ReferenceGraph.Edge> references(ArtifactKey key) {
        return index.getOrDefault(key, List.of());
    }

    public List<ReferenceGraph.Edge> exact(ArtifactKey key, String version) {
        return exact.getOrDefault(key, Map.of()).getOrDefault(version, List.of());
    }

    public List<ReferenceGraph.Edge> unresolved(ArtifactKey key) {
        return unresolved.getOrDefault(key, List.of());
    }
}
