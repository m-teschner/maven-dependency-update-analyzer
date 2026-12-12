package de.mdua.config;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ProjectFolderHistory {
    private static final Logger LOG = LoggerFactory.getLogger(ProjectFolderHistory.class);
    private final Path file;

    public ProjectFolderHistory(Path file) {
        this.file = file.toAbsolutePath();
    }

    public List<String> load() {
        var properties = new Properties();
        try (var reader = Files.newBufferedReader(file)) {
            properties.load(reader);
            var folders = new ArrayList<String>();
            for (int index = 0; index < properties.size(); index++) {
                folders.add(properties.getProperty("folder." + index, ""));
            }
            return folders.stream().filter(folder -> !folder.isBlank()).distinct().toList();
        } catch (NoSuchFileException exception) {
            return List.of();
        } catch (IOException | IllegalArgumentException exception) {
            LOG.warn("Project folder history could not be loaded ({})", exception.getClass().getSimpleName());
            return List.of();
        }
    }

    public boolean save(List<String> folders) {
        var properties = new Properties();
        for (int index = 0; index < folders.size(); index++) {
            properties.setProperty("folder." + index, folders.get(index));
        }
        try {
            Files.createDirectories(file.getParent());
            Path temporary = Files.createTempFile(file.getParent(), "project-folders-", ".tmp");
            try {
                try (var writer = Files.newBufferedWriter(temporary)) {
                    properties.store(writer, null);
                }
                try {
                    Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException exception) {
                    Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temporary);
            }
            return true;
        } catch (IOException exception) {
            LOG.warn("Project folder history could not be saved ({})", exception.getClass().getSimpleName());
            return false;
        }
    }
}
