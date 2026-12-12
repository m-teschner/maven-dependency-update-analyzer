package de.mdua.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mdua.app.AnalysisOptions;
import de.mdua.app.AnalysisRun;
import de.mdua.app.ProjectAnalysisService;
import de.mdua.app.VersionDependencyLookup;
import de.mdua.app.VersionEditWorkflow.Request;
import de.mdua.domain.AnalysisStatus;
import de.mdua.domain.ArtifactKey;
import de.mdua.domain.ArtifactVersion;
import de.mdua.domain.VersionEditPlan.FileEdit;
import de.mdua.domain.VersionEditPlan.ResolvedChange;
import de.mdua.domain.VersionEditPlan.Scope;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.jar.JarOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

class MavenVersionPlannerTest {
    private static final ArtifactKey LIBRARY = new ArtifactKey("fixture", "library", "jar", Optional.empty());
    @TempDir Path temp;
    private Path root;
    private AnalysisOptions options;
    private MavenVersionPlanner planner;

    @BeforeEach
    void fixture() throws IOException {
        root = Files.createDirectory(temp.resolve("reactor"));
        Path repository = Files.createDirectory(temp.resolve("repository"));
        Path settings = Files.writeString(temp.resolve("settings.xml"), "<settings><offline>true</offline></settings>");
        options = new AnalysisOptions(Optional.of(settings), List.of(), List.of(), true, false, Optional.of(repository));
        planner = new MavenVersionPlanner(new MavenProjectModels(Optional.empty(), Optional.empty()));
        pom("pom.xml", """
                <groupId>fixture</groupId><artifactId>parent</artifactId><version>1</version>
                <packaging>pom</packaging>
                <modules><module>api</module><module>batch</module></modules>
                <dependencies>
                  <!-- Keep the comment and the existing formatting. -->
                  <dependency><groupId>fixture</groupId><artifactId>library</artifactId><version>2.0</version></dependency>
                </dependencies>
                """);
        child("api", "");
        child("batch", """
                <dependencies><dependency>
                  <groupId>fixture</groupId><artifactId>library</artifactId><version>1.5</version>
                </dependency></dependencies>
                """);
    }

    @Test
    void editsOnlyParentAndReportsInheritedDowngrade() throws IOException {
        Path parent = Path.of("pom.xml");
        String original = Files.readString(root.resolve(parent));
        var plan = planner.plan(root, parent, LIBRARY, "1.5", Scope.SELECTED_POM, options, () -> false);
        assertEquals(List.of(parent), plan.files().stream().map(file -> file.pom()).toList());
        assertEquals(original.replace("<version>2.0</version>", "<version>1.5</version>"),
                plan.files().getFirst().replacement());
        assertEquals(List.of("1.5", "1.5", "1.5"), plan.modules().stream().map(module -> module.after()).toList());
        assertEquals(Optional.of(parent), plan.modules().get(1).versionSource());
        assertEquals(original, Files.readString(root.resolve(parent)));
    }

    @Test
    void writesLocalOverrideForFullyInheritedDependency() throws IOException {
        var plan = planner.plan(root, Path.of("api/pom.xml"), LIBRARY, "1.4", Scope.SELECTED_POM, options, () -> false);
        assertEquals(List.of(Path.of("api/pom.xml")), plan.files().stream().map(file -> file.pom()).toList());
        assertEquals(List.of("2.0", "1.4", "1.5"), plan.modules().stream().map(module -> module.after()).toList());
        assertTrue(plan.files().getFirst().replacement().contains("<version>1.4</version>"));
    }

    @Test
    void removesLocalVersionWhenParentAlreadySuppliesTarget() throws IOException {
        Path batch = Path.of("batch/pom.xml");
        var plan = planner.plan(root, batch, LIBRARY, "2.0", Scope.SELECTED_POM, options, () -> false);
        assertEquals(List.of(batch), plan.files().stream().map(file -> file.pom()).toList());
        assertFalse(plan.files().getFirst().replacement().contains("<version>1.5</version>"));
        assertEquals(Optional.of(Path.of("pom.xml")), plan.modules().get(2).versionSource());
    }

