package de.mdua.maven;

import de.mdua.domain.ArtifactKey;
import de.mdua.domain.ArtifactVersion;
import de.mdua.graph.DependencyTreeGraph;
import de.mdua.graph.DependencyTreeGraph.Entry;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

final class MavenTreeParser {
    private static final Pattern MANAGED = Pattern.compile("(?:^|; )version managed from ([^;]+)");
    private static final Pattern CONFLICT = Pattern.compile("(?:^|; )omitted for conflict with ([^;]+)");
    private static final Pattern DUPLICATE = Pattern.compile("(?:^|; )omitted for duplicate(?:;|$)");

    private MavenTreeParser() {
    }

    static List<DependencyTreeGraph.Module> readModules(Reader source, Map<String, Path> projects) throws IOException {
        var reader = new BufferedReader(source);
        List<DependencyTreeGraph.Module> modules = new ArrayList<>();
        var seen = new HashSet<Path>();
        Path pom = null;
        List<Entry> entries = new ArrayList<>();
        List<Integer> ancestors = new ArrayList<>();
        for (String line; (line = reader.readLine()) != null;) {
            if (line.isBlank()) {
                continue;
            }
            int offset = 0;
            while (line.startsWith("|  ", offset) || line.startsWith("   ", offset)) {
                offset += 3;
            }
            if (!line.startsWith("+- ", offset) && !line.startsWith("\\- ", offset)) {
                String[] root = line.split(":", -1);
                var next = root.length == 4 && !root[2].isBlank()
                        ? projects.get(root[0] + ":" + root[1] + ":" + root[3]) : null;
                if (next == null || !seen.add(next)) {
                    throw new IOException("Unexpected Maven tree root");
                }
                if (pom != null) {
                    modules.add(new DependencyTreeGraph.Module(pom, entries));
                    entries.clear();
                    ancestors.clear();
                }
                pom = next;
                continue;
            }
            int depth = offset / 3;
            if (pom == null || depth > ancestors.size()) {
                throw new IOException("Unexpected Maven tree depth");
            }
            ancestors.subList(depth, ancestors.size()).clear();
            int parent = ancestors.isEmpty() ? -1 : ancestors.getLast();
            ancestors.add(entries.size());
            entries.add(entry(parent, line.substring(offset + 3)));
        }
        if (pom != null) {
            modules.add(new DependencyTreeGraph.Module(pom, entries));
        }
        return List.copyOf(modules);
    }

    private static Entry entry(int parent, String text) throws IOException {
        boolean wrapped = text.startsWith("(") && text.endsWith(")");
        String value = wrapped ? text.substring(1, text.length() - 1) : text;
        int separator = value.indexOf(" - ");
        String details = separator < 0 ? "" : value.substring(separator + 3);
        // Non-omitted nodes can have management annotations in trailing parentheses.
        if (separator < 0 && !wrapped && value.endsWith(")")) {
            int annotation = value.indexOf(" (");
            if (annotation >= 0) {
                separator = annotation;
                details = value.substring(annotation + 2, value.length() - 1);
            }
        }
        String[] parts = (separator < 0 ? value : value.substring(0, separator)).split(":", -1);
        if ((parts.length != 5 && parts.length != 6) || List.of(parts).stream().anyMatch(String::isBlank)) {
            throw new IOException("Invalid Maven artifact coordinates");
        }
        var key = new ArtifactKey(parts[0], parts[1], parts[2],
                parts.length == 6 ? Optional.of(parts[3]) : Optional.empty());
        var winner = CONFLICT.matcher(details);
        var managed = MANAGED.matcher(details);
        return new Entry(parent, new ArtifactVersion(key, parts[parts.length - 2]), parts[parts.length - 1],
                managed.find() ? Optional.of(managed.group(1).strip()) : Optional.empty(),
                wrapped, winner.find() ? Optional.of(winner.group(1).strip()) : Optional.empty(),
                wrapped && DUPLICATE.matcher(details).find());
    }
}
