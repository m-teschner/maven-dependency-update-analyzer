package de.mdua.graph;

import de.mdua.domain.ArtifactVersion;
import de.mdua.graph.ReferenceGraph.Edge;
import de.mdua.graph.ReferenceGraph.Node;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/** Edges observed in the branch, with Maven's chosen occurrences for conflicts and duplicates. */
public record ResolvedBranch(List<Edge> rows, Set<ArtifactVersion> artifacts, boolean complete,
                             Map<Integer, ArtifactVersion> selected, Map<Integer, Node> targets,
                             Map<Node, Step> predecessors) {
    public ResolvedBranch {
        rows = List.copyOf(rows);
        artifacts = Set.copyOf(artifacts);
        selected = Map.copyOf(selected);
        targets = Map.copyOf(targets);
        predecessors = Map.copyOf(predecessors);
    }

    public Set<Node> affectedAncestors(Predicate<ArtifactVersion> affected) {
        Map<Node, List<Node>> parents = new HashMap<>();
        var pending = new ArrayDeque<Node>();
        var ancestors = new HashSet<Node>();
        for (var edge : rows) {
            var target = targets.get(edge.id());
            if (target != null) {
                parents.computeIfAbsent(target, unused -> new ArrayList<>()).add(edge.from());
            }
            var artifact = selected.get(edge.id());
            if (artifact != null && affected.test(artifact) && ancestors.add(edge.from())) {
                pending.addLast(edge.from());
            }
        }
        while (!pending.isEmpty()) {
            for (var parent : parents.getOrDefault(pending.removeFirst(), List.of())) {
                if (ancestors.add(parent)) {
                    pending.addLast(parent);
                }
            }
        }
        return Set.copyOf(ancestors);
    }

    public List<Step> pathThroughWinner(Edge edge) {
        var path = new ArrayList<Step>();
        var step = new Step(edge, Optional.ofNullable(targets.get(edge.id())));
        boolean redirected = false;
        while (step != null) {
            path.add(step);
            redirected |= step.redirected();
            step = predecessors.get(step.edge().from());
        }
        return redirected ? List.copyOf(path.reversed()) : List.of();
    }

    public record Step(Edge edge, Optional<Node> target) {
        public boolean redirected() {
            return target.isPresent() && !target.equals(edge.target());
        }
    }
}
