package de.mdua.app;

import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

public record AnalysisRun(AnalysisOptions options, BooleanSupplier cancelled, Consumer<AnalysisProgress> progress,
                          AnalysisMetrics metrics) {
    public AnalysisRun(AnalysisOptions options, BooleanSupplier cancelled, Consumer<AnalysisProgress> progress) {
        this(options, cancelled, progress, new AnalysisMetrics());
    }

    public void report(AnalysisProgress.Stage stage, int count) {
        progress.accept(new AnalysisProgress(stage, count));
    }
}
