package de.mdua.graph;

import de.mdua.domain.AnalysisStatus;
import de.mdua.domain.ArtifactKey;
import de.mdua.domain.ArtifactVersion;
import de.mdua.domain.DependencyDeclaration;
import de.mdua.graph.ReferenceGraph.Edge;
import de.mdua.graph.ReferenceGraph.Hop;
import de.mdua.graph.ReferenceGraph.Node;
import de.mdua.graph.ReferenceGraph.Root;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/** Preserves each occurrence independently so Maven's paths cannot be combined across branches or modules. */
public final class DependencyTreeGraph {
    private DependencyTreeGraph() {
    }

    public static Result build(List<Module> modules, boolean incomplete, boolean cancelled) {
        List<Root> roots = new ArrayList<>();
        List<Edge> edges = new ArrayList<>();
        Map<Node, List<Edge>> outgoing = new HashMap<>();
        Map<Node, List<Hop>> incoming = new HashMap<>();
        Map<Path, Set<Node>> reachable = new HashMap<>();
        Map<Path, Map<Integer, ResolutionEvidence>> annotations = new HashMap<>();
        Map<ArtifactKey, Set<String>> observed = new HashMap<>();
        for (int moduleIndex = 0; moduleIndex < modules.size(); moduleIndex++) {
            var module = modules.get(moduleIndex);
            List<Node> occurrences = new ArrayList<>();
            Set<Node> reached = new HashSet<>();
            Map<Integer, ResolutionEvidence> evidence = new HashMap<>();
            for (var entry : module.entries()) {
                var artifact = entry.artifact();
                var key = artifact.key();
                var versions = observed.computeIfAbsent(key, unused -> new HashSet<>());
                versions.add(artifact.version());
                entry.versionBeforeManagement().ifPresent(versions::add);
                entry.conflictWinner().ifPresent(versions::add);
                var node = new Node(artifact, moduleIndex, occurrences.size());
                occurrences.add(node);
                reached.add(node);
                var declaration = entry.declaration();
                if (entry.parent() < 0) {
                    roots.add(new Root(module.pom(), declaration, Optional.of(node)));
                    continue;
                }
                var parent = occurrences.get(entry.parent());
                var version = new ReferenceVersion(Optional.empty(), Optional.empty(), ReferenceVersion.Kind.MAVEN_TREE,
                        entry.versionBeforeManagement().or(() -> Optional.of(artifact.version())));
                var edge = new Edge(edges.size(), parent, declaration, version, Optional.of(node), Optional.empty());
                edges.add(edge);
                outgoing.computeIfAbsent(parent, unused -> new ArrayList<>()).add(edge);
                incoming.put(node, List.of(new Hop(parent, node, Optional.of(edge))));
                var state = entry.conflictWinner().isPresent() ? ResolutionEvidence.State.CONFLICT_OMITTED
                        : entry.duplicate() ? ResolutionEvidence.State.DUPLICATE_OMITTED
                        : entry.omitted() ? ResolutionEvidence.State.NOT_IN_EFFECTIVE_GRAPH
                        : ResolutionEvidence.State.SELECTED;
                var selectedVersion = entry.conflictWinner().or(() -> !entry.omitted() || entry.duplicate()
                        ? Optional.of(artifact.version()) : Optional.empty());
                evidence.put(edge.id(), new ResolutionEvidence(module.pom(), edge.id(), state,
                        ResolutionEvidence.Proof.MAVEN_TREE,
                        entry.versionBeforeManagement().map(unused -> artifact.version()),
                        selectedVersion,
                        Optional.of(entry.scope())));
            }
            annotations.put(module.pom(), evidence);
            reachable.put(module.pom(), reached);
        }
        var status = cancelled ? AnalysisStatus.CANCELLED : incomplete ? AnalysisStatus.PARTIAL : AnalysisStatus.COMPLETE;
        var rootsByNode = roots.stream().collect(Collectors.groupingBy(root -> root.target().orElseThrow()));
        return new Result(new ReferenceGraph(status, roots, new ReverseReferenceIndex(edges), List.of(), List.of(),
                outgoing, incoming, rootsByNode), new ResolutionAnalysis(Map.of(), annotations, reachable),
                observed.entrySet().stream().collect(Collectors.toUnmodifiableMap(
                        Map.Entry::getKey, entry -> Set.copyOf(entry.getValue()))));
    }

    public record Module(Path pom, List<Entry> entries) {
        public Module {
            entries = List.copyOf(entries);
        }
    }

    public record Entry(int parent, ArtifactVersion artifact, String scope, Optional<String> versionBeforeManagement,
                        boolean omitted, Optional<String> conflictWinner, boolean duplicate) {
        public Entry(int parent, ArtifactVersion artifact, String scope, Optional<String> versionBeforeManagement,
                     boolean omitted, Optional<String> conflictWinner) {
            this(parent, artifact, scope, versionBeforeManagement, omitted, conflictWinner, false);
        }

        public DependencyDeclaration declaration() {
            var key = artifact.key();
            return new DependencyDeclaration(key.groupId(), key.artifactId(), key.type(),
                        key.classifier(), artifact.version(), Optional.empty(), scope, false,
                        Optional.empty(), Optional.empty(), Optional.empty(),
                        versionBeforeManagement.isPresent(), List.of());
        }
    }

    public record Result(ReferenceGraph graph, ResolutionAnalysis resolution,
                         Map<ArtifactKey, Set<String>> observedVersions) {
    }
}
