package de.mdua.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mdua.app.AnalysisMetrics.Phase;
import de.mdua.app.AnalysisOptions;
import de.mdua.app.AnalysisRun;
import de.mdua.app.AnalysisSnapshot;
import de.mdua.app.ProjectAnalysisService;
import de.mdua.domain.AnalysisStatus;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

@EnabledIfSystemProperty(named = "mdua.analysis.benchmark.repository", matches = ".+")
class ProductionAnalysisPerformanceTest {
    private static final int SAMPLES = 5;
    private static final int MODULES = 6;
    private static final int LIBRARIES = 30;
    private static final String GROUP = "de.mdua.benchmark";
    private static final String GROUP_PATH = "de/mdua/benchmark/";
    private static final Path TREE_PLUGIN = Path.of("org/apache/maven/plugins/maven-dependency-plugin/3.11.0",
            "maven-dependency-plugin-3.11.0.jar");
    @TempDir Path temporary;

    @Test
    void measuresRealModelBuildingMavenTreeAndGraphWithColdAndWarmRepositories() throws IOException {
        Path tools = Path.of(System.getProperty("mdua.analysis.benchmark.repository")).toRealPath();
        assertTrue(Files.isRegularFile(tools.resolve(TREE_PLUGIN)), "The source repository must contain dependency:tree");
        Path fixtures = Files.createDirectory(temporary.resolve("fixtures"));
        Path reactor = createReactor(fixtures);
        Path settings = Files.writeString(temporary.resolve("settings.xml"), settings(tools, fixtures));
        Path globals = Files.writeString(temporary.resolve("global-settings.xml"), "<settings/>");
        var analysis = new ProjectAnalysisService(new MavenProjectModels(Optional.of(settings), Optional.of(globals)));
        var cold = new ArrayList<Timings>();
        var warm = new ArrayList<Timings>();

        for (int sample = 0; sample <= SAMPLES; sample++) {
            Path repository = Files.createDirectory(temporary.resolve("cache-" + sample));
            var options = new AnalysisOptions(Optional.of(settings), List.of(), List.of(), false, true,
                    Optional.of(repository));
            assertFalse(Files.exists(repository.resolve(TREE_PLUGIN)));
            assertFalse(Files.exists(repository.resolve(GROUP_PATH)));
            var first = measure(analysis, reactor, options);
            assertTrue(Files.isRegularFile(repository.resolve(TREE_PLUGIN)));
            assertTrue(Files.isRegularFile(repository.resolve(GROUP_PATH + "bom/1/bom-1.pom")));
            assertTrue(Files.isRegularFile(repository.resolve(GROUP_PATH + "library-29/1/library-29-1.pom")));
            var second = measure(analysis, reactor, options);
            assertEquals(first.result().projects(), second.result().projects());
            assertEquals(first.result().selectedDependencies(), second.result().selectedDependencies());
            assertEquals(first.result().references().orElseThrow().outgoing(),
                    second.result().references().orElseThrow().outgoing());
            if (sample > 0) {
                cold.add(first.timings());
                warm.add(second.timings());
                print("cold-" + sample, first.timings());
                print("warm-" + sample, second.timings());
            }
        }
        System.out.println("Median in ms (models, dependency:tree, graph, total)");
        print("cold", Timings.median(cold));
        print("warm", Timings.median(warm));
    }

    private Path createReactor(Path fixtures) throws IOException {
        for (int index = 0; index < LIBRARIES; index++) {
            String next = index + 1 == LIBRARIES ? "" : dependencies(dependency("library-" + (index + 1), ""));
            writeArtifact(fixtures, "library-" + index, next);
        }
        var managed = new StringBuilder();
        var modules = new StringBuilder();
        Path reactor = Files.createDirectory(temporary.resolve("reactor"));
        for (int index = 0; index < MODULES; index++) {
            String module = "module-" + index;
            String library = "library-" + index;
            modules.append("<module>").append(module).append("</module>");
            managed.append(dependency(library, ""));
            Path directory = Files.createDirectory(reactor.resolve(module));
            Files.writeString(directory.resolve("pom.xml"), pom(module, """
                    <dependencyManagement><dependencies>%s</dependencies></dependencyManagement>
                    %s
                    """.formatted(dependency("bom", "<type>pom</type><scope>import</scope>"),
                            dependencies("<dependency><groupId>" + GROUP + "</groupId><artifactId>" + library
                                    + "</artifactId></dependency>"))));
        }
        writeArtifact(fixtures, "bom", "<packaging>pom</packaging><dependencyManagement>"
                + dependencies(managed.toString()) + "</dependencyManagement>");
        Files.writeString(reactor.resolve("pom.xml"), pom("reactor", "<packaging>pom</packaging>"
                + "<modules>" + modules + "</modules>"));
        return reactor;
    }

