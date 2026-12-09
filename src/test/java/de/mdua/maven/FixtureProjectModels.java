package de.mdua.maven;


import static de.mdua.maven.MavenProjectModels.convert;
import static de.mdua.maven.MavenProjectModels.coordinates;
import static de.mdua.maven.MavenProjectModels.failed;
import static de.mdua.maven.MavenProjectModels.positiveLine;

import de.mdua.app.AnalysisOptions;
import de.mdua.app.AnalysisMetrics.Phase;
import de.mdua.app.AnalysisProgress.Stage;
import de.mdua.app.AnalysisRun;
import de.mdua.domain.AnalysisIssue;
import de.mdua.domain.AnalysisStatus;
import de.mdua.domain.ModelStatus;
import de.mdua.domain.ProjectPom;
import de.mdua.graph.DescriptorProvider;
import de.mdua.graph.EffectiveGraph;
import de.mdua.versions.VersionSource;
import java.io.IOException;
import java.nio.file.InvalidPathException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.apache.maven.execution.MavenExecutionRequestPopulationException;
import org.apache.maven.model.io.ModelParseException;
import org.apache.maven.project.MavenProject;
import org.apache.maven.project.ProjectBuildingException;
import org.apache.maven.project.ProjectBuildingResult;
import org.apache.maven.settings.building.SettingsBuildingException;
import org.codehaus.plexus.PlexusContainerException;
import org.codehaus.plexus.component.repository.exception.ComponentLookupException;

public final class FixtureProjectModels implements FixtureModelReader {
    private final Optional<Path> userSettings;
    private final Supplier<MavenInstallation> installation;
    private final SharedPomFiles pomFiles = new SharedPomFiles();
    private final MavenDescriptorCache descriptorCache = new MavenDescriptorCache();

    public FixtureProjectModels(Optional<Path> userSettings, Optional<Path> globalSettings) {
        this(userSettings, () -> new MavenInstallation(globalSettings, Optional.empty()));
    }

    FixtureProjectModels(Optional<Path> userSettings, Supplier<MavenInstallation> installation) {
        this.userSettings = userSettings;
        this.installation = installation;
    }

    @Override
    public Result read(Path root, List<Path> poms, BooleanSupplier cancelled) {
        return read(root, poms, cancelled, false);
    }

    @Override
    public Result read(Path root, List<Path> poms, BooleanSupplier cancelled, boolean includeResolution) {
        return read(root, poms, new AnalysisRun(AnalysisOptions.DEFAULT, cancelled, ignored -> {}), includeResolution);
    }

    @Override
    public Result read(Path root, List<Path> poms, AnalysisRun run, boolean includeResolution) {
        var cancelled = run.cancelled();
        var catalog = new RawPomCatalog();
        Map<Path, List<Path>> contexts = new LinkedHashMap<>();
        Map<Path, ProjectPom> projects = new HashMap<>();
        Map<Path, VersionSource> versionSources = new HashMap<>();
        List<DescriptorProvider.Input> referenceInputs = new ArrayList<>();
        Map<Path, EffectiveGraph> effectiveGraphs = new LinkedHashMap<>();
        var localRepositories = new LinkedHashSet<Path>();
        for (Path pom : poms) {
            if (cancelled.getAsBoolean()) {
                return new Result(ordered(poms, projects), versionSources, referenceInputs, effectiveGraphs,
                        localRepositories);
            }
            try {
                var raw = catalog.read(pom);
                if (raw.modelVersion() != null && !raw.modelVersion().equals("4.0.0")) {
                    projects.put(pom, failed(pom, ModelStatus.UNSUPPORTED,
                            List.of(new AnalysisIssue(AnalysisIssue.Code.UNSUPPORTED_MODEL, pom))));
                } else {
                    Path baseDirectory = MavenInvocation.baseDirectory(root, pom);
                    contexts.computeIfAbsent(baseDirectory, path -> new ArrayList<>()).add(pom);
                }
            } catch (IOException exception) {
                OptionalInt line = exception instanceof ModelParseException parse
                        ? positiveLine(parse.getLineNumber()) : OptionalInt.empty();
                projects.put(pom, failed(pom, ModelStatus.INVALID,
                        List.of(new AnalysisIssue(AnalysisIssue.Code.POM_PARSE_FAILED, pom, line))));
            }
        }

        var mavenInstallation = contexts.isEmpty() || cancelled.getAsBoolean()
                ? new MavenInstallation(Optional.empty(), Optional.empty()) : installation.get();
        for (var entry : contexts.entrySet()) {
            if (cancelled.getAsBoolean()) {
                break;
            }
            MavenInvocation invocation = MavenInvocation.read(entry.getKey(), run.options());
            buildContext(invocation, entry.getValue(), catalog, projects, versionSources, referenceInputs,
                    includeResolution ? Optional.of(effectiveGraphs) : Optional.empty(), mavenInstallation, run)
                    .ifPresent(localRepositories::add);
        }
        return new Result(ordered(poms, projects), versionSources, referenceInputs, effectiveGraphs, localRepositories);
    }

