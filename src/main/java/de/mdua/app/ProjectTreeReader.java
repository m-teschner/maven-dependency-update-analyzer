package de.mdua.app;

import de.mdua.domain.AnalysisIssue;
import de.mdua.domain.ProjectPom;
import de.mdua.graph.DependencyTreeGraph;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

@FunctionalInterface
public interface ProjectTreeReader {
    Result read(Path pom, AnalysisRun run);

    record Result(List<DependencyTreeGraph.Module> trees, List<AnalysisIssue> issues,
                  Optional<Path> localRepository, List<ProjectPom> projects, boolean offline) {
        public Result {
            trees = List.copyOf(trees);
            issues = List.copyOf(issues);
            projects = List.copyOf(projects);
        }
    }
}
