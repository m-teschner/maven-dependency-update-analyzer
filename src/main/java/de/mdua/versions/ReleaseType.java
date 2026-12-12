package de.mdua.versions;

import java.util.regex.Pattern;
import org.apache.maven.artifact.ArtifactUtils;

public enum ReleaseType {
    STABLE, PRE_RELEASE, SNAPSHOT, UNKNOWN;

    private static final Pattern PRE_RELEASE_QUALIFIER = Pattern.compile(
            "(?i)(?:^|[._+-]|(?<=\\d))(?:(?:alpha|beta|milestone|rc|cr|preview|ea|eap|dev)"
                    + "(?=\\d|[._+-]|$)|[abm](?=\\d))");

    public static ReleaseType classify(String version) {
        if (!isConcrete(version)) {
            return UNKNOWN;
        }
        if (ArtifactUtils.isSnapshot(version)) {
            return SNAPSHOT;
        }
        return PRE_RELEASE_QUALIFIER.matcher(version).find() ? PRE_RELEASE : STABLE;
    }

    static boolean isConcrete(String version) {
        return !version.isBlank() && !version.contains("${") && !version.startsWith("[") && !version.startsWith("(")
                && !version.equals("LATEST") && !version.equals("RELEASE");
    }
}
