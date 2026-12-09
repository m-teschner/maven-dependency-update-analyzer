package de.mdua.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import de.mdua.app.AnalysisOptions;
import de.mdua.app.AnalysisRun;
import de.mdua.discovery.PomDiscovery;
import de.mdua.versions.RepositoryResultStatus;
import de.mdua.versions.VersionCatalogResult;
import de.mdua.versions.VersionCatalogService;
import de.mdua.versions.VersionSource;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MavenVersionCatalogTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void recognizesOnlyDirectCentralEndpointsAsPublicEvidence() {
        assertTrue(MavenMetadataSource.isPublicCentral("https://repo.maven.apache.org/maven2/"));
        assertTrue(MavenMetadataSource.isPublicCentral("https://repo1.maven.org/maven2"));
        assertFalse(MavenMetadataSource.isPublicCentral("https://repo.maven.apache.org.example.com/maven2"));
        assertFalse(MavenMetadataSource.isPublicCentral("https://repo.maven.apache.org/maven2?private=true"));
        assertFalse(MavenMetadataSource.isPublicCentral("https://mirror.example.com/maven2"));
    }

    @Test
    void mergesAllEffectiveRepositoriesAndKeepsGoodVersionsWhenMetadataIsInvalid() throws Exception {
        Path primary = Files.createDirectory(temporaryDirectory.resolve("primary"));
        Path secondary = Files.createDirectory(temporaryDirectory.resolve("secondary"));
        Path invalid = Files.createDirectory(temporaryDirectory.resolve("invalid"));
        writeMetadata(primary, "library", metadata("library", "1.0", "2.0"));
        writeMetadata(secondary, "library", metadata("library", "2.0", "3.0-RC1", "3.0-SNAPSHOT"));
        writeMetadata(invalid, "library", "<metadata><versioning>");
        Path settings = settings(primary.toUri().toString(), false, "");
        Path firstPom = pom("first", "library", """
                <repositories>
                    <repository><id>secondary</id><url>%s</url>
                        <snapshots><enabled>false</enabled></snapshots>
                    </repository>
                    <repository><id>invalid</id><url>%s</url></repository>
                </repositories>
                """.formatted(secondary.toUri(), invalid.toUri()));
        Path secondPom = pom("second", "library", "");

        VersionCatalogResult first = read(settings, firstPom);
        VersionCatalogResult second = read(settings, secondPom);

        assertEquals(RepositoryResultStatus.PARTIAL, first.status());
        assertEquals(Set.of("1.0", "2.0", "3.0-RC1"), versions(first));
        assertEquals(Set.of("private-mirror", "secondary"), first.versions().stream()
                .filter(version -> version.version().equals("2.0")).findFirst().orElseThrow()
                .repositories().stream().map(VersionSource.Repository::id).collect(Collectors.toSet()));
        assertTrue(first.repositories().stream().anyMatch(listing ->
                listing.repository().id().equals("invalid") && listing.state() == VersionSource.State.INVALID_METADATA));
        assertEquals(RepositoryResultStatus.COMPLETE, second.status());
        assertEquals(Set.of("1.0", "2.0"), versions(second));
        assertFalse(second.confirmsPublicVersion("1.0"));
    }

    @Test
    void usesCachedMetadataOfflineAndNeverReadsAnUncachedFileRemote() throws Exception {
        Path mirror = Files.createDirectory(temporaryDirectory.resolve("mirror"));
        writeMetadata(mirror, "library", metadata("library", "1.0", "2.0"));
        writeMetadata(mirror, "uncached", metadata("uncached", "9.0"));
        Path online = settings(mirror.toUri().toString(), false, "");
        Path libraryPom = pom("library-app", "library", "");
        Path otherPom = pom("uncached-app", "uncached", "");
        assertEquals(Set.of("1.0", "2.0"), versions(read(online, libraryPom)));

        Path offline = settings(mirror.toUri().toString(), true, "");
        var cached = read(offline, libraryPom);
        var forcedOffline = new AnalysisOptions(Optional.empty(), List.of(), List.of(), true, false);
        var uncached = read(online, otherPom, forcedOffline);
        assertEquals(RepositoryResultStatus.OFFLINE_LOCAL_ONLY, cached.status());
        assertEquals(Set.of("1.0", "2.0"), versions(cached));
        assertTrue(cached.repositories().stream().anyMatch(listing ->
                listing.repository().id().equals("private-mirror") && listing.state() == VersionSource.State.OFFLINE_CACHE));
        assertEquals(RepositoryResultStatus.OFFLINE_LOCAL_ONLY, uncached.status());
        assertTrue(uncached.versions().isEmpty());
        assertFalse(Files.exists(temporaryDirectory.resolve("cache/fixture/uncached/maven-metadata-private-mirror.xml")));
    }

    @Test
    void marksAnUnreadableCatalogueAsFailedWhenNoSourceContainsMetadata() throws Exception {
        Path empty = Files.createDirectory(temporaryDirectory.resolve("empty"));
        Path settings = settings(empty.toUri().toString(), false, "");

        var catalog = read(settings, pom("empty-app", "library", ""));

        assertEquals(RepositoryResultStatus.FAILED, catalog.status());
        assertTrue(catalog.versions().isEmpty());
        assertTrue(catalog.repositories().stream().anyMatch(listing ->
                listing.repository().id().equals("private-mirror") && listing.state() == VersionSource.State.NOT_FOUND));
    }

    @Test
    void refreshChecksUpdatedMetadataEvenWhenMavenHasADailyCacheEntry() throws Exception {
        Path mirror = Files.createDirectory(temporaryDirectory.resolve("mirror"));
        Path settings = settings(mirror.toUri().toString(), false, "");
        Path pom = pom("app", "library", "");
        writeMetadata(mirror, "library", metadata("library", "1.0"));
        assertEquals(Set.of("1.0"), versions(read(settings, pom)));
        writeMetadata(mirror, "library", metadata("library", "2.0"));

        var refresh = new AnalysisOptions(Optional.empty(), List.of(), List.of(), false, true);
        assertEquals(Set.of("2.0"), versions(read(settings, pom, refresh)));
    }

    @Test
    void refreshesOnlyMetadataOfAnAlreadyAnalyzedModule() throws Exception {
        Path mirror = Files.createDirectory(temporaryDirectory.resolve("mirror"));
        Path settings = settings(mirror.toUri().toString(), false, "");
        Path pom = pom("app", "library", "");
        writeMetadata(mirror, "library", metadata("library", "1.0"));
        var service = new FixtureAnalysis(new PomDiscovery(),
                new FixtureProjectModels(Optional.of(settings), Optional.empty()));
        var snapshot = service.analyze(temporaryDirectory.resolve("workspace"), () -> false);
        var source = Optional.ofNullable(snapshot.versionSources().get(pom));
        var artifact = snapshot.projects().getFirst().dependencies().getFirst().artifactKey();
        var catalog = new VersionCatalogService();
        assertEquals(Set.of("1.0"), versions(catalog.load(source, artifact)));
        writeMetadata(mirror, "library", metadata("library", "2.0"));
        Files.delete(pom);

        assertEquals(Set.of("2.0"), versions(catalog.refresh(source, artifact)));
    }

    @Test
    void aCancelledSlowHttpReadReleasesTheWorker() throws Exception {
        var started = new CountDownLatch(1);
        var respond = new CountDownLatch(1);
        byte[] xml = metadata("library", "2.0").getBytes(StandardCharsets.UTF_8);
        byte[] sha1 = checksum(xml).getBytes(StandardCharsets.US_ASCII);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                if (respond.getCount() == 0) {
                    String path = exchange.getRequestURI().getPath();
                    if (!path.endsWith(".xml") && !path.endsWith(".xml.sha1")) {
                        exchange.sendResponseHeaders(404, -1);
                        return;
                    }
                    byte[] body = path.endsWith(".sha1") ? sha1 : xml;
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                    return;
                }
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write('<');
                exchange.getResponseBody().flush();
                started.countDown();
                respond.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        var executor = Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().factory());
        try {
            Path settings = settings("http://127.0.0.1:" + server.getAddress().getPort() + "/repository", false, "");
            Path pom = pom("slow-app", "library", "");
            var query = executor.submit(() -> read(settings, pom));
            assertTrue(started.await(7, TimeUnit.SECONDS));
            assertTrue(query.cancel(true));
            assertEquals("available", executor.submit(() -> "available").get(13, TimeUnit.SECONDS));
            respond.countDown();
            var refresh = new AnalysisOptions(Optional.empty(), List.of(), List.of(), false, true);
            assertEquals(Set.of("2.0"), versions(executor.submit(() -> read(settings, pom, refresh))
                    .get(6, TimeUnit.SECONDS)));
        } finally {
            respond.countDown();
            server.stop(0);
            executor.shutdownNow();
        }
    }

    @Test
    void usesTheHttpProxyFromSettingsForTheSelectedMirror() throws Exception {
        byte[] xml = metadata("library", "2.0", "3.0").getBytes(StandardCharsets.UTF_8);
        byte[] checksum = checksum(xml).getBytes(StandardCharsets.US_ASCII);
        var proxied = new AtomicBoolean();
        HttpServer proxy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        proxy.createContext("/", exchange -> {
            try (exchange) {
                if (!"fixture.invalid".equals(exchange.getRequestURI().getHost())) {
                    exchange.sendResponseHeaders(404, -1);
                    return;
                }
                proxied.set(true);
                String path = exchange.getRequestURI().getPath();
                byte[] content;
                if (path.endsWith("/maven-metadata.xml")) {
                    content = xml;
                } else if (path.endsWith("/maven-metadata.xml.sha1")) {
                    content = checksum;
                } else {
                    exchange.sendResponseHeaders(404, -1);
                    return;
                }
                exchange.sendResponseHeaders(200, content.length);
                exchange.getResponseBody().write(content);
            }
        });
        proxy.start();
        try {
            Path settings = settings("http://fixture.invalid/repository", false, """
                    <proxies><proxy>
                        <id>fixture-proxy</id><active>true</active><protocol>http</protocol>
                        <host>127.0.0.1</host><port>%d</port>
                    </proxy></proxies>
                    """.formatted(proxy.getAddress().getPort()));

            var catalog = read(settings, pom("proxied-app", "library", ""));

            assertTrue(proxied.get(), () -> catalog.repositories().toString());
            assertEquals(RepositoryResultStatus.COMPLETE, catalog.status());
            assertEquals(Set.of("2.0", "3.0"), versions(catalog));
        } finally {
            proxy.stop(0);
        }
    }

    private VersionCatalogResult read(Path settings, Path pom) {
        return read(settings, pom, AnalysisOptions.DEFAULT);
    }

    private VersionCatalogResult read(Path settings, Path pom, AnalysisOptions options) {
        Path root = temporaryDirectory.resolve("workspace");
        var service = new FixtureAnalysis(
                new PomDiscovery(), new FixtureProjectModels(Optional.of(settings), Optional.empty()));
        var result = service.analyze(root, new AnalysisRun(options, () -> false, ignored -> {}));
        var project = result.projects().stream().filter(candidate -> candidate.path().equals(pom))
                .findFirst().orElseThrow();
        var source = Optional.ofNullable(result.versionSources().get(pom));
        assertTrue(source.isPresent(), () -> result.issues().toString());
        return new VersionCatalogService().load(source, project.dependencies().getFirst().artifactKey());
    }

    private Path settings(String mirror, boolean offline, String extra) throws IOException {
        return Files.writeString(temporaryDirectory.resolve(offline ? "offline-settings.xml" : "settings.xml"), """
                <settings xmlns="http://maven.apache.org/SETTINGS/1.2.0">
                    <localRepository>%s</localRepository><offline>%s</offline>
                    <mirrors><mirror><id>private-mirror</id><mirrorOf>central</mirrorOf><url>%s</url></mirror></mirrors>
                %s
                </settings>
                """.formatted(temporaryDirectory.resolve("cache"), offline, mirror, extra));
    }

    private Path pom(String module, String artifact, String extra) throws IOException {
        Path directory = Files.createDirectories(temporaryDirectory.resolve("workspace").resolve(module));
        return Files.writeString(directory.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>fixture</groupId><artifactId>%s</artifactId><version>1.0</version>
                    <dependencies><dependency>
                        <groupId>fixture</groupId><artifactId>%s</artifactId><version>1.5</version>
                    </dependency></dependencies>
                %s
                </project>
                """.formatted(module, artifact, extra));
    }

    private static void writeMetadata(Path repo, String artifact, String xml) throws Exception {
        Path path = Files.createDirectories(repo.resolve("fixture").resolve(artifact)).resolve("maven-metadata.xml");
        Files.writeString(path, xml);
        Files.writeString(path.resolveSibling("maven-metadata.xml.sha1"), checksum(Files.readAllBytes(path)));
    }

    private static String checksum(byte[] bytes) throws NoSuchAlgorithmException {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(bytes));
    }

    private static String metadata(String artifact, String... versions) {
        String history = Arrays.stream(versions).map(version -> "<version>" + version + "</version>")
                .collect(Collectors.joining());
        return "<metadata><groupId>fixture</groupId><artifactId>" + artifact
                + "</artifactId><versioning><versions>" + history + "</versions></versioning></metadata>";
    }

    private static Set<String> versions(VersionCatalogResult result) {
        return result.versions().stream().map(version -> version.version()).collect(Collectors.toSet());
    }
}
