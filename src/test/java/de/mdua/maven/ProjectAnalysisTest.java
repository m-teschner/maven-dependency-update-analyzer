package de.mdua.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mdua.discovery.PomDiscovery;
import de.mdua.domain.AnalysisIssue;
import de.mdua.domain.AnalysisStatus;
import de.mdua.domain.DependencyDeclaration;
import de.mdua.domain.ModelStatus;
import de.mdua.domain.ProjectPom;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProjectAnalysisTest {
    @TempDir
    Path temporaryDirectory;
    private Path root;
    private FixtureAnalysis analysis;
    private final Map<Path, String> inputs = new LinkedHashMap<>();

    @BeforeEach
    void setUp() throws IOException {
        root = Files.createDirectory(temporaryDirectory.resolve("project"));
        Path settings = write(temporaryDirectory.resolve("settings.xml"), """
                <settings xmlns="http://maven.apache.org/SETTINGS/1.2.0">
                    <offline>true</offline>
                    <localRepository>${fixture.cache}</localRepository>
                    <profiles>
                        <profile>
                            <id>fixture-settings</id>
                            <properties><settings.version>5.0</settings.version></properties>
                        </profile>
                    </profiles>
                    <activeProfiles><activeProfile>fixture-settings</activeProfile></activeProfiles>
                </settings>
                """.replace("${fixture.cache}", temporaryDirectory.resolve("cache").toString()));
        analysis = new FixtureAnalysis(
                new PomDiscovery(), new FixtureProjectModels(Optional.of(settings), Optional.empty()));
    }

    @Test
    void keepsModuleVersionsSeparateAndReportsBrokenPomWithoutWritingInputs() throws IOException {
        Path first = pom("modules/first", "first", """
                <dependencies>
                    <dependency><groupId>fixture</groupId><artifactId>common</artifactId><version>1.0</version></dependency>
                </dependencies>
                """);
        Path isolated = pom("other/nested", "isolated", """
                <dependencies>
                    <dependency><groupId>fixture</groupId><artifactId>common</artifactId><version>2.0</version></dependency>
                </dependencies>
                """);
        Path aggregator = pom("", "root", """
                <packaging>pom</packaging>
                <modules><module>modules/first</module><module>../outside</module></modules>
                """);
        pom("../outside", "outside", "");
        Path broken = write(root.resolve("corrupt/pom.xml"), "<project><artifactId>");

        var snapshot = analysis.analyze(root, () -> false);

        assertEquals(AnalysisStatus.PARTIAL, snapshot.status());
        assertEquals(4, snapshot.projects().size());
        assertEquals(ModelStatus.RESOLVED, project(snapshot.projects(), aggregator).status());
        assertTrue(project(snapshot.projects(), aggregator).declaredModules().contains(first));
        assertFalse(project(snapshot.projects(), aggregator).declaredModules().contains(isolated));
        assertEquals("1.0", dependency(project(snapshot.projects(), first), "common").effectiveVersion());
        assertEquals("2.0", dependency(project(snapshot.projects(), isolated), "common").effectiveVersion());
        assertEquals(ModelStatus.INVALID, project(snapshot.projects(), broken).status());
        assertTrue(snapshot.issues().stream().anyMatch(issue ->
                issue.path().equals(broken) && issue.code() == AnalysisIssue.Code.POM_PARSE_FAILED));
        assertUnchangedInputs();
    }

    @Test
    void tracesInheritedProfileAndBomVersionsInTheirOwnFiles() throws IOException {
        write(root.resolve(".mvn/maven.config"), """
                -Pvisible,!hidden
                -Dprofile.version=7.0
                """);
        Path parent = pom("", "parent", """
                <packaging>pom</packaging>
                <properties><inherited.version>3.0</inherited.version></properties>
                <dependencies>
                    <dependency>
                        <groupId>fixture</groupId><artifactId>inherited</artifactId><version>${inherited.version}</version>
                    </dependency>
                </dependencies>
                """);
        Path bom = pom("catalog", "bom", """
                <packaging>pom</packaging>
                <dependencyManagement>
                    <dependencies>
                        <dependency><groupId>fixture</groupId><artifactId>managed</artifactId><version>8.0</version></dependency>
                        <dependency><groupId>fixture</groupId><artifactId>unused</artifactId><version>9.0</version></dependency>
                    </dependencies>
                </dependencyManagement>
                """);
        Path child = write(root.resolve("child/pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <parent><groupId>fixture</groupId><artifactId>parent</artifactId><version>1.0</version></parent>
                    <artifactId>child</artifactId>
                    <dependencyManagement><dependencies>
                        <dependency>
                            <groupId>fixture</groupId><artifactId>bom</artifactId><version>1.0</version>
                            <type>pom</type><scope>import</scope>
                        </dependency>
                    </dependencies></dependencyManagement>
                    <dependencies>
                        <dependency><groupId>fixture</groupId><artifactId>managed</artifactId></dependency>
                        <dependency><groupId>fixture</groupId><artifactId>settings</artifactId><version>${settings.version}</version></dependency>
                    </dependencies>
                    <profiles>
                        <profile><id>visible</id><dependencies>
                            <dependency>
                                <groupId>fixture</groupId><artifactId>from-profile</artifactId>
                                <version>${profile.version}</version><scope>test</scope>
                            </dependency>
                        </dependencies></profile>
                        <profile><id>hidden</id><activation><activeByDefault>true</activeByDefault></activation>
                            <dependencies>
                                <dependency><groupId>fixture</groupId><artifactId>disabled</artifactId><version>4.0</version></dependency>
                            </dependencies>
                        </profile>
                    </profiles>
                </project>
                """);

        var snapshot = analysis.analyze(root, () -> false);

        assertEquals(AnalysisStatus.COMPLETE, snapshot.status(), () -> snapshot.issues().toString());
        ProjectPom effective = project(snapshot.projects(), child);
        assertEquals("fixture:child:1.0", effective.coordinates().orElseThrow());
        assertEquals(4, effective.dependencies().size());
        var inherited = dependency(effective, "inherited");
        assertEquals("3.0", inherited.effectiveVersion());
        assertEquals(Optional.of("${inherited.version}"), inherited.versionExpression());
        assertEquals(parent, inherited.declarationSource().orElseThrow().path());

        var profiled = dependency(effective, "from-profile");
        assertEquals("7.0", profiled.effectiveVersion());
        assertEquals("test", profiled.scope());
        assertEquals(Optional.of("visible"), profiled.profile());
        assertEquals(child, profiled.declarationSource().orElseThrow().path());

        var managed = dependency(effective, "managed");
        assertEquals("8.0", managed.effectiveVersion());
        assertEquals(Optional.empty(), managed.versionExpression());
        assertEquals(child, managed.declarationSource().orElseThrow().path());
        assertEquals(bom, managed.versionSource().orElseThrow().path());
        assertTrue(managed.managed());
        assertEquals("5.0", dependency(effective, "settings").effectiveVersion());
        assertFalse(Files.exists(root.resolve("target")));
        assertUnchangedInputs();
    }

    @Test
    void reportsUnknownConfigAndNewerModelWithoutSuppressingValidProjects() throws IOException {
        Path config = write(root.resolve(".mvn/maven.config"), "--settings=private.xml");
        Path modern = write(root.resolve("modern/pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.1.0">
                    <modelVersion>4.1.0</modelVersion>
                    <groupId>fixture</groupId><artifactId>modern</artifactId><version>1.0</version>
                </project>
                """);
        Path valid = pom("valid", "valid", "");

        var snapshot = analysis.analyze(root, () -> false);

        assertEquals(AnalysisStatus.PARTIAL, snapshot.status());
        assertEquals(ModelStatus.UNSUPPORTED, project(snapshot.projects(), modern).status());
        assertEquals(ModelStatus.PARTIAL, project(snapshot.projects(), valid).status());
        assertTrue(snapshot.issues().stream().anyMatch(issue ->
                issue.path().equals(config) && issue.code() == AnalysisIssue.Code.UNSUPPORTED_MAVEN_CONFIG));
    }

    @Test
    void reportsBothRawOccurrencesWhenMavenNormalizesDuplicateDependencies() throws IOException {
        Path duplicate = pom("module", "duplicate", """
                <dependencies>
                    <dependency><groupId>fixture</groupId><artifactId>common</artifactId><version>1.0</version></dependency>
                    <dependency><groupId>fixture</groupId><artifactId>common</artifactId><version>2.0</version></dependency>
                </dependencies>
                """);

        var snapshot = analysis.analyze(root, () -> false);

        assertEquals(AnalysisStatus.PARTIAL, snapshot.status());
        assertEquals(1, project(snapshot.projects(), duplicate).dependencies().size());
        assertEquals(2, snapshot.issues().stream()
                .filter(issue -> issue.code() == AnalysisIssue.Code.DUPLICATE_DECLARATION)
                .map(issue -> issue.line().orElseThrow()).distinct().count());
        assertUnchangedInputs();
    }

    @Test
    void reportsCancellationAndDoesNotPublishAnApparentlyCompleteSnapshot() throws IOException {
        pom("module", "cancelled", "");

        var snapshot = analysis.analyze(root, () -> true);

        assertEquals(AnalysisStatus.CANCELLED, snapshot.status());
        assertTrue(snapshot.projects().isEmpty());
        assertUnchangedInputs();
    }

    @Test
    void doesNotResolveExternalXmlEntitiesInPom() throws IOException {
        Path external = write(temporaryDirectory.resolve("external.txt"), "untrusted-version");
        Path unsafe = write(root.resolve("unsafe/pom.xml"), """
                <!DOCTYPE project [<!ENTITY external SYSTEM "%s">]>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>fixture</groupId><artifactId>unsafe</artifactId><version>1.0</version>
                    <dependencies>
                        <dependency><groupId>fixture</groupId><artifactId>a</artifactId><version>&external;</version></dependency>
                    </dependencies>
                </project>
                """.formatted(external.toUri()));

        var snapshot = analysis.analyze(root, () -> false);

        assertEquals(AnalysisStatus.FAILED, snapshot.status());
        assertTrue(project(snapshot.projects(), unsafe).dependencies().isEmpty());
    }

    private Path pom(String directory, String artifactId, String content) throws IOException {
        return write(root.resolve(directory).resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>fixture</groupId><artifactId>%s</artifactId><version>1.0</version>
                %s
                </project>
                """.formatted(artifactId, content));
    }

    private Path write(Path path, String content) throws IOException {
        Path normalized = path.normalize();
        Files.createDirectories(normalized.getParent());
        Files.writeString(normalized, content);
        inputs.put(normalized, content);
        return normalized;
    }

    private void assertUnchangedInputs() throws IOException {
        for (var input : inputs.entrySet()) {
            assertEquals(input.getValue(), Files.readString(input.getKey()));
        }
    }

    private static ProjectPom project(List<ProjectPom> projects, Path path) {
        return projects.stream().filter(pom -> pom.path().equals(path)).findFirst().orElseThrow();
    }

    private static DependencyDeclaration dependency(ProjectPom project, String artifactId) {
        return project.dependencies().stream()
                .filter(dependency -> dependency.artifactId().equals(artifactId)).findFirst().orElseThrow();
    }
}
