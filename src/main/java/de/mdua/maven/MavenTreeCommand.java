package de.mdua.maven;

import de.mdua.domain.AnalysisIssue;
import de.mdua.domain.AnalysisIssue.Code;
import de.mdua.graph.DependencyTreeGraph;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.apache.maven.model.Plugin;
import org.apache.maven.project.MavenProject;

/** Runs the pinned goal in a separate Maven JVM without project launcher scripts or JVM extensions. */
final class MavenTreeCommand {
    private static final String PLUGIN = "org.apache.maven.plugins:maven-dependency-plugin";
    private static final String GOAL = PLUGIN + ":3.11.0:tree";
    private static final List<String> FILTER_PROPERTIES = List.of("includes", "excludes", "scope");
    static final long MAX_TREE_BYTES = 8L * 1024 * 1024;
    private static final Duration TIMEOUT = Duration.ofMinutes(2);

    private final Optional<Path> home;
    private final Optional<OfflineTreeCache> offlineCache;

    MavenTreeCommand(Optional<Path> home) {
        this(home, Optional.empty());
    }

    MavenTreeCommand(Optional<Path> home, Optional<OfflineTreeCache> offlineCache) {
        this.home = home;
        this.offlineCache = offlineCache;
    }

    Result read(Map<Path, MavenProject> projects, Path pom, MavenInvocation invocation, Optional<Path> settings,
            Optional<Path> globalSettings, Path repository, BooleanSupplier cancelled) {
        return read(projects, pom, invocation, settings, globalSettings, repository, cancelled, true);
    }

