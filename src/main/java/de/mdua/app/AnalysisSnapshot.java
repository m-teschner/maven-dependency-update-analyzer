package de.mdua.app;

import de.mdua.domain.AnalysisIssue;
import de.mdua.domain.AnalysisStatus;
import de.mdua.domain.ArtifactKey;
import de.mdua.domain.ProjectPom;
import de.mdua.graph.ReferenceGraph;
import de.mdua.graph.ResolutionAnalysis;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

public record AnalysisSnapshot(
        Path root,
        AnalysisStatus status,
        List<ProjectPom> projects,
        List<AnalysisIssue> issues,
        Set<Path> localRepositories,
        Optional<ReferenceGraph> references,
        ResolutionAnalysis resolution,
        Map<ArtifactKey, Set<String>> observedVersions,
        boolean offline,
        Map<SelectedDependencies.Coordinate, List<SelectedDependencies.Use>> selectedDependencies,
        Optional<Instant> referencesCachedAt) {
    public AnalysisSnapshot {
        projects = List.copyOf(projects);
        issues = List.copyOf(issues);
        localRepositories = Set.copyOf(localRepositories);
        observedVersions = Map.copyOf(observedVersions);
        selectedDependencies = selectedDependencies.entrySet().stream().collect(
                Collectors.toUnmodifiableMap(Map.Entry::getKey, entry -> List.copyOf(entry.getValue())));
    }
}
