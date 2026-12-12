package de.mdua.app;

import de.mdua.app.AnalysisMetrics.Phase;
import de.mdua.domain.AnalysisIssue;
import de.mdua.domain.AnalysisStatus;
import de.mdua.domain.DependencyDeclaration;
import de.mdua.domain.ProjectPom;
import de.mdua.graph.DependencyTreeGraph;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ProjectAnalysisService {
    private static final Logger LOG = LoggerFactory.getLogger(ProjectAnalysisService.class);
    private final ProjectTreeReader treeReader;

    public ProjectAnalysisService(ProjectTreeReader treeReader) {
        this.treeReader = treeReader;
    }

    public AnalysisSnapshot analyze(Path directory, AnalysisRun input) {
        Path root = directory.toAbsolutePath().normalize();
        Path pom = root.resolve("pom.xml");
        Thread worker = Thread.currentThread();
        BooleanSupplier stop = () -> input.cancelled().getAsBoolean() || worker.isInterrupted();
        var run = new AnalysisRun(input.options(), stop, input.progress(), input.metrics());

        var result = read(root, pom, run);
        var modules = result.trees();
        var tree = run.metrics().measure(Phase.GRAPH_BUILD, () -> DependencyTreeGraph.build(
                modules, !result.issues().isEmpty() || modules.isEmpty(), stop.getAsBoolean()));
        var status = stop.getAsBoolean() ? AnalysisStatus.CANCELLED
                : modules.isEmpty() ? AnalysisStatus.FAILED : tree.graph().status();
        Map<Path, List<DependencyDeclaration>> direct = modules.stream().collect(Collectors.toMap(
                DependencyTreeGraph.Module::pom, module -> module.entries().stream()
                        .filter(entry -> entry.parent() < 0 && !entry.omitted())
                        .map(DependencyTreeGraph.Entry::declaration).toList()));
        var projects = result.projects().stream()
                .map(project -> withTreeDependencies(project, direct.getOrDefault(project.path(), List.of()))).toList();
        LOG.info("Analysis {}: {}", status, input.metrics().snapshot());
        return new AnalysisSnapshot(root, status, projects, result.issues(), result.localRepository().map(Set::of)
                .orElseGet(Set::of), modules.isEmpty() ? Optional.empty() : Optional.of(tree.graph()),
                tree.resolution(), tree.observedVersions(),
                input.options().offline() || result.offline(), SelectedDependencies.from(modules), result.cachedAt());
    }

    private ProjectTreeReader.Result read(Path root, Path pom, AnalysisRun run) {
        if (run.cancelled().getAsBoolean()) {
            return new ProjectTreeReader.Result(List.of(), List.of(), Optional.empty(), List.of(), true);
        }
        if (!Files.isDirectory(root) || !Files.isRegularFile(pom, LinkOption.NOFOLLOW_LINKS)) {
            var code = Files.isDirectory(root) ? AnalysisIssue.Code.PROJECT_POM_MISSING : AnalysisIssue.Code.SCAN_FAILED;
            return new ProjectTreeReader.Result(List.of(), List.of(new AnalysisIssue(code, pom)),
                    Optional.empty(), List.of(), true);
        }
        return treeReader.read(pom, run);
    }

    private static ProjectPom withTreeDependencies(ProjectPom project,
            List<DependencyDeclaration> observedDirect) {
        var declarations = project.dependencies().stream().collect(Collectors.toMap(
                DependencyDeclaration::artifactKey, dependency -> dependency, (first, second) -> first));
        var direct = observedDirect.stream().map(observed -> {
            var declaration = declarations.get(observed.artifactKey());
            return declaration != null && declaration.effectiveVersion().equals(observed.effectiveVersion())
                    && declaration.scope().equals(observed.scope()) ? declaration : observed;
        }).toList();
        return new ProjectPom(project.path(), project.coordinates(), project.packaging(), project.declaredModules(),
                project.status(), direct, project.issues());
    }
}
