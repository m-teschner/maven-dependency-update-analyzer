package de.mdua.app;

import de.mdua.app.SelectedDependencies.Coordinate;
import de.mdua.app.VersionDependencyLookup.Request;
import de.mdua.graph.ReferenceGraph;
import de.mdua.graph.ResolutionAnalysis;
import de.mdua.graph.ResolvedBranch;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Shares candidate resolutions within the current analysis, including requests already in progress. */
public final class VersionDependencyCache {
    public static final int MAX_CONCURRENT_RESOLUTIONS = 2;
    private static final long BACKGROUND_START_INTERVAL_MS = 750;
    private static final int CAPACITY = 24;
    private static final int MAX_CACHED_OCCURRENCES = 50_000;
    private final VersionDependencyLookup lookup;
    private final Executor executor;
    private final ScheduledExecutorService scheduler;
    private final Function<Request, Consumer<ResolutionState>> observeResolution;
    private final Map<Request, Entry> requests = new LinkedHashMap<>();
    private final Map<Request, Result> completed = new LinkedHashMap<>(CAPACITY, 0.75f, true);
    private int activeTasks;
    private boolean backgroundStartDelayed;
    private int cachedOccurrences;

    public VersionDependencyCache(VersionDependencyLookup lookup, Executor executor, ScheduledExecutorService scheduler) {
        this(lookup, executor, scheduler, request -> state -> {});
    }

    public VersionDependencyCache(VersionDependencyLookup lookup, Executor executor, ScheduledExecutorService scheduler,
            Function<Request, Consumer<ResolutionState>> observeResolution) {
        this.lookup = lookup;
        this.executor = executor;
        this.scheduler = scheduler;
        this.observeResolution = observeResolution;
    }

    public synchronized Subscription request(Request request, boolean selected) {
        var cached = completed.get(request);
        if (cached != null) {
            return new Subscription(CompletableFuture.completedFuture(cached), () -> {});
        }
        var entry = requests.computeIfAbsent(request, key -> new Entry(observeResolution.apply(key)));
        entry.subscribers++;
        if (selected) {
            entry.selectedSubscribers++;
        }
        dispatch();
        return new Subscription(entry.result, () -> release(request, entry, selected));
    }

    public synchronized void clear() {
        var entries = List.copyOf(requests.values());
        requests.clear();
        completed.clear();
        cachedOccurrences = 0;
        entries.forEach(Entry::cancel);
    }

    private synchronized void release(Request request, Entry entry, boolean selected) {
        if (selected) {
            entry.selectedSubscribers--;
        }
        if (--entry.subscribers == 0 && requests.remove(request, entry)) {
            entry.cancel();
        }
    }

    private void dispatch() {
        while (activeTasks < MAX_CONCURRENT_RESOLUTIONS) {
            var next = requests.entrySet().stream()
                    .filter(item -> item.getValue().task == null && item.getValue().selectedSubscribers > 0)
                    .findFirst();
            boolean background = next.isEmpty();
            if (background && !backgroundStartDelayed) {
                next = requests.entrySet().stream().filter(item -> item.getValue().task == null).findFirst();
            }
            if (next.isEmpty()) {
                return;
            }
            var work = next.orElseThrow();
            var request = work.getKey();
            var entry = work.getValue();
            entry.task = new FutureTask<>(() -> {
                resolve(request, entry);
                return null;
            });
            activeTasks++;
            if (background) {
                backgroundStartDelayed = true;
            }
            try {
                executor.execute(() -> runTask(request, entry, background));
            } catch (RejectedExecutionException exception) {
                activeTasks--;
                if (background) {
                    backgroundStartDelayed = false;
                }
                finish(request, entry, null, exception);
            }
        }
    }

