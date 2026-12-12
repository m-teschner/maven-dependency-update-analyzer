package de.mdua.app;

import java.time.Duration;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

/** Measurements for one run. Only transfer callbacks may update the counters from other threads. */
public final class AnalysisMetrics {
    public enum Phase {
        DISCOVERY, MODELS, RESOLUTION, REFERENCES, CORRELATION,
        DESCRIPTOR_RESOLUTION, DESCRIPTOR_MODEL, VERSION_LOOKUP, MAVEN_TREE, GRAPH_BUILD
    }

    private final Map<Phase, Duration> durations = new EnumMap<>(Phase.class);
    private final LongAdder transfers = new LongAdder();
    private final LongAdder timeouts = new LongAdder();
    private final LongAdder reusedPomFiles = new LongAdder();
    private int descriptors;
    private int reusedDescriptorModels;

    public <T, E extends Exception> T measure(Phase phase, Work<T, E> work) throws E {
        long start = System.nanoTime();
        try {
            return work.get();
        } finally {
            durations.merge(phase, Duration.ofNanos(System.nanoTime() - start), Duration::plus);
        }
    }

    @FunctionalInterface
    public interface Work<T, E extends Exception> {
        T get() throws E;
    }

    public void descriptor() {
        descriptors++;
    }

    public void reuseDescriptorModel() {
        reusedDescriptorModels++;
    }

    public void transfer() {
        transfers.increment();
    }

    public void timeout() {
        timeouts.increment();
    }

    public void reusePomFile() {
        reusedPomFiles.increment();
    }

    public Snapshot snapshot() {
        var exclusive = new EnumMap<Phase, Duration>(durations);
        var resolution = exclusive.getOrDefault(Phase.RESOLUTION, Duration.ZERO);
        exclusive.computeIfPresent(Phase.MODELS, (phase, duration) -> duration.minus(resolution));
        return new Snapshot(exclusive, descriptors, transfers.sum(), timeouts.sum(), reusedPomFiles.sum(),
                reusedDescriptorModels);
    }

    public record Snapshot(Map<Phase, Duration> durations, int descriptors, long transfers, long timeouts,
                           long reusedPomFiles, int reusedDescriptorModels) {
        public Snapshot {
            durations = Map.copyOf(durations);
        }
    }
}
