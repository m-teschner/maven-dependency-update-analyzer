package de.mdua.domain;

import java.util.List;
import java.util.Optional;

/** Effective model row or a known raw declaration whose effectiveVersion may be absent. */
public record DependencyDeclaration(
        String groupId,
        String artifactId,
        String type,
        Optional<String> classifier,
        String effectiveVersion,
        Optional<String> versionExpression,
        String scope,
        boolean optional,
        Optional<SourceLocation> declarationSource,
        Optional<SourceLocation> versionSource,
        Optional<String> profile,
        boolean managed,
        List<Exclusion> exclusions) {
    public DependencyDeclaration {
        exclusions = List.copyOf(exclusions);
    }

    public record Exclusion(String groupId, String artifactId) {
    }

    public ArtifactKey artifactKey() {
        return new ArtifactKey(groupId, artifactId, type, classifier);
    }
}
