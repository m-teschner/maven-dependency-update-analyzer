package de.mdua.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mdua.app.AnalysisOptions;
import de.mdua.app.AnalysisRun;
import de.mdua.app.ProjectAnalysisService;
import de.mdua.domain.AnalysisIssue;
import de.mdua.domain.AnalysisStatus;
import de.mdua.domain.ArtifactKey;
import de.mdua.graph.ResolutionEvidence;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.apache.maven.model.Build;
import org.apache.maven.model.Model;
import org.apache.maven.model.Plugin;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

class MavenTreeCommandTest {
    @TempDir Path temporary;

    @Test
    void reportsUnavailableMavenAndRejectsProjectOutputConfiguration() {
        var project = new MavenProject(new Model());
        var pom = temporary.resolve("pom.xml");
        var projects = Map.of(pom, project);
        var command = new MavenTreeCommand(Optional.empty());
        var invocation = MavenInvocation.read(temporary, AnalysisOptions.DEFAULT);
        assertEquals(AnalysisIssue.Code.MAVEN_TREE_UNAVAILABLE, command.read(projects, pom, invocation,
                Optional.empty(), Optional.empty(), temporary, () -> false).issue().orElseThrow().code());

        var build = new Build();
        var plugin = new Plugin();
        plugin.setArtifactId("maven-dependency-plugin");
        plugin.setConfiguration(new Xpp3Dom("configuration"));
        build.addPlugin(plugin);
        project.getModel().setBuild(build);
        assertEquals(AnalysisIssue.Code.MAVEN_TREE_UNSUPPORTED_CONFIG, command.read(projects, pom, invocation,
                Optional.empty(), Optional.empty(), temporary, () -> false).issue().orElseThrow().code());
        assertTrue(command.read(projects, pom, invocation, Optional.empty(), Optional.empty(),
                temporary, () -> true).issue().isEmpty());
    }

    @Test
    void reportsReactorModulesOutsideTheEnteredDirectory() throws Exception {
        var workspace = Files.createDirectory(temporary.resolve("workspace"));
        var external = Files.createDirectory(temporary.resolve("external"));
        Files.writeString(workspace.resolve("pom.xml"), """
                <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>fixture</groupId><artifactId>app</artifactId><version>1</version>
                  <packaging>pom</packaging>
                  <modules><module>../external</module></modules>
                </project>
                """);
        var externalPom = Files.writeString(external.resolve("pom.xml"), """
                <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>fixture</groupId><artifactId>external</artifactId><version>1</version>
                </project>
                """);
        var settings = Files.writeString(temporary.resolve("settings.xml"), "<settings/>");
        var options = new AnalysisOptions(Optional.of(settings), List.of(), List.of(), true, false,
                Optional.of(temporary.resolve("repository")));

        var app = new ProjectAnalysisService(new MavenProjectModels(Optional.of(settings), Optional.of(settings)));
        var snapshot = app.analyze(workspace, new AnalysisRun(options, () -> false, ignored -> {}));

        assertEquals(AnalysisStatus.FAILED, snapshot.status());
        assertTrue(snapshot.references().isEmpty());
        var outside = snapshot.issues().stream()
                .filter(issue -> issue.code() == AnalysisIssue.Code.MAVEN_TREE_OUTSIDE_PROJECT).toList();
        assertEquals(1, outside.size(), () -> snapshot.issues().toString());
        assertEquals(externalPom.toRealPath(), outside.getFirst().path().toRealPath());
    }

