package de.mdua.graph;

import de.mdua.domain.AnalysisStatus;
import de.mdua.domain.ArtifactKey;
import de.mdua.domain.ArtifactVersion;
import de.mdua.domain.DependencyDeclaration;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

public record ReferenceGraph(
        AnalysisStatus status,
        List<Root> roots,
        ReverseReferenceIndex index,
        List<Relocation> relocations,
        List<Issue> issues,
        Map<Node, List<Edge>> outgoing,
        Map<Node, List<Hop>> incoming,
        Map<Node, List<Root>> rootsByNode) {
    public ReferenceGraph {
        roots = List.copyOf(roots);
        relocations = List.copyOf(relocations);
        issues = List.copyOf(issues);
        outgoing = immutableLists(outgoing);
        incoming = immutableLists(incoming);
        rootsByNode = immutableLists(rootsByNode);
    }

    public List<Edge> dependenciesOf(Path module, ArtifactVersion selected) {
        var pending = new ArrayDeque<Node>();
        var visited = new HashSet<Node>();
        for (var root : roots) {
            if (root.pom().equals(module)) {
                root.target().filter(node -> node.artifact().equals(selected) && visited.add(node))
                        .ifPresent(pending::addLast);
            }
        }
        var dependencies = new ArrayList<Edge>();
        while (!pending.isEmpty()) {
            for (var edge : outgoing.getOrDefault(pending.removeFirst(), List.of())) {
                dependencies.add(edge);
                edge.target().filter(visited::add).ifPresent(pending::addLast);
            }
        }
        return List.copyOf(dependencies);
    }

    private static <K, V> Map<K, List<V>> immutableLists(Map<K, List<V>> map) {
        return map.entrySet().stream().collect(Collectors.toUnmodifiableMap(
                Map.Entry::getKey, entry -> List.copyOf(entry.getValue())));
    }

    public record Node(ArtifactVersion artifact, int group, int context) {
    }

    public record Root(Path pom, DependencyDeclaration declaration, Optional<Node> target) {
    }

    public record Edge(int id, Node from, DependencyDeclaration declaration, ReferenceVersion version,
                       Optional<Node> target, Optional<Path> descriptorPom) {
    }

    public record Relocation(Node from, Node to) {
    }

    public record Hop(Node from, Node to, Optional<Edge> reference) {
        public boolean relocation() {
            return reference.isEmpty();
        }
    }

    public record Issue(IssueCode code, ArtifactKey key, Optional<String> version, Optional<Path> pom, int pending) {
    }

    public enum IssueCode {
        DESCRIPTOR_UNAVAILABLE, DESCRIPTOR_INVALID, DESCRIPTOR_PARTIAL, DESCRIPTOR_UNSUPPORTED,
        CONTEXT_UNAVAILABLE, RANGE_NOT_EXPANDED, UNKNOWN_VERSION, SYSTEM_NOT_EXPANDED,
        AMBIGUOUS_WORKSPACE_ARTIFACT, INVALID_COORDINATES, NODE_LIMIT
    }
}
