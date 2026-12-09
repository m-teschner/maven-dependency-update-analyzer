package de.mdua.maven;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Stream;

record MavenInstallation(Optional<Path> globalSettings, Optional<String> localRepositoryProperty) {
    static final String LOCAL_REPOSITORY_PROPERTY = "maven.repo.local";

    static MavenInstallation detect() {
        var path = Optional.ofNullable(System.getenv("PATH")).orElse("");
        var repository = Optional.ofNullable(System.getProperty(LOCAL_REPOSITORY_PROPERTY)).filter(value -> !value.isBlank());
        return new MavenInstallation(findGlobalSettings(configuredHomes(), path), repository);
    }

    static Optional<Path> cliHome() {
        var path = Optional.ofNullable(System.getenv("PATH")).orElse("");
        var installed = Pattern.compile(Pattern.quote(File.pathSeparator)).splitAsStream(path)
                .flatMap(value -> absolutePath(value).stream())
                .flatMap(bin -> installedSettings(bin).stream()).map(settings -> settings.getParent().getParent());
        return Stream.concat(configuredHomes().flatMap(value -> absolutePath(value).stream()), installed)
                .filter(MavenInstallation::isMavenThree)
                .findFirst();
    }

    private static boolean isMavenThree(Path home) {
        if (!Files.isRegularFile(home.resolve("bin/m2.conf")) || !Files.isDirectory(home.resolve("boot"))) {
            return false;
        }
        try (var jars = Files.newDirectoryStream(home.resolve("lib"), "maven-core-3.*.jar")) {
            return jars.iterator().hasNext();
        } catch (IOException exception) {
            return false;
        }
    }

    private static Stream<String> configuredHomes() {
        return Stream.of(System.getProperty("maven.home"), System.getenv("MAVEN_HOME"), System.getenv("M2_HOME"))
                .filter(Objects::nonNull);
    }

    static Optional<Path> findGlobalSettings(Stream<String> homes, String searchPath) {
        var homeSettings = homes.flatMap(value -> absolutePath(value).stream())
                .map(home -> home.resolve("conf/settings.xml"));
        var pathSettings = Pattern.compile(Pattern.quote(File.pathSeparator)).splitAsStream(searchPath)
                .flatMap(value -> absolutePath(value).stream())
                .flatMap(bin -> installedSettings(bin).stream());
        return Stream.concat(homeSettings, pathSettings).filter(Files::isRegularFile).findFirst();
    }

    private static Optional<Path> installedSettings(Path bin) {
        String launcher = File.separatorChar == '\\' ? "mvn.cmd" : "mvn";
        Path executable = bin.resolve(launcher);
        if (Files.isRegularFile(executable)) {
            try {
                Path realBin = executable.toRealPath().getParent();
                if (realBin != null && realBin.getParent() != null) {
                    return Optional.of(realBin.getParent().resolve("conf/settings.xml"));
                }
            } catch (IOException exception) {
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    static Optional<Path> absolutePath(String value) {
        if (value == null || value.isBlank()) {
            return Optional.empty();
        }
        String text = value.strip();
        if (text.length() >= 2 && text.startsWith("\"") && text.endsWith("\"")) {
            text = text.substring(1, text.length() - 1);
        }
        try {
            Path path = Path.of(text);
            return path.isAbsolute() ? Optional.of(path.normalize()) : Optional.empty();
        } catch (InvalidPathException exception) {
            return Optional.empty();
        }
    }
}
