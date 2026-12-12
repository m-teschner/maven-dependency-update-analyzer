package de.mdua.config;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProjectFolderHistoryTest {
    @TempDir Path directory;

    @Test
    void reloadsTheSavedOrderAndRemovals() {
        var file = directory.resolve("config").resolve("projektverlauf.properties");
        var history = new ProjectFolderHistory(file);
        var first = directory.resolve("Erstes Projekt").toString();
        var second = directory.resolve("Zweites Projekt – Übersicht").toString();

        assertEquals(List.of(), history.load());
        history.save(List.of(second, first));
        assertEquals(List.of(second, first), new ProjectFolderHistory(file).load());

        history.save(List.of(second));
        assertEquals(List.of(second), new ProjectFolderHistory(file).load());
        history.save(List.of());
        assertEquals(List.of(), new ProjectFolderHistory(file).load());
    }
}