    @Test
    void setsAllVersionsAtParentAndRemovesRedundantChildVersion() throws IOException {
        var plan = planner.plan(root, Path.of("api/pom.xml"), LIBRARY, "2.1", Scope.REACTOR, options, () -> false);
        assertEquals(List.of(Path.of("pom.xml"), Path.of("batch/pom.xml")),
                plan.files().stream().map(file -> file.pom()).toList());
        assertTrue(plan.files().getFirst().replacement().contains("<version>2.1</version>"));
        assertFalse(plan.files().get(1).replacement().contains("<version>1.5</version>"));
        assertEquals(List.of("2.1", "2.1", "2.1"), plan.modules().stream().map(module -> module.after()).toList());
    }

    @Test
    void managesIndependentDeclarationsWithoutAddingDirectDependencyToParent() throws IOException {
        Path parent = Path.of("pom.xml");
        pom("pom.xml", """
                <groupId>fixture</groupId><artifactId>parent</artifactId><version>1</version>
                <packaging>pom</packaging>
                <modules><module>api</module><module>batch</module></modules>
                """);
        child("api", """
                <dependencies><dependency>
                  <groupId>fixture</groupId><artifactId>library</artifactId><version>2.0</version><scope>test</scope>
                </dependency></dependencies>
                """);
        var plan = planner.plan(root, Path.of("api/pom.xml"), LIBRARY, "2.1", Scope.REACTOR, options, () -> false);
        assertEquals(parent, plan.files().getFirst().pom());
        assertTrue(plan.files().getFirst().replacement().contains("<dependencyManagement><dependencies>"));
        assertTrue(plan.files().get(1).replacement().contains("<scope>test</scope>"));
        assertEquals(List.of(Path.of("api/pom.xml"), Path.of("batch/pom.xml")),
                plan.modules().stream().map(module -> module.pom()).toList());
        assertEquals(List.of("2.1", "2.1"), plan.modules().stream().map(module -> module.after()).toList());
    }

    @Test
    void keepsBomCrLfAndUnchangedBytesInTheProposedXml() throws IOException {
        Path parent = Path.of("pom.xml");
        Path file = root.resolve(parent);
        String original = "\uFEFF" + Files.readString(file).replace("\n", "\r\n");
        Files.writeString(file, original);
        var plan = planner.plan(root, parent, LIBRARY, "1.5", Scope.SELECTED_POM, options, () -> false);
        assertEquals(original.replace("<version>2.0</version>", "<version>1.5</version>"),
                plan.files().getFirst().replacement());
        assertEquals(original, Files.readString(file));
    }

    @Test
    void preservesDeclaredEncodingAndNonAsciiContentWhenApplying() throws IOException {
        Path parent = Path.of("pom.xml");
        Path file = root.resolve(parent);
        var encoding = StandardCharsets.ISO_8859_1;
        String original = Files.readString(file).replace("UTF-8", "ISO-8859-1").replace("Keep the comment", "Kommentar für API");
        Files.writeString(file, original, encoding);
        var plan = planner.plan(root, parent, LIBRARY, "1.5", Scope.SELECTED_POM, options, () -> false);
        assertEquals(encoding, plan.files().getFirst().encoding());
        planner.apply(plan);
        assertEquals(original.replace("<version>2.0</version>", "<version>1.5</version>"),
                Files.readString(file, encoding));
    }

    @Test
    void doesNotUseAnAggregatorAsParentOfIndependentModules() throws IOException {
        pom("pom.xml", """
                <groupId>fixture</groupId><artifactId>aggregator</artifactId><version>1</version>
                <packaging>pom</packaging><modules><module>api</module><module>batch</module></modules>
                """);
        for (String module : List.of("api", "batch")) {
            pom(module + "/pom.xml", """
                    <groupId>fixture</groupId><artifactId>%s</artifactId><version>1</version>
                    <dependencies><dependency>
                      <groupId>fixture</groupId><artifactId>library</artifactId><version>1.5</version>
                    </dependency></dependencies>
                    """.formatted(module));
        }
        var plan = planner.plan(root, Path.of("api/pom.xml"), LIBRARY, "2.0", Scope.REACTOR, options, () -> false);
        assertEquals(List.of(Path.of("api/pom.xml"), Path.of("batch/pom.xml")),
                plan.files().stream().map(FileEdit::pom).toList());
        assertEquals(List.of("2.0", "2.0"), plan.modules().stream().map(module -> module.after()).toList());
    }

