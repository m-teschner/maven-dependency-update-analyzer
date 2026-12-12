package de.mdua.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mdua.app.VersionDependencyLookup.Request;
import de.mdua.domain.ArtifactKey;
import de.mdua.domain.ArtifactVersion;
import de.mdua.graph.DependencyTreeGraph;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class VersionDependencyCacheTest {
    private static final Path POM = Path.of("fixture", "pom.xml");
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();

    @AfterEach
    void stopScheduler() {
        scheduler.shutdownNow();
    }

    @Test
    void staggersBackgroundWorkAndPromotesASelectionDuringTheDelay() throws Exception {
        var tasks = new LinkedBlockingDeque<Runnable>();
        var allowWakeup = new CountDownLatch(1);
        var delay = new AtomicLong();
        try (var timer = new ScheduledThreadPoolExecutor(1) {
            @Override
            public ScheduledFuture<?> schedule(Runnable command, long interval, TimeUnit unit) {
                delay.set(unit.toMillis(interval));
                return super.schedule(() -> {
                    try {
                        allowWakeup.await();
                        command.run();
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                    }
                }, interval, unit);
            }
        }) {
            var cache = new VersionDependencyCache((request, cancelled) -> result(request, false), tasks::add, timer);
            var selected = request("3");
            try (var first = cache.request(request("2"), false);
                    var second = cache.request(selected, false);
                    var third = cache.request(request("4"), false)) {
                assertEquals(1, tasks.size());
                tasks.remove().run();
                assertEquals(750, delay.get());
                assertTrue(tasks.isEmpty());

                try (var manual = cache.request(selected, true)) {
                    assertEquals(1, tasks.size());
                    tasks.remove().run();
                    assertSame(second.result().toCompletableFuture().join(),
                            manual.result().toCompletableFuture().join());
                    assertTrue(tasks.isEmpty());
                }

                allowWakeup.countDown();
                var next = tasks.poll(5, TimeUnit.SECONDS);
                assertNotNull(next);
                next.run();
                assertTrue(third.result().toCompletableFuture().join().branch().complete());
            } finally {
                allowWakeup.countDown();
                timer.shutdownNow();
            }
        }
    }

    @Test
    void promotesTheSelectedRequestAndSharesQueuedAndRunningWork() {
        var tasks = new ArrayDeque<Runnable>();
        var calls = new ArrayList<String>();
        var cache = new VersionDependencyCache((request, cancelled) -> {
            calls.add(request.artifact().version());
            return result(request, false);
        }, tasks::add, scheduler);
        var selectedRequest = request("5");
        try (var first = cache.request(request("2"), true);
                var second = cache.request(request("3"), true);
                var waiting = cache.request(request("4"), false);
                var queuedSelection = cache.request(selectedRequest, false);
                var selected = cache.request(selectedRequest, true)) {
            assertEquals(2, tasks.size());
            tasks.remove().run();
            assertEquals(2, tasks.size());
            try (var joined = cache.request(selectedRequest, true)) {
                tasks.remove().run();
                tasks.remove().run();
                assertEquals(List.of("2", "3", "5"), calls);
                assertFalse(waiting.result().toCompletableFuture().isDone());
                assertSame(selected.result().toCompletableFuture().join(), joined.result().toCompletableFuture().join());
                assertSame(selected.result().toCompletableFuture().join(),
                        queuedSelection.result().toCompletableFuture().join());
            }
            tasks.remove().run();
            assertEquals(List.of("2", "3", "5", "4"), calls);
        }
    }

    @Test
    void waitsForCancelledWorkToExitBeforeStartingTheNextSelection() throws Exception {
        var tasks = new LinkedBlockingDeque<Runnable>();
        var started = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var allowExit = new CountDownLatch(1);
        var cache = new VersionDependencyCache((request, cancelled) -> {
            if (request.artifact().version().equals("2")) {
                started.countDown();
                try {
                    allowExit.await();
                } catch (InterruptedException exception) {
                    interrupted.countDown();
                    try {
                        allowExit.await();
                    } catch (InterruptedException again) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
            return result(request, false);
        }, tasks::add, scheduler);
        try (var abandoned = cache.request(request("2"), true);
                var other = cache.request(request("3"), true);
                var selected = cache.request(request("4"), true)) {
            Thread worker = Thread.ofPlatform().daemon().start(tasks.remove());
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS));
                abandoned.close();
                assertTrue(interrupted.await(5, TimeUnit.SECONDS));
                assertEquals(1, tasks.size());
                assertFalse(selected.result().toCompletableFuture().isDone());
            } finally {
                allowExit.countDown();
                assertTrue(worker.join(Duration.ofSeconds(5)));
            }
            assertEquals(2, tasks.size());
            tasks.removeLast().run();
            assertTrue(selected.result().toCompletableFuture().join().branch().complete());
            tasks.remove().run();
        }
    }

    @Test
    void cancelsUnobservedWorkAndInvalidatesAcrossAnalyses() {
        var tasks = new ArrayDeque<Runnable>();
        var calls = new AtomicInteger();
        var cache = new VersionDependencyCache((request, cancelled) -> {
            calls.incrementAndGet();
            return result(request, false);
        }, tasks::add, scheduler);
        var request = request("2");
        try (var abandoned = cache.request(request, false)) {
            abandoned.close();
            tasks.remove().run();
            assertTrue(abandoned.result().toCompletableFuture().isCompletedExceptionally());
        }
        assertEquals(0, calls.get());
        try (var completed = cache.request(request, false);
                var obsolete = cache.request(request("3"), true)) {
            tasks.remove().run();
            assertTrue(completed.result().toCompletableFuture().isDone());
            cache.clear();
            tasks.remove().run();
            assertTrue(obsolete.result().toCompletableFuture().isCompletedExceptionally());
        }
        try (var fresh = cache.request(request, true)) {
            tasks.remove().run();
            assertTrue(fresh.result().toCompletableFuture().isDone());
        }
        assertEquals(2, calls.get());
    }

    @Test
    void retriesFailuresAndPartialResults() {
        var calls = new AtomicInteger();
        var cache = new VersionDependencyCache((request, cancelled) -> {
            int attempt = calls.incrementAndGet();
            if (attempt == 1) {
                throw new IOException("fixture");
            }
            return result(request, attempt == 2);
        }, Runnable::run, scheduler);
        var request = request("2");
        try (var failed = cache.request(request, true);
                var partial = cache.request(request, true);
                var complete = cache.request(request, true);
                var reused = cache.request(request, true)) {
            assertThrows(CompletionException.class, () -> failed.result().toCompletableFuture().join());
            assertFalse(partial.result().toCompletableFuture().join().branch().complete());
            assertTrue(complete.result().toCompletableFuture().join().branch().complete());
            assertSame(complete.result().toCompletableFuture().join(), reused.result().toCompletableFuture().join());
        }
        assertEquals(3, calls.get());
    }

    private static Request request(String version) {
        var artifact = new ArtifactVersion(new ArtifactKey("fixture", "library", "jar", Optional.empty()), version);
        return new Request(POM.getParent(), POM, artifact, AnalysisOptions.DEFAULT);
    }

    private static VersionDependencyLookup.Result result(Request request, boolean partial) {
        var entry = new DependencyTreeGraph.Entry(-1, request.artifact(), "compile", Optional.empty(), false,
                Optional.empty());
        return VersionDependencyLookup.Result.from(new DependencyTreeGraph.Module(POM, List.of(entry)), partial);
    }
}
