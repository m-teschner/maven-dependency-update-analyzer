package de.mdua.versions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class VersionSelectionPolicyTest {
    private static final Set<ReleaseType> ALL = EnumSet.allOf(ReleaseType.class);
    private final VersionSelectionPolicy policy = new VersionSelectionPolicy();

    @Test
    void keepsOnlyThreePredecessorsAndEveryNewerVersionInMavenOrder() {
        var catalog = catalog(RepositoryResultStatus.COMPLETE,
                "10", "1", "3", "2", "8", "7", "6", "5", "4", "9");

        var rows = policy.prepare("5", catalog).visibleVersions(ALL);

        assertEquals(List.of("2", "3", "4", "5", "6", "7", "8", "9", "10"), values(rows));
        assertEquals(VersionSelectionPolicy.Relation.CURRENT, rows.get(3).relation());
        assertEquals(VersionSelectionPolicy.Relation.NEWER, rows.getLast().relation());
    }

    @Test
    void keepsMissingCurrentAndNeverInventsPredecessors() {
        var catalog = catalog(RepositoryResultStatus.COMPLETE, "1", "2", "3", "7");
        for (int predecessors = 0; predecessors < 4; predecessors++) {
            var rows = policy.prepare((predecessors + 1) + "-RC1", catalog).visibleVersions(ALL);
            assertEquals(predecessors, rows.stream()
                    .filter(row -> row.relation() == VersionSelectionPolicy.Relation.PREVIOUS).count());
            assertTrue(rows.get(predecessors).currentMissing());
        }
        var rows = policy.prepare("2.0", catalog).visibleVersions(ALL);
        assertTrue(rows.stream().anyMatch(row -> row.version().version().equals("2.0") && row.currentMissing()));
        assertFalse(values(rows).contains("2")); // Maven-equivalent spelling is neither newer nor older.
    }

    @Test
    void filtersBeforeTakingPredecessorsAndAlwaysKeepsCurrent() {
        var catalog = catalog(RepositoryResultStatus.COMPLETE,
                "1.0", "1.1", "1.2", "2.0-alpha1", "2.0-RC1", "2.0-SNAPSHOT", "2.0", "2.1-SNAPSHOT");
        var selection = policy.prepare("2.0-SNAPSHOT", catalog);

        assertEquals(List.of("1.0", "1.1", "1.2", "2.0-SNAPSHOT", "2.0"),
                values(selection.visibleVersions(Set.of(ReleaseType.STABLE))));
        assertEquals(List.of("2.0-alpha1", "2.0-RC1", "2.0-SNAPSHOT"),
                values(selection.visibleVersions(Set.of(ReleaseType.PRE_RELEASE))));
        assertEquals(List.of("2.0-SNAPSHOT", "2.1-SNAPSHOT"),
                values(selection.visibleVersions(Set.of(ReleaseType.SNAPSHOT))));
    }

    @Test
    void showsTheSelectedVersionAndOnlyNewerVersionsOfEnabledReleaseTypes() {
        var selection = policy.observed("2", Set.of("1", "2-RC1", "2", "3-RC1", "3", "4-SNAPSHOT", "10"));

        assertEquals(List.of("2", "3-RC1", "3", "4-SNAPSHOT", "10"),
                values(selection.visibleNewerVersions(ALL)));
        assertEquals(List.of("2", "3", "10"), values(selection.visibleNewerVersions(Set.of(ReleaseType.STABLE))));
        assertEquals(List.of("2", "3-RC1"), values(selection.visibleNewerVersions(Set.of(ReleaseType.PRE_RELEASE))));
        assertEquals(List.of("2", "4-SNAPSHOT"), values(selection.visibleNewerVersions(Set.of(ReleaseType.SNAPSHOT))));
        assertEquals(List.of("2"), values(selection.visibleNewerVersions(Set.of())));
        assertEquals(List.of("[1,2)"), values(policy.observed("[1,2)", Set.of("1", "2")).visibleNewerVersions(ALL)));
    }

    @Test
    void leavesRangesAndUnresolvedExpressionsUndetermined() {
        var catalog = catalog(RepositoryResultStatus.COMPLETE, "1", "2");
        for (String current : List.of("[1,2)", "${revision}", "LATEST", "RELEASE")) {
            var selection = policy.prepare(current, catalog);
            assertEquals(VersionSelectionPolicy.UpdateStatus.UNDETERMINED, selection.updateStatus());
            var rows = selection.visibleVersions(ALL);
            assertEquals(List.of(current, "1", "2"), values(rows));
            assertTrue(rows.stream().allMatch(row -> row.relation() == VersionSelectionPolicy.Relation.UNDETERMINED));
            assertFalse(rows.getFirst().currentMissing());
        }
    }

    @Test
    void reportsKnownNewerEvenInPartialResultsAndDoesNotInferAbsenceFromOfflineCache() {
        assertEquals(VersionSelectionPolicy.UpdateStatus.NEWER_KNOWN,
                policy.prepare("1", catalog(RepositoryResultStatus.PARTIAL, "2")).updateStatus());
        assertEquals(VersionSelectionPolicy.UpdateStatus.UNDETERMINED,
                policy.prepare("2", catalog(RepositoryResultStatus.OFFLINE_LOCAL_ONLY, "1")).updateStatus());
        assertEquals(VersionSelectionPolicy.UpdateStatus.NONE_KNOWN,
                policy.prepare("2", catalog(RepositoryResultStatus.COMPLETE, "1")).updateStatus());
    }

    @Test
    void determinesUpdateStatusForTheSelectedReleaseTypes() {
        var complete = policy.updates("1", catalog(RepositoryResultStatus.COMPLETE, "1", "2-RC1", "2-SNAPSHOT"));
        assertEquals(VersionSelectionPolicy.UpdateStatus.NEWER_KNOWN,
                complete.status(Set.of(ReleaseType.PRE_RELEASE)));
        assertEquals(VersionSelectionPolicy.UpdateStatus.NEWER_KNOWN,
                complete.status(Set.of(ReleaseType.SNAPSHOT)));
        assertEquals(VersionSelectionPolicy.UpdateStatus.NONE_KNOWN, complete.status(Set.of(ReleaseType.STABLE)));
        assertEquals(VersionSelectionPolicy.UpdateStatus.NONE_KNOWN, complete.status(Set.of()));

        for (var status : List.of(RepositoryResultStatus.PARTIAL, RepositoryResultStatus.OFFLINE_LOCAL_ONLY)) {
            var incomplete = policy.updates("1", catalog(status, "2-RC1"));
            assertEquals(VersionSelectionPolicy.UpdateStatus.NEWER_KNOWN,
                    incomplete.status(Set.of(ReleaseType.PRE_RELEASE)));
            assertEquals(VersionSelectionPolicy.UpdateStatus.UNDETERMINED,
                    incomplete.status(Set.of(ReleaseType.STABLE)));
        }
    }

    private static VersionCatalogResult catalog(RepositoryResultStatus status, String... versions) {
        return new VersionCatalogResult(status, List.of(versions).stream()
                .map(version -> new PublishedVersion(version, ReleaseType.classify(version), List.of()))
                .toList(), List.of(), Instant.EPOCH);
    }

    private static List<String> values(List<VersionSelectionPolicy.Row> rows) {
        return rows.stream().map(row -> row.version().version()).toList();
    }
}
