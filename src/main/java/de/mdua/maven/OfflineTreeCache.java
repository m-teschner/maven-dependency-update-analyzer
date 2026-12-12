package de.mdua.maven;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.function.BooleanSupplier;

/** Stores a complete Maven tree in its original format, with the input fingerprint and analysis time. */
final class OfflineTreeCache {
    private static final String FORMAT = "mdua-offline-tree-2";
    private static final int MAX_ENTRY_BYTES = (int) MavenTreeCommand.MAX_TREE_BYTES + 256
            + 2 * OfflineTreeTrace.MAX_REPORT_BYTES;
    private final Path directory;

    OfflineTreeCache(Path directory) {
        this.directory = directory.toAbsolutePath().normalize();
    }

    Optional<MavenTreeCommand.Result> load(Path pom, String fingerprint, Map<String, Path> coordinates,
            BooleanSupplier cancelled) {
        Path entry = entry(pom);
        try (var stream = Files.newInputStream(entry)) {
            byte[] data = stream.readNBytes(MAX_ENTRY_BYTES + 1);
            if (data.length > MAX_ENTRY_BYTES) {
                return Optional.empty();
            }
            String[] fields = new String(data, StandardCharsets.UTF_8).split("\n", 6);
            if (fields.length != 6 || !FORMAT.equals(fields[0]) || !fingerprint.equals(fields[1])
                    || !digest(fields[4] + "\n" + fields[5]).equals(fields[3])) {
                return Optional.empty();
            }
            var trace = new String(Base64.getDecoder().decode(fields[4]), StandardCharsets.UTF_8);
            if (!OfflineTreeTrace.matches(trace, cancelled)) {
                return Optional.empty();
            }
            Instant analyzedAt = Instant.parse(fields[2]);
            var modules = MavenTreeParser.readModules(new StringReader(fields[5]), coordinates);
            return modules.size() == coordinates.size() && !cancelled.getAsBoolean()
                    ? Optional.of(new MavenTreeCommand.Result(modules, Optional.empty(), Optional.of(analyzedAt)))
                    : Optional.empty();
        } catch (IOException | IllegalArgumentException | DateTimeParseException exception) {
            return Optional.empty();
        }
    }

    void save(Path pom, String fingerprint, Path tree, String trace, BooleanSupplier cancelled) {
        try {
            Files.createDirectories(directory);
            Path temporary = Files.createTempFile(directory, "tree-", ".tmp");
            try {
                String content = Base64.getEncoder().encodeToString(trace.getBytes(StandardCharsets.UTF_8))
                        + "\n" + Files.readString(tree);
                try (var writer = Files.newBufferedWriter(temporary)) {
                    writer.write(FORMAT + "\n" + fingerprint + "\n" + Instant.now() + "\n" + digest(content) + "\n");
                    writer.write(content);
                }
                if (!cancelled.getAsBoolean()) {
                    try {
                        Files.move(temporary, entry(pom), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    } catch (AtomicMoveNotSupportedException exception) {
                        Files.move(temporary, entry(pom), StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException exception) {
            // A cache write must not discard an otherwise successful Maven analysis.
        }
    }

    private Path entry(Path pom) {
        return directory.resolve(digest(pom.toAbsolutePath().normalize().toString()) + ".tree");
    }

    private static String digest(String value) {
        return HexFormat.of().formatHex(OfflineTreeInputs.sha256().digest(value.getBytes(StandardCharsets.UTF_8)));
    }
}
