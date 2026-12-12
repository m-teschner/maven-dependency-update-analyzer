package de.mdua.domain;

import java.nio.file.Path;

public record SourceLocation(Path path, int line, int column) {
}
