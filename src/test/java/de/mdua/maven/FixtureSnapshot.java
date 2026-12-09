package de.mdua.maven;

import de.mdua.domain.AnalysisIssue;
import de.mdua.domain.AnalysisStatus;
import de.mdua.domain.ProjectPom;
import de.mdua.graph.ReferenceGraph;
import de.mdua.graph.ResolutionAnalysis;
import de.mdua.versions.VersionSource;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public record FixtureSnapshot(
        Path root,
        AnalysisStatus status,
        List<ProjectPom> projects,
        List<AnalysisIssue> issues,
        Map<Path, VersionSource> versionSources,
        Set<Path> localRepositories,
        Optional<ReferenceGraph> references,
        ResolutionAnalysis resolution) {
    public FixtureSnapshot {
        projects = List.copyOf(projects);
        issues = List.copyOf(issues);
        versionSources = Map.copyOf(versionSources);
        localRepositories = Set.copyOf(localRepositories);
    }
}
