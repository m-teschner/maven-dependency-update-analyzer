package de.mdua.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mdua.app.AnalysisMetrics;
import de.mdua.app.AnalysisOptions;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.eclipse.aether.DefaultRepositorySystemSession;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.repository.LocalArtifactRequest;
import org.eclipse.aether.repository.RemoteRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OfflineRepositoryAliasesTest {
    @TempDir Path temporary;

    @Test
    void acceptsResolver2OriginOnlyForTheConfiguredRepositoryIdAndUrl() throws Exception {
        var repository = Files.createDirectory(temporary.resolve("repository"));
        var options = new AnalysisOptions(Optional.empty(), List.of(), List.of(), true, false);
        var invocation = MavenInvocation.read(temporary, options);
        try (var context = MavenContext.open(Optional.empty(), Optional.empty(), invocation,
                Optional.of(repository.toString()), () -> false, new AnalysisMetrics(), ignored -> {})) {
            var session = context.session();
            var manager = session.getLocalRepositoryManager();
            var central = new RemoteRepository.Builder("central", "default", "https://repo.maven.apache.org/maven2").build();
            var artifact = new DefaultArtifact("fixture:library:jar:1");
            var cached = repository.resolve(manager.getPathForRemoteArtifact(artifact, central, ""));
            Files.createDirectories(cached.getParent());
            Files.writeString(cached, "fixture");
            String origin = "library-1.jar>central-8fac3ebd6edbaca3c794783fa38088af0aa128e7=\n";
            var tracking = Files.writeString(cached.resolveSibling("_remote.repositories"), origin);

            var exact = new LocalArtifactRequest(artifact, List.of(central), "");
            var hit = manager.find(session, exact);
            assertTrue(hit.isAvailable());
            assertEquals(central, hit.getRepository());
            assertEquals(cached, hit.getFile().toPath());
            var wrongUrl = new RemoteRepository.Builder(central).setUrl("https://mirror.invalid/maven2").build();
            var wrongId = new RemoteRepository.Builder(central).setId("other").build();
            assertFalse(manager.find(session, new LocalArtifactRequest(artifact, List.of(wrongUrl, wrongId), "")).isAvailable());
            assertFalse(manager.find(new DefaultRepositorySystemSession(session).setOffline(false), exact).isAvailable());
            assertEquals(origin, Files.readString(tracking));
        }
    }
}
