package de.mdua.maven;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;
import org.eclipse.aether.DefaultRepositorySystemSession;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OfflineTreeCacheTest {
    @TempDir Path temporary;

    @Test
    void allowsSkippedRepositoryFilterAndRejectsEnabledFilter() {
        String prefixes = "aether.remoteRepositoryFilter.prefixes";
        var session = new DefaultRepositorySystemSession().setOffline(true);
        session.setConfigProperty(prefixes + ".skipped", true);
        assertDoesNotThrow(() -> OfflineTreeRepositorySpy.requireStandardOffline(session));
        session.setConfigProperty(prefixes, true);
        assertDoesNotThrow(() -> OfflineTreeRepositorySpy.requireStandardOffline(session));
        session.setConfigProperty(prefixes + ".skipped", false);
        assertThrows(IOException.class, () -> OfflineTreeRepositorySpy.requireStandardOffline(session));
    }

    @Test
    void rejectsChangedInputsCancelledReadsAndCorruptTreeContent() throws Exception {
        var pom = temporary.resolve("pom.xml");
        var projects = Map.of("fixture:app:1", pom);
        var tree = Files.writeString(temporary.resolve("tree.txt"), """
                fixture:app:pom:1
                +- fixture:lib:jar:1:compile
                """);
        var directory = temporary.resolve("cache");
        var cache = new OfflineTreeCache(directory);
        Path input = Files.writeString(temporary.resolve("observed.pom"), "original");
        var originalTimestamp = Files.getLastModifiedTime(input);
        var properties = new Properties();
        properties.setProperty("f" + input, OfflineTreeRepositorySpy.fingerprint(input, false));
        var trace = new StringWriter();
        properties.store(trace, OfflineTreeRepositorySpy.FORMAT);
        cache.save(pom, "first", tree, trace.toString(), () -> false);
        assertTrue(cache.load(pom, "second", projects, () -> false).isEmpty());
        assertTrue(cache.load(pom, "first", projects, () -> true).isEmpty());

        var hit = new OfflineTreeCache(directory).load(pom, "first", projects, () -> false).orElseThrow();
        assertTrue(hit.cachedAt().isPresent());
        assertEquals("1", hit.modules().getFirst().entries().getFirst().artifact().version());
        Files.writeString(input, "changed!");
        assertTrue(cache.load(pom, "first", projects, () -> false).isEmpty());
        Files.writeString(input, "original");
        Files.setLastModifiedTime(input, originalTimestamp);
        assertTrue(cache.load(pom, "first", projects, () -> false).isPresent());
        try (var files = Files.list(directory)) {
            var entry = files.findFirst().orElseThrow();
            Files.writeString(entry, Files.readString(entry).replace("fixture:lib:jar:1", "fixture:lib:jar:2"));
        }
        assertTrue(cache.load(pom, "first", projects, () -> false).isEmpty());
    }
}
