package de.mdua.maven;

import de.mdua.app.AnalysisMetrics.Phase;
import de.mdua.app.AnalysisProgress.Stage;
import de.mdua.app.AnalysisRun;
import de.mdua.app.ProjectTreeReader;
import de.mdua.domain.AnalysisIssue;
import de.mdua.domain.DependencyDeclaration;
import de.mdua.domain.ModelStatus;
import de.mdua.domain.ProjectPom;
import java.io.IOException;
import java.nio.file.InvalidPathException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.function.Supplier;
import org.apache.maven.execution.MavenExecutionRequestPopulationException;
import org.apache.maven.model.building.ModelProblem;
import org.apache.maven.model.io.ModelParseException;
import org.apache.maven.project.MavenProject;
import org.apache.maven.project.ProjectBuildingException;
import org.apache.maven.project.ProjectBuildingResult;
import org.apache.maven.settings.building.SettingsBuildingException;
import org.codehaus.plexus.PlexusContainerException;
import org.codehaus.plexus.component.repository.exception.ComponentLookupException;

public final class MavenProjectModels implements ProjectTreeReader {
    private final Optional<Path> userSettings;
    private final Supplier<MavenInstallation> installation;
    private final Optional<OfflineTreeCache> offlineCache;

    public MavenProjectModels(Optional<Path> userSettings, Optional<Path> globalSettings) {
        this(userSettings, () -> new MavenInstallation(globalSettings, Optional.empty()));
    }

    MavenProjectModels(Optional<Path> userSettings, Supplier<MavenInstallation> installation) {
        this(userSettings, installation, Optional.empty());
    }

    MavenProjectModels(Optional<Path> userSettings, Supplier<MavenInstallation> installation,
            Optional<OfflineTreeCache> offlineCache) {
        this.userSettings = userSettings;
        this.installation = installation;
        this.offlineCache = offlineCache;
    }

    public static MavenProjectModels forCurrentUser() {
        Path userSettings = Path.of(System.getProperty("user.home"), ".m2", "settings.xml");
        var cache = new OfflineTreeCache(Path.of(System.getProperty("user.home"), ".mdua", "offline-trees"));
        return new MavenProjectModels(Optional.of(userSettings), MavenInstallation::detect, Optional.of(cache));
    }

    MavenContext openContext(AnalysisRun run, MavenInvocation invocation, MavenInstallation mavenInstallation)
            throws IOException, PlexusContainerException, ComponentLookupException,
            SettingsBuildingException, MavenExecutionRequestPopulationException {
        var settings = userSettings(run);
        var repositoryOverride = run.options().localRepository().map(Path::toString)
                .or(mavenInstallation::localRepositoryProperty);
        return MavenContext.open(settings, mavenInstallation.globalSettings(), invocation,
                repositoryOverride, run.cancelled(), run.metrics(), ignored -> {});
    }

    MavenInstallation installation() {
        return installation.get();
    }

    Optional<Path> userSettings(AnalysisRun run) {
        return run.options().userSettings().or(() -> userSettings);
    }

    MavenTreeCommand.Result readTree(Map<Path, MavenProject> projects, Path pom, MavenInvocation invocation,
            AnalysisRun run, MavenInstallation installation, Path repository) {
        return readTree(projects, pom, invocation, run, installation, repository, Optional.empty());
    }

    private MavenTreeCommand.Result readTree(Map<Path, MavenProject> projects, Path pom, MavenInvocation invocation,
            AnalysisRun run, MavenInstallation installation, Path repository, Optional<OfflineTreeCache> cache) {
        var command = new MavenTreeCommand(MavenInstallation.cliHome(), cache);
        return command.read(projects, pom, invocation, userSettings(run),
                installation.globalSettings(), repository, run.cancelled());
    }

