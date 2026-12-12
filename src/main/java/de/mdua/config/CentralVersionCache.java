package de.mdua.config;

import de.mdua.domain.ArtifactKey;
import de.mdua.versions.CentralVersionLookup;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Optional;
import java.util.Properties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Stores the latest successful Maven Central response for each groupId and artifactId. */
public final class CentralVersionCache implements CentralVersionLookup {
    private static final Logger LOG = LoggerFactory.getLogger(CentralVersionCache.class);
    private static final String RETRIEVED_AT = "retrievedAt";
    private static final String VERSION_PREFIX = "version.";
    private final CentralVersionLookup remote;
    private final Path directory;
    private final Clock clock;

    public CentralVersionCache(CentralVersionLookup remote, Path directory, Clock clock) {
        this.remote = remote;
        this.directory = directory.toAbsolutePath();
        this.clock = clock;
    }

    @Override
    public Result load(ArtifactKey artifact) throws InterruptedException {
        var result = remote.load(artifact);
        if (result.status() != Status.LOADED) {
            return result;
        }
        var retrievedAt = clock.instant();
        var properties = new Properties();
        properties.setProperty(RETRIEVED_AT, retrievedAt.toString());
        int index = 0;
        for (String version : result.versions()) {
            properties.setProperty(VERSION_PREFIX + index++, version);
        }
        save(entry(artifact), properties);
        return new Result(Status.LOADED, result.versions(), Optional.of(retrievedAt));
    }

    @Override
    public Result loadCached(ArtifactKey artifact) {
        var properties = new Properties();
        try (var reader = Files.newBufferedReader(entry(artifact))) {
            properties.load(reader);
            var retrievedAt = Instant.parse(properties.getProperty(RETRIEVED_AT, ""));
            var versions = new HashSet<String>();
            for (int index = 0; index < properties.size() - 1; index++) {
                var version = properties.getProperty(VERSION_PREFIX + index, "");
                if (version.isBlank()) {
                    throw new IllegalArgumentException("Invalid cached version");
                }
                versions.add(version);
            }
            return new Result(Status.CACHED, versions, Optional.of(retrievedAt));
        } catch (NoSuchFileException exception) {
            return CentralVersionLookup.super.loadCached(artifact);
        } catch (IOException | IllegalArgumentException | DateTimeParseException exception) {
            LOG.warn("Version catalog cache entry could not be read ({})", exception.getClass().getSimpleName());
            return CentralVersionLookup.super.loadCached(artifact);
        }
    }

    private Path entry(ArtifactKey artifact) {
        String coordinate = artifact.groupId().length() + ":" + artifact.groupId() + artifact.artifactId();
        try {
            var digest = MessageDigest.getInstance("SHA-256").digest(coordinate.getBytes(StandardCharsets.UTF_8));
            return directory.resolve(HexFormat.of().formatHex(digest) + ".properties");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private void save(Path file, Properties properties) {
        try {
            Files.createDirectories(directory);
            Path temporary = Files.createTempFile(directory, "versions-", ".tmp");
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
        } catch (IOException exception) {
            LOG.warn("Version catalog cache entry could not be saved ({})", exception.getClass().getSimpleName());
        }
    }
}
