package de.mdua.maven;

import de.mdua.domain.DependencyDeclaration;
import de.mdua.domain.SourceLocation;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import org.apache.maven.model.Dependency;
import org.apache.maven.model.Profile;
import org.apache.maven.project.MavenProject;

final class MavenDependencies {
    private MavenDependencies() {
    }

    static DependencyDeclaration effective(Dependency dependency, RawPomCatalog catalog) {
        var source = RawPomCatalog.source(dependency.getLocation(""));
        var raw = source.flatMap(catalog::declaration);
        var versionSource = RawPomCatalog.source(dependency.getLocation("version"));
        return declaration(dependency, source, versionSource, raw,
                versionSource.filter(catalog::isManagedVersion).isPresent());
    }

    /** Model normalization may hide corroborated raw occurrences from active declaration lists. */
    static List<DependencyDeclaration> descriptor(
            MavenProject project, Path path, RawPomCatalog.RawPom ownPom, RawPomCatalog catalog) {
        var rows = new ArrayList<>(project.getDependencies().stream()
                .map(dependency -> effective(dependency, catalog)).toList());
        var retained = new HashSet<SourceLocation>();
        rows.forEach(row -> row.declarationSource().ifPresent(retained::add));
        var effectiveRows = List.copyOf(rows);
        for (var row : effectiveRows) {
            for (var occurrence : row.declarationSource().map(catalog::duplicateOccurrences).orElse(List.of())) {
                if (retained.add(occurrence)) {
                    var raw = catalog.declaration(occurrence);
                    raw.ifPresent(declaration -> rows.add(new DependencyDeclaration(
                            row.groupId(), row.artifactId(), row.type(), row.classifier(),
                            declaration.version().orElse(null), declaration.version(),
                            scope(declaration.dependency()), declaration.dependency().isOptional(),
                            Optional.of(occurrence), RawPomCatalog.source(declaration.dependency().getLocation("version")),
                            declaration.profile(), false, exclusions(declaration.dependency()))));
                }
            }
        }
        var active = project.getActiveProfiles().stream()
                .filter(profile -> RawPomCatalog.source(profile.getLocation(""))
                        .map(location -> location.path().equals(path)).orElse(false))
                .map(Profile::getId).collect(Collectors.toSet());
        for (var entry : ownPom.declarations().entrySet()) {
            var original = entry.getValue();
            if (original.profile().map(active::contains).orElse(true) && knownKey(original)
                    && retained.add(entry.getKey())) {
                rows.add(withoutModel(entry, true));
            }
        }
        return rows;
    }

    static List<DependencyDeclaration> knownRawDeclarations(RawPomCatalog.RawPom pom) {
        return pom.declarations().entrySet().stream()
                .filter(entry -> entry.getValue().profile().isEmpty())
                .filter(entry -> knownKey(entry.getValue()))
                .map(entry -> withoutModel(entry, false)).toList();
    }

    private static boolean knownKey(RawPomCatalog.RawDeclaration raw) {
        return raw.dependency().getGroupId() != null && raw.dependency().getArtifactId() != null;
    }

    private static DependencyDeclaration withoutModel(
            Map.Entry<SourceLocation, RawPomCatalog.RawDeclaration> entry, boolean retainLiteralVersion) {
        var raw = entry.getValue();
        var dependency = raw.dependency();
        var version = retainLiteralVersion ? raw.version().filter(value -> !value.contains("${")) : Optional.<String>empty();
        return new DependencyDeclaration(dependency.getGroupId(), dependency.getArtifactId(), dependency.getType(),
                Optional.ofNullable(dependency.getClassifier()), version.orElse(null), raw.version(), scope(dependency),
                dependency.isOptional(), Optional.of(entry.getKey()), RawPomCatalog.source(dependency.getLocation("version")),
                raw.profile(), false, exclusions(dependency));
    }

    private static DependencyDeclaration declaration(
            Dependency dependency, Optional<SourceLocation> source, Optional<SourceLocation> versionSource,
            Optional<RawPomCatalog.RawDeclaration> raw, boolean managed) {
        return new DependencyDeclaration(dependency.getGroupId(), dependency.getArtifactId(), dependency.getType(),
                Optional.ofNullable(dependency.getClassifier()), dependency.getVersion(),
                raw.flatMap(RawPomCatalog.RawDeclaration::version), scope(dependency), dependency.isOptional(),
                source, versionSource, raw.flatMap(RawPomCatalog.RawDeclaration::profile), managed, exclusions(dependency));
    }

    private static String scope(Dependency dependency) {
        return dependency.getScope() == null ? "compile" : dependency.getScope();
    }

    private static List<DependencyDeclaration.Exclusion> exclusions(Dependency dependency) {
        return dependency.getExclusions().stream()
                .map(exclusion -> new DependencyDeclaration.Exclusion(exclusion.getGroupId(), exclusion.getArtifactId()))
                .toList();
    }
}
