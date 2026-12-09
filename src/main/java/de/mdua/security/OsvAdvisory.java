package de.mdua.security;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.UnaryOperator;
import org.apache.maven.artifact.versioning.ComparableVersion;
import us.springett.cvss.Cvss;

public record OsvAdvisory(List<String> identifiers, String summary, List<String> fixedVersions,
                          List<Severity> severity, List<String> references) {
    public OsvAdvisory {
        identifiers = List.copyOf(identifiers);
        summary = summary == null ? "" : summary;
        fixedVersions = List.copyOf(fixedVersions);
        severity = List.copyOf(severity);
        references = List.copyOf(references);
    }

    public String sourceId() {
        return identifiers.stream().filter(id -> id.startsWith("GHSA-")).findFirst()
                .orElseGet(identifiers::getFirst);
    }

    static boolean withdrawn(JsonNode detail) {
        return !detail.path("withdrawn").asText("").isBlank();
    }

    static Map<String, Prepared> prepare(JsonNode detail, UnaryOperator<String> shareVersion) {
        Map<String, List<Affected>> packages = new HashMap<>();
        for (var affected : detail.path("affected")) {
            var pkg = affected.path("package");
            if (pkg.path("ecosystem").asText().equals("Maven")) {
                packages.computeIfAbsent(pkg.path("name").asText(), unused -> new ArrayList<>())
                        .add(Affected.from(affected, shareVersion));
            }
        }
        if (packages.isEmpty()) {
            return Map.of();
        }
        var metadata = metadata(detail);
        Map<String, Prepared> prepared = new HashMap<>();
        packages.forEach((name, affected) -> prepared.put(name, new Prepared(metadata, List.copyOf(affected))));
        return prepared;
    }

    private static Metadata metadata(JsonNode detail) {
        var identifiers = new LinkedHashSet<String>();
        identifiers.add(detail.path("id").asText());
        detail.path("aliases").forEach(alias -> {
            if (OsvScanner.validId(alias.asText())) {
                identifiers.add(alias.asText());
            }
        });
        var references = new LinkedHashSet<String>();
        detail.path("references").forEach(reference -> {
            String url = reference.path("url").asText("");
            if (url.startsWith("https://") || url.startsWith("http://")) {
                references.add(url);
            }
        });
        return new Metadata(orderedIds(identifiers), detail.path("summary").asText(),
                severity(detail.path("severity")), List.copyOf(references));
    }

    static boolean match(JsonNode affected, String version, Collection<String> fixes) {
        return Affected.from(affected, UnaryOperator.identity()).match(new ComparableVersion(version), version, fixes);
    }

    /** OSV FIXED and LIMIT are exclusive. LAST_AFFECTED includes its endpoint. */
    private static boolean matchRanges(List<JsonNode> ranges, ComparableVersion current, Collection<String> fixes) {
        boolean matches = false;
        for (var range : ranges) {
            var events = range.path("events");
            var limits = events.valueStream().filter(event -> event.hasNonNull("limit")).toList();
            if (!limits.isEmpty() && limits.stream().map(limit -> limit.path("limit").asText())
                    .noneMatch(limit -> limit.equals("*") || compare(current, limit) < 0)) {
                continue;
            }
            boolean inRange = false;
            var timeline = events.valueStream()
                    .filter(event -> event.hasNonNull("introduced") || event.hasNonNull("fixed")
                            || event.hasNonNull("last_affected"))
                    .sorted(Comparator.comparing(OsvAdvisory::eventVersion,
                            Comparator.nullsFirst(Comparator.naturalOrder())))
                    .toList();
            for (var event : timeline) {
                if (event.hasNonNull("introduced")) {
                    var introduced = event.path("introduced").asText();
                    inRange = introduced.equals("0") || compare(current, introduced) >= 0;
                } else if (event.hasNonNull("fixed")) {
                    String bound = event.path("fixed").asText();
                    if (inRange && compare(current, bound) < 0) {
                        matches = true;
                        fixes.add(bound);
                    }
                    inRange = false;
                } else if (event.hasNonNull("last_affected")) {
                    matches |= inRange && compare(current, event.path("last_affected").asText()) <= 0;
                    inRange = false;
                }
            }
            matches |= inRange;
        }
        return matches;
    }

    private static ComparableVersion eventVersion(JsonNode event) {
        if (event.hasNonNull("introduced")) {
            String version = event.path("introduced").asText();
            return version.equals("0") ? null : new ComparableVersion(version);
        }
        return new ComparableVersion(event.path(event.hasNonNull("fixed") ? "fixed" : "last_affected").asText());
    }

    private static int compare(ComparableVersion current, String endpoint) {
        return current.compareTo(new ComparableVersion(endpoint));
    }

    private static List<Severity> severity(JsonNode values) {
        var result = new ArrayList<Severity>();
        for (var value : values) {
            String vector = value.path("score").asText();
            try {
                var cvss = Cvss.fromVector(vector);
                if (cvss != null) {
                    double score = cvss.calculateScore().getBaseScore();
                    if (Double.isFinite(score) && score >= 0 && score <= 10) {
                        result.add(new Severity(cvss.getName(), score, vector));
                    }
                }
            } catch (IllegalArgumentException | IllegalStateException ignored) {
                // An unsupported vector does not establish a numeric score.
            }
        }
        return List.copyOf(result);
    }

    static List<OsvAdvisory> deduplicate(List<OsvAdvisory> advisories) {
        var merged = new ArrayList<OsvAdvisory>();
        for (var advisory : advisories) {
            var equivalents = merged.stream().filter(other ->
                    other.identifiers().stream().anyMatch(advisory.identifiers()::contains)).toList();
            var resulting = advisory;
            for (var equivalent : equivalents) {
                resulting = equivalent.merge(resulting);
            }
            merged.removeAll(equivalents);
            merged.add(resulting);
        }
        return merged.stream().sorted(Comparator.comparing(advisory -> advisory.identifiers().getFirst())).toList();
    }

    private OsvAdvisory merge(OsvAdvisory other) {
        return new OsvAdvisory(orderedIds(union(identifiers, other.identifiers)),
                summary.isBlank() ? other.summary : summary, orderedVersions(union(fixedVersions, other.fixedVersions)),
                List.copyOf(union(severity, other.severity)), List.copyOf(union(references, other.references)));
    }

    private static <T> Collection<T> union(List<T> first, List<T> second) {
        var values = new LinkedHashSet<>(first);
        values.addAll(second);
        return values;
    }

    private static List<String> orderedIds(Collection<String> ids) {
        return ids.stream().sorted(Comparator.comparing((String id) -> !id.startsWith("CVE-"))
                .thenComparing(Comparator.naturalOrder())).toList();
    }

    private static List<String> orderedVersions(Collection<String> versions) {
        return versions.stream().sorted(Comparator.comparing(ComparableVersion::new)).toList();
    }

    private record Metadata(List<String> ids, String summary, List<Severity> severity, List<String> references) {}

    private record Affected(List<String> versions, List<JsonNode> ranges, List<Severity> severity) {
        private static Affected from(JsonNode affected, UnaryOperator<String> shareVersion) {
            var versions = affected.path("versions").valueStream().map(JsonNode::asText)
                    .map(shareVersion).sorted().toList();
            var ranges = affected.path("ranges").valueStream()
                    .filter(range -> range.path("type").asText().equals("ECOSYSTEM")).toList();
            return new Affected(versions, ranges, OsvAdvisory.severity(affected.path("severity")));
        }

        private boolean match(ComparableVersion orderedVersion, String version, Collection<String> fixes) {
            return matchRanges(ranges, orderedVersion, fixes) || Collections.binarySearch(versions, version) >= 0;
        }
    }

    record Prepared(Metadata metadata, List<Affected> affected) {
        Evaluation evaluate(ComparableVersion orderedVersion, String version) {
            var fixes = new LinkedHashSet<String>();
            boolean match = false;
            boolean incomplete = false;
            for (var entry : affected) {
                if (entry.match(orderedVersion, version, fixes)) {
                    match = true;
                } else if (entry.versions().isEmpty() && entry.ranges().isEmpty()) {
                    incomplete = true;
                }
            }
            if (!match) {
                return new Evaluation(Optional.empty(), incomplete);
            }
            var severity = new LinkedHashSet<Severity>();
            affected.forEach(entry -> severity.addAll(entry.severity()));
            return new Evaluation(Optional.of(new OsvAdvisory(metadata.ids(), metadata.summary(),
                    orderedVersions(fixes), severity.isEmpty() ? metadata.severity() : List.copyOf(severity),
                    metadata.references())), incomplete);
        }
    }

    record Evaluation(Optional<OsvAdvisory> advisory, boolean incomplete) {}

    public record Severity(String name, double score, String vector) {}
}