    private void runTask(Request request, Entry entry, boolean background) {
        try {
            if (background) {
                if (entry.task.isCancelled()) {
                    backgroundDelayElapsed();
                } else {
                    // Measure the interval from when a worker starts, not from submission.
                    scheduler.schedule(this::backgroundDelayElapsed, BACKGROUND_START_INTERVAL_MS,
                            TimeUnit.MILLISECONDS);
                }
            }
            entry.task.run();
        } catch (RejectedExecutionException exception) {
            finish(request, entry, null, exception);
            backgroundDelayElapsed();
        } finally {
            taskExited();
        }
    }

    private synchronized void backgroundDelayElapsed() {
        backgroundStartDelayed = false;
        dispatch();
    }

    private synchronized void taskExited() {
        // A cancelled resolution still occupies a slot until Maven has finished cleaning up.
        activeTasks--;
        dispatch();
    }

    private void resolve(Request request, Entry entry) {
        entry.observer.accept(ResolutionState.RUNNING);
        BooleanSupplier cancelled = () -> entry.task.isCancelled() || Thread.currentThread().isInterrupted();
        try {
            var tree = lookup.dependencies(request, cancelled).tree();
            if (cancelled.getAsBoolean()) {
                throw new CancellationException();
            }
            var branch = tree.resolution().branch(tree.graph(), request.module(), request.artifact());
            var coordinates = branch.artifacts().stream().map(Coordinate::from).collect(Collectors.toUnmodifiableSet());
            finish(request, entry, new Result(tree.graph(), tree.resolution(), branch, coordinates), null);
        } catch (Exception exception) {
            finish(request, entry, null, exception);
        }
    }

    private void finish(Request request, Entry entry, Result result, Exception failure) {
        synchronized (this) {
            if (!requests.remove(request, entry)) {
                return;
            }
            if (result != null && result.branch().complete()) {
                retain(request, result);
            }
        }
        if (failure != null) {
            entry.result.completeExceptionally(failure);
        } else {
            entry.result.complete(result);
        }
    }

    private void retain(Request request, Result result) {
        int occurrences = result.occurrences();
        if (occurrences <= MAX_CACHED_OCCURRENCES) {
            completed.put(request, result);
            cachedOccurrences += occurrences;
            var oldest = completed.values().iterator();
            while (completed.size() > CAPACITY || cachedOccurrences > MAX_CACHED_OCCURRENCES) {
                cachedOccurrences -= oldest.next().occurrences();
                oldest.remove();
            }
        }
    }

    public record Result(ReferenceGraph graph, ResolutionAnalysis resolution, ResolvedBranch branch,
                         Set<Coordinate> coordinates) {
        private int occurrences() {
            return resolution.reachable().values().stream().mapToInt(Set::size).sum();
        }
    }

    public enum ResolutionState { RUNNING, COMPLETE, PARTIAL, FAILED, CANCELLED }

    public static final class Subscription implements AutoCloseable {
        private final CompletionStage<Result> result;
        private final Runnable release;
        private final AtomicBoolean closed = new AtomicBoolean();

        private Subscription(CompletableFuture<Result> result, Runnable release) {
            this.result = result.minimalCompletionStage();
            this.release = release;
        }

        public CompletionStage<Result> result() {
            return result;
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                release.run();
            }
        }
    }

    private static final class Entry {
        private final CompletableFuture<Result> result = new CompletableFuture<>();
        private final Consumer<ResolutionState> observer;
        private FutureTask<Void> task;
        private int subscribers;
        private int selectedSubscribers;

        private Entry(Consumer<ResolutionState> observer) {
            this.observer = observer;
            result.whenComplete((resolved, failure) -> {
                if (failure instanceof CancellationException) {
                    observer.accept(ResolutionState.CANCELLED);
                } else if (failure != null) {
                    observer.accept(ResolutionState.FAILED);
                } else {
                    observer.accept(resolved.branch().complete() ? ResolutionState.COMPLETE : ResolutionState.PARTIAL);
                }
            });
        }

        private void cancel() {
            if (task != null) {
                task.cancel(true);
            }
            result.cancel(false);
        }
    }
}
