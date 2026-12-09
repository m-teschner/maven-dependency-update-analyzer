package de.mdua.discovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PomDiscoveryTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void findsExactNamesIncludingUnlistedHiddenAndTargetProjects() throws IOException {
        Path root = Files.createDirectory(temporaryDirectory.resolve("project"));
        Path rootPom = write(root.resolve("pom.xml"));
        Path nested = write(root.resolve("module/nested/pom.xml"));
        Path hidden = write(root.resolve(".hidden/isolated/pom.xml"));
        Path generated = write(root.resolve("target/pom.xml"));
        write(root.resolve("wrong/POM.XML"));
        write(temporaryDirectory.resolve("outside/pom.xml"));
        Files.createDirectories(root.resolve("folder/pom.xml"));

        var result = new PomDiscovery().scan(root, () -> false);

        assertEquals(Set.of(rootPom, nested, hidden, generated), Set.copyOf(result.poms()));
        assertEquals(4, result.poms().size());
        assertEquals(0, result.issues().size());
    }

    @Test
    void ignoresDirectoryLinksAndPomLinks() throws IOException {
        Path root = Files.createDirectory(temporaryDirectory.resolve("project"));
        Path rootPom = write(root.resolve("pom.xml"));
        Path outsidePom = write(temporaryDirectory.resolve("outside/pom.xml"));
        try {
            Files.createSymbolicLink(root.resolve("link"), outsidePom.getParent());
            Files.createSymbolicLink(Files.createDirectory(root.resolve("file-link")).resolve("pom.xml"), outsidePom);
        } catch (IOException | UnsupportedOperationException unavailable) {
            assumeTrue(false, "Symbolic links are unavailable: " + unavailable.getClass().getSimpleName());
        }

        assertEquals(Set.of(rootPom), Set.copyOf(new PomDiscovery().scan(root, () -> false).poms()));
    }

    private static Path write(Path path) throws IOException {
        Files.createDirectories(path.getParent());
        return Files.writeString(path, "<project/>");
    }
}
