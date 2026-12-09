package de.mdua.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import de.mdua.app.AnalysisMetrics.Phase;
import de.mdua.app.AnalysisMetrics.Snapshot;
import de.mdua.app.AnalysisOptions;
import de.mdua.app.AnalysisRun;
import de.mdua.discovery.PomDiscovery;
import de.mdua.domain.AnalysisStatus;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

@EnabledIfSystemProperty(named = "mdua.performance-tests", matches = "true")
class AnalysisPerformanceTest {
    private static final int SAMPLES = 5;
    private static final int DELAY_MILLIS = 15;
    @TempDir Path temporary;

    @Test
    void measuresColdAndWarmedRepositoriesWithoutInternet() throws Exception {
        var artifacts = new HashMap<String, byte[]>();
        for (int i = 0; i < 30; i++) {
            String artifact = "library-" + i;
            String dependencies = i < 29 ? dependency("library-" + (i + 1)) : "";
            artifacts.put("/fixture/" + artifact + "/1/" + artifact + "-1.pom",
                    pom(artifact, dependencies).getBytes(StandardCharsets.UTF_8));
        }
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try (var executor = Executors.newFixedThreadPool(4)) {
            server.setExecutor(executor);
            server.createContext("/", exchange -> serve(exchange, artifacts));
            server.start();
            try {
                String repository = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
                benchmark("small", 1, 27, repository);
                benchmark("multi", 6, 0, repository);
            } finally {
                server.stop(0);
            }
        }
    }

    private void benchmark(String name, int modules, int firstLibrary, String repository) throws IOException {
        Path workspace = Files.createDirectory(temporary.resolve(name));
        for (int module = 0; module < modules; module++) {
            Path directory = Files.createDirectory(workspace.resolve("module-" + module));
            Files.writeString(directory.resolve("pom.xml"), pom("module-" + module,
                    dependency("library-" + (firstLibrary + module))));
        }
        var cold = new ArrayList<Snapshot>();
        var warm = new ArrayList<Snapshot>();
        var warmWithoutModels = new ArrayList<Snapshot>();
        for (int sample = -1; sample < SAMPLES; sample++) {
            Path settings = temporary.resolve(name + "-settings-" + sample + ".xml");
            Files.writeString(settings, """
                    <settings><localRepository>%s</localRepository>
                      <mirrors><mirror><id>fixture</id><mirrorOf>*</mirrorOf><url>%s</url></mirror></mirrors>
                    </settings>
                    """.formatted(temporary.resolve(name + "-cache-" + sample), repository));
            var analysis = new FixtureAnalysis(new PomDiscovery(),
                    new FixtureProjectModels(Optional.of(settings), Optional.empty()));
            var coldRun = measure(analysis, workspace, modules);
            var uncachedAnalysis = new FixtureAnalysis(new PomDiscovery(),
                    new FixtureProjectModels(Optional.of(settings), Optional.empty()));
            var first = sample % 2 == 0 ? analysis : uncachedAnalysis;
            var second = sample % 2 == 0 ? uncachedAnalysis : analysis;
            var firstRun = measure(first, workspace, modules);
            var secondRun = measure(second, workspace, modules);
            var warmRun = sample % 2 == 0 ? firstRun : secondRun;
            var warmWithoutModelRun = sample % 2 == 0 ? secondRun : firstRun;
            assertTrue(coldRun.transfers() > 0);
            assertEquals(0, warmRun.transfers());
            assertEquals(0, warmWithoutModelRun.transfers());
            assertEquals(30 - firstLibrary, warmRun.descriptors());
            assertEquals(warmRun.descriptors(), warmRun.reusedDescriptorModels());
            assertEquals(0, warmWithoutModelRun.reusedDescriptorModels());
            if (sample >= 0) {
                cold.add(coldRun);
                warm.add(warmRun);
                warmWithoutModels.add(warmWithoutModelRun);
            }
        }
        print(name + " cold", cold);
        print(name + " warm, empty model cache", warmWithoutModels);
        print(name + " warm, populated model cache", warm);
    }

    private static Snapshot measure(FixtureAnalysis analysis, Path workspace, int modules) {
        var run = new AnalysisRun(AnalysisOptions.DEFAULT, () -> false, ignored -> {});
        var snapshot = analysis.analyzeWithResolution(workspace, run);
        assertEquals(AnalysisStatus.COMPLETE, snapshot.status(), () -> snapshot.issues() + " / "
                + snapshot.references().orElseThrow().issues());
        assertEquals(modules, snapshot.projects().size());
        return run.metrics().snapshot();
    }

    private static void print(String name, List<Snapshot> samples) {
        System.out.println(name + " median (ms), " + samples.getFirst().descriptors() + " descriptors");
        for (Phase phase : samples.getFirst().durations().keySet().stream().sorted().toList()) {
            var median = samples.stream().map(snapshot -> snapshot.durations().get(phase))
                    .sorted().skip(SAMPLES / 2).findFirst().orElseThrow();
            System.out.printf("  %s %.1f%n", phase, median.toNanos() / 1_000_000.0);
        }
        System.out.println("  transfers " + samples.stream().mapToLong(Snapshot::transfers)
                .sorted().skip(SAMPLES / 2).findFirst().orElseThrow());
        System.out.println("  reused descriptor models " + samples.getFirst().reusedDescriptorModels());
    }

    private static void serve(HttpExchange exchange, Map<String, byte[]> artifacts) throws IOException {
        try (exchange) {
            var pom = artifacts.get(exchange.getRequestURI().getPath());
            if (pom == null) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            try {
                Thread.sleep(Duration.ofMillis(DELAY_MILLIS));
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                return;
            }
            exchange.sendResponseHeaders(200, pom.length);
            exchange.getResponseBody().write(pom);
        }
    }

    private static String pom(String artifact, String dependencies) {
        return """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>fixture</groupId><artifactId>%s</artifactId><version>1</version>
                  <dependencies>%s</dependencies>
                </project>
                """.formatted(artifact, dependencies);
    }

    private static String dependency(String artifact) {
        return "<dependency><groupId>fixture</groupId><artifactId>" + artifact
                + "</artifactId><version>1</version></dependency>";
    }
}