    @Test
    void rejectsRangeTargets() {
        assertThrows(IllegalArgumentException.class, () -> planner.plan(root, Path.of("pom.xml"), LIBRARY,
                "[1.0,2.0)", Scope.SELECTED_POM, options, () -> false));
    }

    @Test
    void editsActiveProfileWhereItDeclaresTheVersionAndKeepsInactiveAlternative() throws IOException {
        child("api", """
                <profiles>
                  <profile><id>work</id><dependencies><dependency>
                    <groupId>fixture</groupId><artifactId>library</artifactId><version>3.0</version>
                  </dependency></dependencies></profile>
                  <profile><id>legacy</id><dependencies><dependency>
                    <groupId>fixture</groupId><artifactId>library</artifactId><version>0.8</version>
                  </dependency></dependencies></profile>
                </profiles>
                """);
        var active = new AnalysisOptions(options.userSettings(), List.of("work"), List.of(), true, false,
                options.localRepository());
        var plan = planner.plan(root, Path.of("api/pom.xml"), LIBRARY, "2.5", Scope.SELECTED_POM, active, () -> false);
        assertEquals(List.of("2.0", "2.5", "1.5"), plan.modules().stream().map(module -> module.after()).toList());
        var file = plan.files().getFirst();
        assertEquals(file.original().replace("<version>3.0</version>", "<version>2.5</version>"), file.replacement());
    }

    @Test
    void updatesOnlyTheLocalPropertyValueAndKeepsTheVersionExpression() throws IOException {
        child("api", """
                <properties><fixture.version>3.0</fixture.version></properties>
                <dependencies><dependency>
                  <groupId>fixture</groupId><artifactId>library</artifactId><version>${fixture.version}</version>
                </dependency></dependencies>
                """);
        var plan = planner.plan(root, Path.of("api/pom.xml"), LIBRARY, "2.5", Scope.SELECTED_POM, options, () -> false);
        var edit = plan.files().getFirst();
        assertEquals(edit.original().replace("<fixture.version>3.0", "<fixture.version>2.5"), edit.replacement());
        assertEquals("2.5", plan.modules().get(1).after());
    }

    @Test
    void changesAPropertyInParentManagementForTheWholeReactor() throws IOException {
        var parent = Path.of("pom.xml");
        String original = Files.readString(root.resolve(parent))
                .replace("<dependencies>", "<properties><fixture.version>2.0</fixture.version></properties><dependencyManagement><dependencies>")
                .replace("</dependencies>", "</dependencies></dependencyManagement>")
                .replace("<version>2.0</version>", "<version>${fixture.version}</version>");
        Files.writeString(root.resolve(parent), original);
        child("api", """
                <dependencies><dependency><groupId>fixture</groupId><artifactId>library</artifactId></dependency></dependencies>
                """);
        var plan = planner.plan(root, Path.of("api/pom.xml"), LIBRARY, "2.5", Scope.REACTOR, options, () -> false);
        assertEquals(original.replace("<fixture.version>2.0", "<fixture.version>2.5"),
                plan.files().getFirst().replacement());
        assertEquals(List.of("2.5", "2.5"), plan.modules().stream().map(module -> module.after()).toList());
    }

    @Test
    void overridesAnInheritedVersionPropertyInTheSelectedPom() throws IOException {
        Path parent = root.resolve("pom.xml");
        String original = Files.readString(parent)
                .replace("<dependencies>", "<properties><fixture.version>2.0</fixture.version></properties><dependencies>")
                .replace("<version>2.0</version>", "<version>${fixture.version}</version>");
        Files.writeString(parent, original);
        var plan = planner.plan(root, Path.of("api/pom.xml"), LIBRARY, "1.4", Scope.SELECTED_POM, options, () -> false);
        assertEquals(List.of(Path.of("api/pom.xml")), plan.files().stream().map(FileEdit::pom).toList());
        assertTrue(plan.files().getFirst().replacement().contains("<fixture.version>1.4</fixture.version>"));
        assertFalse(plan.files().getFirst().replacement().contains("<version>1.4</version>"));
        assertEquals(List.of("2.0", "1.4", "1.5"), plan.modules().stream().map(module -> module.after()).toList());
        assertEquals(original, Files.readString(parent));
    }

