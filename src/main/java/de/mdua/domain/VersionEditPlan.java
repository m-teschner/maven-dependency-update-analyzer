package de.mdua.domain;

import java.nio.file.Path;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** A model-verified proposal. POM paths inside the plan are relative to the project root. */
public record VersionEditPlan(Path projectRoot, ArtifactKey library, String targetVersion, Scope scope,
                              List<FileEdit> files, List<ModuleVersion> modules,
                              Map<Path, Optional<String>> inputFingerprints, Resolution resolution) {
    public VersionEditPlan {
        files = List.copyOf(files);
        modules = List.copyOf(modules);
        inputFingerprints = Map.copyOf(inputFingerprints);
    }

    public enum Scope { SELECTED_POM, REACTOR }

    public record FileEdit(Path pom, String original, String replacement, Charset encoding) {
        public FileEdit(Path pom, String original, String replacement) {
            this(pom, original, replacement, StandardCharsets.UTF_8);
        }
    }

    public record ModuleVersion(Path pom, String before, String after, Optional<Path> versionSource) {}

    public record Resolution(boolean confirmed, List<ResolvedChange> changes) {
        public Resolution {
            changes = List.copyOf(changes);
        }

        public static Resolution unconfirmed() {
            return new Resolution(false, List.of());
        }
    }

    public record ResolvedChange(Path pom, ArtifactKey library, List<String> before, List<String> after) {
        public ResolvedChange {
            before = List.copyOf(before);
            after = List.copyOf(after);
        }
    }
}
