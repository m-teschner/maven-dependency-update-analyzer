package de.mdua.graph;

import de.mdua.domain.AnalysisStatus;
import de.mdua.domain.ArtifactKey;
import de.mdua.domain.ArtifactVersion;
import de.mdua.graph.ReferenceGraph.Edge;
import de.mdua.graph.ReferenceGraph.Node;
import de.mdua.graph.ResolutionEvidence.Proof;
import de.mdua.graph.ResolutionEvidence.State;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Correlates only uniquely attributable Maven observations with the immutable reference graph. */
public final class EffectiveGraphCorrelator {
    public ResolutionAnalysis correlate(ReferenceGraph graph, Map<Path, EffectiveGraph> modules,
                                        BooleanSupplier cancelled) {
        var roots = graph.roots().stream().collect(Collectors.groupingBy(ReferenceGraph.Root::pom));
        var relocations = graph.relocations().stream().collect(Collectors.groupingBy(
                ReferenceGraph.Relocation::from, Collectors.mapping(ReferenceGraph.Relocation::to, Collectors.toList())));
        Map<Path, Map<Integer, ResolutionEvidence>> annotations = new HashMap<>();
        Map<Path, Set<Node>> reachable = new HashMap<>();
        for (var entry : roots.entrySet()) {
            if (cancelled.getAsBoolean()) {
                break;
            }
            reachable.put(entry.getKey(), reachable(graph, entry.getValue(), relocations, cancelled));
        }
        for (var entry : modules.entrySet()) {
            if (cancelled.getAsBoolean()) {
                break;
            }
            if (entry.getValue().status() == AnalysisStatus.COMPLETE) {
                Set<Node> nodes = reachable.getOrDefault(entry.getKey(), Set.of());
                annotations.put(entry.getKey(), annotate(graph, nodes, entry.getValue(), cancelled));
            }
        }
        return new ResolutionAnalysis(modules, annotations, reachable);
    }

    private static Set<Node> reachable(ReferenceGraph graph, List<ReferenceGraph.Root> roots,
                                       Map<Node, List<Node>> relocations, BooleanSupplier cancelled) {
        var queue = new ArrayDeque<Node>();
        var seen = new HashSet<Node>();
        roots.stream().flatMap(root -> root.target().stream()).filter(seen::add).forEach(queue::add);
        while (!queue.isEmpty() && !cancelled.getAsBoolean()) {
            Node node = queue.removeFirst();
            graph.outgoing().getOrDefault(node, List.of()).stream().flatMap(edge -> edge.target().stream())
                    .filter(seen::add).forEach(queue::addLast);
            relocations.getOrDefault(node, List.of()).stream().filter(seen::add).forEach(queue::addLast);
        }
        return seen;
    }

    private static Map<Integer, ResolutionEvidence> annotate(
            ReferenceGraph graph, Set<Node> nodes, EffectiveGraph module, BooleanSupplier cancelled) {
        var contexts = nodes.stream().collect(Collectors.groupingBy(Node::artifact, Collectors.counting()));
        var observations = new Observations(module);
        Map<Integer, ResolutionEvidence> result = new HashMap<>();
        for (Node node : nodes) {
            if (cancelled.getAsBoolean()) {
                break;
            }
            if (contexts.get(node.artifact()) != 1) {
                continue;
            }
            List<Edge> edges = graph.outgoing().getOrDefault(node, List.of());
            var counts = edges.stream().collect(Collectors.groupingBy(Signature::from, Collectors.counting()));
            for (Edge edge : edges) {
                var signature = Signature.from(edge);
                if (signature.inputVersion().isPresent() && counts.get(signature) == 1) {
                    result.put(edge.id(), observations.evidence(edge, signature));
                }
            }
        }
        return result;
    }

    private record Signature(ArtifactVersion parent, ArtifactKey dependency, Optional<String> inputVersion) {
        static Signature from(Edge edge) {
            return new Signature(edge.from().artifact(), edge.declaration().artifactKey(), edge.version().descriptorVersion());
        }
    }

    private static final class Observations {
        private final Path module;
        private final Map<Signature, List<EffectiveGraph.Occurrence>> links;
        private final Map<Signature, List<EffectiveGraph.Rejection>> rejections;
        private final Set<ArtifactVersion> selectedParents;
        private final Map<ArtifactKey, Set<String>> moduleVersions;

