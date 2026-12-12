package de.mdua.versions;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.apache.maven.artifact.versioning.ComparableVersion;

public final class VersionSelectionPolicy {
    public static Relation relation(String current, String target) {
        if (!ReleaseType.isConcrete(current) || !ReleaseType.isConcrete(target)) {
            return Relation.UNDETERMINED;
        }
        int comparison = new ComparableVersion(target).compareTo(new ComparableVersion(current));
        if (comparison == 0) {
            return Relation.CURRENT;
        }
        return comparison < 0 ? Relation.PREVIOUS : Relation.NEWER;
    }

    public Selection prepare(String current, VersionCatalogResult catalog) {
        return prepare(current, catalog.versions(), catalog.status() == RepositoryResultStatus.COMPLETE);
    }

    private Selection prepare(String current, List<PublishedVersion> versions, boolean complete) {
        boolean comparable = ReleaseType.isConcrete(current);
        var currentOrder = new ComparableVersion(current);
        var currentVersion = versions.stream().filter(version -> version.version().equals(current))
                .findFirst();
        var ordered = versions.stream().filter(version -> !version.version().equals(current))
                .map(version -> new OrderedVersion(version, new ComparableVersion(version.version())))
                .sorted(Comparator.comparing(OrderedVersion::order).thenComparing(value -> value.version().version()))
                .toList();

        List<Row> alternatives = new ArrayList<>();
        for (var version : ordered) {
            int order = comparable ? version.order().compareTo(currentOrder) : 0;
            if (!comparable || order != 0) {
                var relation = !comparable ? Relation.UNDETERMINED : order < 0 ? Relation.PREVIOUS : Relation.NEWER;
                alternatives.add(new Row(version.version(), relation, false));
            }
        }
        var currentRow = new Row(currentVersion.orElseGet(
                () -> new PublishedVersion(current, ReleaseType.classify(current), List.of())),
                comparable ? Relation.CURRENT : Relation.UNDETERMINED, comparable && currentVersion.isEmpty());
        return new Selection(currentRow, alternatives, updates(current, versions, complete).status(EnumSet.allOf(ReleaseType.class)));
    }

    public UpdateAvailability updates(String current, VersionCatalogResult catalog) {
        return updates(current, catalog.versions(), catalog.status() == RepositoryResultStatus.COMPLETE);
    }

    private UpdateAvailability updates(String current, List<PublishedVersion> versions, boolean complete) {
        var newerTypes = EnumSet.noneOf(ReleaseType.class);
        boolean comparable = ReleaseType.isConcrete(current);
        if (comparable) {
            var currentOrder = new ComparableVersion(current);
            for (var version : versions) {
                if (version.releaseType() != ReleaseType.UNKNOWN
                        && new ComparableVersion(version.version()).compareTo(currentOrder) > 0) {
                    newerTypes.add(version.releaseType());
                }
            }
        }
        return new UpdateAvailability(newerTypes, comparable && complete);
    }

    public Selection observed(String current, Set<String> versions) {
        return prepare(current, observations(versions), false);
    }

    public UpdateAvailability centralUpdates(String current, CentralVersionLookup.Result result) {
        return updates(current, observations(result.versions()), result.status() == CentralVersionLookup.Status.LOADED);
    }

    private static List<PublishedVersion> observations(Set<String> versions) {
        return versions.stream().filter(ReleaseType::isConcrete)
                .map(version -> new PublishedVersion(version, ReleaseType.classify(version), List.of())).toList();
    }

    public record Selection(Row current, List<Row> alternatives, UpdateStatus updateStatus) {
        public Selection {
            alternatives = List.copyOf(alternatives);
        }

        public List<Row> visibleNewerVersions(Set<ReleaseType> filter) {
            List<Row> visible = new ArrayList<>();
            visible.add(current);
            alternatives.stream()
                    .filter(row -> row.relation() == Relation.NEWER && filter.contains(row.version().releaseType()))
                    .forEach(visible::add);
            return List.copyOf(visible);
        }

        public List<Row> visibleVersions(Set<ReleaseType> filter) {
            var predecessors = new ArrayDeque<Row>(3);
            List<Row> later = new ArrayList<>();
            for (Row row : alternatives) {
                if (!filter.contains(row.version().releaseType())) {
                    continue;
                }
                if (row.relation() == Relation.PREVIOUS) {
                    if (predecessors.size() == 3) {
                        predecessors.removeFirst();
                    }
                    predecessors.addLast(row);
                } else {
                    later.add(row);
                }
            }
            List<Row> visible = new ArrayList<>(predecessors);
            visible.add(current);
            visible.addAll(later);
            return List.copyOf(visible);
        }
    }

    public record Row(PublishedVersion version, Relation relation, boolean currentMissing) {
    }

    public enum Relation {
        PREVIOUS, CURRENT, NEWER, UNDETERMINED
    }

    public enum UpdateStatus {
        NEWER_KNOWN, NONE_KNOWN, UNDETERMINED
    }

    public record UpdateAvailability(Set<ReleaseType> newerTypes, boolean complete) {
        public UpdateAvailability {
            newerTypes = Set.copyOf(newerTypes);
        }

        public UpdateStatus status(Set<ReleaseType> filter) {
            if (!Collections.disjoint(newerTypes, filter)) {
                return UpdateStatus.NEWER_KNOWN;
            }
            return complete ? UpdateStatus.NONE_KNOWN : UpdateStatus.UNDETERMINED;
        }
    }

    private record OrderedVersion(PublishedVersion version, ComparableVersion order) {
    }
}
