package de.mdua.graph;

import de.mdua.graph.ReferenceGraph.Edge;
import de.mdua.graph.ReferenceGraph.Hop;
import de.mdua.graph.ReferenceGraph.Node;
import de.mdua.graph.ReferenceGraph.Root;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** A paged reverse DFS. Its memory is proportional to the current path, including in cyclic graphs. */
public final class ReferencePaths {
    private static final int PAGE_VISIT_LIMIT = 2_000;
    private final ReferenceGraph graph;
    private final Edge edge;
    private final Optional<java.nio.file.Path> module;
    private final ArrayDeque<Frame> stack = new ArrayDeque<>();
    private final ArrayDeque<Hop> path = new ArrayDeque<>();
    private final Set<Node> onPath = new HashSet<>();

    public ReferencePaths(ReferenceGraph graph, Edge edge) {
        this(graph, edge, Optional.empty());
    }

    public ReferencePaths(ReferenceGraph graph, Edge edge, Optional<java.nio.file.Path> module) {
        this.graph = graph;
        this.edge = edge;
        this.module = module;
        push(edge.from());
    }

    public Page next(int count) {
        if (count < 1) {
            throw new IllegalArgumentException("count must be positive");
        }
        List<Path> paths = new ArrayList<>();
        for (int visited = 0; visited < PAGE_VISIT_LIMIT && !stack.isEmpty() && paths.size() < count; visited++) {
            Frame frame = stack.getLast();
            if (frame.roots().hasNext()) {
                paths.add(new Path(frame.roots().next(), List.copyOf(path.reversed()), edge));
            } else if (frame.incoming().hasNext()) {
                Hop hop = frame.incoming().next();
                if (!onPath.contains(hop.from())) {
                    path.addLast(hop);
                    push(hop.from());
                }
            } else {
                onPath.remove(stack.removeLast().node());
                if (!path.isEmpty()) {
                    path.removeLast();
                }
            }
        }
        return new Page(List.copyOf(paths), !stack.isEmpty());
    }

    private void push(Node node) {
        onPath.add(node);
        var roots = graph.rootsByNode().getOrDefault(node, List.of());
        stack.addLast(new Frame(node, module.isEmpty() ? roots.iterator()
                : roots.stream().filter(root -> module.orElseThrow().equals(root.pom())).iterator(),
                graph.incoming().getOrDefault(node, List.of()).iterator()));
    }

    public record Path(Root root, List<Hop> hops, Edge reference) {
    }

    public record Page(List<Path> paths, boolean hasMore) {
    }

    private record Frame(Node node, Iterator<Root> roots, Iterator<Hop> incoming) {
    }
}