    @Test
    @EnabledIfSystemProperty(named = "mdua.tree.test.repository", matches = ".+")
    void runsVerboseGoalOfflineAndKeepsConflictsAndManagement() throws Exception {
        // This disposable cache must already contain the pinned goal and its plugin dependencies.
        var repository = Path.of(System.getProperty("mdua.tree.test.repository")).toAbsolutePath();
        var settings = Files.writeString(temporary.resolve("settings.xml"), "<settings/>");
        var fixture = Path.of(getClass().getResource("/fixtures").toURI());
        try (var paths = Files.walk(fixture.resolve("repository"))) {
            for (Path path : paths.filter(path -> path.toString().endsWith(".pom")).toList()) {
                Path target = repository.resolve(fixture.resolve("repository").relativize(path));
                Files.createDirectories(target.getParent());
                Files.copy(path, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        }
        var workspace = Files.createDirectory(temporary.resolve("project with spaces"));
        var conflict = copyPom(fixture, workspace, "conflict");
        var managed = copyPom(fixture, workspace, "managed");
        var app = new ProjectAnalysisService(new MavenProjectModels(Optional.of(settings), Optional.of(settings)));
        var options = new AnalysisOptions(Optional.of(settings), List.of(), List.of(), true, false,
                Optional.of(repository));
        var run = new AnalysisRun(options, () -> false, ignored -> {});
        var snapshot = app.analyze(conflict.getParent(), run);
        assertEquals(AnalysisStatus.COMPLETE, snapshot.status(), () -> snapshot.issues().toString());
        assertEquals(List.of(conflict), snapshot.projects().stream().map(project -> project.path()).toList());
        var key = new ArtifactKey("de.mdua.fixture", "a", "jar", Optional.empty());
        var refs = snapshot.references().orElseThrow().index().references(key);
        assertEquals(List.of("1.0", "3.0"), refs.stream()
                .map(edge -> edge.version().treeVersion().orElseThrow()).toList());
        assertEquals(Set.of("1.0", "2.0", "3.0"), snapshot.observedVersions().get(key));
        assertEquals(ResolutionEvidence.State.CONFLICT_OMITTED,
                snapshot.resolution().evidence(conflict, refs.getFirst().id()).state());

        var managedSnapshot = app.analyze(managed.getParent(), run);
        assertEquals(AnalysisStatus.COMPLETE, managedSnapshot.status(), () -> managedSnapshot.issues().toString());
        var managedRef = managedSnapshot.references().orElseThrow().index().references(key).getFirst();
        assertEquals("1.0", managedRef.version().treeVersion().orElseThrow());
        assertEquals(Optional.of("2.0"),
                managedSnapshot.resolution().evidence(managed, managedRef.id()).projectManagedVersion());
        assertEquals(-1L, Files.mismatch(conflict, fixture.resolve("conflict/pom.xml")));
        assertEquals(-1L, Files.mismatch(managed, fixture.resolve("managed/pom.xml")));
        assertFalse(Files.exists(conflict.getParent().resolve("target")));

        Files.writeString(workspace.resolve("pom.xml"), """
                <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>de.mdua.fixture</groupId><artifactId>reactor</artifactId><version>1.0</version>
                  <packaging>pom</packaging>
                  <modules><module>conflict</module><module>managed</module></modules>
                </project>
                """);
        Files.writeString(managed, Files.readString(managed).replace("<artifactId>app</artifactId>",
                "<artifactId>managed</artifactId>"));
        var unrelated = Files.createDirectory(workspace.resolve("unrelated")).resolve("pom.xml");
        Files.writeString(unrelated, "This POM is outside the Maven reactor");
        var reactor = app.analyze(workspace, run);
        assertEquals(AnalysisStatus.COMPLETE, reactor.status(), () -> reactor.issues().toString());
        assertEquals(Set.of(workspace.resolve("pom.xml"), conflict, managed),
                Set.copyOf(reactor.projects().stream().map(project -> project.path()).toList()));
        assertEquals(List.of("a", "b", "c"), reactor.projects().stream().filter(project -> project.path().equals(conflict))
                .findFirst().orElseThrow().dependencies().stream().map(dependency -> dependency.artifactId()).toList());
        assertEquals(List.of("b"), reactor.projects().stream().filter(project -> project.path().equals(managed))
                .findFirst().orElseThrow().dependencies().stream().map(dependency -> dependency.artifactId()).toList());
        var reactorRefs = reactor.references().orElseThrow().index().references(key);
        assertEquals(2, reactorRefs.stream().filter(edge -> reactor.resolution().reaches(conflict, edge)).count());
        assertEquals(1, reactorRefs.stream().filter(edge -> reactor.resolution().reaches(managed, edge)).count());
    }

    private static Path copyPom(Path fixture, Path workspace, String name) throws Exception {
        var module = Files.createDirectory(workspace.resolve(name));
        Files.createDirectory(module.resolve(".mvn"));
        return Files.copy(fixture.resolve(name).resolve("pom.xml"), module.resolve("pom.xml"));
    }
}
