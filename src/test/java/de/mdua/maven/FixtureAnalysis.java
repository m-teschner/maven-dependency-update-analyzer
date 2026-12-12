package de.mdua.maven;

import de.mdua.app.AnalysisProgress.Stage;
import de.mdua.app.AnalysisMetrics.Phase;
import de.mdua.discovery.PomDiscovery;
import de.mdua.domain.AnalysisIssue;
import de.mdua.domain.AnalysisStatus;
import de.mdua.domain.ModelStatus;
import de.mdua.graph.ReferenceGraph;
import de.mdua.app.AnalysisOptions;
import de.mdua.app.AnalysisRun;
import de.mdua.graph.ReferenceGraphBuilder;
import de.mdua.graph.EffectiveGraphCorrelator;
import de.mdua.graph.ResolutionAnalysis;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class FixtureAnalysis {
    private static final Logger LOG = LoggerFactory.getLogger(FixtureAnalysis.class);
    private static final int DESCRIPTOR_LIMIT = 20_000;
    private final PomDiscovery discovery;
    private final FixtureModelReader models;

    public FixtureAnalysis(PomDiscovery discovery, FixtureModelReader models) {
        this.discovery = discovery;
        this.models = models;
    }

    public FixtureSnapshot analyze(Path directory, BooleanSupplier cancelled) {
        return analyze(directory, cancelled, Mode.MODELS);
    }

    public FixtureSnapshot analyze(Path directory, AnalysisRun run) {
        return analyze(directory, run, Mode.MODELS);
    }

    public FixtureSnapshot analyzeWithReferences(Path directory, BooleanSupplier cancelled) {
        return analyze(directory, cancelled, Mode.REFERENCES);
    }

    public FixtureSnapshot analyzeWithResolution(Path directory, BooleanSupplier cancelled) {
        return analyze(directory, cancelled, Mode.RESOLUTION);
    }

    public FixtureSnapshot analyzeWithResolution(Path directory, AnalysisRun run) {
        return analyze(directory, run, Mode.RESOLUTION);
    }

    private FixtureSnapshot analyze(Path directory, BooleanSupplier cancelled, Mode mode) {
        return analyze(directory, new AnalysisRun(AnalysisOptions.DEFAULT, cancelled, ignored -> {}), mode);
    }

    private FixtureSnapshot analyze(Path directory, AnalysisRun input, Mode mode) {
        Path root = directory.toAbsolutePath().normalize();
        Thread worker = Thread.currentThread();
        BooleanSupplier stop = () -> input.cancelled().getAsBoolean() || worker.isInterrupted();
        var metrics = input.metrics();
        var run = new AnalysisRun(input.options(), stop, input.progress(), metrics);
        run.report(Stage.DISCOVERY, 0);
        var discovered = metrics.measure(Phase.DISCOVERY,
                () -> discovery.scan(root, stop, count -> run.report(Stage.DISCOVERY, count)));
        run.report(Stage.MODELS, 0);
        var modelsResult = metrics.measure(Phase.MODELS,
                () -> models.read(root, discovered.poms(), run, mode == Mode.RESOLUTION));
        var projects = modelsResult.projects();
        var resolutionIssues = modelsResult.effectiveGraphs().values().stream()
                .filter(module -> module.status() != AnalysisStatus.COMPLETE
                        && module.status() != AnalysisStatus.CANCELLED)
                .map(module -> new AnalysisIssue(AnalysisIssue.Code.RESOLUTION_INCOMPLETE, module.module()));
        var issues = Stream.of(discovered.issues().stream(),
                projects.stream().flatMap(project -> project.issues().stream()), resolutionIssues).flatMap(stream -> stream).distinct().toList();
        Optional<ReferenceGraph> graph = Optional.empty();
        ResolutionAnalysis resolution;
        if (mode != Mode.MODELS) {
            run.report(Stage.REFERENCES, 0);
            graph = Optional.of(metrics.measure(Phase.REFERENCES, () -> new ReferenceGraphBuilder(DESCRIPTOR_LIMIT)
                    .build(modelsResult.referenceInputs(), stop, count -> run.report(Stage.REFERENCES, count))));
            if (mode == Mode.RESOLUTION) {
                run.report(Stage.CORRELATION, 0);
                var referenceGraph = graph.orElseThrow();
                resolution = metrics.measure(Phase.CORRELATION,
                        () -> new EffectiveGraphCorrelator().correlate(referenceGraph, modelsResult.effectiveGraphs(), stop));
            } else {
                resolution = new ResolutionAnalysis(Map.of(), Map.of(), Map.of());
            }
        } else {
            resolution = new ResolutionAnalysis(Map.of(), Map.of(), Map.of());
        }

        AnalysisStatus status;
        if (stop.getAsBoolean()) {
            status = AnalysisStatus.CANCELLED;
        } else if (issues.isEmpty() && projects.stream().allMatch(project -> project.status() == ModelStatus.RESOLVED)
                && graph.map(ReferenceGraph::status).orElse(AnalysisStatus.COMPLETE) == AnalysisStatus.COMPLETE) {
            status = AnalysisStatus.COMPLETE;
        } else if (projects.stream().anyMatch(project ->
                project.status() == ModelStatus.RESOLVED || project.status() == ModelStatus.PARTIAL)) {
            status = AnalysisStatus.PARTIAL;
        } else {
            status = AnalysisStatus.FAILED;
        }
        if (LOG.isInfoEnabled()) {
            LOG.info("Analysis {}: {}", status, metrics.snapshot());
        }
        return new FixtureSnapshot(root, status, projects, issues, modelsResult.versionSources(),
                modelsResult.localRepositories(), graph, resolution);
    }

    private enum Mode {
        MODELS, REFERENCES, RESOLUTION
    }
}
