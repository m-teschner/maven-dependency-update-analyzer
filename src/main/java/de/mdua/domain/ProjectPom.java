package de.mdua.domain;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

public record ProjectPom(
        Path path,
        Optional<String> coordinates,
        Optional<String> packaging,
        List<Path> declaredModules,
        ModelStatus status,
        List<DependencyDeclaration> dependencies,
        List<AnalysisIssue> issues) {
    public ProjectPom {
        declaredModules = List.copyOf(declaredModules);
        dependencies = List.copyOf(dependencies);
        issues = List.copyOf(issues);
    }
}
