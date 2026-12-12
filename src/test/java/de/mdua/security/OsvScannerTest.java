package de.mdua.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mdua.app.SelectedDependencies.Coordinate;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OsvScannerTest {
    private static final Coordinate ONE = new Coordinate("fixture", "one", "2");
    private static final Coordinate TWO = new Coordinate("fixture", "two", "3");
    private static final Instant NOW = Instant.parse("2026-01-01T10:00:00Z");
    private static final String GHSA = "GHSA-fixture";
    private static final String CVE = "CVE-2026-1000";
    private static final String ADVISORY = """
            {"id":"%s","aliases":["%s"],"summary":"Example",
             "severity":[{"type":"CVSS_V3","score":"CVSS:3.1/AV:N/AC:L/PR:N/UI:N/S:U/C:H/I:H/A:H"}],
             "affected":[
               {"package":{"ecosystem":"Maven","name":"fixture:one"},
                "ranges":[{"type":"ECOSYSTEM","events":[{"introduced":"1"},{"fixed":"3"}]}]},
               {"package":{"ecosystem":"Maven","name":"fixture:other"},
                "ranges":[{"type":"ECOSYSTEM","events":[{"introduced":"0"},{"fixed":"99"}]}]}]}
            """;

    @TempDir Path directory;

    @Test
    void downloadsOncePerDayAndReusesTheZipAcrossRestarts() throws Exception {
        var downloads = new AtomicInteger();
        var clock = new TestClock();
        OsvScanner.Download download = () -> {
            downloads.incrementAndGet();
            return export();
        };
        var scanner = scanner(download, clock);
        assertEquals(OsvScanner.State.UNAVAILABLE, scanner.scan(List.of(ONE)).get(ONE).state());
        assertTrue(scanner.refresh());
        assertFalse(scanner.refresh());

        var restarted = scanner(download, clock);
        assertFalse(restarted.refresh());
        var result = restarted.scan(List.of(ONE, TWO));
        var found = result.get(ONE);
        assertEquals(OsvScanner.State.LOCAL, found.state());
        assertEquals(1, found.advisories().size());
        assertEquals(List.of(CVE, GHSA), found.advisories().getFirst().identifiers());
        assertEquals(List.of("3"), found.advisories().getFirst().fixedVersions());
        assertEquals(9.8, found.advisories().getFirst().severity().getFirst().score());
        assertTrue(result.get(TWO).advisories().isEmpty());

        clock.now = NOW.plus(Duration.ofDays(1));
        assertTrue(restarted.refresh());
        assertEquals(2, downloads.get());
    }

    @Test
    void scansUseThePreviousIndexWhileTheDailyUpdateIsRunning() throws Exception {
        var clock = new TestClock();
        var downloadStarted = new CountDownLatch(1);
        var allowDownload = new CountDownLatch(1);
        var scanner = scanner(() -> {
            if (clock.instant().equals(NOW)) {
                return export();
            }
            downloadStarted.countDown();
            allowDownload.await();
            return export(ADVISORY.formatted(GHSA, CVE).replace("fixture:one", "fixture:two")
                    .replace("\"fixed\":\"3\"", "\"fixed\":\"4\""));
        }, clock);
        assertTrue(scanner.refresh());
        var coordinates = List.of(ONE, TWO);
        var previous = scanner.scan(coordinates);
        clock.now = NOW.plus(Duration.ofDays(1));

        try (var executor = Executors.newFixedThreadPool(2)) {
            var update = executor.submit(scanner::refresh);
            try {
                assertTrue(downloadStarted.await(5, TimeUnit.SECONDS));
                var scan = executor.submit(() -> scanner.scan(coordinates));
                var duringUpdate = scan.get(5, TimeUnit.SECONDS);
                assertEquals(OsvScanner.State.CACHED, duringUpdate.get(ONE).state());
                assertEquals(Optional.of(NOW), duringUpdate.get(ONE).checkedAt());
                assertSame(previous.get(ONE).advisories().getFirst(),
                        duringUpdate.get(ONE).advisories().getFirst());
                assertFalse(duringUpdate.get(TWO).hasCve());
            } finally {
                allowDownload.countDown();
            }
            assertTrue(update.get(5, TimeUnit.SECONDS));
        }

        var updated = scanner.scan(coordinates);
        assertFalse(updated.get(ONE).hasCve());
        assertTrue(updated.get(TWO).hasCve());
        assertEquals(OsvScanner.State.LOCAL, updated.get(TWO).state());
        assertEquals(Optional.of(clock.now), updated.get(TWO).checkedAt());
    }

    @Test
    void preservesThePreviousZipWhenTheDailyDownloadIsInvalid() throws Exception {
        var clock = new TestClock();
        var attempts = new AtomicInteger();
        var scanner = scanner(() -> {
            return attempts.incrementAndGet() == 1 ? export() : new byte[] {1, 2, 3};
        }, clock);
        assertTrue(scanner.refresh());
        var current = scanner.scan(List.of(ONE)).get(ONE);
        assertEquals(OsvScanner.State.LOCAL, current.state());
        assertSame(current.advisories().getFirst(), scanner.scan(List.of(ONE)).get(ONE).advisories().getFirst());
        clock.now = NOW.plus(Duration.ofDays(1));
        assertFalse(scanner.refresh());
        assertFalse(scanner.refresh());
        assertEquals(2, attempts.get());
        var fixed = new Coordinate("fixture", "one", "3");
        var result = scanner.scan(List.of(ONE, fixed));
        assertEquals(OsvScanner.State.CACHED, result.get(ONE).state());
        assertEquals(Optional.of(NOW), result.get(ONE).checkedAt());
        assertSame(current.advisories().getFirst(), result.get(ONE).advisories().getFirst());
        assertTrue(result.get(fixed).advisories().isEmpty());
    }

    @Test
    void replacesTheIndexAndKeepsFindingsFromPartiallyReadableExports() throws Exception {
        var clock = new TestClock();
        var scanner = scanner(() -> clock.instant().equals(NOW) ? export() : export(
                ADVISORY.formatted(GHSA, CVE).replace("fixture:one", "fixture:two")
                        .replace("\"fixed\":\"3\"", "\"fixed\":\"4\""),
                "{damaged"), clock);
        assertTrue(scanner.refresh());
        var previous = scanner.scan(List.of(ONE, TWO));
        assertTrue(previous.get(ONE).hasCve());
        assertFalse(previous.get(TWO).hasCve());
        clock.now = NOW.plus(Duration.ofDays(1));
        assertTrue(scanner.refresh());
        var findings = scanner.scan(List.of(ONE, TWO));
        assertFalse(findings.get(ONE).hasCve());
        assertTrue(findings.get(TWO).hasCve());
        assertEquals(OsvScanner.State.PARTIAL, findings.get(ONE).state());
        assertEquals(OsvScanner.State.PARTIAL, findings.get(TWO).state());
        assertEquals(Optional.of(clock.now), findings.get(TWO).checkedAt());
        assertEquals(List.of("4"), findings.get(TWO).advisories().getFirst().fixedVersions());
    }

    @Test
    void discardsCachedFindingsWhenTheLocalExportChanges() throws Exception {
        var clock = new TestClock();
        var scanner = scanner(this::export, clock);
        Path archive = Files.write(directory.resolve("Maven.zip"), export());
        Files.setLastModifiedTime(archive, FileTime.from(NOW));
        var previous = scanner.scan(List.of(ONE, TWO));
        assertTrue(previous.get(ONE).hasCve());
        assertFalse(previous.get(TWO).hasCve());

        Files.write(archive, export(ADVISORY.formatted(GHSA, CVE).replace("fixture:one", "fixture:two")
                .replace("\"fixed\":\"3\"", "\"fixed\":\"4\"")));
        Instant replacementTime = NOW.plusSeconds(60);
        Files.setLastModifiedTime(archive, FileTime.from(replacementTime));

        var findings = scanner.scan(List.of(ONE, TWO));
        assertFalse(findings.get(ONE).hasCve());
        assertTrue(findings.get(TWO).hasCve());
        assertEquals(Optional.of(replacementTime), findings.get(TWO).checkedAt());
    }

    private byte[] export() throws IOException {
        return export(ADVISORY.formatted(GHSA, CVE), ADVISORY.formatted(CVE, GHSA));
    }

    private static byte[] export(String... advisories) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            for (int i = 0; i < advisories.length; i++) {
                zip.putNextEntry(new ZipEntry(i + ".json"));
                zip.write(advisories[i].getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    @Test
    void evaluatesUnorderedRangeEventsAndMultipleLimits() throws Exception {
        var entry = OsvScanner.JSON.readTree("""
                {"ranges":[{"type":"ECOSYSTEM","events":[
                  {"limit":"3.1"},{"fixed":"3"},{"introduced":"1"},{"limit":"*"}
                ]}]}
                """);
        var fixes = new ArrayList<String>();
        assertTrue(OsvAdvisory.match(entry, "2", fixes));
        assertEquals(List.of("3"), fixes);
        assertFalse(OsvAdvisory.match(entry, "3", new ArrayList<>()));
    }

    private OsvScanner scanner(OsvScanner.Download download, Clock clock) {
        return new OsvScanner(download, directory.resolve("Maven.zip"), clock);
    }

    private static final class TestClock extends Clock {
        private Instant now = NOW;

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }
}
