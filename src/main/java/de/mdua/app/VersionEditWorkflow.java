package de.mdua.app;

import de.mdua.domain.ArtifactKey;
import de.mdua.domain.VersionEditPlan;
import de.mdua.domain.VersionEditPlan.Scope;
import java.io.IOException;
import java.nio.file.Path;
import java.util.function.BooleanSupplier;

/** Boundary used by the desktop dialog for preview and confirmed writes. */
public interface VersionEditWorkflow {
    VersionEditPlan preview(Request request, BooleanSupplier cancelled) throws IOException;

    void apply(VersionEditPlan plan) throws IOException;

    record Request(Path root, Path pom, ArtifactKey library, String target, Scope scope, AnalysisOptions options) {}
}
