package de.mdua.domain;

public record ArtifactVersion(ArtifactKey key, String version) {
    @Override
    public String toString() {
        return key.groupId() + ":" + key.artifactId() + ":" + key.type()
                + key.classifier().map(classifier -> ":" + classifier).orElse("") + ":" + version;
    }
}
