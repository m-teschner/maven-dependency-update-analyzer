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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

/** Shares candidate resolutions within the current analysis, including requests already in progress. */
public final class VersionDependencyCache {
    private static final int CAPACITY = 24;
    private static final int MAX_CACHED_OCCURRENCES = 50_000;
    private final VersionDependencyLookup lookup;
    private final Executor catalogExecutor;
    private final Executor selectionExecutor;
    private final Map<Request, Entry> running = new LinkedHashMap<>();
    private final Map<Request, Result> completed = new LinkedHashMap<>(CAPACITY, 0.75f, true);
    private int cachedOccurrences;

    public VersionDependencyCache(VersionDependencyLookup lookup, Executor catalogExecutor, Executor selectionExecutor) {
        this.lookup = lookup;
        this.catalogExecutor = catalogExecutor;
        this.selectionExecutor = selectionExecutor;
    }

    public synchronized Subscription request(Request request, boolean selected) {
        var cached = completed.get(request);
        if (cached != null) {
            return new Subscription(CompletableFuture.completedFuture(cached), () -> {});
        }
        var active = running.get(request);
        if (active != null) {
            return subscribe(request, active);
        }
        var entry = new Entry();
        running.put(request, entry);
        var subscription = subscribe(request, entry);
        entry.task = new FutureTask<>(() -> {
            resolve(request, entry);
            return null;
        });
        try {
            (selected ? selectionExecutor : catalogExecutor).execute(entry.task);
        } catch (RejectedExecutionException exception) {
            finish(request, entry, null, exception);
        }
        return subscription;
    }

    public synchronized void clear() {
        var entries = List.copyOf(running.values());
        running.clear();
        completed.clear();
        cachedOccurrences = 0;
        entries.forEach(Entry::cancel);
    }

    private Subscription subscribe(Request request, Entry entry) {
        entry.subscribers++;
        return new Subscription(entry.result, () -> release(request, entry));
    }

    private synchronized void release(Request request, Entry entry) {
        if (--entry.subscribers == 0 && running.remove(request, entry)) {
            entry.cancel();
        }
    }

    private void resolve(Request request, Entry entry) {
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
            if (!running.remove(request, entry)) {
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
        private FutureTask<Void> task;
        private int subscribers;

        private void cancel() {
            task.cancel(true);
            result.cancel(false);
        }
    }
}
