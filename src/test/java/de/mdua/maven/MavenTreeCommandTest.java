package de.mdua.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mdua.app.AnalysisMetrics.Phase;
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
    void forcesMavenRefreshOnlineAndOfflineModeOffline() {
        var online = MavenInvocation.read(temporary,
                new AnalysisOptions(Optional.empty(), List.of(), List.of(), false, true));
        var repository = temporary.resolve("repository");
        var pom = temporary.resolve("pom.xml");
        var java = temporary.resolve("java");
        var launcher = temporary.resolve("launcher.jar");
        var output = temporary.resolve("tree.txt");
        var onlineArgs = MavenTreeCommand.arguments(java, temporary, launcher, temporary, output, pom, online,
                Optional.empty(), Optional.empty(), repository);
        assertTrue(onlineArgs.contains("-U"));
        assertFalse(onlineArgs.contains("-o"));
        var offlineArgs = MavenTreeCommand.arguments(java, temporary, launcher, temporary, output, pom,
                online.withOffline(true), Optional.empty(), Optional.empty(), repository);
        assertTrue(offlineArgs.contains("-o"));
        assertFalse(offlineArgs.contains("-U"));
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
        Path unrelatedArtifact = Files.createDirectories(repository.resolve("cache-fixture/unrelated/1"))
                .resolve("unrelated-1.pom");
        Files.writeString(unrelatedArtifact, "Unrelated broken POM");
        var conflict = copyPom(fixture, workspace, "conflict");
        var managed = copyPom(fixture, workspace, "managed");
        var cachePath = temporary.resolve("offline-trees");
        var app = cachedAnalysis(settings, cachePath);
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
        assertTrue(snapshot.referencesCachedAt().isEmpty());
        Files.writeString(unrelatedArtifact, "An unrelated repository change");
        var cached = cachedAnalysis(settings, cachePath).analyze(conflict.getParent(), run);
        assertTrue(cached.referencesCachedAt().isPresent(), () -> cached.issues().toString());
        assertEquals(snapshot.references().orElseThrow().outgoing(), cached.references().orElseThrow().outgoing());
        assertEquals(snapshot.resolution(), cached.resolution());

        assertVersionMetadataInvalidatesCache(fixture, repository, app, run, key);
        assertTimestampedSnapshotInvalidatesCache(repository, app, run, key);

        var managedSnapshot = app.analyze(managed.getParent(), run);
        assertEquals(AnalysisStatus.COMPLETE, managedSnapshot.status(), () -> managedSnapshot.issues().toString());
        var managedRef = managedSnapshot.references().orElseThrow().index().references(key).getFirst();
        assertEquals("1.0", managedRef.version().treeVersion().orElseThrow());
        assertEquals(Optional.of("2.0"),
                managedSnapshot.resolution().evidence(managed, managedRef.id()).projectManagedVersion());
        assertEquals(-1L, Files.mismatch(conflict, fixture.resolve("conflict/pom.xml")));
        assertEquals(-1L, Files.mismatch(managed, fixture.resolve("managed/pom.xml")));
        assertFalse(Files.exists(conflict.getParent().resolve("target")));

        Path reactorPom = Files.writeString(workspace.resolve("pom.xml"), """
                <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>de.mdua.fixture</groupId><artifactId>reactor</artifactId><version>1.0</version>
                  <packaging>pom</packaging>
                  <modules><module>conflict</module><module>managed</module></modules>
                  <profiles><profile><id>cache-fixture</id>
                    <activation><file><exists>${basedir}/activate-cache-fixture</exists></file></activation>
                    <dependencies><dependency><groupId>de.mdua.fixture</groupId><artifactId>a</artifactId>
                      <version>1.0</version></dependency></dependencies>
                  </profile></profiles>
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

        assertTrue(app.analyze(workspace, run).referencesCachedAt().isPresent());
        Files.writeString(conflict, Files.readString(conflict).replace("<a.version>2.0", "<a.version>1.0"));
        var changedModule = app.analyze(workspace, run);
        assertEquals(AnalysisStatus.COMPLETE, changedModule.status(), () -> changedModule.issues().toString());
        assertTrue(changedModule.referencesCachedAt().isEmpty());
        assertEquals("1.0", changedModule.projects().stream().filter(project -> project.path().equals(conflict))
                .findFirst().orElseThrow().dependencies().getFirst().effectiveVersion());

        var bom = repository.resolve("de/mdua/fixture/bom/1.0/bom-1.0.pom");
        var originalTimestamp = Files.getLastModifiedTime(bom);
        Files.writeString(bom, Files.readString(bom).replace("<version>2.0</version>", "<version>3.0</version>"));
        Files.setLastModifiedTime(bom, originalTimestamp);
        var changedBom = app.analyze(workspace, run);
        assertEquals(AnalysisStatus.COMPLETE, changedBom.status(), () -> changedBom.issues().toString());
        assertTrue(changedBom.referencesCachedAt().isEmpty());
        var changedRef = changedBom.references().orElseThrow().index().references(key).stream()
                .filter(edge -> changedBom.resolution().reaches(managed, edge)).findFirst().orElseThrow();
        assertEquals(Optional.of("3.0"), changedBom.resolution().evidence(managed, changedRef.id()).projectManagedVersion());

        Files.createFile(workspace.resolve("activate-cache-fixture"));
        var activeProfile = app.analyze(workspace, run);
        assertEquals(AnalysisStatus.COMPLETE, activeProfile.status(), () -> activeProfile.issues().toString());
        assertTrue(activeProfile.referencesCachedAt().isEmpty());
        assertEquals(List.of("a"), activeProfile.projects().stream().filter(project -> project.path().equals(reactorPom))
                .findFirst().orElseThrow().dependencies().stream().map(dependency -> dependency.artifactId()).toList());
        assertTrue(app.analyze(workspace, run).referencesCachedAt().isPresent());

        Files.writeString(settings, """
                <settings><mirrors><mirror><id>central</id><mirrorOf>*</mirrorOf>
                    <url>https://cache-fixture.invalid/repository</url>
                </mirror></mirrors></settings>
                """);
        var changedRepository = app.analyze(workspace, run);
        assertEquals(AnalysisStatus.COMPLETE, changedRepository.status(), () -> changedRepository.issues().toString());
        assertTrue(changedRepository.referencesCachedAt().isEmpty());
        assertTrue(app.analyze(workspace, run).referencesCachedAt().isPresent());
    }

    @Test
    @EnabledIfSystemProperty(named = "mdua.tree.large.repository", matches = ".+")
    void reusesGraphWithoutScanningExistingLocalRepository() throws Exception {
        var repository = Path.of(System.getProperty("mdua.tree.large.repository")).toAbsolutePath();
        var settings = Optional.ofNullable(System.getProperty("mdua.tree.large.settings")).map(Path::of);
        Path settingsFile = settings.isPresent() ? settings.orElseThrow()
                : Files.writeString(temporary.resolve("settings.xml"), "<settings/>");
        Files.writeString(temporary.resolve("pom.xml"), """
                <project><modelVersion>4.0.0</modelVersion><groupId>fixture</groupId>
                  <artifactId>cache-probe</artifactId><version>1</version>
                  <dependencies><dependency><groupId>org.apache.maven</groupId>
                    <artifactId>maven-model</artifactId><version>3.9.15</version>
                  </dependency></dependencies>
                </project>
                """);
        var cache = temporary.resolve("cache");
        var options = new AnalysisOptions(Optional.of(settingsFile), List.of(), List.of(), true, false,
                Optional.of(repository));
        var firstRun = new AnalysisRun(options, () -> false, ignored -> {});
        var first = cachedAnalysis(settingsFile, cache).analyze(temporary, firstRun);
        assertEquals(AnalysisStatus.COMPLETE, first.status(), () -> first.issues().toString());
        var secondRun = new AnalysisRun(options, () -> false, ignored -> {});
        var second = cachedAnalysis(settingsFile, cache).analyze(temporary, secondRun);
        assertTrue(second.referencesCachedAt().isPresent(), () -> second.issues().toString());
        assertEquals(first.references().orElseThrow().outgoing(), second.references().orElseThrow().outgoing());
        System.out.printf("Maven tree phase: %d ms fresh, %d ms cached%n",
                firstRun.metrics().snapshot().durations().get(Phase.MAVEN_TREE).toMillis(),
                secondRun.metrics().snapshot().durations().get(Phase.MAVEN_TREE).toMillis());
    }

    private void assertVersionMetadataInvalidatesCache(Path fixture, Path repository, ProjectAnalysisService app,
            AnalysisRun run, ArtifactKey key) throws Exception {
        Path artifact = repository.resolve("de/mdua/fixture/a");
        Path metadata = artifact.resolve("maven-metadata-local.xml");
        Files.copy(fixture.resolve("repository/de/mdua/fixture/a/maven-metadata.xml"), metadata,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        Path newVersion = Files.createDirectories(artifact.resolve("4.0")).resolve("a-4.0.pom");
        Files.writeString(newVersion, Files.readString(artifact.resolve("3.0/a-3.0.pom"))
                .replace("<version>3.0</version>", "<version>4.0</version>"));
        Path carrier = Files.createDirectories(repository.resolve("de/mdua/fixture/range-carrier/1"))
                .resolve("range-carrier-1.pom");
        Files.writeString(carrier, """
                <project><modelVersion>4.0.0</modelVersion><groupId>de.mdua.fixture</groupId>
                  <artifactId>range-carrier</artifactId><version>1</version>
                  <dependencies><dependency><groupId>de.mdua.fixture</groupId><artifactId>a</artifactId>
                    <version>[1.0,5.0)</version></dependency></dependencies>
                </project>
                """);
        var range = Files.createDirectory(temporary.resolve("range"));
        Files.writeString(range.resolve("pom.xml"), """
                <project><modelVersion>4.0.0</modelVersion><groupId>de.mdua.fixture</groupId>
                  <artifactId>range-app</artifactId><version>1</version>
                  <dependencies><dependency><groupId>de.mdua.fixture</groupId><artifactId>range-carrier</artifactId>
                    <version>1</version></dependency></dependencies>
                </project>
                """);
        Path remoteMetadata = artifact.resolve("maven-metadata-central.xml");
        Files.deleteIfExists(remoteMetadata);
        var original = app.analyze(range, run);
        assertEquals(AnalysisStatus.COMPLETE, original.status(), () -> original.issues().toString());
        assertEquals(Set.of("3.0"), original.observedVersions().get(key));
        assertTrue(app.analyze(range, run).referencesCachedAt().isPresent());

        Files.writeString(remoteMetadata, Files.readString(metadata)
                .replace("<version>3.0</version>", "<version>4.0</version>"));
        var updated = app.analyze(range, run);
        assertEquals(AnalysisStatus.COMPLETE, updated.status(), () -> updated.issues().toString());
        assertTrue(updated.referencesCachedAt().isEmpty());
        assertEquals(Set.of("4.0"), updated.observedVersions().get(key));
        assertTrue(app.analyze(range, run).referencesCachedAt().isPresent());

        Path activation = temporary.resolve("activate-external-profile");
        String path = activation.toString().replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        Files.writeString(carrier, Files.readString(carrier).replace("</project>", """
                <profiles><profile><id>conditional</id>
                  <activation><file><exists>%s</exists></file></activation>
                  <dependencies><dependency><groupId>de.mdua.fixture</groupId><artifactId>a</artifactId>
                    <version>1.0</version></dependency></dependencies>
                </profile></profiles></project>
                """.formatted(path)));
        assertTrue(app.analyze(range, run).referencesCachedAt().isEmpty());
        assertTrue(app.analyze(range, run).referencesCachedAt().isPresent());
        Files.createFile(activation);
        var activated = app.analyze(range, run);
        assertEquals(AnalysisStatus.COMPLETE, activated.status(), () -> activated.issues().toString());
        assertTrue(activated.referencesCachedAt().isEmpty());
        assertEquals(Set.of("1.0"), activated.observedVersions().get(key));
    }

    private void assertTimestampedSnapshotInvalidatesCache(Path repository, ProjectAnalysisService app, AnalysisRun run,
            ArtifactKey key) throws Exception {
        Path version = Files.createDirectories(repository.resolve("de/mdua/fixture/snapshot-carrier/1.0-SNAPSHOT"));
        String timestamp = "1.0-20261211.100000-1";
        Path source = version.resolve("snapshot-carrier-" + timestamp + ".pom");
        Files.deleteIfExists(version.resolve("snapshot-carrier-1.0-SNAPSHOT.pom"));
        Files.writeString(source, """
                <project><modelVersion>4.0.0</modelVersion><groupId>de.mdua.fixture</groupId>
                  <artifactId>snapshot-carrier</artifactId><version>1.0-SNAPSHOT</version>
                  <dependencies><dependency><groupId>de.mdua.fixture</groupId><artifactId>a</artifactId>
                    <version>1.0</version></dependency></dependencies>
                </project>
                """);
        Files.writeString(version.resolve("maven-metadata-central.xml"), """
                <metadata><groupId>de.mdua.fixture</groupId><artifactId>snapshot-carrier</artifactId>
                  <version>1.0-SNAPSHOT</version><versioning>
                    <snapshot><timestamp>20261211.100000</timestamp><buildNumber>1</buildNumber></snapshot>
                    <snapshotVersions><snapshotVersion><extension>pom</extension><value>%s</value>
                      <updated>20261211100000</updated></snapshotVersion></snapshotVersions>
                  </versioning>
                </metadata>
                """.formatted(timestamp));
        Path snapshot = Files.createDirectory(temporary.resolve("snapshot"));
        Files.writeString(snapshot.resolve("pom.xml"), """
                <project><modelVersion>4.0.0</modelVersion><groupId>de.mdua.fixture</groupId>
                  <artifactId>snapshot-app</artifactId><version>1</version>
                  <repositories><repository><id>central</id><url>https://repo.maven.apache.org/maven2</url>
                    <snapshots><enabled>true</enabled></snapshots></repository></repositories>
                  <dependencies><dependency><groupId>de.mdua.fixture</groupId><artifactId>snapshot-carrier</artifactId>
                    <version>1.0-SNAPSHOT</version></dependency></dependencies>
                </project>
                """);
        var original = app.analyze(snapshot, run);
        assertEquals(AnalysisStatus.COMPLETE, original.status(), () -> original.issues().toString());
        assertEquals(Set.of("1.0"), original.observedVersions().get(key));
        app.analyze(snapshot, run); // The first resolution can create the normalized local alias.
        assertTrue(app.analyze(snapshot, run).referencesCachedAt().isPresent());

        Files.writeString(source, Files.readString(source).replace("<version>1.0</version>", "<version>2.0</version>"));
        var revised = app.analyze(snapshot, run);
        assertEquals(AnalysisStatus.COMPLETE, revised.status(), () -> revised.issues().toString());
        assertTrue(revised.referencesCachedAt().isEmpty());
        assertEquals(Set.of("2.0"), revised.observedVersions().get(key));
    }

    private static ProjectAnalysisService cachedAnalysis(Path settings, Path cache) {
        return new ProjectAnalysisService(new MavenProjectModels(Optional.of(settings),
                () -> new MavenInstallation(Optional.of(settings), Optional.empty()),
                Optional.of(new OfflineTreeCache(cache))));
    }

    private static Path copyPom(Path fixture, Path workspace, String name) throws Exception {
        var module = Files.createDirectory(workspace.resolve(name));
        Files.createDirectory(module.resolve(".mvn"));
        return Files.copy(fixture.resolve(name).resolve("pom.xml"), module.resolve("pom.xml"));
    }
}
