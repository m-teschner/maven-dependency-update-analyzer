package de.mdua.graph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mdua.domain.AnalysisStatus;
import de.mdua.domain.ArtifactVersion;
import de.mdua.domain.DependencyDeclaration;
import de.mdua.domain.ModelStatus;
import de.mdua.domain.ProjectPom;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class ReferenceGraphBuilderTest {
    @Test
    void preservesTheIncomingEdgeAndReportsTheRemainingQueueAtTheLimit() {
        var calls = new AtomicInteger();
        var graph = new ReferenceGraphBuilder(1).build(List.of(input(calls)), () -> false);

        assertEquals(1, calls.get());
        assertEquals(AnalysisStatus.PARTIAL, graph.status());
        assertEquals(1, graph.index().exact(declaration("child").artifactKey(), "1").size());
        assertTrue(graph.issues().stream().anyMatch(issue ->
                issue.code() == ReferenceGraph.IssueCode.NODE_LIMIT && issue.pending() == 1));
    }

    @Test
    void doesNotPublishCompleteWhenCancelledBetweenDescriptorLoads() {
        var calls = new AtomicInteger();
        var graph = new ReferenceGraphBuilder(100).build(List.of(input(calls)), () -> calls.get() > 0);

        assertEquals(1, calls.get());
        assertEquals(AnalysisStatus.CANCELLED, graph.status());
        assertEquals(1, graph.index().references(declaration("child").artifactKey()).size());
    }

    @Test
    void stopsALargeQueueAtTheReportedProgress() {
        var calls = new AtomicInteger();
        var progress = new AtomicInteger();
        var children = IntStream.range(0, 1_200).mapToObj(index -> declaration("child-" + index)).toList();

        var graph = new ReferenceGraphBuilder(2_000).build(
                List.of(input(calls, children)), () -> progress.get() >= 250, progress::set);

        assertEquals(250, calls.get());
        assertEquals(AnalysisStatus.CANCELLED, graph.status());
        assertEquals(1, graph.index().references(children.getLast().artifactKey()).size());
    }

    private static DescriptorProvider.Input input(AtomicInteger calls) {
        return input(calls, List.of(declaration("child")));
    }

    private static DescriptorProvider.Input input(AtomicInteger calls, List<DependencyDeclaration> children) {
        var project = new ProjectPom(Path.of("pom.xml").toAbsolutePath(), Optional.empty(), Optional.empty(),
                List.of(), ModelStatus.RESOLVED, List.of(declaration("root")), List.of());
        return new DescriptorProvider.Input(List.of(project), () -> Optional.of(new DescriptorProvider() {
            @Override
            public int contextOf(Path pom) {
                return 0;
            }

            @Override
            public Descriptor load(ArtifactVersion artifact, int context) {
                calls.incrementAndGet();
                return new Descriptor(context, Optional.empty(),
                        artifact.key().artifactId().equals("root") ? children : List.of(),
                        Optional.empty(), List.of());
            }

            @Override
            public void close() {
            }
        }));
    }

    private static DependencyDeclaration declaration(String id) {
        return new DependencyDeclaration("fixture", id, "jar", Optional.empty(), "1", Optional.of("1"),
                "compile", false, Optional.empty(), Optional.empty(), Optional.empty(), false, List.of());
    }
}
