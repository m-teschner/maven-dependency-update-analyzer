package de.mdua.security;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.mdua.app.SelectedDependencies.Coordinate;
import de.mdua.versions.ReleaseType;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import java.util.zip.ZipFile;
import org.apache.maven.artifact.versioning.ComparableVersion;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class OsvScanner implements VulnerabilityLookup {
    private static final Logger LOG = LoggerFactory.getLogger(OsvScanner.class);
    private static final URI MAVEN_EXPORT = URI.create("https://storage.googleapis.com/osv-vulnerabilities/Maven/all.zip");
    static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,199}");
    private static final int MAX_DOCUMENT_BYTES = 2 * 1024 * 1024;
    private static final int MAX_DOWNLOAD_BYTES = 32 * 1024 * 1024;
    private static final int MAX_EXPORT_ENTRIES = 100_000;
    private static final long MAX_EXPORT_BYTES = 256L * 1024 * 1024;
    private static final int MAX_CACHED_FINDINGS_WEIGHT = 8_192;
    private final Download download;
    private final Path export;
    private final Clock clock;
    private final Object refreshLock = new Object();
    private LocalDate lastAttempt;
    private IndexedExport indexed;

    public OsvScanner(HttpClient http, Path export, Clock clock) {
        this(() -> fetch(http), export, clock);
    }

    OsvScanner(Download download, Path export, Clock clock) {
        this.download = download;
        this.export = export;
        this.clock = clock;
    }

    /** Called by the background scheduler. The ZIP timestamp records the last successful download. */
    public boolean refresh() throws InterruptedException {
        return refreshStatus() == RefreshStatus.UPDATED;
    }

    public RefreshStatus refreshStatus() throws InterruptedException {
        synchronized (refreshLock) {
            return refreshExport();
        }
    }

    public enum RefreshStatus { UPDATED, CURRENT, ALREADY_ATTEMPTED, FAILED }

    private RefreshStatus refreshExport() throws InterruptedException {
        var today = LocalDate.now(clock);
        if (today.equals(lastAttempt)) {
            return RefreshStatus.ALREADY_ATTEMPTED;
        }
        try {
            if (isCurrent(Optional.of(Files.getLastModifiedTime(export).toInstant()))) {
                return RefreshStatus.CURRENT;
            }
        } catch (NoSuchFileException ignored) {
            // The first download has no prior timestamp.
        } catch (IOException exception) {
            LOG.warn("OSV ZIP date could not be read ({})", exception.getClass().getSimpleName());
        }
        lastAttempt = today;
        try {
            Files.createDirectories(export.toAbsolutePath().getParent());
            Path temporary = Files.createTempFile(export.toAbsolutePath().getParent(), "osv-maven-", ".zip");
            try {
                Files.write(temporary, download.get());
                var index = readIndex(temporary, true);
                Files.setLastModifiedTime(temporary, FileTime.from(clock.instant()));
                publishExport(temporary, new IndexedExport(stamp(temporary), index));
                return RefreshStatus.UPDATED;
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException exception) {
            LOG.warn("OSV Maven ZIP refresh failed ({})", exception.getClass().getSimpleName());
            return RefreshStatus.FAILED;
        }
    }

    private synchronized void publishExport(Path temporary, IndexedExport replacement) throws IOException {
        try {
            Files.move(temporary, export, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException exception) {
            Files.move(temporary, export, StandardCopyOption.REPLACE_EXISTING);
        }
        indexed = replacement;
    }

    private static byte[] fetch(HttpClient http) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(MAVEN_EXPORT).timeout(Duration.ofSeconds(60)).build();
        var response = http.send(request, HttpResponse.BodyHandlers.limiting(
                HttpResponse.BodyHandlers.ofByteArray(), MAX_DOWNLOAD_BYTES));
        if (response.statusCode() != 200) {
            throw new IOException("Unexpected OSV ZIP HTTP status " + response.statusCode());
        }
        return response.body();
    }

    private static Index readIndex(Path archive, boolean strict) throws IOException, InterruptedException {
        Map<String, List<OsvAdvisory.Prepared>> packages = new HashMap<>();
        var versions = new HashMap<String, String>();
        boolean incomplete = false;
        int records = 0;
        int documents = 0;
        long bytes = 0;
        try (var zip = new ZipFile(archive.toFile())) {
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                checkInterrupted();
                if (++records > MAX_EXPORT_ENTRIES || bytes >= MAX_EXPORT_BYTES) {
                    if (strict) {
                        throw new IOException("OSV ZIP exceeds its limits");
                    }
                    incomplete = true;
                    break;
                }
                var entry = entries.nextElement();
                if (entry.isDirectory() || !entry.getName().endsWith(".json")) {
                    continue;
                }
                try (var input = zip.getInputStream(entry)) {
                    var document = input.readNBytes(MAX_DOCUMENT_BYTES + 1);
                    var crc = new CRC32();
                    crc.update(document);
                    bytes += document.length;
                    if (document.length > MAX_DOCUMENT_BYTES || bytes > MAX_EXPORT_BYTES
                            || document.length != entry.getSize() || crc.getValue() != entry.getCrc()) {
                        throw new IOException("Invalid OSV ZIP entry");
                    }
                    JsonNode advisory;
                    try {
                        advisory = JSON.readTree(document);
                    } catch (IOException exception) {
                        incomplete = true;
                        continue;
                    }
                    boolean withdrawn = advisory != null && OsvAdvisory.withdrawn(advisory);
                    if (advisory == null || !validId(advisory.path("id").asText())
                            || (!withdrawn && !advisory.path("affected").isArray())) {
                        incomplete = true;
                        continue;
                    }
                    documents++;
                    if (!withdrawn) {
                        OsvAdvisory.prepare(advisory, version -> versions.computeIfAbsent(version, key -> key))
                                .forEach((name, prepared) ->
                                        packages.computeIfAbsent(name, unused -> new ArrayList<>()).add(prepared));
                    }
                } catch (IOException exception) {
                    if (strict) {
                        throw exception;
                    }
                    incomplete = true;
                }
            }
        }
        if (strict && documents == 0) {
            throw new IOException("OSV ZIP contains no readable advisories");
        }
        packages.replaceAll((key, advisories) -> List.copyOf(advisories));
        return new Index(Map.copyOf(packages), incomplete, documents > 0);
    }

    private synchronized IndexedExport index() throws InterruptedException {
        try {
            var stamp = stamp(export);
            if (indexed == null || !indexed.stamp().equals(stamp)) {
                indexed = new IndexedExport(stamp, readIndex(export, false));
            }
            return indexed;
        } catch (IOException exception) {
            indexed = null;
            return null;
        }
    }

    private static Stamp stamp(Path archive) throws IOException {
        var attributes = Files.readAttributes(archive, BasicFileAttributes.class);
        return new Stamp(attributes.lastModifiedTime(), attributes.size(), attributes.fileKey());
    }

    @Override
    public Map<Coordinate, Check> scan(Collection<Coordinate> coordinates) throws InterruptedException {
        Map<Coordinate, Check> checks = new LinkedHashMap<>();
        var known = new ArrayList<Coordinate>();
        for (var coordinate : new LinkedHashSet<>(coordinates)) {
            if (ReleaseType.classify(coordinate.version()) == ReleaseType.UNKNOWN) {
                checks.put(coordinate, Check.unavailable());
            } else {
                known.add(coordinate);
            }
        }
        if (!known.isEmpty()) {
            checks.putAll(local(known));
        }
        return Map.copyOf(checks);
    }

    private Map<Coordinate, Check> local(List<Coordinate> coordinates) throws InterruptedException {
        var exportIndex = index();
        var checks = new LinkedHashMap<Coordinate, Check>();
        if (exportIndex == null || !exportIndex.index().available) {
            coordinates.forEach(coordinate -> checks.put(coordinate, Check.unavailable()));
            return checks;
        }
        var index = exportIndex.index();
        var timestamp = Optional.of(exportIndex.stamp().modified().toInstant());
        State available = isCurrent(timestamp) ? State.LOCAL : State.CACHED;
        for (var coordinate : coordinates) {
            var findings = index.findings(coordinate);
            checks.put(coordinate, new Check(findings.incomplete() ? State.PARTIAL : available, timestamp,
                    findings.advisories()));
        }
        return checks;
    }

    private boolean isCurrent(Optional<Instant> timestamp) {
        return timestamp.map(time -> time.atZone(clock.getZone()).toLocalDate().equals(LocalDate.now(clock)))
                .orElse(false);
    }

    private static void checkInterrupted() throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedException();
        }
    }

    static boolean validId(String id) {
        return ID.matcher(id).matches();
    }

    private record Stamp(FileTime modified, long size, Object fileKey) {}

    /** Each loaded export owns its cache, so in-flight scans cannot populate a newer index. */
    private static final class Index {
        private final Map<String, List<OsvAdvisory.Prepared>> packages;
        private final boolean incomplete;
        private final boolean available;
        private final LinkedHashMap<Coordinate, Findings> cache = new LinkedHashMap<>(16, 0.75f, true);
        private int cachedWeight;

        private Index(Map<String, List<OsvAdvisory.Prepared>> packages, boolean incomplete, boolean available) {
            this.packages = packages;
            this.incomplete = incomplete;
            this.available = available;
        }

        private synchronized Findings findings(Coordinate coordinate) throws InterruptedException {
            checkInterrupted();
            var cached = cache.get(coordinate);
            if (cached != null) {
                return cached;
            }
            var hits = new ArrayList<OsvAdvisory>();
            boolean partial = incomplete;
            var orderedVersion = new ComparableVersion(coordinate.version());
            for (var advisory : packages.getOrDefault(coordinate.packageName(), List.of())) {
                checkInterrupted();
                var evaluation = advisory.evaluate(orderedVersion, coordinate.version());
                evaluation.advisory().ifPresent(hits::add);
                partial |= evaluation.incomplete();
            }
            var result = new Findings(partial, List.copyOf(OsvAdvisory.deduplicate(hits)));
            int weight = result.weight();
            if (weight <= MAX_CACHED_FINDINGS_WEIGHT) {
                while (cachedWeight + weight > MAX_CACHED_FINDINGS_WEIGHT) {
                    cachedWeight -= cache.pollFirstEntry().getValue().weight();
                }
                cache.put(coordinate, result);
                cachedWeight += weight;
            }
            return result;
        }
    }

    private record Findings(boolean incomplete, List<OsvAdvisory> advisories) {
        private int weight() {
            return 1 + advisories.size();
        }
    }

    private record IndexedExport(Stamp stamp, Index index) {}

    @FunctionalInterface
    interface Download {
        byte[] get() throws IOException, InterruptedException;
    }

    public enum State { LOCAL, CACHED, PARTIAL, UNAVAILABLE }

    public record Check(State state, Optional<Instant> checkedAt, List<OsvAdvisory> advisories) {
        public Check {
            advisories = List.copyOf(advisories);
        }

        public boolean hasCve() {
            return advisories.stream().flatMap(advisory -> advisory.identifiers().stream())
                    .anyMatch(id -> id.startsWith("CVE-"));
        }

        static Check unavailable() {
            return new Check(State.UNAVAILABLE, Optional.empty(), List.of());
        }
    }
}
