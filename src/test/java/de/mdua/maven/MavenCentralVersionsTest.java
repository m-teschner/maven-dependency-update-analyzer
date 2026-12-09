package de.mdua.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.sun.net.httpserver.HttpServer;
import de.mdua.domain.ArtifactKey;
import de.mdua.versions.CentralVersionLookup;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class MavenCentralVersionsTest {
    private static final ArtifactKey ARTIFACT = new ArtifactKey("org.example", "demo", "jar", Optional.empty());

    @Test
    void fetchesFreshMetadataAndReportsHttpFailures() throws Exception {
        var requests = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try (var http = HttpClient.newHttpClient()) {
            server.createContext("/maven2/org/example/demo/maven-metadata.xml", exchange -> {
                try (exchange) {
                    switch (requests.incrementAndGet()) {
                        case 3 -> exchange.sendResponseHeaders(404, -1);
                        case 4 -> exchange.sendResponseHeaders(503, -1);
                        default -> {
                            byte[] xml = metadata(requests.get() == 1 ? "2" : "3").getBytes(StandardCharsets.UTF_8);
                            exchange.sendResponseHeaders(200, xml.length);
                            exchange.getResponseBody().write(xml);
                        }
                    }
                }
            });
            server.start();
            var lookup = new MavenCentralVersions(http,
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/maven2/"));

            assertEquals(Set.of("1", "2"), lookup.load(ARTIFACT).versions());
            assertEquals(Set.of("1", "3"), lookup.load(ARTIFACT).versions());
            assertEquals(CentralVersionLookup.Status.NOT_FOUND, lookup.load(ARTIFACT).status());
            assertEquals(CentralVersionLookup.Status.UNAVAILABLE, lookup.load(ARTIFACT).status());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void acceptsOnlyVersionListForTheRequestedArtifact() throws Exception {
        assertEquals(Set.of("1", "2"), MavenCentralVersions.parse(metadata("2").getBytes(StandardCharsets.UTF_8), ARTIFACT));
        for (String invalid : Set.of(metadata("2").replace("org.example", "other.group"),
                "<html><version>99</version></html>", metadata("2").replace("<versions>", "<other>"),
                "<!DOCTYPE metadata [<!ENTITY x SYSTEM 'file:///does-not-exist'>]>" + metadata("&x;"))) {
            assertThrows(IOException.class,
                    () -> MavenCentralVersions.parse(invalid.getBytes(StandardCharsets.UTF_8), ARTIFACT));
        }
    }

    private static String metadata(String newerVersion) {
        return """
                <metadata>
                  <groupId>org.example</groupId><artifactId>demo</artifactId>
                  <versioning><latest>999</latest><versions>
                    <version>1</version><version>%s</version><version>%s</version>
                  </versions></versioning>
                </metadata>
                """.formatted(newerVersion, newerVersion);
    }
}
