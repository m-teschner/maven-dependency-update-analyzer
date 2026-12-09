package de.mdua.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mdua.domain.AnalysisIssue;
import de.mdua.domain.ArtifactKey;
import de.mdua.domain.ArtifactVersion;
import de.mdua.graph.DependencyTreeGraph.Entry;
import de.mdua.graph.DependencyTreeGraph.Module;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class VersionResolutionComparisonTest {
    private static final Path ROOT = Path.of("work").toAbsolutePath();
    private static final ArtifactKey DIRECT = key("direct");
    private static final ArtifactKey CHILD = key("transitive");

    @Test
    void showsChangesInSelectedTransitivesForTheirOwnModule() {
        var old = new Module(ROOT.resolve("child/pom.xml"),
                List.of(entry(-1, DIRECT, "2", false), entry(0, CHILD, "3", false), entry(0, CHILD, "1", true)));
        var next = new Module(old.pom(), List.of(entry(-1, DIRECT, "1", false), entry(0, CHILD, "2", false)));
        var difference = VersionResolutionComparison.compare(ROOT, tree(old), tree(next));
        assertTrue(difference.confirmed());
        assertEquals(1, difference.changes().size());
        var change = difference.changes().getFirst();
        assertEquals(Path.of("child/pom.xml"), change.pom());
        assertEquals(CHILD, change.library());
        assertEquals(List.of("3"), change.before());
        assertEquals(List.of("2"), change.after());
    }

    @Test
    void reportsUnconfirmedWhenMavenCannotProduceComparatorInput() {
        var module = new Module(ROOT.resolve("pom.xml"), List.of(entry(-1, DIRECT, "2", false)));
        var failure = new MavenTreeCommand.Result(List.of(), Optional.of(
                new AnalysisIssue(AnalysisIssue.Code.MAVEN_TREE_FAILED, module.pom())));
        assertFalse(VersionResolutionComparison.compare(ROOT, tree(module), failure).confirmed());
    }

    private static MavenTreeCommand.Result tree(Module module) {
        return new MavenTreeCommand.Result(List.of(module), Optional.empty());
    }

    private static Entry entry(int parent, ArtifactKey key, String version, boolean omitted) {
        return new Entry(parent, new ArtifactVersion(key, version), "compile", Optional.empty(), omitted, Optional.empty());
    }

    private static ArtifactKey key(String artifact) {
        return new ArtifactKey("fixture", artifact, "jar", Optional.empty());
    }
}
