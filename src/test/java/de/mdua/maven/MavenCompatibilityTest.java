package de.mdua.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Properties;
import org.apache.maven.project.MavenProject;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.graph.DependencyNode;
import org.eclipse.aether.transfer.MetadataNotFoundException;
import org.eclipse.aether.util.graph.manager.DependencyManagerUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MavenCompatibilityTest {
    private static final String GROUP = "de.mdua.fixture";

    @TempDir
    Path temporaryDirectory;

    @BeforeEach
    void copyFixture() throws IOException, NoSuchAlgorithmException {
        MessageDigest checksum = MessageDigest.getInstance("SHA-1");
        for (String resource : List.of(
                "settings.xml", "conflict/pom.xml", "managed/pom.xml",
                "repository/de/mdua/fixture/a/1.0/a-1.0.pom",
                "repository/de/mdua/fixture/a/2.0/a-2.0.pom",
                "repository/de/mdua/fixture/a/3.0/a-3.0.pom",
                "repository/de/mdua/fixture/a/maven-metadata.xml",
                "repository/de/mdua/fixture/b/1.0/b-1.0.pom",
                "repository/de/mdua/fixture/c/1.0/c-1.0.pom",
                "repository/de/mdua/fixture/bom/1.0/bom-1.0.pom")) {
            Path destination = temporaryDirectory.resolve(resource);
            Files.createDirectories(destination.getParent());
            try (var input = Objects.requireNonNull(getClass().getResourceAsStream("/fixtures/" + resource))) {
                Files.copy(input, destination);
            }
            if (resource.startsWith("repository/")) {
                byte[] digest = checksum.digest(Files.readAllBytes(destination));
                Files.writeString(destination.resolveSibling(destination.getFileName() + ".sha1"),
                        HexFormat.of().formatHex(digest));
            }
        }
    }

    @Test
    void keepsDisplacedReferencesInRawModelsAndDescriptors() throws Exception {
        try (FixtureMavenContext context = openContext()) {
            MavenProject project = context.buildProject(temporaryDirectory.resolve("conflict/pom.xml"));
            assertEquals("${a.version}", project.getOriginalModel().getDependencies().getFirst().getVersion());
            assertEquals("2.0", project.getModel().getDependencies().getFirst().getVersion());
            assertEquals(List.of("fixture"), project.getRemoteProjectRepositories().stream()
                    .map(repository -> repository.getId()).toList());

            DependencyNode effective = context.collectSelectedDependencies(project);
            assertEquals("2.0", child(effective, "a").getArtifact().getVersion());
            assertEquals(3, effective.getChildren().size());
            assertTrue(child(effective, "b").getChildren().isEmpty());
            assertTrue(child(effective, "c").getChildren().isEmpty());

            assertReference(context, project, "b", "1.0", "1.0");
            assertReference(context, project, "c", "${a.version}", "3.0");
        }
    }

    @Test
    void keepsForeignVersionWhenProjectBomManagesTheTransitiveDependency() throws Exception {
        try (FixtureMavenContext context = openContext()) {
            MavenProject project = context.buildProject(temporaryDirectory.resolve("managed/pom.xml"));
            assertEquals(List.of("b"), project.getDependencies().stream()
                    .map(dependency -> dependency.getArtifactId()).toList());
            assertEquals("2.0", project.getDependencyManagement().getDependencies().getFirst().getVersion());

            DependencyNode selected = child(child(context.collectSelectedDependencies(project), "b"), "a");
            assertEquals("2.0", selected.getArtifact().getVersion());
            assertEquals("1.0", DependencyManagerUtils.getPremanagedVersion(selected));
            assertReference(context, project, "b", "1.0", "1.0");
        }
    }

    @Test
    void resolvesVersionsFromTheMirroredFileRepositoryAndReusesCachedPomOffline() throws Exception {
        Path pom = temporaryDirectory.resolve("conflict/pom.xml");
        try (FixtureMavenContext context = openContext()) {
            MavenProject project = context.buildProject(pom);
            var versions = context.resolveVersionRange(project, new DefaultArtifact(GROUP, "a", "jar", "[1.0,)"));
            assertEquals(List.of("1.0", "2.0", "3.0"), versions.getVersions().stream()
                    .map(Object::toString).toList());
            assertEquals(1, versions.getExceptions().size());
            var missingLocalMetadata = assertInstanceOf(
                    MetadataNotFoundException.class, versions.getExceptions().getFirst());
            assertNull(missingLocalMetadata.getRepository());
            assertEquals(List.of("fixture", "fixture", "fixture"), versions.getVersions().stream()
                    .map(version -> versions.getRepository(version).getId()).toList());
            assertReference(context, project, "b", "1.0", "1.0");
        }

        assertTrue(Files.isRegularFile(temporaryDirectory.resolve("cache/de/mdua/fixture/b/1.0/b-1.0.pom")));
        Path settings = temporaryDirectory.resolve("settings.xml");
        Files.writeString(settings, Files.readString(settings).replace(
                "<offline>false</offline>", "<offline>true</offline>"));
        Files.move(temporaryDirectory.resolve("repository"), temporaryDirectory.resolve("offline-repository"));
        try (FixtureMavenContext context = openContext()) {
            assertTrue(context.isOffline());
            assertReference(context, context.buildProject(pom), "b", "1.0", "1.0");
        }
    }

    private FixtureMavenContext openContext() throws Exception {
        Properties fixtureProperties = new Properties();
        fixtureProperties.setProperty("fixture.repository", temporaryDirectory.resolve("repository").toUri().toString());
        fixtureProperties.setProperty("fixture.cache", temporaryDirectory.resolve("cache").toString());
        return FixtureMavenContext.open(temporaryDirectory.resolve("settings.xml"), fixtureProperties);
    }

    private static void assertReference(
            FixtureMavenContext context, MavenProject project, String source, String expression, String version)
            throws Exception {
        var artifact = new DefaultArtifact(GROUP, source, "jar", "1.0");
        var raw = context.readRawPom(project, artifact).getDependencies();
        assertEquals(1, raw.size());
        assertEquals("a", raw.getFirst().getArtifactId());
        assertEquals(expression, raw.getFirst().getVersion());

        var descriptor = context.readDescriptor(project, artifact);
        assertEquals(artifact, descriptor.getArtifact());
        assertEquals(1, descriptor.getDependencies().size());
        var target = descriptor.getDependencies().getFirst().getArtifact();
        assertEquals(GROUP, target.getGroupId());
        assertEquals("a", target.getArtifactId());
        assertEquals("jar", target.getExtension());
        assertEquals("", target.getClassifier());
        assertEquals(version, target.getVersion());
    }

    private static DependencyNode child(DependencyNode parent, String artifactId) {
        return parent.getChildren().stream()
                .filter(node -> artifactId.equals(node.getArtifact().getArtifactId()))
                .findFirst()
                .orElseThrow();
    }
}
