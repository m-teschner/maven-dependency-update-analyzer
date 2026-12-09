package de.mdua.app;

import static org.junit.jupiter.api.Assertions.assertEquals;

import de.mdua.domain.ArtifactKey;
import de.mdua.domain.ArtifactVersion;
import de.mdua.graph.DependencyTreeGraph;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

class SelectedDependenciesTest {
    @Test
    void inventoriesEffectiveVersionsAndPathsAcrossModules() {
        var first = Path.of("pom.xml");
        var second = Path.of("child/pom.xml");
        var selected = SelectedDependencies.from(List.of(
                new DependencyTreeGraph.Module(first, List.of(
                        entry(-1, "direct", "2", false, null, null),
                        entry(0, "library", "4", false, "1", null),
                        entry(0, "library", "3", true, null, "4"),
                        entry(-1, "other", "2", false, null, null),
                        new DependencyTreeGraph.Entry(3, entry(3, "library", "4", true, null, null).artifact(),
                                "test", Optional.empty(), true, Optional.empty(), true))),
                new DependencyTreeGraph.Module(second, List.of(
                        entry(-1, "library", "5", false, null, null),
                        entry(-1, "library", "4", false, null, null)))));
        var direct = new SelectedDependencies.Coordinate("test", "direct", "2");
        var other = new SelectedDependencies.Coordinate("test", "other", "2");
        var library4 = new SelectedDependencies.Coordinate("test", "library", "4");
        var library5 = new SelectedDependencies.Coordinate("test", "library", "5");
        assertEquals(Set.of(direct, other, library4, library5), selected.keySet());
        var uses = selected.get(library4);
        assertEquals(List.of(first, first, second), uses.stream().map(SelectedDependencies.Use::module).toList());
        assertEquals(List.of(false, false, true), uses.stream().map(SelectedDependencies.Use::direct).toList());
        assertEquals(List.of("test:direct:jar:2", "test:library:jar:4"),
                uses.getFirst().path().stream().map(ArtifactVersion::toString).toList());
        assertEquals("test", uses.getFirst().scope());
        assertEquals("other", uses.get(1).parent().artifact().key().artifactId());
    }

    private static DependencyTreeGraph.Entry entry(int parent, String artifact, String version,
            boolean omitted, String managedFrom, String winner) {
        return new DependencyTreeGraph.Entry(parent,
                new ArtifactVersion(new ArtifactKey("test", artifact, "jar", Optional.empty()), version),
                "test", Optional.ofNullable(managedFrom), omitted, Optional.ofNullable(winner));
    }
}
