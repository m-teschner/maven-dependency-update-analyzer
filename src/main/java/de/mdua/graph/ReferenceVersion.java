package de.mdua.graph;

import de.mdua.domain.DependencyDeclaration;
import java.util.Optional;

public record ReferenceVersion(Optional<String> expression, Optional<String> descriptorVersion, Kind kind,
                               Optional<String> treeVersion) {
    public ReferenceVersion(Optional<String> expression, Optional<String> descriptorVersion, Kind kind) {
        this(expression, descriptorVersion, kind, Optional.empty());
    }

    Optional<String> concreteReference() {
        if (kind == Kind.EXACT) {
            return descriptorVersion;
        }
        return treeVersion.filter(value -> !value.startsWith("[") && !value.startsWith("(")
                && !value.contains("${") && !value.equals("LATEST") && !value.equals("RELEASE"));
    }

    public static ReferenceVersion of(DependencyDeclaration declaration) {
        var version = Optional.ofNullable(declaration.effectiveVersion()).filter(value -> !value.isBlank());
        var expression = declaration.versionExpression();
        var known = version.or(() -> expression);
        Kind kind;
        if (known.isEmpty()) {
            kind = Kind.MISSING;
        } else {
            String value = known.orElseThrow();
            if (value.contains("${")) {
                kind = Kind.UNRESOLVED_PROPERTY;
            } else if (value.startsWith("[") || value.startsWith("(")) {
                kind = Kind.RANGE;
            } else if (value.equals("LATEST") || value.equals("RELEASE")) {
                kind = Kind.DYNAMIC;
            } else {
                kind = version.isPresent() ? Kind.EXACT : Kind.NOT_CONCRETIZED;
            }
        }
        return new ReferenceVersion(expression, version, kind);
    }

    public enum Kind {
        EXACT, RANGE, UNRESOLVED_PROPERTY, DYNAMIC, NOT_CONCRETIZED, MISSING, MAVEN_TREE
    }
}
