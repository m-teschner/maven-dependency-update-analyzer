package de.mdua.domain;

import java.nio.file.Path;
import java.util.OptionalInt;

public record AnalysisIssue(Code code, Path path, OptionalInt line) {
    public AnalysisIssue(Code code, Path path) {
        this(code, path, OptionalInt.empty());
    }

    public enum Code {
        SCAN_FAILED,
        PROJECT_POM_MISSING,
        POM_PARSE_FAILED,
        POM_MODEL_INVALID,
        POM_MODEL_WARNING,
        PARENT_UNAVAILABLE,
        BOM_UNAVAILABLE,
        DUPLICATE_DECLARATION,
        AMBIGUOUS_PROJECT,
        UNKNOWN_ORIGIN,
        UNRESOLVED_EXPRESSION,
        UNSUPPORTED_MODEL,
        UNSUPPORTED_MAVEN_CONFIG,
        UNREADABLE_MAVEN_CONFIG,
        MAVEN_CONTEXT_FAILED, SETTINGS_UNREADABLE,
        LOCAL_REPOSITORY_INVALID,
        RESOLUTION_INCOMPLETE,
        MAVEN_TREE_UNAVAILABLE,
        MAVEN_TREE_UNSUPPORTED_CONFIG,
        MAVEN_TREE_OUTSIDE_PROJECT,
        MAVEN_TREE_FAILED,
        MAVEN_TREE_TIMEOUT,
        MAVEN_TREE_INVALID_OUTPUT,
        MAVEN_TREE_WARNINGS
    }
}