    @Override
    public Result read(Path pom, AnalysisRun run) {
        var catalog = new RawPomCatalog();
        try {
            var raw = catalog.read(pom);
            if (raw.modelVersion() != null && !raw.modelVersion().equals("4.0.0")) {
                return problem(pom, AnalysisIssue.Code.UNSUPPORTED_MODEL, OptionalInt.empty());
            }
        } catch (IOException exception) {
            var line = exception instanceof ModelParseException parse
                    ? positiveLine(parse.getLineNumber()) : OptionalInt.empty();
            return problem(pom, AnalysisIssue.Code.POM_PARSE_FAILED, line);
        }

        var settings = userSettings(run);
        if (run.options().userSettings().filter(path -> !Files.isRegularFile(path) || !Files.isReadable(path)).isPresent()) {
            return problem(settings.orElseThrow(), AnalysisIssue.Code.SETTINGS_UNREADABLE, OptionalInt.empty());
        }
        var mavenInstallation = installation();
        var invocation = MavenInvocation.read(pom.getParent(), run.options());

        run.report(Stage.MODELS, 0);
        try (var context = openContext(run, invocation, mavenInstallation)) {
            List<ProjectBuildingResult> models;
            boolean modelBuildFailed = false;
            try {
                models = run.metrics().measure(Phase.MODELS, () -> context.buildProjects(List.of(pom), true));
            } catch (ProjectBuildingException exception) {
                models = Optional.ofNullable(exception.getResults()).orElseGet(List::of);
                modelBuildFailed = true;
            }
            var root = pom.getParent();
            var realRoot = root.toRealPath();
            var projects = new ArrayList<ProjectPom>();
            var resolved = new LinkedHashMap<Path, MavenProject>();
            var issues = new ArrayList<>(invocation.issues());
            for (var model : models) {
                if (run.cancelled().getAsBoolean()) {
                    break;
                }
                var location = model.getPomFile();
                if (location == null) {
                    modelBuildFailed = true;
                    continue;
                }
                var path = location.toPath().toAbsolutePath().normalize();
                if (!path.startsWith(root) && path.startsWith(realRoot)) {
                    // Maven may return the long spelling of a Windows short path.
                    path = root.resolve(realRoot.relativize(path));
                }
                if (!path.startsWith(root) || (Files.exists(path) && !path.toRealPath().startsWith(realRoot))) {
                    issues.add(new AnalysisIssue(AnalysisIssue.Code.MAVEN_TREE_OUTSIDE_PROJECT, path));
                    modelBuildFailed = true;
                    continue;
                }
                ProjectPom project;
                try {
                    var raw = catalog.read(path);
                    project = raw.modelVersion() != null && !raw.modelVersion().equals("4.0.0")
                            ? failed(path, ModelStatus.UNSUPPORTED,
                                    List.of(new AnalysisIssue(AnalysisIssue.Code.UNSUPPORTED_MODEL, path)))
                            : convert(path, model, catalog, List.of(), false);
                } catch (IOException exception) {
                    var line = exception instanceof ModelParseException parse
                            ? positiveLine(parse.getLineNumber()) : OptionalInt.empty();
                    project = failed(path, ModelStatus.INVALID,
                            List.of(new AnalysisIssue(AnalysisIssue.Code.POM_PARSE_FAILED, path, line)));
                }
                projects.add(project);
                issues.addAll(project.issues());
                if (project.status() == ModelStatus.RESOLVED || project.status() == ModelStatus.PARTIAL) {
                    resolved.put(path, model.getProject());
                } else {
                    modelBuildFailed = true;
                }
            }
            if (modelBuildFailed || !resolved.containsKey(pom) || run.cancelled().getAsBoolean()) {
                if (issues.isEmpty() && !run.cancelled().getAsBoolean()) {
                    issues.add(new AnalysisIssue(AnalysisIssue.Code.POM_MODEL_INVALID, pom));
                }
                return new Result(List.of(), issues.stream().distinct().toList(), Optional.of(context.localRepository()),
                        projects, context.session().isOffline());
            }
            run.report(Stage.MAVEN_TREE, 0);
            boolean offline = context.session().isOffline();
            var treeInvocation = invocation.withOffline(offline);
            var cache = offline && issues.isEmpty() ? offlineCache : Optional.<OfflineTreeCache>empty();
            var tree = run.metrics().measure(Phase.MAVEN_TREE, () -> readTree(resolved, pom, treeInvocation,
                    run, mavenInstallation, context.localRepository(), cache));
            tree.issue().ifPresent(issues::add);
            return new Result(tree.modules(), issues.stream().distinct().toList(), Optional.of(context.localRepository()), projects,
                    offline, tree.cachedAt());
        } catch (MavenContext.InvalidLocalRepositoryException exception) {
            return problem(exception.path().filter(Path::isAbsolute).or(() -> settings).orElse(pom),
                    AnalysisIssue.Code.LOCAL_REPOSITORY_INVALID, OptionalInt.empty());
        } catch (IOException | InvalidPathException | PlexusContainerException | ComponentLookupException
                | SettingsBuildingException | MavenExecutionRequestPopulationException exception) {
            return problem(pom, AnalysisIssue.Code.MAVEN_CONTEXT_FAILED, OptionalInt.empty());
        }
    }

