package de.mdua.maven;

import de.mdua.app.AnalysisOptions;
import de.mdua.domain.AnalysisIssue;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.SequencedSet;

record MavenInvocation(
        Path baseDirectory,
        Map<String, String> properties,
        List<String> activeProfiles,
        List<String> inactiveProfiles,
        boolean offline,
        boolean refresh,
        List<AnalysisIssue> issues) {
    MavenInvocation withOffline(boolean value) {
        return value == offline ? this
                : new MavenInvocation(baseDirectory, properties, activeProfiles, inactiveProfiles, value, refresh, issues);
    }

    static Path baseDirectory(Path root, Path pom) {
        for (Path directory = pom.getParent(); directory != null; directory = directory.getParent()) {
            if (Files.isDirectory(directory.resolve(".mvn"))) {
                return directory;
            }
        }
        return root;
    }

    static MavenInvocation read(Path baseDirectory, AnalysisOptions options) {
        Path configuration = baseDirectory.resolve(".mvn/maven.config");
        Map<String, String> properties = new LinkedHashMap<>();
        SequencedSet<String> activeProfiles = new LinkedHashSet<>();
        SequencedSet<String> inactiveProfiles = new LinkedHashSet<>();
        List<AnalysisIssue> issues = new ArrayList<>();
        boolean offline = false;

        try {
            if (Files.exists(configuration)) {
                List<String> lines = Files.readAllLines(configuration);
                for (int index = 0; index < lines.size(); index++) {
                    String option = lines.get(index);
                    if (option.isBlank() || option.startsWith("#")) {
                        continue;
                    }
                    int line = index + 1;
                    if (option.equals("-o") || option.equals("--offline")) {
                        offline = true;
                        continue;
                    }
                    String prefix = optionPrefix(option);
                    if (prefix != null) {
                        String value = option.substring(prefix.length());
                        if (value.startsWith("=")) {
                            value = value.substring(1);
                        }
                        if (value.isEmpty() && index + 1 < lines.size()) {
                            String next = lines.get(index + 1);
                            if (!next.isBlank() && !next.startsWith("-") && !next.startsWith("#")) {
                                value = next;
                                index++;
                            }
                        }
                        boolean profileOption = prefix.equals("-P") || prefix.equals("--activate-profiles");
                        if (profileOption ? addProfiles(value, activeProfiles, inactiveProfiles)
                                : addProperty(value, properties)) {
                            continue;
                        }
                    }
                    issues.add(new AnalysisIssue(
                            AnalysisIssue.Code.UNSUPPORTED_MAVEN_CONFIG, configuration, OptionalInt.of(line)));
                }
            }
        } catch (IOException exception) {
            issues.add(new AnalysisIssue(AnalysisIssue.Code.UNREADABLE_MAVEN_CONFIG, configuration));
        }

        for (String file : List.of("extensions.xml", "jvm.config")) {
            Path path = baseDirectory.resolve(".mvn").resolve(file);
            if (Files.exists(path)) {
                issues.add(new AnalysisIssue(AnalysisIssue.Code.UNSUPPORTED_MAVEN_CONFIG, path));
            }
        }
        activeProfiles.removeAll(options.inactiveProfiles());
        inactiveProfiles.removeAll(options.activeProfiles());
        activeProfiles.addAll(options.activeProfiles());
        inactiveProfiles.addAll(options.inactiveProfiles());
        return new MavenInvocation(baseDirectory, Map.copyOf(properties), List.copyOf(activeProfiles),
                List.copyOf(inactiveProfiles), offline || options.offline(), options.refresh(), List.copyOf(issues));
    }

    private static String optionPrefix(String option) {
        for (String prefix : List.of("-P", "-D")) {
            if (option.startsWith(prefix)) {
                return prefix;
            }
        }
        for (String prefix : List.of("--activate-profiles", "--define")) {
            if (option.equals(prefix) || option.startsWith(prefix + "=")) {
                return prefix;
            }
        }
        return null;
    }

    private static boolean addProfiles(String value, SequencedSet<String> active, SequencedSet<String> inactive) {
        if (value.isBlank()) {
            return false;
        }
        String[] profiles = value.split(",", -1);
        for (String profile : profiles) {
            if (profile.isBlank() || profile.equals("!") || profile.equals("-") || profile.equals("+")) {
                return false;
            }
        }
        for (String profile : profiles) {
            char first = profile.charAt(0);
            if (first == '!' || first == '-') {
                inactive.add(profile.substring(1));
            } else {
                active.add(first == '+' ? profile.substring(1) : profile);
            }
        }
        return true;
    }

    private static boolean addProperty(String value, Map<String, String> properties) {
        int equals = value.indexOf('=');
        String key = (equals < 0 ? value : value.substring(0, equals)).strip();
        if (key.isEmpty() || key.startsWith("maven.repo.local") || key.startsWith("aether.")) {
            return false;
        }
        properties.put(key, equals < 0 ? "true" : value.substring(equals + 1));
        return true;
    }
}