    @Test
    void reusesTheEditedParentPropertyInChildrenWithTheSameVersionExpression() throws IOException {
        Path parent = root.resolve("pom.xml");
        String original = Files.readString(parent)
                .replace("<dependencies>", "<properties><fixture.version>2.0</fixture.version></properties><dependencies>")
                .replace("<version>2.0</version>", "<version>${fixture.version}</version>");
        Files.writeString(parent, original);
        child("batch", """
                <dependencies><dependency>
                  <groupId>fixture</groupId><artifactId>library</artifactId><version>${fixture.version}</version>
                </dependency></dependencies>
                """);
        var plan = planner.plan(root, Path.of("batch/pom.xml"), LIBRARY, "2.5", Scope.REACTOR, options, () -> false);
        assertEquals(List.of(Path.of("pom.xml")), plan.files().stream().map(FileEdit::pom).toList());
        assertEquals(List.of("2.5", "2.5", "2.5"), plan.modules().stream().map(module -> module.after()).toList());
    }

    @Test
    void editsThePropertyOfTheActiveProfileWhenTheVersionUsesIt() throws IOException {
        child("api", """
                <properties><fixture.version>2.0</fixture.version></properties>
                <dependencies><dependency>
                  <groupId>fixture</groupId><artifactId>library</artifactId><version>${fixture.version}</version>
                </dependency></dependencies>
                <profiles><profile><id>work</id>
                  <properties><fixture.version>3.0</fixture.version></properties>
                </profile></profiles>
                """);
        var active = new AnalysisOptions(options.userSettings(), List.of("work"), List.of(), true, false,
                options.localRepository());
        var plan = planner.plan(root, Path.of("api/pom.xml"), LIBRARY, "2.5", Scope.SELECTED_POM, active, () -> false);
        var edit = plan.files().getFirst();
        assertEquals(edit.original().replace("<fixture.version>3.0", "<fixture.version>2.5"), edit.replacement());
    }

    @Test
    void blocksTheChangeWhenThePropertyAlsoControlsAnotherLibrary() throws IOException {
        child("api", """
                <properties><fixture.version>3.0</fixture.version></properties>
                <dependencies>
                  <dependency><groupId>fixture</groupId><artifactId>library</artifactId><version>${fixture.version}</version></dependency>
                  <dependency><groupId>fixture</groupId><artifactId>other</artifactId><version>${fixture.version}</version></dependency>
                </dependencies>
                """);
        var error = assertThrows(IOException.class, () -> planner.plan(root, Path.of("api/pom.xml"), LIBRARY, "2.5",
                Scope.SELECTED_POM, options, () -> false));
        assertTrue(error.getMessage().contains("fixture.version"));
    }

    @Test
    void preservesImportedBomAndUsesAnExplicitVersionForTheSelectedModule() throws IOException {
        Path repository = options.localRepository().orElseThrow();
        Path bom = repository.resolve("fixture/catalog/1/catalog-1.pom");
        Files.createDirectories(bom.getParent());
        Files.writeString(bom, """
                <project>
                  <modelVersion>4.0.0</modelVersion><groupId>fixture</groupId><artifactId>catalog</artifactId><version>1</version>
                  <packaging>pom</packaging>
                  <dependencyManagement><dependencies><dependency>
                    <groupId>fixture</groupId><artifactId>library</artifactId><version>3.0</version>
                  </dependency></dependencies></dependencyManagement>
                </project>
                """);
        pom("pom.xml", """
                <groupId>fixture</groupId><artifactId>parent</artifactId><version>1</version>
                <packaging>pom</packaging><modules><module>api</module><module>batch</module></modules>
                <dependencyManagement><dependencies><dependency>
                  <groupId>fixture</groupId><artifactId>catalog</artifactId><version>1</version>
                  <type>pom</type><scope>import</scope>
                </dependency></dependencies></dependencyManagement>
                """);
        child("api", """
                <dependencies><dependency><groupId>fixture</groupId><artifactId>library</artifactId></dependency></dependencies>
                """);
        var plan = planner.plan(root, Path.of("api/pom.xml"), LIBRARY, "2.5", Scope.SELECTED_POM, options, () -> false);
        assertEquals(List.of(Path.of("api/pom.xml")), plan.files().stream().map(file -> file.pom()).toList());
        assertEquals(List.of("2.5", "1.5"), plan.modules().stream().map(module -> module.after()).toList());
        assertTrue(plan.files().getFirst().replacement().contains("<version>2.5</version>"));
    }

