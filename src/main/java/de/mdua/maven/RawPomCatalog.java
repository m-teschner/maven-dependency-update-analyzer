package de.mdua.maven;

import de.mdua.domain.AnalysisIssue;
import de.mdua.domain.SourceLocation;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.stream.Stream;
import org.apache.maven.model.Dependency;
import org.apache.maven.model.DependencyManagement;
import org.apache.maven.model.InputLocation;
import org.apache.maven.model.InputSource;
import org.apache.maven.model.Model;
import org.apache.maven.model.ModelBase;
import org.apache.maven.model.io.DefaultModelReader;
import org.apache.maven.model.io.ModelReader;

/** Indexes Maven's raw dependency occurrences by the source position that survives model building. */
final class RawPomCatalog {
    private final ModelReader reader = new DefaultModelReader();
    private final Map<Path, RawPom> entries = new HashMap<>();

    RawPom read(Path path) throws IOException {
        RawPom cached = entries.get(path);
        if (cached != null) {
            return cached;
        }
        InputSource source = new InputSource();
        source.setLocation(path.toString());
        // Maven's ProjectBuilder performs strict validation. Reading the raw version first also detects Maven 4 POMs.
        var model = reader.read(path.toFile(), Map.of(ModelReader.INPUT_SOURCE, source, ModelReader.IS_STRICT, false));
        Map<SourceLocation, RawDeclaration> declarations = new LinkedHashMap<>();
        Map<SourceLocation, List<SourceLocation>> duplicates = new HashMap<>();
        Set<SourceLocation> managedVersions = new HashSet<>();
        List<AnalysisIssue> issues = new ArrayList<>();
        index(model.getDependencies(), Optional.empty(), declarations, duplicates, issues);
        indexManagement(model.getDependencyManagement(), managedVersions);
        for (var profile : model.getProfiles()) {
            index(profile.getDependencies(), Optional.ofNullable(profile.getId()), declarations, duplicates, issues);
            indexManagement(profile.getDependencyManagement(), managedVersions);
        }
        RawPom entry = new RawPom(model.getModelVersion(),
                Collections.unmodifiableMap(declarations), Map.copyOf(duplicates),
                Set.copyOf(managedVersions), List.copyOf(issues), model);
        entries.put(path, entry);
        return entry;
    }

    List<SourceLocation> duplicateOccurrences(SourceLocation location) {
        try {
            return read(location.path()).duplicates().getOrDefault(location, List.of());
        } catch (IOException exception) {
            return List.of();
        }
    }

    Optional<RawDeclaration> declaration(SourceLocation location) {
        try {
            return Optional.ofNullable(read(location.path()).declarations().get(location));
        } catch (IOException exception) {
            return Optional.empty();
        }
    }

    boolean isManagedVersion(SourceLocation location) {
        try {
            return read(location.path()).managedVersions().contains(location);
        } catch (IOException exception) {
            return false;
        }
    }

    Optional<String> versionExpression(SourceLocation location) throws IOException {
        Model model = read(location.path()).model();
        return Stream.concat(Stream.of(model), model.getProfiles().stream())
                .flatMap(RawPomCatalog::dependencies)
                .filter(dependency -> source(dependency.getLocation("version")).filter(location::equals).isPresent())
                .map(Dependency::getVersion).findFirst();
    }

    private static Stream<Dependency> dependencies(ModelBase scope) {
        return Stream.concat(scope.getDependencies().stream(),
                Optional.ofNullable(scope.getDependencyManagement()).stream()
                        .flatMap(management -> management.getDependencies().stream()));
    }

    static Optional<SourceLocation> source(InputLocation location) {
        if (location == null || location.getSource() == null || location.getLineNumber() <= 0) {
            return Optional.empty();
        }
        return filePath(location.getSource().getLocation()).map(path ->
                new SourceLocation(path, location.getLineNumber(), location.getColumnNumber()));
    }

    static Optional<Path> filePath(String value) {
        if (value == null || value.isBlank()) {
            return Optional.empty();
        }
        try {
            Path path = value.startsWith("file:") ? Path.of(URI.create(value)) : Path.of(value);
            return path.isAbsolute() ? Optional.of(path.normalize()) : Optional.empty();
        } catch (IllegalArgumentException exception) {
            return Optional.empty();
        }
    }

    private static void index(
            List<Dependency> dependencies,
            Optional<String> profile,
            Map<SourceLocation, RawDeclaration> declarations,
            Map<SourceLocation, List<SourceLocation>> duplicates,
            List<AnalysisIssue> issues) {
        Map<String, List<SourceLocation>> occurrences = new LinkedHashMap<>();
        for (Dependency dependency : dependencies) {
            source(dependency.getLocation("")).ifPresent(location -> {
                declarations.put(location,
                        new RawDeclaration(Optional.ofNullable(dependency.getVersion()), profile, dependency));
                occurrences.computeIfAbsent(dependency.getManagementKey(), key -> new ArrayList<>()).add(location);
            });
        }
        for (var positions : occurrences.values()) {
            if (positions.size() > 1) {
                for (var position : positions) {
                    duplicates.put(position, List.copyOf(positions));
                    issues.add(new AnalysisIssue(
                            AnalysisIssue.Code.DUPLICATE_DECLARATION, position.path(), OptionalInt.of(position.line())));
                }
            }
        }
    }

    private static void indexManagement(DependencyManagement management, Set<SourceLocation> positions) {
        if (management != null) {
            for (Dependency dependency : management.getDependencies()) {
                source(dependency.getLocation("version")).ifPresent(positions::add);
            }
        }
    }

    record RawPom(
            String modelVersion,
            Map<SourceLocation, RawDeclaration> declarations,
            Map<SourceLocation, List<SourceLocation>> duplicates,
            Set<SourceLocation> managedVersions,
            List<AnalysisIssue> issues,
            Model model) {
    }

    record RawDeclaration(Optional<String> version, Optional<String> profile, Dependency dependency) {
    }
}