        Observations(EffectiveGraph graph) {
            module = graph.module();
            links = graph.dependencies().stream().filter(link -> link.parent().isPresent()).collect(Collectors.groupingBy(
                    link -> new Signature(link.parent().orElseThrow(), link.artifact().key(), Optional.of(link.declaredVersion()))));
            rejections = graph.rejections().stream().collect(Collectors.groupingBy(
                    rejection -> new Signature(rejection.parent(), rejection.dependency().key(),
                            Optional.of(rejection.dependency().version()))));
            selectedParents = graph.dependencies().stream().filter(link -> link.winner().isEmpty())
                    .map(EffectiveGraph.Occurrence::artifact).collect(Collectors.toUnmodifiableSet());
            moduleVersions = selectedParents.stream().collect(Collectors.groupingBy(
                    ArtifactVersion::key, Collectors.mapping(ArtifactVersion::version, Collectors.toSet())));
        }

        ResolutionEvidence evidence(Edge edge, Signature signature) {
            var candidates = links.getOrDefault(signature, List.of());
            if (!selectedParents.contains(signature.parent())) {
                return evidence(edge, State.NOT_IN_EFFECTIVE_GRAPH, Proof.ABSENT_PARENT);
            }
            var selected = candidates.stream().filter(link -> link.winner().isEmpty()).toList();
            if (!selected.isEmpty()) {
                return new ResolutionEvidence(module, edge.id(), State.SELECTED, Proof.MAVEN_NODE,
                        consistent(selected, EffectiveGraph.Occurrence::managedVersion),
                        consistent(selected, link -> Optional.of(link.artifact().version())),
                        consistent(selected, link -> Optional.of(link.scope())));
            }
            var coalesced = candidates.stream().filter(link -> link.winner().filter(link.artifact()::equals)
                    .isPresent()).toList();
            if (!coalesced.isEmpty()) {
                return new ResolutionEvidence(module, edge.id(), State.SELECTED, Proof.MAVEN_SAME_VERSION,
                        consistent(coalesced, EffectiveGraph.Occurrence::managedVersion),
                        consistent(coalesced, link -> Optional.of(link.artifact().version())), Optional.empty());
            }
            var rejected = rejections.getOrDefault(signature, List.of()).stream()
                    .filter(rejection -> rejection.declaredScope().equals(edge.declaration().scope())
                            && rejection.optional() == edge.declaration().optional())
                    .map(EffectiveGraph.Rejection::reason).collect(Collectors.toSet());
            if (!candidates.isEmpty() && rejected.isEmpty() && candidates.stream().allMatch(Observations::provedConflict)) {
                var winner = consistent(candidates, link -> link.winner().map(ArtifactVersion::version));
                if (winner.isPresent()) {
                    return new ResolutionEvidence(module, edge.id(), State.CONFLICT_OMITTED, Proof.MAVEN_WINNER,
                            consistent(candidates, EffectiveGraph.Occurrence::managedVersion), winner, Optional.empty());
                }
            }
            if (candidates.isEmpty() && rejected.size() == 1 && !rejected.contains(State.UNKNOWN)) {
                return evidence(edge, rejected.iterator().next(), Proof.MAVEN_SELECTOR);
            }
            return evidence(edge, State.UNKNOWN, Proof.NONE);
        }

        private ResolutionEvidence evidence(Edge edge, State state, Proof proof) {
            var versions = moduleVersions.getOrDefault(edge.declaration().artifactKey(), Set.of());
            var selectedVersion = versions.size() == 1 ? Optional.of(versions.iterator().next()) : Optional.<String>empty();
            return new ResolutionEvidence(module, edge.id(), state, proof, Optional.empty(), selectedVersion, Optional.empty());
        }

        private static boolean provedConflict(EffectiveGraph.Occurrence link) {
            return link.winner().filter(winner -> winner.key().equals(link.artifact().key())
                    && !winner.version().equals(link.artifact().version())).isPresent();
        }

        private static Optional<String> consistent(List<EffectiveGraph.Occurrence> candidates,
                                                   Function<EffectiveGraph.Occurrence, Optional<String>> value) {
            var first = value.apply(candidates.getFirst());
            return candidates.stream().allMatch(candidate -> value.apply(candidate).equals(first))
                    ? first : Optional.empty();
        }
    }
}
