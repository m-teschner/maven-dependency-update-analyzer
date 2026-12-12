package de.mdua.maven;

import de.mdua.domain.ArtifactKey;
import de.mdua.versions.CentralVersionLookup;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.xpath.XPathFactory;
import javax.xml.xpath.XPathExpressionException;
import javax.xml.xpath.XPathNodes;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

/** Reads the published version list for one groupId and artifactId from Maven Central. */
public final class MavenCentralVersions implements CentralVersionLookup {
    private static final URI CENTRAL = URI.create("https://repo.maven.apache.org/maven2/");
    private static final Duration TIMEOUT = Duration.ofSeconds(8);
    private static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final Pattern ID = Pattern.compile("[a-zA-Z0-9_-]+(?:\\.[a-zA-Z0-9_-]+)*");
    private final HttpClient http;
    private final URI repository;

    public MavenCentralVersions(HttpClient http) {
        this(http, CENTRAL);
    }

    MavenCentralVersions(HttpClient http, URI repository) {
        this.http = http;
        this.repository = repository;
    }

    @Override
    public Result load(ArtifactKey artifact) throws InterruptedException {
        if (!ID.matcher(artifact.groupId()).matches() || !ID.matcher(artifact.artifactId()).matches()) {
            return empty(Status.UNSUPPORTED_COORDINATES);
        }
        String path = artifact.groupId().replace('.', '/') + "/" + artifact.artifactId() + "/maven-metadata.xml";
        var request = HttpRequest.newBuilder(repository.resolve(path)).timeout(TIMEOUT)
                .header("Accept", "application/xml, text/xml")
                .header("Cache-Control", "no-cache")
                .GET().build();
        var download = http.sendAsync(request, response -> HttpResponse.BodySubscribers.limiting(
                HttpResponse.BodySubscribers.ofByteArray(), MAX_BYTES));
        try {
            var response = download.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            return switch (response.statusCode()) {
                case 200 -> new Result(Status.LOADED, parse(response.body(), artifact));
                case 404 -> empty(Status.NOT_FOUND);
                default -> empty(Status.UNAVAILABLE);
            };
        } catch (ExecutionException | TimeoutException exception) {
            return empty(Status.UNAVAILABLE);
        } catch (IOException exception) {
            return empty(Status.INVALID_METADATA);
        } finally {
            if (!download.isDone()) {
                download.cancel(true);
            }
        }
    }

    static Set<String> parse(byte[] bytes, ArtifactKey expected) throws IOException {
        var factory = DocumentBuilderFactory.newDefaultInstance();
        try {
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            var builder = factory.newDocumentBuilder();
            builder.setErrorHandler(new DefaultHandler());
            var metadata = builder.parse(new ByteArrayInputStream(bytes));
            var xpath = XPathFactory.newDefaultInstance().newXPath();
            if (!expected.groupId().equals(xpath.evaluate("/metadata/groupId", metadata).strip())
                    || !expected.artifactId().equals(xpath.evaluate("/metadata/artifactId", metadata).strip())
                    || xpath.evaluateExpression("/metadata/versioning/versions", metadata, XPathNodes.class).size() != 1) {
                throw new IOException("Unexpected Maven metadata");
            }
            Set<String> versions = new HashSet<>();
            for (var entry : xpath.evaluateExpression("/metadata/versioning/versions/version", metadata, XPathNodes.class)) {
                String version = entry.getTextContent().strip();
                if (!version.isEmpty()) {
                    versions.add(version);
                }
            }
            return Set.copyOf(versions);
        } catch (SAXException | XPathExpressionException exception) {
            throw new IOException("Invalid Maven metadata", exception);
        } catch (ParserConfigurationException exception) {
            throw new IllegalStateException("Could not configure Maven metadata parser", exception);
        }
    }

    private static Result empty(Status status) {
        return new Result(status, Set.of());
    }
}