    private static Result problem(Path path, AnalysisIssue.Code code, OptionalInt line) {
        return new Result(List.of(), List.of(new AnalysisIssue(code, path, line)),
                Optional.empty(), List.of(), true);
    }

    static ProjectPom convert(
            Path pom,
            ProjectBuildingResult result,
            RawPomCatalog catalog,
            List<AnalysisIssue> configurationIssues,
            boolean ambiguousContext) throws IOException {
        List<AnalysisIssue> issues = new ArrayList<>(configurationIssues);
        issues.addAll(catalog.read(pom).issues());
        if (result == null) {
            issues.add(new AnalysisIssue(AnalysisIssue.Code.POM_MODEL_INVALID, pom));
            return failed(pom, ModelStatus.INVALID, issues);
        }
        boolean fatal = result.getProblems().stream()
                .anyMatch(problem -> problem.getSeverity() != ModelProblem.Severity.WARNING);
        for (var problem : result.getProblems()) {
            issues.add(toIssue(pom, problem));
        }
        var project = result.getProject();
        if (fatal || project == null || project.getArtifact() == null) {
            if (issues.isEmpty()) {
                issues.add(new AnalysisIssue(AnalysisIssue.Code.POM_MODEL_INVALID, pom));
            }
            return failed(pom, ModelStatus.INVALID, issues);
        }
        if (ambiguousContext) {
            issues.add(new AnalysisIssue(AnalysisIssue.Code.AMBIGUOUS_PROJECT, pom));
        }
        List<DependencyDeclaration> dependencies = new ArrayList<>();
        for (var dependency : project.getDependencies()) {
            var declaration = MavenDependencies.effective(dependency, catalog);
            if (declaration.declarationSource().flatMap(catalog::declaration).isEmpty()
                    || declaration.versionSource().isEmpty()) {
                issues.add(new AnalysisIssue(AnalysisIssue.Code.UNKNOWN_ORIGIN, pom));
            }
            if (dependency.getVersion().contains("${")) {
                issues.add(new AnalysisIssue(AnalysisIssue.Code.UNRESOLVED_EXPRESSION, pom));
            }
            dependencies.add(declaration);
        }
        return new ProjectPom(pom, Optional.of(coordinates(project)), Optional.of(project.getPackaging()),
                project.getModules().stream().flatMap(module -> modulePom(pom.getParent(), module).stream()).toList(),
                issues.isEmpty() ? ModelStatus.RESOLVED : ModelStatus.PARTIAL, dependencies,
                issues.stream().distinct().toList());
    }

    private static AnalysisIssue toIssue(Path pom, ModelProblem problem) {
        // Maven messages may include repository URLs or interpolated values. Keep their category and source only.
        String message = problem.getMessage();
        var code = switch (message) {
            case String text when text.startsWith("Non-resolvable parent POM") ->
                    AnalysisIssue.Code.PARENT_UNAVAILABLE;
            case String text when text.startsWith("Non-resolvable import POM") ->
                    AnalysisIssue.Code.BOM_UNAVAILABLE;
            case String text when text.contains("must be unique") && text.contains("dependencies.dependency") ->
                    AnalysisIssue.Code.DUPLICATE_DECLARATION;
            default -> problem.getSeverity() == ModelProblem.Severity.WARNING
                    ? AnalysisIssue.Code.POM_MODEL_WARNING : AnalysisIssue.Code.POM_MODEL_INVALID;
        };
        return new AnalysisIssue(code, RawPomCatalog.filePath(problem.getSource()).orElse(pom),
                positiveLine(problem.getLineNumber()));
    }

    static OptionalInt positiveLine(int line) {
        return line > 0 ? OptionalInt.of(line) : OptionalInt.empty();
    }

    static String coordinates(MavenProject project) {
        return "%s:%s:%s".formatted(project.getGroupId(), project.getArtifactId(), project.getVersion());
    }

    private static Optional<Path> modulePom(Path basedir, String module) {
        try {
            Path path = basedir.resolve(module).normalize();
            return Optional.of(Files.isRegularFile(path) || path.endsWith("pom.xml") ? path : path.resolve("pom.xml"));
        } catch (InvalidPathException exception) {
            return Optional.empty();
        }
    }

    static ProjectPom failed(Path pom, ModelStatus status, List<AnalysisIssue> issues) {
        return new ProjectPom(pom, Optional.empty(), Optional.empty(), List.of(), status, List.of(), issues);
    }

}
