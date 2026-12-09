package de.mdua.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mdua.domain.ArtifactKey;
import de.mdua.domain.VersionEditPlan;
import de.mdua.domain.VersionEditPlan.FileEdit;
import de.mdua.domain.VersionEditPlan.Resolution;
import de.mdua.domain.VersionEditPlan.Scope;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class VersionEditWriterTest {
    @TempDir Path root;

    @Test
    void appliesAllProposedFiles() throws IOException {
        var plan = plan();
        new VersionEditWriter().apply(plan);
        assertEquals("new parent", Files.readString(root.resolve("pom.xml")));
        assertEquals("new child", Files.readString(root.resolve("child/pom.xml")));
    }

    @Test
    void rejectsChangesToAnUneditedInputBeforeAnyWrite() throws IOException {
        var plan = plan();
        Files.writeString(root.resolve("config"), "different config");
        var error = assertThrows(IOException.class, () -> new VersionEditWriter().apply(plan));
        assertTrue(error.getMessage().contains("config"));
        assertEquals("old parent", Files.readString(root.resolve("pom.xml")));
        assertEquals("old child", Files.readString(root.resolve("child/pom.xml")));
    }

    @Test
    void restoresParentWhenReplacingChildFails() throws IOException {
        var plan = plan();
        var moves = new AtomicInteger();
        var writer = new VersionEditWriter((source, destination) -> {
            if (moves.incrementAndGet() == 2) {
                throw new IOException("test failure");
            }
            VersionEditWriter.replace(source, destination);
        });
        assertThrows(IOException.class, () -> writer.apply(plan));
        assertEquals("old parent", Files.readString(root.resolve("pom.xml")));
        assertEquals("old child", Files.readString(root.resolve("child/pom.xml")));
        try (var files = Files.walk(root)) {
            assertEquals(5, files.count());
        }
    }

    private VersionEditPlan plan() throws IOException {
        Path project = root.toRealPath();
        Path parent = Path.of("pom.xml");
        Path child = Path.of("child/pom.xml");
        Files.createDirectory(project.resolve("child"));
        Files.writeString(project.resolve(parent), "old parent");
        Files.writeString(project.resolve(child), "old child");
        Path config = Files.writeString(project.resolve("config"), "old config");
        return new VersionEditPlan(project, new ArtifactKey("fixture", "library", "jar", Optional.empty()),
                "2.0", Scope.REACTOR,
                List.of(new FileEdit(parent, "old parent", "new parent"), new FileEdit(child, "old child", "new child")),
                List.of(), Map.of(config, VersionEditWriter.fingerprint(config)), Resolution.unconfirmed());
    }
}