    private Result read(Map<Path, MavenProject> projects, Path pom, MavenInvocation invocation, Optional<Path> settings,
            Optional<Path> globalSettings, Path repository, BooleanSupplier cancelled, boolean tracingAllowed) {
        if (cancelled.getAsBoolean()) {
            return new Result(List.of(), Optional.empty());
        }
        if (projects.values().stream().anyMatch(MavenTreeCommand::unsupportedBuild)
                || FILTER_PROPERTIES.stream().anyMatch(invocation.properties()::containsKey)
                || invocation.properties().keySet().stream().anyMatch(
                        key -> key.startsWith("maven.ext.") || key.equals("maven.multiModuleProjectDirectory"))) {
            return failed(pom, Code.MAVEN_TREE_UNSUPPORTED_CONFIG);
        }
        var javaExecutable = javaExecutable();
        if (home.isEmpty() || javaExecutable.isEmpty()) {
            return failed(pom, Code.MAVEN_TREE_UNAVAILABLE);
        }
        Map<String, Path> coordinates = new HashMap<>();
        for (var entry : projects.entrySet()) {
            if (coordinates.putIfAbsent(MavenProjectModels.coordinates(entry.getValue()), entry.getKey()) != null) {
                return failed(entry.getKey(), Code.AMBIGUOUS_PROJECT);
            }
        }
        Path temporary = null;
        try {
            Path maven = home.orElseThrow();
            Path launcher;
            try (var jars = Files.list(maven.resolve("boot"))) {
                launcher = jars.filter(path -> path.getFileName().toString().matches("plexus-classworlds-.*\\.jar"))
                        .findFirst().orElse(null);
            }
            if (launcher == null) {
                return failed(pom, Code.MAVEN_TREE_UNAVAILABLE);
            }
            Supplier<Optional<String>> fingerprint = () -> tracingAllowed && invocation.offline()
                    ? offlineCache.flatMap(cache -> OfflineTreeInputs.capture(projects, pom, invocation, repository,
                            maven, javaExecutable.orElseThrow(), settings, globalSettings, GOAL, cancelled))
                    : Optional.empty();
            var before = fingerprint.get();
            var cached = before.flatMap(value -> offlineCache.orElseThrow().load(pom, value, coordinates, cancelled));
            if (cached.isPresent()) {
                return cached.orElseThrow();
            }
            if (cancelled.getAsBoolean()) {
                return new Result(List.of(), Optional.empty());
            }
            temporary = Files.createTempDirectory("mdua-tree-");
            Path tree = temporary.resolve("tree.txt");
            boolean aliases = tracingAllowed && invocation.offline() && OfflineTreeTrace.supportsAliases(maven);
            var trace = before.isPresent() || aliases
                    ? OfflineTreeTrace.prepare(temporary, projects.keySet(), aliases) : Optional.<OfflineTreeTrace>empty();
            var arguments = arguments(javaExecutable.orElseThrow(), maven, launcher, temporary,
                    tree, pom, invocation, settings, globalSettings, repository);
            trace.ifPresent(observer -> observer.configure(arguments));
            var builder = new ProcessBuilder(arguments).directory(pom.getParent().toFile());
            builder.redirectErrorStream(true);
            for (String key : List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS", "MAVEN_ARGS")) {
                builder.environment().remove(key);
            }
            var process = builder.start();
            var warnings = new AtomicBoolean();
            try {
                process.getOutputStream().close();
                var drain = Thread.ofVirtual().start(() -> consumeOutput(process, warnings));
                long deadline = System.nanoTime() + TIMEOUT.toNanos();
                while (!cancelled.getAsBoolean() && !process.waitFor(100, TimeUnit.MILLISECONDS)) {
                    if (System.nanoTime() >= deadline) {
                        return failed(pom, Code.MAVEN_TREE_TIMEOUT);
                    }
                    if (Files.exists(tree) && Files.size(tree) > MAX_TREE_BYTES) {
                        return failed(pom, Code.MAVEN_TREE_INVALID_OUTPUT);
                    }
                }
                if (cancelled.getAsBoolean()) {
                    return new Result(List.of(), Optional.empty());
                }
                if (!drain.join(Duration.ofSeconds(2))) {
                    return failed(pom, Code.MAVEN_TREE_FAILED);
                }
                boolean mavenFailed = process.exitValue() != 0;
                if (mavenFailed && trace.filter(observer -> !observer.started()).isPresent()) {
                    return read(projects, pom, invocation, settings, globalSettings, repository, cancelled, false);
                }
                if (!Files.isRegularFile(tree) || Files.size(tree) > MAX_TREE_BYTES) {
                    return failed(pom, mavenFailed ? Code.MAVEN_TREE_FAILED : Code.MAVEN_TREE_INVALID_OUTPUT);
                }
                try (var reader = Files.newBufferedReader(tree, StandardCharsets.UTF_8)) {
                    var modules = MavenTreeParser.readModules(reader, coordinates);
                    var issue = mavenFailed ? Code.MAVEN_TREE_FAILED
                            : modules.size() != projects.size() ? Code.MAVEN_TREE_INVALID_OUTPUT
                            : warnings.get() ? Code.MAVEN_TREE_WARNINGS : null;
                    if (issue == null && trace.isPresent() && before.isPresent() && !cancelled.getAsBoolean()
                            && before.equals(fingerprint.get())) {
                        var observed = trace.orElseThrow().read(cancelled);
                        if (observed.isPresent()) {
                            offlineCache.orElseThrow().save(pom, before.orElseThrow(), tree, observed.orElseThrow(), cancelled);
                        }
                    }
                    return new Result(modules, Optional.ofNullable(issue).map(code -> new AnalysisIssue(code, pom)));
                } catch (IOException exception) {
                    return failed(pom, mavenFailed ? Code.MAVEN_TREE_FAILED : Code.MAVEN_TREE_INVALID_OUTPUT);
                }
            } finally {
                if (process.isAlive()) {
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly();
                    process.onExit().completeOnTimeout(process, 2, TimeUnit.SECONDS).join();
                }
                process.getInputStream().close();
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return new Result(List.of(), Optional.empty());
        } catch (IOException exception) {
            return failed(pom, Code.MAVEN_TREE_FAILED);
        } finally {
            if (temporary != null) {
                cleanup(temporary.resolve("tree.txt"));
                cleanup(temporary.resolve("modules.txt"));
                cleanup(temporary.resolve("inputs.jar"));
                cleanup(temporary.resolve("inputs.properties"));
                cleanup(temporary.resolve("inputs.started"));
                cleanup(temporary);
            }
        }
    }

    static boolean unsupportedBuild(MavenProject project) {
        if (FILTER_PROPERTIES.stream().anyMatch(project.getProperties()::containsKey)) {
            return true;
        }
        for (MavenProject current = project; current != null; current = current.getParent()) {
            if (!current.getBuildExtensions().isEmpty()) {
                return true;
            }
            var management = current.getPluginManagement();
            var plugins = Stream.concat(current.getBuildPlugins().stream(),
                    management == null ? Stream.empty() : management.getPlugins().stream());
            if (plugins.anyMatch(MavenTreeCommand::changesGoalExecution)) {
                return true;
            }
        }
        return false;
    }

    private static boolean changesGoalExecution(Plugin plugin) {
        return plugin.isExtensions() || (PLUGIN.equals(plugin.getKey()) &&
                (!plugin.getDependencies().isEmpty() || plugin.getConfiguration() != null || plugin.getExecutions().stream()
                        .anyMatch(execution -> "default-cli".equals(execution.getId())
                                && execution.getConfiguration() != null)));
    }

    private static Optional<Path> javaExecutable() {
        String executable = File.separatorChar == '\\' ? "java.exe" : "java";
        var homes = Stream.of(System.getProperty("java.home"), System.getenv("JAVA_HOME"))
                .flatMap(value -> MavenInstallation.absolutePath(value).stream()).map(path -> path.resolve("bin"));
        var searchPath = Optional.ofNullable(System.getenv("PATH")).orElse("");
        var bins = Pattern.compile(Pattern.quote(File.pathSeparator)).splitAsStream(searchPath)
                .flatMap(value -> MavenInstallation.absolutePath(value).stream());
        return Stream.concat(homes, bins).map(path -> path.resolve(executable)).filter(Files::isRegularFile).findFirst();
    }

    static List<String> arguments(Path javaExecutable, Path home, Path launcher, Path temporary, Path tree, Path pom,
            MavenInvocation invocation, Optional<Path> settings, Optional<Path> globalSettings, Path repository) {
        List<String> arguments = new ArrayList<>(List.of(javaExecutable.toString(), "--enable-native-access=ALL-UNNAMED",
                "-Dclassworlds.conf=" + home.resolve("bin/m2.conf"), "-Dmaven.home=" + home,
                "-Dmaven.multiModuleProjectDirectory=" + temporary, "-cp", launcher.toString(),
                "org.codehaus.plexus.classworlds.launcher.Launcher",
                "-B", "-ntp", "-f", pom.toString()));
        settings.filter(Files::isRegularFile).ifPresent(path -> arguments.addAll(List.of("-s", path.toString())));
        globalSettings.ifPresent(path -> arguments.addAll(List.of("-gs", path.toString())));
        if (invocation.offline()) {
            arguments.add("-o");
        } else if (invocation.refresh()) {
            arguments.add("-U");
        }
        var profiles = Stream.concat(invocation.activeProfiles().stream(),
                invocation.inactiveProfiles().stream().map(profile -> "!" + profile)).toList();
        if (!profiles.isEmpty()) {
            arguments.add("-P" + String.join(",", profiles));
        }
        invocation.properties().forEach((key, value) -> arguments.add("-D" + key + "=" + value));
        arguments.addAll(List.of("-Dmaven.multiModuleProjectDirectory=" + invocation.baseDirectory(),
                "-Dmaven.repo.local=" + repository, "-Dverbose=true", "-DoutputType=text",
                "-Dtokens=standard", "-DoutputEncoding=UTF-8", "-DoutputFile=" + tree, "-DappendOutput=true",
                "-Dskip=false", GOAL));
        return arguments;
    }

    private static void consumeOutput(Process process, AtomicBoolean warnings) {
        try (var reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            for (String line; (line = reader.readLine()) != null;) {
                if (line.startsWith("[WARNING]") || line.startsWith("[ERROR]")) {
                    warnings.set(true);
                }
            }
        } catch (IOException exception) {
            warnings.set(true);
        }
    }

    private static void cleanup(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException exception) {
            path.toFile().deleteOnExit();
        }
    }

    private static Result failed(Path pom, Code code) {
        return new Result(List.of(), Optional.of(new AnalysisIssue(code, pom)));
    }

    record Result(List<DependencyTreeGraph.Module> modules, Optional<AnalysisIssue> issue, Optional<Instant> cachedAt) {
        Result(List<DependencyTreeGraph.Module> modules, Optional<AnalysisIssue> issue) {
            this(modules, issue, Optional.empty());
        }
    }
}