    @Test
    void reusesExternalRelativeParentWithoutEditingIt() throws IOException {
        Path external = Files.writeString(temp.resolve("pom.xml"), """
                <project>
                  <modelVersion>4.0.0</modelVersion><groupId>fixture</groupId><artifactId>external</artifactId><version>1</version>
                  <packaging>pom</packaging>
                  <dependencyManagement><dependencies><dependency>
                    <groupId>fixture</groupId><artifactId>library</artifactId><version>2.0</version>
                  </dependency></dependencies></dependencyManagement>
                </project>
                """).toRealPath();
        pom("pom.xml", """
                <parent><groupId>fixture</groupId><artifactId>external</artifactId><version>1</version></parent>
                <artifactId>app</artifactId>
                <dependencies><dependency>
                  <groupId>fixture</groupId><artifactId>library</artifactId><version>1.5</version>
                </dependency></dependencies>
                """);
        var plan = planner.plan(root, Path.of("pom.xml"), LIBRARY, "2.0", Scope.REACTOR, options, () -> false);
        assertEquals(List.of(Path.of("pom.xml")), plan.files().stream().map(file -> file.pom()).toList());
        assertEquals(Optional.of(external), plan.modules().getFirst().versionSource());
        assertFalse(plan.files().getFirst().replacement().contains("<version>2.0</version>"));
        assertTrue(plan.inputFingerprints().containsKey(external));
    }

    @Test
    @EnabledIfSystemProperty(named = "mdua.tree.test.repository", matches = ".+")
    void previewsAndAppliesAnOfflineChangeWithThePinnedMavenGoal() throws IOException {
        Path repository = Path.of(System.getProperty("mdua.tree.test.repository")).toAbsolutePath();
        var mavenOptions = new AnalysisOptions(options.userSettings(), List.of(), List.of(), true, false,
                Optional.of(repository));
        var selected = new ArtifactKey("de.mdua.versionfixture", "library", "jar", Optional.empty());
        var transitive = new ArtifactKey("de.mdua.versionfixture", "transitive", "jar", Optional.empty());
        for (String version : List.of("1.0", "2.0")) {
            artifact(repository, transitive, version, "");
            artifact(repository, selected, version, "<dependencies>" + dependencyXml(transitive, version) + "</dependencies>");
        }
        pom("pom.xml", """
                <groupId>fixture</groupId><artifactId>app</artifactId><version>1</version>
                <properties><library.version>2.0</library.version></properties>
                <dependencies>%s</dependencies>
                """.formatted(dependencyXml(selected, "${library.version}")));
        Path pom = root.resolve("pom.xml");
        String original = Files.readString(pom);
        var target = new ArtifactVersion(selected, "1.0");
        var dependencies = planner.dependencies(new VersionDependencyLookup.Request(root, pom, target, mavenOptions),
                () -> false);
        assertEquals(AnalysisStatus.COMPLETE, dependencies.tree().graph().status());
        var descendants = dependencies.tree().graph().dependenciesOf(pom, target);
        assertEquals(List.of(new ArtifactVersion(transitive, "1.0")),
                descendants.stream().map(edge -> edge.target().orElseThrow().artifact()).toList());
        assertEquals(original, Files.readString(pom));
        var plan = planner.preview(new Request(root, pom, selected, "1.0", Scope.SELECTED_POM, mavenOptions), () -> false);
        assertTrue(plan.resolution().confirmed());
        var change = plan.resolution().changes().getFirst();
        assertEquals(transitive, change.library());
        assertEquals(List.of("2.0"), change.before());
        assertEquals(List.of("1.0"), change.after());
        assertEquals(original, Files.readString(pom));
        planner.apply(plan);
        var snapshot = new ProjectAnalysisService(new MavenProjectModels(Optional.empty(), Optional.empty()))
                .analyze(root, new AnalysisRun(mavenOptions, () -> false, ignored -> {}));
        assertEquals(AnalysisStatus.COMPLETE, snapshot.status(), () -> snapshot.issues().toString());
        assertEquals("1.0", snapshot.projects().getFirst().dependencies().getFirst().effectiveVersion());
    }

