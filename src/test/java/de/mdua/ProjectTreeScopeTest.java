package de.mdua;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mdua.app.AnalysisOptions;
import de.mdua.app.AnalysisRun;
import de.mdua.app.ProjectAnalysisService;
import de.mdua.app.ProjectTreeReader;
import de.mdua.domain.AnalysisIssue;
import de.mdua.domain.AnalysisStatus;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProjectTreeScopeTest {
    @TempDir Path directory;

    @Test
    void invokesMavenOnlyForThePomInTheEnteredDirectory() throws Exception {
        Path pom = Files.writeString(directory.resolve("pom.xml"), "<project/>");
        Path child = Files.createDirectory(directory.resolve("child"));
        Files.writeString(child.resolve("pom.xml"), "<project/>");
        List<Path> invoked = new ArrayList<>();
        var service = new ProjectAnalysisService((path, run) -> {
            invoked.add(path);
            return new ProjectTreeReader.Result(List.of(), List.of(), Optional.empty(), List.of(), false);
        });

        service.analyze(directory, run());
        assertEquals(List.of(pom), invoked);

        Files.delete(pom);
        var result = service.analyze(directory, run());
        assertEquals(List.of(pom), invoked);
        assertEquals(AnalysisStatus.FAILED, result.status());
        assertEquals(AnalysisIssue.Code.PROJECT_POM_MISSING, result.issues().getFirst().code());
        assertTrue(result.projects().isEmpty());
    }

    private static AnalysisRun run() {
        return new AnalysisRun(AnalysisOptions.DEFAULT, () -> false, ignored -> {});
    }
}

