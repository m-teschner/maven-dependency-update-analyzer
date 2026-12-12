package de.mdua.graph;

import de.mdua.domain.AnalysisStatus;
import de.mdua.domain.ArtifactVersion;
import de.mdua.graph.ReferenceGraph.Edge;
import de.mdua.graph.ReferenceGraph.Node;
import de.mdua.graph.ResolutionEvidence.State;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

public record ResolutionAnalysis(Map<Path, EffectiveGraph> graphs,
                                 Map<Path, Map<Integer, ResolutionEvidence>> annotations,
                                 Map<Path, Set<ReferenceGraph.Node>> reachable) {
    public ResolutionAnalysis {
        graphs = Map.copyOf(graphs);
        annotations = annotations.entrySet().stream().collect(Collectors.toUnmodifiableMap(
                Map.Entry::getKey, entry -> Map.copyOf(entry.getValue())));
        reachable = reachable.entrySet().stream().collect(Collectors.toUnmodifiableMap(
                Map.Entry::getKey, entry -> Set.copyOf(entry.getValue())));
    }

    public boolean reaches(Path module, ReferenceGraph.Edge edge) {
        return reachable.getOrDefault(module, Set.of()).contains(edge.from());
    }

    public ResolutionEvidence evidence(Path module, int edgeId) {
        var found = annotations.getOrDefault(module, Map.of()).get(edgeId);
        return found == null ? ResolutionEvidence.unknown(module, edgeId) : found;
    }

    public ResolvedBranch branch(ReferenceGraph graph, Path module, ArtifactVersion root) {
        var pending = new ArrayDeque<Node>();
        var visited = new HashSet<Node>();
        graph.roots().stream().filter(entry -> entry.pom().equals(module)).flatMap(entry -> entry.target().stream())
                .filter(node -> node.artifact().equals(root) && visited.add(node)).forEach(pending::addLast);
        boolean complete = !pending.isEmpty() && graph.status() == AnalysisStatus.COMPLETE;
        var artifacts = new HashSet<ArtifactVersion>();
        var rows = new ArrayList<Edge>();
        var selections = new HashMap<Integer, ArtifactVersion>();
        var targets = new HashMap<Integer, Node>();
        var predecessors = new HashMap<Node, ResolvedBranch.Step>();
        Map<ArtifactVersion, Set<Node>> occurrences = null;
        while (!pending.isEmpty()) {
            var node = pending.removeFirst();
            for (var edge : graph.outgoing().getOrDefault(node, List.of())) {
                rows.add(edge);
                var evidence = evidence(module, edge.id());
                if (evidence.selectedVersion().isEmpty()) {
                    continue;
                }
                var resolved = new ArtifactVersion(edge.declaration().artifactKey(), evidence.selectedVersion().orElseThrow());
                artifacts.add(resolved);
                selections.put(edge.id(), resolved);
                Optional<Node> target = Optional.empty();
                if (evidence.state() == State.SELECTED) {
                    target = edge.target().filter(candidate -> candidate.artifact().equals(resolved));
                } else if (evidence.state() == State.DUPLICATE_OMITTED || evidence.state() == State.CONFLICT_OMITTED) {
                    if (occurrences == null) {
                        occurrences = selectedOccurrences(graph, module);
                    }
                    var winners = occurrences.getOrDefault(resolved, Set.of());
                    if (winners.size() == 1) {
                        target = Optional.of(winners.iterator().next());
                    }
                }
                if (target.isPresent()) {
                    var winner = target.orElseThrow();
                    targets.put(edge.id(), winner);
                    if (visited.add(winner)) {
                        predecessors.put(winner, new ResolvedBranch.Step(edge, target));
                        pending.addLast(winner);
                    }
                } else {
                    complete = false;
                }
            }
        }
        artifacts.remove(root);
        return new ResolvedBranch(rows, artifacts, complete, selections, targets, predecessors);
    }

    // Maven emits the children of an omitted occurrence at its selected occurrence in the same module.
    private Map<ArtifactVersion, Set<Node>> selectedOccurrences(ReferenceGraph graph, Path module) {
        var result = new HashMap<ArtifactVersion, Set<Node>>();
        var pending = new ArrayDeque<Node>();
        graph.roots().stream().filter(root -> root.pom().equals(module)).flatMap(root -> root.target().stream())
                .forEach(pending::addLast);
        while (!pending.isEmpty()) {
            var node = pending.removeFirst();
            if (result.computeIfAbsent(node.artifact(), ignored -> new HashSet<>()).add(node)) {
                graph.outgoing().getOrDefault(node, List.of()).stream()
                        .filter(edge -> evidence(module, edge.id()).state() == State.SELECTED)
                        .flatMap(edge -> edge.target().stream()).forEach(pending::addLast);
            }
        }
        return result;
    }
}
