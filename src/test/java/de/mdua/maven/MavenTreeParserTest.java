package de.mdua.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mdua.domain.ArtifactVersion;
import de.mdua.graph.DependencyTreeGraph;
import de.mdua.graph.ReferenceGraph;
import de.mdua.graph.ReferencePaths;
import de.mdua.graph.ResolutionEvidence;
import java.io.StringReader;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class MavenTreeParserTest {
    @Test
    void startsANewTreeForEachReactorHeader() throws Exception {
        var root = Path.of("pom.xml");
        var child = Path.of("child/pom.xml");
        var projects = Map.of("fixture:root:1", root, "fixture:child:1", child);
        var parsed = MavenTreeParser.readModules(new StringReader("""
                fixture:root:pom:1

                fixture:child:jar:1
                \\- fixture:b:jar:1:compile
                   \\- fixture:a:jar:2:compile
                """), projects);
        assertEquals(List.of(root, child), parsed.stream().map(DependencyTreeGraph.Module::pom).toList());
        assertTrue(parsed.getFirst().entries().isEmpty());
        assertEquals(List.of(-1, 0), parsed.getLast().entries().stream().map(DependencyTreeGraph.Entry::parent).toList());
        assertThrows(java.io.IOException.class, () -> MavenTreeParser.readModules(
                new StringReader("fixture:root:pom:1\nfixture:root:pom:1\n"), projects));
    }

    @Test
    void retainsVerboseConflictsManagementClassifiersAndModulePaths() throws Exception {
        String tree = """
                fixture:app:jar:1
                +- fixture:a:jar:tests:2:compile
                +- fixture:b:jar:1:compile
                |  \\- (fixture:a:jar:tests:1:compile - omitted for conflict with 2)
                \\- fixture:c:jar:1:compile
                   \\- (fixture:a:jar:tests:2:compile - version managed from 3; omitted for duplicate)
                """;
        var first = Path.of("first/pom.xml");
        var second = Path.of("second/pom.xml");
        var entries = MavenTreeParser.readModules(new StringReader(tree), Map.of("fixture:app:1", first))
                .getFirst().entries();
        assertFalse(entries.get(2).duplicate());
        assertTrue(entries.getLast().duplicate());
        var result = DependencyTreeGraph.build(List.of(new DependencyTreeGraph.Module(first, entries),
                new DependencyTreeGraph.Module(second, entries)), false, false);
        var graph = result.graph();
        var references = graph.index().references(entries.getFirst().artifact().key());
        assertEquals(List.of("1", "3", "1", "3"),
                references.stream().map(edge -> edge.version().treeVersion().orElseThrow()).toList());
        assertTrue(references.stream().allMatch(edge -> edge.version().descriptorVersion().isEmpty()));
        var conflict = references.getFirst();
        assertEquals(ResolutionEvidence.State.CONFLICT_OMITTED, result.resolution().evidence(first, conflict.id()).state());
        assertEquals("2", result.resolution().evidence(first, conflict.id()).selectedVersion().orElseThrow());
        var duplicate = result.resolution().evidence(first, references.get(1).id());
        assertEquals(ResolutionEvidence.State.DUPLICATE_OMITTED, duplicate.state());
        assertEquals("2", duplicate.projectManagedVersion().orElseThrow());
        assertEquals("2", duplicate.selectedVersion().orElseThrow());
        var paths = new ReferencePaths(graph, conflict).next(5).paths();
        assertEquals(List.of(first), paths.stream().map(path -> path.root().pom()).toList());
        assertFalse(result.resolution().reaches(second, conflict));
        assertEquals(2, graph.index().exact(entries.getFirst().artifact().key(), "3").size());
    }

    @Test
    void followsOnlyTheSelectedVersionAndModuleSubtree() throws Exception {
        var first = Path.of("first/pom.xml");
        var second = Path.of("second/pom.xml");
        var modules = MavenTreeParser.readModules(new StringReader("""
                fixture:first:jar:1
                +- fixture:a:jar:2:compile
                |  \\- fixture:b:jar:1:compile
                |     \\- fixture:c:jar:3:compile
                \\- fixture:d:jar:1:compile
                   \\- fixture:e:jar:1:compile

                fixture:second:jar:1
                \\- fixture:a:jar:2:compile
                   \\- fixture:f:jar:1:compile
                """), Map.of("fixture:first:1", first, "fixture:second:1", second));
        var graph = DependencyTreeGraph.build(modules, false, false).graph();
        var selected = modules.getFirst().entries().getFirst().artifact();

        assertEquals(List.of("b", "c"), dependencyNames(graph, first, selected));
        assertEquals(List.of("f"), dependencyNames(graph, second, selected));
        assertTrue(graph.dependenciesOf(first, new ArtifactVersion(selected.key(), "1")).isEmpty());
    }

    private static List<String> dependencyNames(ReferenceGraph graph, Path module, ArtifactVersion selected) {
        return graph.dependenciesOf(module, selected).stream().map(edge -> edge.declaration().artifactId()).toList();
    }

    @Test
    void rejectsWrongProjectAndBrokenIndentation() {
        var projects = Map.of("fixture:app:1", Path.of("pom.xml"));
        assertThrows(java.io.IOException.class, () -> MavenTreeParser.readModules(
                new StringReader("fixture:other:jar:1\n"), projects));
        assertThrows(java.io.IOException.class, () -> MavenTreeParser.readModules(
                new StringReader("fixture:app:jar:1\n   +- fixture:a:jar:1:compile\n"), projects));
    }
}
