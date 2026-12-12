package de.mdua.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mdua.app.VersionDependencyLookup.Request;
import de.mdua.domain.ArtifactKey;
import de.mdua.domain.ArtifactVersion;
import de.mdua.graph.DependencyTreeGraph;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class VersionDependencyCacheTest {
    private static final Path POM = Path.of("fixture", "pom.xml");

    @Test
    void sharesWorkAndUsesTheInteractiveExecutorForNewSelections() {
        var catalog = new ArrayDeque<Runnable>();
        var interactive = new ArrayDeque<Runnable>();
        var calls = new AtomicInteger();
        var cache = new VersionDependencyCache((request, cancelled) -> {
            calls.incrementAndGet();
            return result(request, false);
        }, catalog::add, interactive::add);
        var request = request("2");
        try (var background = cache.request(request, false);
                var selection = cache.request(request, true);
                var otherSelection = cache.request(request("3"), true)) {
            var shared = selection.result().toCompletableFuture();
            assertEquals(1, catalog.size());
            assertEquals(1, interactive.size());
            background.close();
            assertFalse(shared.isDone());
            interactive.remove().run();
            assertTrue(otherSelection.result().toCompletableFuture().isDone());
            catalog.remove().run();
            try (var reused = cache.request(request, true)) {
                assertSame(shared.join(), reused.result().toCompletableFuture().join());
            }
            assertEquals(2, calls.get());
        }
    }

    @Test
    void cancelsUnobservedWorkAndInvalidatesAcrossAnalyses() {
        var tasks = new ArrayDeque<Runnable>();
        var calls = new AtomicInteger();
        var cache = new VersionDependencyCache((request, cancelled) -> {
            calls.incrementAndGet();
            return result(request, false);
        }, tasks::add, tasks::add);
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
        }, Runnable::run, Runnable::run);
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
