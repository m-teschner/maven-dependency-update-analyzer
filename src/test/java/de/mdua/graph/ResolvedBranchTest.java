package de.mdua.graph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mdua.domain.ArtifactKey;
import de.mdua.domain.ArtifactVersion;
import de.mdua.graph.DependencyTreeGraph.Entry;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ResolvedBranchTest {
    private static final Path MODULE = Path.of("app", "pom.xml");
    private static final ArtifactVersion ROOT = artifact("root", "1");
    private static final ArtifactVersion LOSER = artifact("shared", "1");
    private static final ArtifactVersion WINNER = artifact("shared", "2");
    private static final ArtifactVersion CVE = artifact("vulnerable", "1");

    @Test
    void followsMavenWinnersAndDuplicatesAndPreservesTheEvidence() {
        var sibling = artifact("sibling", "1");
        var duplicate = artifact("duplicate", "1");
        var tree = tree(List.of(selected(-1, ROOT), selected(-1, WINNER), selected(-1, duplicate),
                selected(-1, sibling), conflict(0), new Entry(1, duplicate, "compile", Optional.empty(), true,
                        Optional.empty(), true), selected(2, CVE), selected(3, artifact("unrelated", "1"))));
        var branch = tree.resolution().branch(tree.graph(), MODULE, ROOT);
        assertTrue(branch.complete());
        assertEquals(Set.of(WINNER, duplicate, CVE), branch.artifacts());
        var rows = branch.rows();
        assertEquals(List.of(LOSER, duplicate, CVE),
                rows.stream().map(edge -> edge.target().orElseThrow().artifact()).toList());
        assertEquals(List.of(true, true, false), branch.pathThroughWinner(rows.getLast()).stream()
                .map(ResolvedBranch.Step::redirected).toList());
        assertEquals(WINNER, branch.targets().get(rows.getFirst().id()).artifact());
        assertEquals(Set.of(ROOT, WINNER, duplicate), branch.affectedAncestors(CVE::equals).stream()
                .map(ReferenceGraph.Node::artifact).collect(java.util.stream.Collectors.toSet()));
    }

    @Test
    void retainsTheKnownVersionWhenTheWinningOccurrenceIsAmbiguous() {
        var tree = tree(List.of(selected(-1, ROOT), selected(-1, WINNER), selected(-1, WINNER), conflict(0),
                selected(1, CVE)));
        var branch = tree.resolution().branch(tree.graph(), MODULE, ROOT);
        assertFalse(branch.complete());
        assertEquals(Set.of(WINNER), branch.artifacts());
        assertEquals(1, branch.rows().size());
        assertTrue(branch.pathThroughWinner(branch.rows().getFirst()).isEmpty());
    }

    private static DependencyTreeGraph.Result tree(List<Entry> entries) {
        var otherModule = new DependencyTreeGraph.Module(Path.of("other", "pom.xml"), List.of(selected(-1, WINNER)));
        return DependencyTreeGraph.build(List.of(new DependencyTreeGraph.Module(MODULE, entries), otherModule),
                false, false);
    }

    private static Entry selected(int parent, ArtifactVersion artifact) {
        return new Entry(parent, artifact, "compile", Optional.empty(), false, Optional.empty());
    }

    private static Entry conflict(int parent) {
        return new Entry(parent, LOSER, "compile", Optional.empty(), true, Optional.of(WINNER.version()));
    }

    private static ArtifactVersion artifact(String name, String version) {
        return new ArtifactVersion(new ArtifactKey("fixture", name, "jar", Optional.empty()), version);
    }
}