    private Optional<Path> buildContext(
            MavenInvocation invocation,
            List<Path> poms,
            RawPomCatalog catalog,
            Map<Path, ProjectPom> projects,
            Map<Path, VersionSource> versionSources,
            List<DescriptorProvider.Input> referenceInputs,
            Optional<Map<Path, EffectiveGraph>> effectiveGraphs,
            MavenInstallation mavenInstallation,
            AnalysisRun run) {
        var cancelled = run.cancelled();
        var settings = run.options().userSettings().or(() -> userSettings);
        if (run.options().userSettings().filter(path -> !Files.isRegularFile(path) || !Files.isReadable(path)).isPresent()) {
            for (Path pom : poms) {
                projects.put(pom, failed(pom, ModelStatus.INVALID, List.of(new AnalysisIssue(
                        AnalysisIssue.Code.SETTINGS_UNREADABLE, settings.orElseThrow()))));
            }
            return Optional.empty();
        }
        run.report(Stage.MODELS, projects.size());
        var localRepositoryOverride = run.options().localRepository().map(Path::toString)
                .or(mavenInstallation::localRepositoryProperty);
        try (MavenContext context = MavenContext.open(settings, mavenInstallation.globalSettings(), invocation,
                localRepositoryOverride, cancelled, run.metrics(), pomFiles::observe)) {
            var resolver = new FixtureMavenContext(context, run.metrics(), pomFiles);
            List<ProjectBuildingResult> results;
            try {
                // Maven's two-pass builder makes local BOMs available without invoking the reactor or installing them.
                results = context.buildProjects(poms);
            } catch (ProjectBuildingException exception) {
                results = exception.getResults();
            }
            var byPath = results.stream().filter(result -> result.getPomFile() != null)
                    .collect(Collectors.toMap(
                            result -> result.getPomFile().toPath().toAbsolutePath().normalize(),
                            result -> result));
            Map<String, Long> coordinateCounts = results.stream()
                    .filter(result -> result.getProject() != null && result.getProject().getArtifact() != null)
                    .collect(Collectors.groupingBy(
                            result -> coordinates(result.getProject()), Collectors.counting()));
            boolean ambiguousContext = coordinateCounts.values().stream().anyMatch(count -> count > 1);
            Map<Path, MavenProject> resolvedModels = new LinkedHashMap<>();
            for (Path pom : poms) {
                if (cancelled.getAsBoolean()) {
                    break;
                }
                var result = byPath.get(pom);
                var project = convert(pom, result, catalog, invocation.issues(), ambiguousContext);
                projects.put(pom, project);
                run.report(Stage.MODELS, projects.size());
                if (project.status() == ModelStatus.RESOLVED || project.status() == ModelStatus.PARTIAL) {
                    versionSources.put(pom, resolver.versionSource(result.getProject(),
                            ambiguousContext || !invocation.issues().isEmpty()));
                    resolvedModels.put(pom, result.getProject());
                }
            }
            if (!resolvedModels.isEmpty()) {
                referenceInputs.add(new DescriptorProvider.Input(ordered(List.copyOf(resolvedModels.keySet()), projects),
                        resolver.descriptorFactory(resolvedModels, cancelled, descriptorCache)));
                effectiveGraphs.ifPresent(graphs -> {
                    int previous = graphs.size();
                    run.report(Stage.RESOLUTION, previous);
                    var collected = run.metrics().measure(Phase.RESOLUTION, () ->
                            resolver.effectiveGraphs(resolvedModels, cancelled,
                                    count -> run.report(Stage.RESOLUTION, previous + count)));
                    if (ambiguousContext || !invocation.issues().isEmpty()) {
                        collected.replaceAll((path, graph) -> graph.status() == AnalysisStatus.COMPLETE
                                ? new EffectiveGraph(path, AnalysisStatus.PARTIAL,
                                        graph.dependencies(), graph.rejections()) : graph);
                    }
                    graphs.putAll(collected);
                });
            }
            return Optional.of(context.localRepository());
        } catch (IOException | InvalidPathException | PlexusContainerException | ComponentLookupException
                | SettingsBuildingException | MavenExecutionRequestPopulationException exception) {
            for (Path pom : poms) {
                List<AnalysisIssue> issues = new ArrayList<>(invocation.issues());
                if (exception instanceof MavenContext.InvalidLocalRepositoryException repository) {
                    Path location = repository.path().filter(Path::isAbsolute).or(() -> settings).orElse(pom);
                    issues.add(new AnalysisIssue(AnalysisIssue.Code.LOCAL_REPOSITORY_INVALID, location));
                } else {
                    issues.add(new AnalysisIssue(AnalysisIssue.Code.MAVEN_CONTEXT_FAILED, pom));
                }
                projects.put(pom, failed(pom, ModelStatus.INVALID, issues));
                versionSources.remove(pom);
            }
            return Optional.empty();
        }
    }

    private static List<ProjectPom> ordered(List<Path> poms, Map<Path, ProjectPom> projects) {
        return poms.stream().map(projects::get).filter(Objects::nonNull).toList();
    }
}
