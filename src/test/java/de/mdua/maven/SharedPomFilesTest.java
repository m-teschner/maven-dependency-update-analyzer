package de.mdua.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import com.sun.net.httpserver.HttpServer;
import de.mdua.app.AnalysisMetrics;
import de.mdua.app.AnalysisOptions;
import de.mdua.app.AnalysisRun;
import de.mdua.discovery.PomDiscovery;
import de.mdua.domain.AnalysisStatus;
import de.mdua.domain.ArtifactKey;
import de.mdua.graph.ReferencePaths;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.maven.execution.DefaultMavenExecutionRequest;
import org.apache.maven.execution.MavenExecutionRequestPopulator;
import org.codehaus.plexus.DefaultPlexusContainer;
import org.eclipse.aether.DefaultRepositorySystemSession;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.repository.RepositoryPolicy;
import org.eclipse.aether.resolution.ArtifactRequest;
import org.eclipse.aether.resolution.ArtifactResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SharedPomFilesTest {
    private static final String RESOURCE = "/fixture/library/1/library-1.pom";
    @TempDir Path temporary;

    @Test
    void reusesProvenReleasePomAcrossLayoutsAndSessionsWithoutAnExtraGet() throws Exception {
        try (var first = new RepositoryFixture("one"); var second = new RepositoryFixture("one");
                var resolver = new ResolverFixture()) {
            var primary = first.repository("primary");
            var secondary = second.repository("secondary");
            var proof = new SharedPomFiles();
            var flat = resolver.session(proof);
            var expected = resolver.resolve(flat, primary);

            var split = resolver.split(resolver.session(proof), proof);
            var actual = resolver.resolve(split, primary, secondary);

            assertEquals(primary, actual.getRepository());
            assertEquals(expected.getArtifact().getFile(), actual.getArtifact().getFile());
            assertEquals(pom("one"), Files.readString(actual.getArtifact().getFile().toPath()));
            assertEquals(1, first.gets.get());
            assertEquals(0, second.gets.get());
            assertEquals(1, resolver.metrics.snapshot().reusedPomFiles());
        }
    }

    @Test
    void respectsRepositoryOrderEvenWhenAnEarlierSourceHasDifferentBytes() throws Exception {
        try (var first = new RepositoryFixture("one"); var second = new RepositoryFixture("two");
                var resolver = new ResolverFixture()) {
            var primary = first.repository("primary");
            var secondary = second.repository("secondary");
            var proof = new SharedPomFiles();
            var flat = resolver.session(proof);
            resolver.resolve(flat, primary);

            var actual = resolver.resolve(resolver.split(flat, proof), secondary, primary);

            assertEquals(secondary, actual.getRepository());
            assertEquals(pom("two"), Files.readString(actual.getArtifact().getFile().toPath()));
            assertEquals(1, first.gets.get());
            assertEquals(1, second.gets.get());
            assertEquals(0, resolver.metrics.snapshot().reusedPomFiles());
        }
    }

    @Test
    void repositoryIdAloneIsNotEvidenceForAnotherEndpoint() throws Exception {
        try (var first = new RepositoryFixture("one"); var second = new RepositoryFixture("two");
                var resolver = new ResolverFixture()) {
            var oldEndpoint = first.repository("shared");
            var newEndpoint = second.repository("shared");
            var proof = new SharedPomFiles();
            var flat = resolver.session(proof);
            resolver.resolve(flat, oldEndpoint);

            var actual = resolver.resolve(resolver.split(flat, proof), newEndpoint);

            assertEquals(newEndpoint, actual.getRepository());
            assertEquals(pom("two"), Files.readString(actual.getArtifact().getFile().toPath()));
            assertEquals(1, second.gets.get());
        }
    }

    @Test
    void fallsBackToMavenForUnprovenChangedOrForcedRefreshEntries() throws Exception {
        for (String scenario : List.of("unproven", "changed", "refresh")) {
            try (var endpoint = new RepositoryFixture("one"); var resolver = new ResolverFixture()) {
                var remote = endpoint.repository(scenario);
                var proof = new SharedPomFiles();
                var flat = resolver.session(proof);
                var baseline = resolver.resolve(flat, remote).getArtifact().getFile();
                if (scenario.equals("changed")) {
                    Files.writeString(baseline.toPath(), pom("two"));
                }

                var split = resolver.split(flat, scenario.equals("unproven") ? new SharedPomFiles() : proof);
                if (scenario.equals("refresh")) {
                    split.setUpdatePolicy(RepositoryPolicy.UPDATE_POLICY_ALWAYS);
                }
                var resolved = resolver.resolve(split, remote).getArtifact().getFile();

                assertNotEquals(baseline, resolved, scenario);
                assertEquals(pom("one"), Files.readString(resolved.toPath()), scenario);
                assertEquals(2, endpoint.gets.get(), scenario);
            }
        }
    }

    @Test
    void preservesTheFullAnalysisAndReferencePathWithFewerDownloads() throws Exception {
        try (var first = new RepositoryFixture("one"); var second = new RepositoryFixture("one")) {
            var primary = first.repository("primary");
            var secondary = second.repository("secondary");
            Path warmup = project("warmup", primary);
            Path project = project("project", primary, secondary);
            var analysis = analyzer("observed", primary);
            var warmupSnapshot = analysis.analyzeWithResolution(warmup, () -> false);
            assertEquals(AnalysisStatus.COMPLETE, warmupSnapshot.status());

            var run = new AnalysisRun(AnalysisOptions.DEFAULT, () -> false, ignored -> {});
            int beforeOptimized = first.gets.get() + second.gets.get();
            var optimized = analysis.analyzeWithResolution(project, run);
            int optimizedGets = first.gets.get() + second.gets.get() - beforeOptimized;

            int beforeBaseline = first.gets.get() + second.gets.get();
            var baseline = analyzer("baseline", primary).analyzeWithResolution(project, () -> false);
            int baselineGets = first.gets.get() + second.gets.get() - beforeBaseline;

            assertEquals(AnalysisStatus.COMPLETE, baseline.status());
            assertEquals(baseline.status(), optimized.status());
            assertEquals(baseline.resolution(), optimized.resolution());
            var target = new ArtifactKey("fixture", "one", "jar", Optional.empty());
            var expectedGraph = baseline.references().orElseThrow();
            var actualGraph = optimized.references().orElseThrow();
            var expectedEdge = expectedGraph.index().references(target).getFirst();
            var actualEdge = actualGraph.index().references(target).getFirst();
            assertEquals(expectedEdge.from().artifact(), actualEdge.from().artifact());
            assertEquals(expectedEdge.version(), actualEdge.version());
            var expectedSource = expectedEdge.declaration().declarationSource().orElseThrow();
            var actualSource = actualEdge.declaration().declarationSource().orElseThrow();
            assertEquals(expectedSource.path().getFileName(), actualSource.path().getFileName());
            assertEquals(expectedSource.line(), actualSource.line());
            assertEquals(new ReferencePaths(expectedGraph, expectedEdge).next(1).paths().getFirst().root().pom(),
                    new ReferencePaths(actualGraph, actualEdge).next(1).paths().getFirst().root().pom());
            assertEquals(2, baselineGets);
            assertEquals(0, optimizedGets);
            assertEquals(4, run.metrics().snapshot().reusedPomFiles());
        }
    }

    @Test
    void preservesAPomInstalledInTheStandardLocalRepository() throws Exception {
        try (var endpoint = new RepositoryFixture("one"); var resolver = new ResolverFixture()) {
            var remote = endpoint.repository("primary");
            Path local = resolver.localRepository.resolve(RESOURCE.substring(1));
            Files.createDirectories(local.getParent());
            Files.writeString(local, pom("local"));
            var proof = new SharedPomFiles();

            var result = resolver.resolve(resolver.split(resolver.session(proof), proof), remote);

            assertEquals(local, result.getArtifact().getFile().toPath());
            assertEquals(pom("local"), Files.readString(local));
            assertEquals(0, endpoint.gets.get());
        }
    }

    private Path project(String name, RemoteRepository... repositories) throws IOException {
        var declarations = new StringBuilder("<repositories>");
        for (var repository : repositories) {
            declarations.append("<repository><id>").append(repository.getId())
                    .append("</id><url>").append(repository.getUrl()).append("</url></repository>");
        }
        declarations.append("</repositories>");
        Path root = Files.createDirectory(temporary.resolve(name));
        Files.writeString(root.resolve("pom.xml"), """
                <project><modelVersion>4.0.0</modelVersion><groupId>fixture</groupId>
                  <artifactId>app</artifactId><version>1</version>
                  %s
                  <dependencies><dependency><groupId>fixture</groupId>
                    <artifactId>library</artifactId><version>1</version>
                  </dependency></dependencies>
                </project>
                """.formatted(declarations));
        return root;
    }

    private FixtureAnalysis analyzer(String cache, RemoteRepository primary) throws IOException {
        Path settings = Files.writeString(temporary.resolve(cache + ".xml"), """
                <settings><localRepository>%s</localRepository>
                  <mirrors><mirror><id>%s</id><mirrorOf>central</mirrorOf><url>%s</url></mirror></mirrors>
                </settings>
                """.formatted(temporary.resolve(cache), primary.getId(), primary.getUrl()));
        return new FixtureAnalysis(new PomDiscovery(),
                new FixtureProjectModels(Optional.of(settings), Optional.empty()));
    }

    private final class ResolverFixture implements AutoCloseable {
        private final DefaultPlexusContainer container;
        private final RepositorySystem resolver;
        private final Path localRepository;
        private final AnalysisMetrics metrics = new AnalysisMetrics();

        ResolverFixture() throws Exception {
            localRepository = Files.createTempDirectory(temporary, "cache-");
            container = MavenContext.newContainer();
            resolver = container.lookup(RepositorySystem.class);
        }

        RepositorySystemSession session(SharedPomFiles proof) throws Exception {
            var request = new DefaultMavenExecutionRequest().setLocalRepositoryPath(localRepository.toFile());
            container.lookup(MavenExecutionRequestPopulator.class).populateDefaults(request);
            return MavenContext.newSession(container, request, () -> false, metrics, proof::observe);
        }

        DefaultRepositorySystemSession split(RepositorySystemSession flat, SharedPomFiles proof) {
            return FixtureMavenContext.isolatedSession(resolver, flat, true, proof, metrics);
        }

        ArtifactResult resolve(RepositorySystemSession session, RemoteRepository... repositories) throws Exception {
            var pom = new DefaultArtifact("fixture:library:pom:1");
            return resolver.resolveArtifact(session, new ArtifactRequest(pom, List.of(repositories), "project"));
        }

        @Override
        public void close() {
            try {
                resolver.shutdown();
            } finally {
                container.dispose();
            }
        }
    }

    private static final class RepositoryFixture implements AutoCloseable {
        private final HttpServer server;
        private final AtomicInteger gets = new AtomicInteger();

        RepositoryFixture(String dependency) throws IOException, NoSuchAlgorithmException {
            var payloads = new HashMap<String, byte[]>();
            var poms = Map.of(RESOURCE, pom(dependency), "/fixture/" + dependency + "/1/" + dependency + "-1.pom",
                    """
                    <project><modelVersion>4.0.0</modelVersion><groupId>fixture</groupId>
                      <artifactId>%s</artifactId><version>1</version>
                    </project>
                    """.formatted(dependency));
            var sha1 = MessageDigest.getInstance("SHA-1");
            for (var entry : poms.entrySet()) {
                var content = entry.getValue().getBytes(StandardCharsets.UTF_8);
                payloads.put(entry.getKey(), content);
                payloads.put(entry.getKey() + ".sha1", HexFormat.of().formatHex(sha1.digest(content))
                        .getBytes(StandardCharsets.US_ASCII));
            }
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                try (exchange) {
                    String path = exchange.getRequestURI().getPath();
                    var content = payloads.get(path);
                    if (content == null) {
                        exchange.sendResponseHeaders(404, -1);
                    } else {
                        if (path.endsWith(".pom")) {
                            gets.incrementAndGet();
                        }
                        exchange.sendResponseHeaders(200, content.length);
                        exchange.getResponseBody().write(content);
                    }
                }
            });
            server.start();
        }

        RemoteRepository repository(String id) {
            return new RemoteRepository.Builder(id, "default", "http://127.0.0.1:" + server.getAddress().getPort())
                    .build();
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    private static String pom(String dependency) {
        return """
                <project><modelVersion>4.0.0</modelVersion><groupId>fixture</groupId>
                  <artifactId>library</artifactId><version>1</version><dependencies><dependency>
                  <groupId>fixture</groupId><artifactId>%s</artifactId><version>1</version>
                  </dependency></dependencies></project>
                """.formatted(dependency);
    }
}
