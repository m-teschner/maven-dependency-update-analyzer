package de.mdua.app;

import de.mdua.domain.VersionEditPlan;
import de.mdua.domain.VersionEditPlan.FileEdit;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Applies a confirmed plan with adjacent staging files and restores earlier replacements on failure. */
public final class VersionEditWriter {
    private static final Logger LOG = LoggerFactory.getLogger(VersionEditWriter.class);
    private final Replace move;

    public VersionEditWriter() {
        this(VersionEditWriter::replace);
    }

    VersionEditWriter(Replace move) {
        this.move = move;
    }

    public synchronized void apply(VersionEditPlan plan) throws IOException {
        Path root = plan.projectRoot();
        if (!root.isAbsolute() || !root.equals(root.toRealPath())) {
            throw stale(root);
        }
        var staged = new ArrayList<StagedFile>();
        var replaced = new ArrayList<StagedFile>();
        var retainedBackups = new HashSet<Path>();
        var seen = new HashSet<Path>();
        try {
            validateInputs(plan);
            for (var edit : plan.files()) {
                Path pom = validatedPom(root, edit);
                if (!seen.add(pom)) {
                    throw new IOException("Mehrfache POM-Änderung im Schreibplan: " + edit.pom());
                }
                Path backup = Files.createTempFile(pom.getParent(), ".mdua-original-", ".xml");
                Path replacement = null;
                try {
                    replacement = Files.createTempFile(pom.getParent(), ".mdua-neu-", ".xml");
                    Files.copy(pom, backup, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                    Files.copy(backup, replacement, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                    Files.writeString(replacement, edit.replacement(), edit.encoding());
                    staged.add(new StagedFile(edit, pom, backup, replacement));
                } catch (IOException failure) {
                    cleanup(backup);
                    cleanup(replacement);
                    throw failure;
                }
            }
            validateInputs(plan);
            for (var file : staged) {
                validatedPom(root, file.edit());
                // Include the current file if a filesystem reports failure after applying the replacement.
                replaced.add(file);
                move.replace(file.replacement(), file.pom());
            }
        } catch (IOException failure) {
            List<Path> pending = new ArrayList<>();
            for (var file : replaced.reversed()) {
                try {
                    if (Files.isRegularFile(file.pom(), LinkOption.NOFOLLOW_LINKS)
                            && file.pom().equals(file.pom().toRealPath())) {
                        String current = Files.readString(file.pom(), file.edit().encoding());
                        if (current.equals(file.edit().original())) {
                            continue;
                        }
                        if (current.equals(file.edit().replacement())) {
                            move.replace(file.backup(), file.pom());
                            continue;
                        }
                    } else if (Files.notExists(file.pom(), LinkOption.NOFOLLOW_LINKS)
                            && file.pom().getParent().equals(file.pom().getParent().toRealPath())) {
                        move.replace(file.backup(), file.pom());
                        continue;
                    }
                } catch (IOException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
                pending.add(file.pom());
                retainedBackups.add(file.backup());
            }
            if (!pending.isEmpty()) {
                var recovery = staged.stream().filter(file -> retainedBackups.contains(file.backup()))
                        .map(file -> file.pom() + " → " + file.backup()).toList();
                throw new IOException("Wiederherstellung ausstehend. Originalkopien: " + String.join(", ", recovery),
                        failure);
            }
            throw failure;
        } finally {
            for (var file : staged) {
                if (!retainedBackups.contains(file.backup())) {
                    cleanup(file.backup());
                }
                cleanup(file.replacement());
            }
        }
    }

    private static void validateInputs(VersionEditPlan plan) throws IOException {
        for (var input : plan.inputFingerprints().entrySet()) {
            if (!fingerprint(input.getKey()).equals(input.getValue())) {
                throw stale(input.getKey());
            }
        }
    }

    private static Path validatedPom(Path root, FileEdit edit) throws IOException {
        Path pom = root.resolve(edit.pom()).normalize();
        if (edit.pom().isAbsolute() || !pom.startsWith(root) || !pom.getFileName().toString().equals("pom.xml")
                || !Files.isRegularFile(pom, LinkOption.NOFOLLOW_LINKS) || !pom.equals(pom.toRealPath())
                || !Files.readString(pom, edit.encoding()).equals(edit.original())) {
            throw stale(edit.pom());
        }
        return pom;
    }

    public static Optional<String> fingerprint(Path path) throws IOException {
        try (InputStream input = Files.newInputStream(path)) {
            var digest = sha256();
            try (var hashed = new DigestInputStream(input, digest)) {
                hashed.transferTo(OutputStream.nullOutputStream());
            }
            return Optional.of(HexFormat.of().formatHex(digest.digest()));
        } catch (NoSuchFileException exception) {
            return Optional.empty();
        }
    }

    public static String fingerprint(byte[] content) {
        return HexFormat.of().formatHex(sha256().digest(content));
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    static void replace(Path source, Path destination) throws IOException {
        try {
            Files.move(source, destination, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException exception) {
            Files.move(source, destination, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static IOException stale(Path path) {
        return new IOException("Die Datei hat sich seit der Vorschau geändert oder ist nicht mehr am erwarteten Ort: "
                + path);
    }

    private static void cleanup(Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException exception) {
            LOG.warn("A temporary POM could not be removed ({})", exception.getClass().getSimpleName());
        }
    }

    @FunctionalInterface
    interface Replace {
        void replace(Path source, Path destination) throws IOException;
    }

    private record StagedFile(FileEdit edit, Path pom, Path backup, Path replacement) {}
}
