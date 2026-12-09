package de.mdua.graph;

import de.mdua.domain.AnalysisStatus;
import de.mdua.domain.ArtifactVersion;
import de.mdua.domain.DependencyDeclaration;
import de.mdua.graph.ReferenceGraph.Edge;
import de.mdua.graph.ReferenceGraph.Hop;
import de.mdua.graph.ReferenceGraph.Issue;
import de.mdua.graph.ReferenceGraph.IssueCode;
import de.mdua.graph.ReferenceGraph.Node;
import de.mdua.graph.ReferenceGraph.Relocation;
import de.mdua.graph.ReferenceGraph.Root;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import java.util.stream.Collectors;

public final class ReferenceGraphBuilder {
    private final int nodeLimit;

    public ReferenceGraphBuilder(int nodeLimit) {
        if (nodeLimit < 1) {
            throw new IllegalArgumentException("nodeLimit must be positive");
        }
        this.nodeLimit = nodeLimit;
    }

    public ReferenceGraph build(List<DescriptorProvider.Input> inputs, BooleanSupplier cancelled) {
        return build(inputs, cancelled, ignored -> {});
    }

    public ReferenceGraph build(List<DescriptorProvider.Input> inputs, BooleanSupplier cancelled, IntConsumer progress) {
        var traversal = new Traversal(nodeLimit, progress);
        int group = 0;
        for (var input : inputs) {
            if (cancelled.getAsBoolean()) {
                break;
            }
            if (input.projects().stream().noneMatch(project -> !project.dependencies().isEmpty())) {
                continue;
            }
            int groupId = group++;
            var opened = input.provider().open();
            if (opened.isEmpty()) {
                for (var project : input.projects()) {
                    for (var declaration : project.dependencies()) {
                        traversal.roots.add(new Root(project.path(), declaration, Optional.empty()));
                        traversal.issue(IssueCode.CONTEXT_UNAVAILABLE, declaration, Optional.of(project.path()));
                    }
                }
                continue;
            }
            try (var provider = opened.orElseThrow()) {
                var queue = new ArrayDeque<Node>();
                for (var project : input.projects()) {
                    int context = provider.contextOf(project.path());
                    for (var declaration : project.dependencies()) {
                        var target = traversal.target(declaration, groupId, context, Optional.of(project.path()));
                        target.ifPresent(node -> traversal.enqueue(node, queue));
                        traversal.roots.add(new Root(project.path(), declaration, target));
                    }
                }
                traversal.expand(provider, queue, cancelled);
            }
        }
        return traversal.result(cancelled.getAsBoolean());
    }

    private static final class Traversal {
        private final int nodeLimit;
        private final IntConsumer progress;
        private int expanded;
        private final List<Root> roots = new ArrayList<>();
        private final List<Edge> edges = new ArrayList<>();
        private final List<Relocation> relocations = new ArrayList<>();
        private final LinkedHashSet<Issue> issues = new LinkedHashSet<>();
        private final Set<Node> discovered = new HashSet<>();
        private final Map<Node, List<Hop>> incoming = new LinkedHashMap<>();

        Traversal(int nodeLimit, IntConsumer progress) {
            this.nodeLimit = nodeLimit;
            this.progress = progress;
        }

        void expand(DescriptorProvider provider, ArrayDeque<Node> queue, BooleanSupplier cancelled) {
            while (!queue.isEmpty() && !cancelled.getAsBoolean()) {
                Node node = queue.removeFirst();
                if (expanded >= nodeLimit) {
                    issues.add(new Issue(IssueCode.NODE_LIMIT, node.artifact().key(), Optional.of(node.artifact().version()),
                            Optional.empty(), queue.size() + 1));
                    break;
                }
                expanded++;
                var descriptor = provider.load(node.artifact(), node.context());
                for (var problem : descriptor.problems()) {
                    issues.add(new Issue(problem, node.artifact().key(), Optional.of(node.artifact().version()),
                            descriptor.pom(), 0));
                }
                for (var declaration : descriptor.dependencies()) {
                    var target = target(declaration, node.group(), descriptor.childContext(), descriptor.pom());
                    var edge = new Edge(edges.size(), node, declaration, ReferenceVersion.of(declaration),
                            target, descriptor.pom());
                    edges.add(edge);
                    target.ifPresent(child -> {
                        link(node, child, Optional.of(edge));
                        enqueue(child, queue);
                    });
                }
                descriptor.relocation().ifPresent(artifact -> {
                    Node child = new Node(artifact, node.group(), descriptor.childContext());
                    relocations.add(new Relocation(node, child));
                    link(node, child, Optional.empty());
                    enqueue(child, queue);
                });
                progress.accept(expanded);
            }
        }

        void enqueue(Node node, ArrayDeque<Node> queue) {
            if (discovered.add(node)) {
                queue.addLast(node);
            }
        }

        Optional<Node> target(DependencyDeclaration declaration, int group, int context, Optional<Path> pom) {
            if ("system".equals(declaration.scope())) {
                issue(IssueCode.SYSTEM_NOT_EXPANDED, declaration, pom);
                return Optional.empty();
            }
            var version = ReferenceVersion.of(declaration);
            if (version.kind() != ReferenceVersion.Kind.EXACT) {
                issue(version.kind() == ReferenceVersion.Kind.RANGE
                        ? IssueCode.RANGE_NOT_EXPANDED : IssueCode.UNKNOWN_VERSION, declaration, pom);
                return Optional.empty();
            }
            return Optional.of(new Node(
                    new ArtifactVersion(declaration.artifactKey(), version.descriptorVersion().orElseThrow()),
                    group, context));
        }

        void issue(IssueCode code, DependencyDeclaration declaration, Optional<Path> pom) {
            issues.add(new Issue(code, declaration.artifactKey(), ReferenceVersion.of(declaration).descriptorVersion(),
                    declaration.declarationSource().map(source -> source.path()).or(() -> pom), 0));
        }

        void link(Node from, Node to, Optional<Edge> reference) {
            incoming.computeIfAbsent(to, unused -> new ArrayList<>()).add(new Hop(from, to, reference));
        }

        ReferenceGraph result(boolean cancelled) {
            var rootsByNode = roots.stream().filter(root -> root.target().isPresent()).collect(Collectors.groupingBy(
                    root -> root.target().orElseThrow(), Collectors.toUnmodifiableList()));
            var outgoing = edges.stream().collect(Collectors.groupingBy(Edge::from, Collectors.toList()));
            var status = cancelled ? AnalysisStatus.CANCELLED
                    : issues.isEmpty() ? AnalysisStatus.COMPLETE : AnalysisStatus.PARTIAL;
            return new ReferenceGraph(status, roots, new ReverseReferenceIndex(edges), relocations,
                    List.copyOf(issues), outgoing, incoming, rootsByNode);
        }
    }
}
