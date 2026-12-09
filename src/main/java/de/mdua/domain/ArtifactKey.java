package de.mdua.domain;

import java.util.Optional;

public record ArtifactKey(String groupId, String artifactId, String type, Optional<String> classifier) {
    public ArtifactKey {
        type = type == null || type.isBlank() ? "jar" : type;
        classifier = classifier.filter(value -> !value.isEmpty());
    }
}
