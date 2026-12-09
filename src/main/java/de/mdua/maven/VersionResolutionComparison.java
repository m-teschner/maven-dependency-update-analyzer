package de.mdua.maven;

import de.mdua.domain.ArtifactKey;
import de.mdua.domain.VersionEditPlan.Resolution;
import de.mdua.domain.VersionEditPlan.ResolvedChange;
import de.mdua.graph.DependencyTreeGraph;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;

final class VersionResolutionComparison {
    private VersionResolutionComparison() {}

    static Optional<String> directVersion(MavenTreeCommand.Result tree, Path pom, ArtifactKey library) {
        return tree.modules().stream().filter(module -> module.pom().equals(pom))
                .flatMap(module -> module.entries().stream())
                .filter(entry -> entry.parent() < 0 && !entry.omitted() && entry.artifact().key().equals(library))
                .map(entry -> entry.artifact().version()).findFirst();
    }

    static Resolution compare(Path work, MavenTreeCommand.Result before, MavenTreeCommand.Result after) {
        if (before.issue().isPresent() || after.issue().isPresent() || before.modules().isEmpty()
                || before.modules().size() != after.modules().size()) {
            return Resolution.unconfirmed();
        }
        var previous = collect(work, before.modules());
        var proposed = collect(work, after.modules());
        if (!previous.keySet().equals(proposed.keySet())) {
            return Resolution.unconfirmed();
        }
        List<ResolvedChange> changes = new ArrayList<>();
        for (var module : previous.keySet().stream().sorted().toList()) {
            var old = previous.get(module);
            var next = proposed.get(module);
            var keys = new HashSet<>(old.keySet());
            keys.addAll(next.keySet());
            for (var key : keys.stream().sorted(Comparator.comparing(ArtifactKey::groupId)
                    .thenComparing(ArtifactKey::artifactId).thenComparing(ArtifactKey::type)
                    .thenComparing(value -> value.classifier().orElse(""))).toList()) {
                var previousVersions = old.getOrDefault(key, List.of());
                var newVersions = next.getOrDefault(key, List.of());
                if (!previousVersions.equals(newVersions)) {
                    changes.add(new ResolvedChange(module, key, previousVersions, newVersions));
                }
            }
        }
        return new Resolution(true, changes);
    }

    private static Map<Path, Map<ArtifactKey, List<String>>> collect(Path work, List<DependencyTreeGraph.Module> modules) {
        var result = new HashMap<Path, Map<ArtifactKey, List<String>>>();
        for (var module : modules) {
            var versions = new HashMap<ArtifactKey, TreeSet<String>>();
            for (var entry : module.entries()) {
                if (entry.parent() >= 0 && !entry.omitted()) {
                    versions.computeIfAbsent(entry.artifact().key(), ignored -> new TreeSet<>())
                            .add(entry.artifact().version());
                }
            }
            var immutable = new HashMap<ArtifactKey, List<String>>();
            versions.forEach((key, values) -> immutable.put(key, List.copyOf(values)));
            result.put(work.relativize(module.pom()), immutable);
        }
        return result;
    }
}
