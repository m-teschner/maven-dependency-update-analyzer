package de.mdua.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mdua.app.AnalysisOptions;
import de.mdua.app.AnalysisRun;
import de.mdua.discovery.PomDiscovery;
import de.mdua.domain.AnalysisIssue;
import de.mdua.domain.AnalysisStatus;
import de.mdua.versions.RepositoryResultStatus;
import de.mdua.versions.VersionCatalogService;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LocalRepositoryTest {
    @TempDir Path temporary;

    @Test
    void usesTheEffectiveUserSettingsAndFallsBackToGlobalSettings() throws Exception {
        Path globalRepository = temporary.resolve("global repository");
        Path userRepository = temporary.resolve("user repository");
        Path global = settings("global.xml", globalRepository);
        Path user = settings("user.xml", userRepository);
        Path emptyUser = write("empty.xml", "<settings><offline>true</offline></settings>");
        Path project = project("");
        var installation = new MavenInstallation(Optional.of(global), Optional.empty());

        assertEquals(Set.of(userRepository), analyze(project, user, installation, Optional.empty()).localRepositories());
        assertEquals(Set.of(globalRepository),
                analyze(project, emptyUser, installation, Optional.empty()).localRepositories());
    }

    @Test
    void usesManualAndStartupOverridesAndReadsAllDataFromTheSelectedCache() throws Exception {
        Path manual = Files.createDirectory(temporary.resolve("local with spaces"));
        Path startup = temporary.resolve("startup cache");
        Path settingsRepository = temporary.resolve("default cache");
        Path user = settings("user.xml", settingsRepository);
        Path project = project("""
                <parent><groupId>fixture</groupId><artifactId>parent</artifactId><version>1</version>
                  <relativePath/></parent>
                <dependencies>
                  <dependency><groupId>fixture</groupId><artifactId>library</artifactId>
                    <version>${library.version}</version></dependency>
                </dependencies>
                """);
        write("local with spaces/fixture/parent/1/parent-1.pom", """
                <project><modelVersion>4.0.0</modelVersion>
                  <groupId>fixture</groupId><artifactId>parent</artifactId><version>1</version><packaging>pom</packaging>
                  <properties><library.version>1</library.version></properties>
                </project>
                """);
        Path descriptor = write("local with spaces/fixture/library/1/library-1.pom", """
                <project><modelVersion>4.0.0</modelVersion>
                  <groupId>fixture</groupId><artifactId>library</artifactId><version>1</version>
                  <dependencies>
                    <dependency><groupId>fixture</groupId><artifactId>leaf</artifactId><version>1</version></dependency>
                  </dependencies>
                </project>
                """);
        write("local with spaces/fixture/leaf/1/leaf-1.pom", """
                <project><modelVersion>4.0.0</modelVersion>
                  <groupId>fixture</groupId><artifactId>leaf</artifactId><version>1</version>
                </project>
                """);
        write("local with spaces/fixture/library/maven-metadata-local.xml", """
                <metadata><groupId>fixture</groupId><artifactId>library</artifactId>
                  <versioning><versions><version>1</version><version>2</version></versions></versioning>
                </metadata>
                """);
        var installation = new MavenInstallation(Optional.empty(), Optional.of(startup.toString()));

        assertEquals(Set.of(startup), analyze(project, user, installation, Optional.empty()).localRepositories());
        var selected = analyze(project, user, installation, Optional.of(manual));
        assertEquals(Set.of(manual), selected.localRepositories());
        assertEquals(AnalysisStatus.COMPLETE, selected.status());
        var edges = selected.references().orElseThrow().outgoing().values().stream().flatMap(List::stream).toList();
        assertTrue(edges.stream().anyMatch(edge -> edge.declaration().artifactId().equals("leaf")
                && edge.declaration().declarationSource().orElseThrow().path().equals(descriptor)));
        var module = selected.projects().getFirst();
        assertEquals("1", module.dependencies().getFirst().effectiveVersion());
        var versions = new VersionCatalogService().refresh(Optional.of(selected.versionSources().get(module.path())),
                module.dependencies().getFirst().artifactKey());
        assertEquals(RepositoryResultStatus.OFFLINE_LOCAL_ONLY, versions.status());
        assertEquals(List.of("1", "2"), versions.versions().stream().map(version -> version.version()).toList());
        assertFalse(Files.exists(settingsRepository));
    }

    @Test
    void projectConfigurationCannotRedirectTheUserRepository() throws Exception {
        Path expected = temporary.resolve("settings cache");
        Path user = settings("user.xml", expected);
        Path project = project("");
        Path redirected = project.resolve("untrusted cache");
        Path config = write("project/.mvn/maven.config", "-Dmaven.repo.local=" + redirected);

        var result = analyze(project, user, new MavenInstallation(Optional.empty(), Optional.empty()),
                Optional.empty());

        assertEquals(Set.of(expected), result.localRepositories());
        assertTrue(result.issues().stream().anyMatch(issue -> issue.path().equals(config)
                && issue.code() == AnalysisIssue.Code.UNSUPPORTED_MAVEN_CONFIG));
        assertFalse(Files.exists(redirected));
    }

    @Test
    void reportsInvalidConfiguredPathsInsteadOfSelectingAnotherCache() throws Exception {
        Path user = settings("user.xml", temporary.resolve("settings cache"));
        Path project = project("");
        Path file = write("not-a-directory", "fixture");

        var result = analyze(project, user, new MavenInstallation(Optional.empty(), Optional.empty()),
                Optional.of(file));

        assertEquals(AnalysisStatus.FAILED, result.status());
        assertEquals(Set.of(), result.localRepositories());
        assertTrue(result.issues().contains(new AnalysisIssue(AnalysisIssue.Code.LOCAL_REPOSITORY_INVALID, file)));
        assertEquals("fixture", Files.readString(file));
    }

    @Test
    void recognizesMavenGlobalSettingsNextToTheLauncherOnPath() throws Exception {
        write("installation/bin/mvn", "");
        write("installation/bin/mvn.cmd", "");
        Path global = settings("installation/conf/settings.xml", temporary.resolve("repo"));
        String path = temporary.resolve("installation/bin").toString();

        assertEquals(Optional.of(global.toRealPath()), MavenInstallation.findGlobalSettings(Stream.empty(), path));
        assertEquals(Optional.of(global),
                MavenInstallation.findGlobalSettings(Stream.of(temporary.resolve("installation").toString()), ""));
    }

    private FixtureSnapshot analyze(Path project, Path user, MavenInstallation installation, Optional<Path> repository) {
        var analysis = new FixtureAnalysis(new PomDiscovery(),
                new FixtureProjectModels(Optional.of(user), () -> installation));
        var options = new AnalysisOptions(Optional.empty(), List.of(), List.of(), true, false, repository);
        return analysis.analyzeWithResolution(project, new AnalysisRun(options, () -> false, ignored -> {}));
    }

    private Path project(String body) throws IOException {
        return write("project/pom.xml", """
                <project><modelVersion>4.0.0</modelVersion>
                  <groupId>fixture</groupId><artifactId>app</artifactId><version>1</version>
                  %s
                </project>
                """.formatted(body)).getParent();
    }

    private Path settings(String path, Path repository) throws IOException {
        return write(path, """
                <settings><offline>true</offline><localRepository>%s</localRepository></settings>
                """.formatted(repository));
    }

    private Path write(String name, String value) throws IOException {
        Path file = temporary.resolve(name);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, value);
    }
}
