package de.mdua.maven;

import de.mdua.domain.ProjectPom;
import de.mdua.app.AnalysisRun;
import de.mdua.graph.DescriptorProvider;
import de.mdua.graph.EffectiveGraph;
import de.mdua.versions.VersionSource;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

@FunctionalInterface
public interface FixtureModelReader {
    Result read(Path root, List<Path> poms, BooleanSupplier cancelled);

    default Result read(Path root, List<Path> poms, BooleanSupplier cancelled, boolean includeResolution) {
        return read(root, poms, cancelled);
    }

    default Result read(Path root, List<Path> poms, AnalysisRun run, boolean includeResolution) {
        return read(root, poms, run.cancelled(), includeResolution);
    }

    record Result(List<ProjectPom> projects, Map<Path, VersionSource> versionSources,
                  List<DescriptorProvider.Input> referenceInputs, Map<Path, EffectiveGraph> effectiveGraphs,
                  Set<Path> localRepositories) {
        public Result {
            projects = List.copyOf(projects);
            versionSources = Map.copyOf(versionSources);
            referenceInputs = List.copyOf(referenceInputs);
            effectiveGraphs = Map.copyOf(effectiveGraphs);
            localRepositories = Set.copyOf(localRepositories);
        }
    }
}
