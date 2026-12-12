package de.mdua.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mdua.app.AnalysisOptions;
import de.mdua.app.AnalysisMetrics.Phase;
import de.mdua.app.AnalysisProgress;
import de.mdua.app.AnalysisRun;
import de.mdua.discovery.PomDiscovery;
import de.mdua.domain.AnalysisIssue;
import de.mdua.domain.AnalysisStatus;
import de.mdua.domain.ArtifactKey;
import de.mdua.graph.ReferenceGraph;
import de.mdua.graph.ReferencePaths;
import de.mdua.graph.ReferenceVersion;
import de.mdua.graph.ResolutionEvidence;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReferenceAnalysisTest {
    @TempDir Path temporary;
    private Path workspace;
    private Path repository;
    private FixtureAnalysis analysis;

    @BeforeEach
    void configure() throws IOException {
        workspace = Files.createDirectory(temporary.resolve("workspace"));
        repository = Files.createDirectory(temporary.resolve("repository"));
        Path settings = write(temporary.resolve("settings.xml"), """
                <settings><localRepository>%s</localRepository>
                <mirrors><mirror><id>fixture</id><mirrorOf>*</mirrorOf><url>%s</url></mirror></mirrors>
                </settings>
                """.formatted(temporary.resolve("cache"), repository.toUri()));
        analysis = new FixtureAnalysis(new PomDiscovery(),
                new FixtureProjectModels(Optional.of(settings), Optional.empty()));
    }

    @Test
    void measuresEachAnalysisPhaseAndPreservesExcludedReferences() throws Exception {
        local("app", pom("app", "1", deps(dependency("b", "<version>1</version><exclusions><exclusion>"
                + "<groupId>fixture</groupId><artifactId>a</artifactId></exclusion></exclusions>"))));
        remote("b", "1", deps(dep("a", "1")));
        remote("a", "1", "");
        var run = new AnalysisRun(AnalysisOptions.DEFAULT, () -> false, ignored -> {});

        var snapshot = analysis.analyzeWithResolution(workspace, run);
        var measurement = run.metrics().snapshot();

        assertEquals(AnalysisStatus.COMPLETE, snapshot.status());
        assertEquals(1, snapshot.references().orElseThrow().index().exact(key("a", "jar", null), "1").size());
        assertEquals(2, measurement.descriptors());
        var expected = EnumSet.of(Phase.DISCOVERY, Phase.MODELS, Phase.RESOLUTION, Phase.REFERENCES,
                Phase.CORRELATION, Phase.DESCRIPTOR_RESOLUTION, Phase.DESCRIPTOR_MODEL);
        assertEquals(expected, measurement.durations().keySet());
        assertTrue(measurement.durations().values().stream().noneMatch(java.time.Duration::isNegative));
    }

    @Test
    void reusesReleaseDescriptorsAndInvalidatesTransitiveBomAndParentChanges() throws Exception {
        local("app", pom("app", "1", deps(dep("b", "1"), dep("c", "1"))));
        remote("parent", "1", "<packaging>pom</packaging><properties><leaf.version>1</leaf.version></properties>");
        remote("outer", "1", "<packaging>pom</packaging>" + importBom("inner"));
        remote("inner", "1", "<packaging>pom</packaging><dependencyManagement>"
                + deps(dep("managed", "1")) + "</dependencyManagement>");
        String inherited = """
                <parent><groupId>fixture</groupId><artifactId>parent</artifactId><version>1</version>
                    <relativePath/></parent>
                """ + importBom("outer") + deps(dep("leaf", "${leaf.version}"), dependency("managed", ""));
        remote("b", "1", inherited);
        remote("c", "1", inherited);
        for (String id : List.of("leaf", "managed")) {
            remote(id, "1", "");
            remote(id, "2", "");
        }

        var first = new AnalysisRun(AnalysisOptions.DEFAULT, () -> false, ignored -> {});
        var baseline = analysis.analyzeWithResolution(workspace, first);
        var second = new AnalysisRun(AnalysisOptions.DEFAULT, () -> false, ignored -> {});
        var warm = analysis.analyzeWithResolution(workspace, second);

        assertEquals(AnalysisStatus.COMPLETE, baseline.status());
        assertEquals(baseline.status(), warm.status());
        assertEquals(baseline.references().orElseThrow().outgoing(), warm.references().orElseThrow().outgoing());
        assertEquals(baseline.resolution(), warm.resolution());
        assertEquals(4, second.metrics().snapshot().reusedDescriptorModels());
        assertFalse(second.metrics().snapshot().durations().containsKey(Phase.DESCRIPTOR_MODEL));

        Path cache = temporary.resolve("cache/fixture");
        Path parent = cache.resolve("parent/1/parent-1.pom");
        Files.writeString(parent, Files.readString(parent).replace("<leaf.version>1", "<leaf.version>2"));
        var changedParent = new AnalysisRun(AnalysisOptions.DEFAULT, () -> false, ignored -> {});
        var afterParent = analysis.analyzeWithResolution(workspace, changedParent);
        assertEquals(Set.of("2"), descriptorVersions(afterParent, "leaf"));
        assertEquals(Set.of("1"), descriptorVersions(afterParent, "managed"));
        assertTrue(changedParent.metrics().snapshot().durations().containsKey(Phase.DESCRIPTOR_MODEL));

        Path bom = cache.resolve("inner/1/inner-1.pom");
        Files.writeString(bom, Files.readString(bom).replace(
                "<artifactId>managed</artifactId><version>1", "<artifactId>managed</artifactId><version>2"));
        var afterBom = analysis.analyzeWithResolution(workspace, () -> false);
        assertEquals(AnalysisStatus.COMPLETE, afterBom.status());
        assertEquals(Set.of("2"), descriptorVersions(afterBom, "managed"));
    }

    @Test
    void doesNotReuseDescriptorAcrossProfileAndForcedRefreshChanges() throws Exception {
        local("app", pom("app", "1", deps(dep("b", "1"))));
        remote("b", "1", """
                <properties><leaf.version>1</leaf.version></properties>
                <profiles><profile><id>alternate</id><properties><leaf.version>2</leaf.version></properties>
                </profile></profiles>
                """ + deps(dep("leaf", "${leaf.version}")));
        remote("leaf", "1", "");
        remote("leaf", "2", "");
        assertEquals(Set.of("1"), descriptorVersions(analysis.analyzeWithResolution(workspace, () -> false), "leaf"));

        var active = new AnalysisOptions(Optional.empty(), List.of("alternate"), List.of(), false, false);
        var changed = new AnalysisRun(active, () -> false, ignored -> {});
        assertEquals(Set.of("2"), descriptorVersions(analysis.analyzeWithResolution(workspace, changed), "leaf"));
        assertEquals(0, changed.metrics().snapshot().reusedDescriptorModels());
        var repeated = new AnalysisRun(active, () -> false, ignored -> {});
        analysis.analyzeWithResolution(workspace, repeated);
        assertEquals(2, repeated.metrics().snapshot().reusedDescriptorModels());

        var refresh = new AnalysisOptions(Optional.empty(), List.of("alternate"), List.of(), false, true);
        var refreshed = new AnalysisRun(refresh, () -> false, ignored -> {});
        assertEquals(Set.of("2"), descriptorVersions(analysis.analyzeWithResolution(workspace, refreshed), "leaf"));
        assertEquals(0, refreshed.metrics().snapshot().reusedDescriptorModels());
    }

    @Test
    void fileActivatedProfilesKeepTheirDescriptorOutOfTheCrossRunCache() throws Exception {
        local("app", pom("app", "1", deps(dep("b", "1"))));
        Path flag = temporary.resolve("activate-profile");
        remote("b", "1", """
                <profiles><profile><id>external</id><activation><file><exists>%s</exists></file></activation>
                <dependencies><dependency><groupId>fixture</groupId><artifactId>leaf</artifactId><version>1</version>
                </dependency></dependencies></profile></profiles>
                """.formatted(flag));
        remote("leaf", "1", "");
        var baseline = analysis.analyzeWithResolution(workspace, () -> false);
        assertEquals(Set.of(), descriptorVersions(baseline, "leaf"));

        Files.createFile(flag);
        var repeat = new AnalysisRun(AnalysisOptions.DEFAULT, () -> false, ignored -> {});
        var after = analysis.analyzeWithResolution(workspace, repeat);
        assertEquals(0, repeat.metrics().snapshot().reusedDescriptorModels());
        assertTrue(repeat.metrics().snapshot().durations().containsKey(Phase.DESCRIPTOR_MODEL));
        assertEquals(Set.of("1"), descriptorVersions(after, "leaf"));
    }

    private static String importBom(String artifact) {
        return "<dependencyManagement>" + deps(dependency(artifact,
                "<version>1</version><type>pom</type><scope>import</scope>")) + "</dependencyManagement>";
    }

    private static Set<String> descriptorVersions(FixtureSnapshot snapshot, String artifact) {
        return snapshot.references().orElseThrow().index().references(key(artifact, "jar", null)).stream()
                .flatMap(edge -> edge.version().descriptorVersion().stream()).collect(Collectors.toSet());
    }

    @Test
    void findsOriginalVersionsBeyondConflictExclusionOptionalAndTestBranches() throws Exception {
        var app = local("app", pom("app", "1", deps(dep("a", "2.0"),
                dependency("b", "<version>1</version><exclusions><exclusion>"
                        + "<groupId>fixture</groupId><artifactId>a</artifactId></exclusion></exclusions>"),
                dep("c", "1"))));
        remote("b", "1", deps(dep("a", "1.0")));
        remote("c", "1", deps(dependency("a", "<version>3.0</version><optional>true</optional><scope>test</scope>")));
        for (String version : List.of("1.0", "2.0", "3.0")) {
            remote("a", version, "");
        }

        var snapshot = analysis.analyzeWithReferences(workspace, () -> false);
        var graph = snapshot.references().orElseThrow();
        assertEquals(AnalysisStatus.COMPLETE, snapshot.status(), () -> graph.issues().toString());
        var references = graph.index().references(key("a", "jar", null));
        assertEquals(Set.of("1.0", "3.0"), references.stream()
                .map(edge -> edge.version().descriptorVersion().orElseThrow()).collect(Collectors.toSet()));
        var optional = references.stream().filter(edge -> edge.declaration().optional()).findFirst().orElseThrow();
        assertEquals("test", optional.declaration().scope());
        assertEquals("c", optional.from().artifact().key().artifactId());
        assertTrue(graph.roots().stream().anyMatch(root -> root.declaration().exclusions().size() == 1));
        assertEquals(app, new ReferencePaths(graph, optional).next(1).paths().getFirst().root().pom());
    }

    @Test
    void keepsOwnBomVersionRangesAndDistinctTypesAndReportsMissingDescriptors() throws Exception {
        local("app", pom("app", "1", deps(dep("b", "1"))));
        remote("bom", "1", "<packaging>pom</packaging>"
                + "<dependencyManagement>" + deps(dep("a", "1"), dep("only-managed", "9")) + "</dependencyManagement>");
        remote("parent", "1", "<packaging>pom</packaging><properties><managed>1</managed></properties>");
        remote("b", "1", """
                <parent><groupId>fixture</groupId><artifactId>parent</artifactId><version>1</version><relativePath/></parent>
                <dependencyManagement>
                    <dependencies><dependency><groupId>fixture</groupId><artifactId>bom</artifactId><version>${managed}</version>
                    <type>pom</type><scope>import</scope></dependency></dependencies>
                </dependencyManagement>
                """ + deps(dependency("a", ""), dependency("a", "<version>2</version><type>test-jar</type><classifier>tests</classifier>"),
                dep("range", "[1,2)"), dep("missing", "1")));
        remote("a", "1", "");
        remote("a", "2", "");

        var snapshot = analysis.analyzeWithReferences(workspace, () -> false);
        var graph = snapshot.references().orElseThrow();
        assertEquals(AnalysisStatus.PARTIAL, snapshot.status());
        var managed = graph.index().references(key("a", "jar", null)).getFirst();
        assertTrue(managed.declaration().managed());
        assertTrue(managed.version().expression().isEmpty());
        assertEquals(Optional.of("1"), managed.version().descriptorVersion());
        assertEquals("bom-1.pom", managed.declaration().versionSource().orElseThrow().path().getFileName().toString());
        assertEquals(Optional.of("2"), graph.index().references(key("a", "test-jar", "tests"))
                .getFirst().version().descriptorVersion());
        assertTrue(graph.index().references(key("only-managed", "jar", null)).isEmpty());
        var range = graph.index().references(key("range", "jar", null)).getFirst();
        assertEquals(ReferenceVersion.Kind.RANGE, range.version().kind());
        assertTrue(range.target().isEmpty());
        assertEquals(Optional.of("[1,2)"), range.version().expression());
        assertTrue(graph.issues().stream().anyMatch(issue -> issue.code() == ReferenceGraph.IssueCode.DESCRIPTOR_UNAVAILABLE
                && issue.key().artifactId().equals("missing")));
    }

    @Test
    void keepsSharedEdgesOnceAndPagesMultipleWorkspacePathsAcrossACycle() throws Exception {
        var app = local("app", pom("app", "1", deps(dep("b", "1"), dep("c", "1"))));
        remote("b", "1", deps(dep("shared", "1")));
        remote("c", "1", deps(dep("shared", "1")));
        local("shared", pom("shared", "1", deps(dep("b", "1"), dep("a", "1"))));
        remote("a", "1", "");

        var graph = analysis.analyzeWithReferences(workspace, () -> false).references().orElseThrow();

        assertEquals(AnalysisStatus.COMPLETE, graph.status(), () -> graph.issues().toString());
        var matches = graph.index().references(key("a", "jar", null));
        assertEquals(1, matches.size());
        var cursor = new ReferencePaths(graph, matches.getFirst());
        var first = cursor.next(1);
        assertTrue(first.hasMore());
        var paths = new ArrayList<>(first.paths());
        var page = first;
        for (int attempt = 0; page.hasMore() && attempt < 10; attempt++) {
            page = cursor.next(1);
            paths.addAll(page.paths());
        }
        assertFalse(page.hasMore());
        assertEquals(Set.of("b", "c"), paths.stream().filter(path -> path.root().pom().equals(app))
                .map(path -> path.root().declaration().artifactId()).collect(Collectors.toSet()));
        assertEquals(3, paths.size());
    }

    @Test
    void retainsDuplicateXmlOccurrencesAndRelocationAsSeparateEvidence() throws Exception {
        local("app", pom("app", "1", deps(dep("before", "1"))));
        remote("before", "1", """
                <distributionManagement><relocation><artifactId>after</artifactId></relocation></distributionManagement>
                """);
        remote("after", "1", deps(dep("a", "1"), dep("a", "2")));
        remote("a", "1", "");
        remote("a", "2", "");

        var graph = analysis.analyzeWithReferences(workspace, () -> false).references().orElseThrow();

        assertEquals(1, graph.relocations().size());
        var references = graph.index().references(key("a", "jar", null));
        assertEquals(Set.of("1", "2"), references.stream()
                .map(edge -> edge.version().descriptorVersion().orElseThrow()).collect(Collectors.toSet()));
        assertEquals(2, references.stream().map(edge -> edge.declaration().declarationSource().orElseThrow())
                .distinct().count());
        assertTrue(new ReferencePaths(graph, references.getFirst()).next(1).paths().getFirst()
                .hops().getFirst().relocation());
    }

    @Test
    void retainsKnownRawDeclarationsWhenForeignModelCannotBeBuilt() throws Exception {
        local("app", pom("app", "1", deps(dep("b", "1"))));
        remote("b", "1", """
                <parent><groupId>fixture</groupId><artifactId>missing-parent</artifactId><version>1</version>
                <relativePath/></parent>
                """ + deps(dep("a", "${parent.version}")));

        var graph = analysis.analyzeWithReferences(workspace, () -> false).references().orElseThrow();

        assertEquals(AnalysisStatus.PARTIAL, graph.status());
        var found = graph.index().references(key("a", "jar", null)).getFirst();
        assertEquals(Optional.of("${parent.version}"), found.version().expression());
        assertEquals(ReferenceVersion.Kind.UNRESOLVED_PROPERTY, found.version().kind());
        assertTrue(found.version().descriptorVersion().isEmpty());
        assertTrue(found.target().isEmpty());
    }

    @Test
    void isolatesDescriptorsAndRawExpressionsForDifferentRepositoryContexts() throws Exception {
        Path settings = write(temporary.resolve("settings.xml"), """
                <settings><localRepository>%s</localRepository>
                <mirrors><mirror><id>empty</id><mirrorOf>central</mirrorOf><url>%s</url></mirror></mirrors>
                </settings>
                """.formatted(temporary.resolve("cache"), repository.toUri()));
        analysis = new FixtureAnalysis(new PomDiscovery(),
                new FixtureProjectModels(Optional.of(settings), Optional.empty()));
        for (String suffix : List.of("1", "2")) {
            Path repo = Files.createDirectory(temporary.resolve("repo-" + suffix));
            local("app-" + suffix, pom("app-" + suffix, "1", """
                    <repositories><repository><id>repo-%s</id><url>%s</url></repository></repositories>
                    """.formatted(suffix, repo.toUri()) + deps(dep("b", "1"))));
            remote(repo, "b", "1", deps(dep("a", suffix)));
            remote(repo, "a", suffix, "");
        }

        for (int scan = 0; scan < 2; scan++) {
            var graph = analysis.analyzeWithReferences(workspace, () -> false).references().orElseThrow();
            assertEquals(AnalysisStatus.COMPLETE, graph.status(), () -> graph.issues().toString());
            var edges = graph.index().references(key("a", "jar", null));
            assertEquals(2, edges.size());
            for (var edge : edges) {
                assertEquals(edge.version().descriptorVersion(), edge.version().expression());
            }
            assertEquals(Set.of("1", "2"), edges.stream()
                    .map(edge -> edge.version().expression().orElseThrow()).collect(Collectors.toSet()));
        }
    }

    @Test
    void doesNotApplyTheLocalProjectBomToForeignDeclarations() throws Exception {
        local("app", pom("app", "1", """
                <dependencyManagement><dependencies><dependency>
                    <groupId>fixture</groupId><artifactId>project-bom</artifactId><version>1</version>
                    <type>pom</type><scope>import</scope>
                </dependency></dependencies></dependencyManagement>
                """ + deps(dep("b", "1"))));
        remote("project-bom", "1", "<packaging>pom</packaging><dependencyManagement>"
                + deps(dep("a", "2")) + "</dependencyManagement>");
        remote("b", "1", deps(dep("a", "1")));
        remote("a", "1", "");

        var snapshot = analysis.analyzeWithReferences(workspace, () -> false);
        var graph = snapshot.references().orElseThrow();

        assertEquals(AnalysisStatus.COMPLETE, snapshot.status(), () -> graph.issues().toString());
        assertEquals(1, graph.index().exact(key("a", "jar", null), "1").size());
        assertTrue(graph.index().exact(key("a", "jar", null), "2").isEmpty());
        assertTrue(graph.index().references(key("project-bom", "pom", null)).isEmpty());
    }

    @Test
    void keepsBaseAndActiveProfileDeclarationsWithoutAddingInactiveProfiles() throws Exception {
        local("app", pom("app", "1", deps(dep("b", "1"))));
        remote("b", "1", deps(dep("a", "1")) + """
                <profiles>
                    <profile><id>active</id><activation><activeByDefault>true</activeByDefault></activation>
                    %s</profile>
                    <profile><id>inactive</id>%s</profile>
                </profiles>
                """.formatted(deps(dep("a", "2")), deps(dep("a", "3"))));
        remote("a", "1", "");
        remote("a", "2", "");

        var graph = analysis.analyzeWithReferences(workspace, () -> false).references().orElseThrow();

        var edges = graph.index().references(key("a", "jar", null));
        assertEquals(Set.of("1", "2"), edges.stream()
                .map(edge -> edge.version().expression().orElseThrow()).collect(Collectors.toSet()));
        assertEquals(Optional.of("active"), graph.index().exact(key("a", "jar", null), "2").getFirst()
                .declaration().profile());
    }

    @Test
    void separatesManagementFromMediationAndUsesTheSelectedModulesOwnModel() throws Exception {
        String bomImport = "<dependencyManagement>"
                + deps(dependency("override-bom", "<version>1</version><type>pom</type><scope>import</scope>"))
                + "</dependencyManagement>";
        Path override = local("override", pom("override", "1", bomImport + deps(dep("b", "1"))));
        Path coalesced = local("coalesced", pom("coalesced", "1", bomImport + deps(dep("a", "2"), dep("b", "1"))));
        remote("override-bom", "1", "<packaging>pom</packaging><dependencyManagement>"
                + deps(dep("a", "2")) + "</dependencyManagement>");
        Path conflict = local("conflict", pom("conflict", "1", deps(dep("a", "3"), dep("b", "1"))));
        remote("b", "1", deps(dep("a", "1")));
        for (String version : List.of("1", "2", "3")) {
            remote("a", version, "");
        }

        var declarationsOnly = analysis.analyzeWithReferences(workspace, () -> false).references().orElseThrow();
        var snapshot = analysis.analyzeWithResolution(workspace, () -> false);
        var graph = snapshot.references().orElseThrow();
        var edge = graph.index().exact(key("a", "jar", null), "1").getFirst();
        var managed = snapshot.resolution().evidence(override, edge.id());
        var duplicated = snapshot.resolution().evidence(coalesced, edge.id());
        var mediated = snapshot.resolution().evidence(conflict, edge.id());

        assertEquals(AnalysisStatus.COMPLETE, snapshot.status());
        assertEquals(declarationsOnly.roots(), graph.roots());
        assertEquals(declarationsOnly.outgoing(), graph.outgoing());
        assertEquals(Optional.of("1"), edge.version().expression());
        assertEquals(Optional.of("1"), edge.version().descriptorVersion());
        assertEquals(ResolutionEvidence.State.SELECTED, managed.state());
        assertEquals(Optional.of("2"), managed.projectManagedVersion());
        assertEquals(Optional.of("2"), managed.selectedVersion());
        assertEquals(ResolutionEvidence.State.SELECTED, duplicated.state());
        assertEquals(ResolutionEvidence.Proof.MAVEN_SAME_VERSION, duplicated.proof());
        assertEquals(Optional.of("2"), duplicated.projectManagedVersion());
        assertEquals(Optional.of("2"), duplicated.selectedVersion());
        assertEquals(ResolutionEvidence.State.CONFLICT_OMITTED, mediated.state());
        assertEquals(Optional.empty(), mediated.projectManagedVersion());
        assertEquals(Optional.of("3"), mediated.selectedVersion());
    }

    @Test
    void reportsSelectorDecisionsAndNeverCallsAnUnvisitedBranchAConflict() throws Exception {
        Path module = local("app", pom("app", "1", deps(dep("a", "2"),
                dependency("b", "<version>1</version><exclusions><exclusion>"
                        + "<groupId>fixture</groupId><artifactId>excluded</artifactId></exclusion></exclusions>"))));
        remote("b", "1", deps(dep("excluded", "1"),
                dependency("optional", "<version>1</version><optional>true</optional>"),
                dependency("scoped", "<version>1</version><scope>test</scope>"),
                dependency("both", "<version>1</version><scope>test</scope><optional>true</optional>")));
        remote("excluded", "1", deps(dep("a", "1")));
        for (String id : List.of("optional", "scoped", "both", "a")) {
            remote(id, "1", "");
        }
        remote("a", "2", "");

        var snapshot = analysis.analyzeWithResolution(workspace, () -> false);
        var graph = snapshot.references().orElseThrow();
        var evidence = snapshot.resolution();

        assertEquals(AnalysisStatus.COMPLETE, snapshot.status());
        assertEquals(ResolutionEvidence.State.EXCLUDED,
                evidence.evidence(module, graph.index().exact(key("excluded", "jar", null), "1").getFirst().id()).state());
        assertEquals(ResolutionEvidence.State.OPTIONAL_NOT_PROPAGATED,
                evidence.evidence(module, graph.index().exact(key("optional", "jar", null), "1").getFirst().id()).state());
        assertEquals(ResolutionEvidence.State.SCOPE_NOT_INCLUDED,
                evidence.evidence(module, graph.index().exact(key("scoped", "jar", null), "1").getFirst().id()).state());
        assertEquals(ResolutionEvidence.State.UNKNOWN,
                evidence.evidence(module, graph.index().exact(key("both", "jar", null), "1").getFirst().id()).state());
        var unseen = graph.index().exact(key("a", "jar", null), "1").getFirst();
        assertEquals(ResolutionEvidence.State.NOT_IN_EFFECTIVE_GRAPH, evidence.evidence(module, unseen.id()).state());
        assertEquals(Optional.of("2"), evidence.evidence(module, unseen.id()).selectedVersion());
    }

    @Test
    void keepsUncorrelatedRawDeclarationsUnknownEvenWhenMavenSelectsAnotherVersion() throws Exception {
        Path module = local("app", pom("app", "1", deps(dep("a", "3"), dep("b", "1"))));
        remote("b", "1", deps(dep("a", "1"), dep("a", "2")));
        for (String version : List.of("1", "2", "3")) {
            remote("a", version, "");
        }

        var snapshot = analysis.analyzeWithResolution(workspace, () -> false);
        var graph = snapshot.references().orElseThrow();
        var observations = graph.index().references(key("a", "jar", null)).stream()
                .map(edge -> snapshot.resolution().evidence(module, edge.id())).toList();
        var states = observations.stream().map(ResolutionEvidence::state).collect(Collectors.toSet());

        assertTrue(states.contains(ResolutionEvidence.State.UNKNOWN));
        assertTrue(states.contains(ResolutionEvidence.State.CONFLICT_OMITTED));
        assertTrue(observations.stream().allMatch(evidence -> evidence.selectedVersion().equals(Optional.of("3"))));
    }

    @Test
    void keepsReferenceEvidenceUnknownWhenMavenCollectionIsIncomplete() throws Exception {
        Path module = local("app", pom("app", "1", deps(dep("b", "1"))));
        remote("b", "1", deps(dep("missing", "1")));

        var snapshot = analysis.analyzeWithResolution(workspace, () -> false);
        var edge = snapshot.references().orElseThrow().index().exact(key("missing", "jar", null), "1").getFirst();

        assertEquals(AnalysisStatus.PARTIAL, snapshot.status());
        assertTrue(snapshot.issues().stream().anyMatch(issue ->
                issue.code() == AnalysisIssue.Code.RESOLUTION_INCOMPLETE && issue.path().equals(module)));
        assertEquals(ResolutionEvidence.State.UNKNOWN, snapshot.resolution().evidence(module, edge.id()).state());
    }

    @Test
    void replacesTheMavenContextWhenSettingsAndExplicitProfilesChange() throws Exception {
        local("app", pom("app", "1", """
                <profiles>
                  <profile><id>previous</id>%s</profile>
                  <profile><id>current</id>%s</profile>
                </profiles>
                """.formatted(deps(dep("lib", "1")), deps(dep("lib", "2")))));
        write(workspace.resolve(".mvn/maven.config"), "-Pprevious,\u0021current");
        remote("lib", "1", "");
        Path otherRepo = Files.createDirectory(temporary.resolve("second-source"));
        remote(otherRepo, "lib", "2", "");
        Path settings = write(temporary.resolve("selected-settings.xml"), """
                <settings><localRepository>%s</localRepository>
                  <mirrors><mirror><id>second-source</id><mirrorOf>*</mirrorOf><url>%s</url></mirror></mirrors>
                </settings>
                """.formatted(temporary.resolve("second-cache"), otherRepo.toUri()));
        var before = analysis.analyzeWithResolution(workspace, () -> false);
        var events = new ArrayList<AnalysisProgress>();
        var options = new AnalysisOptions(Optional.of(settings), List.of("current"), List.of("previous"), false, true);
        var after = analysis.analyzeWithResolution(workspace, new AnalysisRun(options, () -> false, events::add));

        assertEquals("1", before.projects().getFirst().dependencies().getFirst().effectiveVersion());
        assertEquals("2", after.projects().getFirst().dependencies().getFirst().effectiveVersion());
        assertEquals(AnalysisStatus.COMPLETE, after.status(), () -> after.issues().toString());
        assertEquals(java.util.EnumSet.complementOf(java.util.EnumSet.of(AnalysisProgress.Stage.MAVEN_TREE)),
                events.stream().map(AnalysisProgress::stage).collect(Collectors.toSet()));
        assertTrue(Files.exists(temporary.resolve("second-cache/fixture/lib/2/lib-2.pom")));
    }

    private static ArtifactKey key(String id, String type, String classifier) {
        return new ArtifactKey("fixture", id, type, Optional.ofNullable(classifier));
    }

    private Path local(String directory, String xml) throws IOException {
        return write(workspace.resolve(directory).resolve("pom.xml"), xml);
    }

    private void remote(String id, String version, String content) throws Exception {
        remote(repository, id, version, content);
    }

    private static void remote(Path repo, String id, String version, String content) throws Exception {
        Path path = write(repo.resolve("fixture").resolve(id).resolve(version).resolve(id + "-" + version + ".pom"),
                pom(id, version, content));
        String sha1 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(Files.readAllBytes(path)));
        write(path.resolveSibling(path.getFileName() + ".sha1"), sha1);
    }

    private static String pom(String id, String version, String content) {
        return "<project xmlns=\"http://maven.apache.org/POM/4.0.0\"><modelVersion>4.0.0</modelVersion>"
                + "<groupId>fixture</groupId><artifactId>" + id + "</artifactId><version>" + version + "</version>"
                + content + "</project>";
    }

    private static String deps(String... dependencies) {
        return "<dependencies>" + String.join("", dependencies) + "</dependencies>";
    }

    private static String dep(String id, String version) {
        return dependency(id, "<version>" + version + "</version>");
    }

    private static String dependency(String id, String content) {
        return "<dependency><groupId>fixture</groupId><artifactId>" + id + "</artifactId>" + content + "</dependency>";
    }

    private static Path write(Path path, String content) throws IOException {
        Files.createDirectories(path.getParent());
        return Files.writeString(path, content);
    }
}