    private static void writeArtifact(Path fixtures, String artifact, String body) throws IOException {
        Path directory = Files.createDirectories(fixtures.resolve(GROUP_PATH + artifact + "/1"));
        Files.writeString(directory.resolve(artifact + "-1.pom"), pom(artifact, body));
    }

    private static String settings(Path tools, Path fixtures) {
        String toolsUrl = tools.toUri().toASCIIString().replace("&", "&amp;");
        String fixtureUrl = fixtures.toUri().toASCIIString().replace("&", "&amp;");
        String central = "<id>central</id><url>" + toolsUrl + "</url>"
                + "<releases><checksumPolicy>ignore</checksumPolicy></releases>";
        return """
                <settings>
                  <mirrors><mirror><id>benchmark-tools</id><url>%s</url>
                    <mirrorOf>*,!benchmark-fixtures</mirrorOf>
                  </mirror></mirrors>
                  <profiles><profile><id>benchmark</id>
                  <repositories>
                    <repository><id>benchmark-fixtures</id><url>%s</url>
                      <releases><checksumPolicy>ignore</checksumPolicy></releases>
                    </repository>
                    <repository>%s</repository>
                  </repositories>
                  <pluginRepositories><pluginRepository>%s</pluginRepository></pluginRepositories>
                </profile></profiles><activeProfiles><activeProfile>benchmark</activeProfile></activeProfiles></settings>
                """.formatted(toolsUrl, fixtureUrl, central, central);
    }

    private static String pom(String artifact, String body) {
        return """
                <project><modelVersion>4.0.0</modelVersion><groupId>%s</groupId>
                  <artifactId>%s</artifactId><version>1</version>%s
                </project>
                """.formatted(GROUP, artifact, body);
    }

    private static String dependency(String artifact, String extra) {
        return "<dependency><groupId>" + GROUP + "</groupId><artifactId>" + artifact
                + "</artifactId><version>1</version>" + extra + "</dependency>";
    }

    private static String dependencies(String declarations) {
        return "<dependencies>" + declarations + "</dependencies>";
    }

    private static Sample measure(ProjectAnalysisService analysis, Path reactor, AnalysisOptions options) {
        var run = new AnalysisRun(options, () -> false, ignored -> {});
        long start = System.nanoTime();
        var result = analysis.analyze(reactor, run);
        long total = System.nanoTime() - start;
        assertEquals(AnalysisStatus.COMPLETE, result.status(), () -> result.issues().toString());
        assertEquals(MODULES + 1, result.projects().size());
        assertEquals(LIBRARIES, result.selectedDependencies().size());
        var durations = run.metrics().snapshot().durations();
        return new Sample(result, new Timings(durations.get(Phase.MODELS).toNanos(),
                durations.get(Phase.MAVEN_TREE).toNanos(), durations.get(Phase.GRAPH_BUILD).toNanos(), total));
    }

    private static void print(String label, Timings times) {
        System.out.printf(Locale.ROOT, "%s %.3f %.3f %.3f %.3f%n", label,
                times.models() / 1e6, times.tree() / 1e6, times.graph() / 1e6, times.total() / 1e6);
    }

    private record Sample(AnalysisSnapshot result, Timings timings) {}

    private record Timings(long models, long tree, long graph, long total) {
        private static Timings median(List<Timings> values) {
            int middle = values.size() / 2;
            return new Timings(values.stream().mapToLong(Timings::models).sorted().skip(middle).findFirst().orElseThrow(),
                    values.stream().mapToLong(Timings::tree).sorted().skip(middle).findFirst().orElseThrow(),
                    values.stream().mapToLong(Timings::graph).sorted().skip(middle).findFirst().orElseThrow(),
                    values.stream().mapToLong(Timings::total).sorted().skip(middle).findFirst().orElseThrow());
        }
    }
}