    @Test
    @EnabledIfSystemProperty(named = "mdua.tree.test.repository", matches = ".+")
    void previewsTheEditedPomAfterCheckingTheProfileVariants() throws IOException {
        Path repository = Path.of(System.getProperty("mdua.tree.test.repository")).toAbsolutePath();
        var mavenOptions = new AnalysisOptions(options.userSettings(), List.of("work"), List.of(), true, false,
                Optional.of(repository));
        var library = new ArtifactKey("de.mdua.previewfixture", "library", "jar", Optional.empty());
        var transitive = new ArtifactKey("de.mdua.previewfixture", "transitive", "jar", Optional.empty());
        for (String version : List.of("1.0", "2.0")) {
            artifact(repository, transitive, version, "");
            artifact(repository, library, version, "<dependencies>" + dependencyXml(transitive, version) + "</dependencies>");
        }
        pom("pom.xml", """
                <groupId>fixture</groupId><artifactId>parent</artifactId><version>1</version>
                <packaging>pom</packaging>
                <modules><module>api</module><module>batch</module></modules>
                """);
        child("api", """
                <properties><library.version>2.0</library.version></properties>
                <dependencies>%s</dependencies>
                <profiles><profile><id>work</id>
                  <properties>
                    <library.version>2.0</library.version><!-- active override -->
                  </properties>
                </profile></profiles>
                """.formatted(dependencyXml(library, "${library.version}")));
        child("batch", "<dependencies>" + dependencyXml(library, "2.0") + "</dependencies>");
        Path api = Path.of("api/pom.xml");
        Path batch = Path.of("batch/pom.xml");
        String original = Files.readString(root.resolve(api));

        var plan = planner.preview(new Request(root, api, library, "1.0", Scope.SELECTED_POM, mavenOptions), () -> false);

        assertEquals(List.of(new FileEdit(api, original, original.replace(
                "2.0</library.version><!-- active override -->", "1.0</library.version><!-- active override -->"))),
                plan.files());
        assertEquals(List.of("2.0", "2.0"), plan.modules().stream().map(module -> module.before()).toList());
        assertEquals(List.of("1.0", "2.0"), plan.modules().stream().map(module -> module.after()).toList());
        assertTrue(plan.resolution().confirmed());
        assertEquals(List.of(new ResolvedChange(api, transitive,
                List.of("2.0"), List.of("1.0"))), plan.resolution().changes());
        assertEquals(List.of(api, batch), plan.modules().stream().map(module -> module.pom()).toList());
        assertEquals(original, Files.readString(root.resolve(api)));
    }

    private static void artifact(Path repository, ArtifactKey key, String version, String content) throws IOException {
        Path directory = repository.resolve(key.groupId().replace('.', '/')).resolve(key.artifactId()).resolve(version);
        Files.createDirectories(directory);
        String base = key.artifactId() + "-" + version;
        Files.writeString(directory.resolve(base + ".pom"), """
                <project><modelVersion>4.0.0</modelVersion><groupId>%s</groupId><artifactId>%s</artifactId>
                  <version>%s</version>%s
                </project>
                """.formatted(key.groupId(), key.artifactId(), version, content));
        try (var jar = new JarOutputStream(Files.newOutputStream(directory.resolve(base + ".jar")))) {
            jar.finish();
        }
    }

    private static String dependencyXml(ArtifactKey key, String version) {
        return "<dependency><groupId>%s</groupId><artifactId>%s</artifactId><version>%s</version></dependency>"
                .formatted(key.groupId(), key.artifactId(), version);
    }

    private void child(String name, String content) throws IOException {
        pom(name + "/pom.xml", """
                <parent><groupId>fixture</groupId><artifactId>parent</artifactId><version>1</version></parent>
                <artifactId>%s</artifactId>
                %s
                """.formatted(name, content));
    }

    private void pom(String relative, String content) throws IOException {
        Path path = root.resolve(relative);
        Files.createDirectories(path.getParent());
        Files.writeString(path, """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                %s</project>
                """.formatted(content));
    }
}
