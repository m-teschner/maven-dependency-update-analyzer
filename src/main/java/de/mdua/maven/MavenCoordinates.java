package de.mdua.maven;

import de.mdua.domain.ArtifactKey;
import java.util.regex.Pattern;

final class MavenCoordinates {
    private static final Pattern GROUP = Pattern.compile("[A-Za-z0-9_-]+(?:\\.[A-Za-z0-9_-]+)*");
    private static final Pattern ARTIFACT = Pattern.compile("[A-Za-z0-9_.-]+");

    private MavenCoordinates() {
    }

    static boolean validKey(ArtifactKey key) {
        return GROUP.matcher(key.groupId()).matches() && ARTIFACT.matcher(key.artifactId()).matches()
                && !key.artifactId().equals(".") && !key.artifactId().equals("..");
    }

    static boolean safeVersion(String version) {
        return version != null && !version.isBlank() && !version.equals(".") && !version.equals("..")
                && version.chars().noneMatch(character ->
                        Character.isWhitespace(character) || Character.isISOControl(character)
                                || "/\\:[](){}<>|\"?*".indexOf(character) >= 0);
    }
}
