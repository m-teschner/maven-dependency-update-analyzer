package de.mdua.discovery;

import de.mdua.domain.AnalysisIssue;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;

public final class PomDiscovery {
    public Result scan(Path directory, BooleanSupplier cancelled) {
        return scan(directory, cancelled, ignored -> {});
    }

    public Result scan(Path directory, BooleanSupplier cancelled, IntConsumer progress) {
        Path root = directory.toAbsolutePath().normalize();
        List<Path> poms = new ArrayList<>();
        List<AnalysisIssue> issues = new ArrayList<>();
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            return new Result(poms, List.of(new AnalysisIssue(AnalysisIssue.Code.SCAN_FAILED, root)));
        }

        try {
            Path realRoot = root.toRealPath();
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes attributes) {
                    if (cancelled.getAsBoolean()) {
                        return FileVisitResult.TERMINATE;
                    }
                    try {
                        // Windows junctions can be reported as directories even without FOLLOW_LINKS.
                        if (realRoot.resolve(root.relativize(path)).equals(path.toRealPath())) {
                            return FileVisitResult.CONTINUE;
                        }
                    } catch (IOException exception) {
                        issues.add(new AnalysisIssue(AnalysisIssue.Code.SCAN_FAILED, path));
                    }
                    return FileVisitResult.SKIP_SUBTREE;
                }

                @Override
                public FileVisitResult visitFile(Path path, BasicFileAttributes attributes) {
                    if (cancelled.getAsBoolean()) {
                        return FileVisitResult.TERMINATE;
                    }
                    if (attributes.isRegularFile() && path.getFileName().toString().equals("pom.xml")) {
                        poms.add(path);
                        progress.accept(poms.size());
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path path, IOException exception) {
                    issues.add(new AnalysisIssue(AnalysisIssue.Code.SCAN_FAILED, path));
                    return cancelled.getAsBoolean() ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path path, IOException exception) {
                    if (exception != null) {
                        issues.add(new AnalysisIssue(AnalysisIssue.Code.SCAN_FAILED, path));
                    }
                    return cancelled.getAsBoolean() ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException | SecurityException exception) {
            issues.add(new AnalysisIssue(AnalysisIssue.Code.SCAN_FAILED, root));
        }
        poms.sort(Path::compareTo);
        return new Result(poms, issues);
    }

    public record Result(List<Path> poms, List<AnalysisIssue> issues) {
        public Result {
            poms = List.copyOf(poms);
            issues = List.copyOf(issues);
        }
    }
}
