package de.mdua.app;

import de.mdua.domain.ArtifactVersion;
import de.mdua.graph.DependencyTreeGraph;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.function.BooleanSupplier;

@FunctionalInterface
public interface VersionDependencyLookup {
    Result dependencies(Request request, BooleanSupplier cancelled) throws IOException;

    record Request(Path root, Path module, ArtifactVersion artifact, AnalysisOptions options) {}

    record Result(DependencyTreeGraph.Result tree) {
        public static Result from(DependencyTreeGraph.Module module, boolean partial) {
            return new Result(DependencyTreeGraph.build(List.of(module), partial, false));
        }
    }
}
