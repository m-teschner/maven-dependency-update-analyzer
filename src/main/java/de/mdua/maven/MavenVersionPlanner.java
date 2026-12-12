package de.mdua.maven;

import de.mdua.app.AnalysisOptions;
import de.mdua.app.AnalysisRun;
import de.mdua.app.VersionDependencyLookup;
import de.mdua.app.VersionEditWorkflow;
import de.mdua.app.VersionEditWriter;
import de.mdua.domain.ArtifactKey;
import de.mdua.domain.ArtifactVersion;
import de.mdua.domain.SourceLocation;
import de.mdua.domain.VersionEditPlan;
import de.mdua.domain.VersionEditPlan.FileEdit;
import de.mdua.domain.VersionEditPlan.ModuleVersion;
import de.mdua.domain.VersionEditPlan.Resolution;
import de.mdua.domain.VersionEditPlan.Scope;
import de.mdua.graph.DependencyTreeGraph;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.DosFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import org.apache.maven.execution.MavenExecutionRequestPopulationException;
import org.apache.maven.model.Dependency;
import org.apache.maven.model.Profile;
import org.apache.maven.model.building.ModelProblem;
import org.apache.maven.project.MavenProject;
import org.apache.maven.project.ProjectBuildingException;
import org.apache.maven.settings.building.SettingsBuildingException;
import org.codehaus.plexus.PlexusContainerException;
import org.codehaus.plexus.component.repository.exception.ComponentLookupException;
import org.codehaus.plexus.util.xml.XmlStreamReader;

/** Builds the original and proposed effective Maven models without editing the project's POMs. */
public final class MavenVersionPlanner implements VersionEditWorkflow, VersionDependencyLookup {
    private static final Path ROOT_POM = Path.of("pom.xml");
    private static final Comparator<Path> POM_ORDER = Comparator.comparingInt(Path::getNameCount)
            .thenComparing(Comparator.naturalOrder());
    private final MavenProjectModels models;
    private final VersionEditWriter writer = new VersionEditWriter();

    public MavenVersionPlanner(MavenProjectModels models) {
        this.models = models;
    }

    @Override
    public VersionEditPlan preview(VersionEditWorkflow.Request request, BooleanSupplier cancelled) throws IOException {
        return plan(request.root(), request.pom(), request.library(), request.target(), request.scope(),
                request.options(), cancelled, Mode.COMPARE).plan();
    }

    @Override
    public VersionDependencyLookup.Result dependencies(VersionDependencyLookup.Request request,
            BooleanSupplier cancelled) throws IOException {
        return plan(request.root(), request.module(), request.artifact().key(), request.artifact().version(),
                Scope.SELECTED_POM, request.options(), cancelled, Mode.ALTERNATIVE).dependencies().orElseThrow();
    }

    @Override
    public void apply(VersionEditPlan plan) throws IOException {
        writer.apply(plan);
    }

    public VersionEditPlan plan(Path directory, Path selectedPom, ArtifactKey library, String target,
            Scope scope, AnalysisOptions options, BooleanSupplier cancelled) throws IOException {
        return plan(directory, selectedPom, library, target, scope, options, cancelled, Mode.MODEL).plan();
    }

    private PlanningResult plan(Path directory, Path selectedPom, ArtifactKey library, String target,
            Scope scope, AnalysisOptions options, BooleanSupplier cancelled, Mode mode) throws IOException {
        target = target.strip();
        if (target.isEmpty() || target.indexOf('$') >= 0 || target.matches(".*[\\[\\](),/\\\\].*")
                || target.codePoints().anyMatch(character -> Character.isWhitespace(character)
                        || Character.isISOControl(character))
                || target.equals("LATEST") || target.equals("RELEASE")) {
            throw new IllegalArgumentException("Eine konkrete Maven-Version ist erforderlich.");
        }
        checkCancelled(cancelled);
        Path root = directory.toRealPath();
        Path selected = selectedPom.isAbsolute() ? relativePom(root, selectedPom)
                : selectedPom.normalize();
        var run = new AnalysisRun(options, cancelled, ignored -> {});
        var installation = models.installation();
        var watched = new LinkedHashMap<Path, Optional<String>>();
        for (String file : List.of("maven.config", "extensions.xml", "jvm.config")) {
            watch(watched, root.resolve(".mvn").resolve(file));
        }
        var invocation = MavenInvocation.read(root, options);
        if (!invocation.issues().isEmpty()) {
            throw new IOException("Der Maven-Kontext enthält nicht unterstützte Projekteinstellungen.");
        }
        if (options.userSettings().isPresent() && !Files.isRegularFile(options.userSettings().orElseThrow())) {
            throw new UnverifiedModels("Die ausgewählten Maven-Settings sind nicht verfügbar.");
        }
        for (Path settings : java.util.stream.Stream.concat(models.userSettings(run).stream(),
                installation.globalSettings().stream()).toList()) {
            watch(watched, settings);
        }
        var original = readModels(root, run, invocation, installation);
        var selectedProject = original.get(selected);
        if (selectedProject == null || dependency(selectedProject, library).isEmpty()) {
            throw new IOException("Die ausgewählte direkte Abhängigkeit wurde im Reactor nicht gefunden: " + selected);
        }
        var encodings = new LinkedHashMap<Path, Charset>();
        var inputs = readInputs(root, original, encodings, watched, cancelled);
        var profiles = activeEditProfiles(root, original, inputs, library);
        Path scratch = Files.createTempDirectory("mdua-version-plan-");
        try {
            scratch = scratch.toRealPath();
            Path work = scratch.resolve(root.getRoot().relativize(root));
            var workspace = new ModelWorkspace(work, run, invocation, installation, encodings, new HashMap<>());
            copyExternalRelativeParents(root, scratch, original, watched);
            var baseline = copyAndRead(workspace, inputs);
            verify(original, baseline, library, Map.of(), true);
            var beforeTree = mode == Mode.COMPARE ? resolve(work, baseline, run, invocation, installation) : null;
            var trees = new TreeRequest(mode, selected, beforeTree);
            var changes = new LinkedHashMap<>(inputs);
            var expected = new LinkedHashMap<Path, String>();
            expected.put(selected, target);
            if (mode == Mode.ALTERNATIVE) {
                var local = document(selected, inputs.get(selected), profiles);
                changes.put(selected, local.withAlternativeVersion(library, target));
                var proposed = copyAndRead(workspace, changes);
                verify(original, proposed, library, expected, false);
                return finish(root, workspace, library, target, scope, inputs, changes, original, proposed,
                        watched, trees);
            }
            Optional<String> selectedProperty = Optional.empty();
            if (scope == Scope.SELECTED_POM) {
                var existing = dependency(original.get(selected), library).orElseThrow();
                var local = document(selected, inputs.get(selected), profiles);
                selectedProperty = selectedProperty(local, selectedProject, library, existing);
                if (selectedProperty.isPresent()) {
                    if (!existing.getVersion().equals(target)) {
                        changes.put(selected, changeProperty(local, selectedProject, selectedProperty.orElseThrow(),
                                library, target, profiles.get(selected)));
                    }
                } else {
                    var candidates = new LinkedHashSet<>(List.of(local.removeDirectVersion(library),
                            local.removeDirectOverride(library), local.removeManagedVersion(library)));
                    candidates.remove(inputs.get(selected));
                    for (String candidate : candidates) {
                        changes.put(selected, candidate);
                        try {
                            var inherited = copyAndRead(workspace, changes);
                            verify(original, inherited, library, expected, false);
                            verifyInheritance(work, selected, library, inherited);
                            verifyProfiles(workspace, library, inputs, changes, profiles);
                            return finish(root, workspace, library, target, scope, inputs, changes, original, inherited,
                                    watched, trees);
                        } catch (UnverifiedModels exception) {
                            changes.put(selected, inputs.get(selected));
                        }
                    }
                    if (!existing.getVersion().equals(target)) {
                        boolean updateManagement = local.declaration(library, false).isEmpty()
                                && local.declaration(library, true).isPresent();
                        changes.put(selected, local.setVersion(library, updateManagement, target));
                    }
                }
            }
            Map<Path, MavenProject> verified;
            if (scope == Scope.SELECTED_POM) {
                verified = copyAndRead(workspace, changes);
                try {
                    verify(original, verified, library, expected, false);
                } catch (UnverifiedModels exception) {
                    if (selectedProperty.isPresent()) {
                        throw new UnverifiedModels("Das Property " + selectedProperty.orElseThrow()
                                + " kann in der ausgewählten POM nicht wirksam und isoliert geändert werden. "
                                + exception.getMessage());
                    }
                    throw exception;
                }
            } else {
                var branches = groupBranches(root, original, inputs, profiles, library, target, expected);
                centralize(root, branches, changes, profiles, original, library, target, false);
                try {
                    verified = copyAndRead(workspace, changes);
                    verify(original, verified, library, expected, false);
                } catch (UnverifiedModels exception) {
                    changes.putAll(inputs);
                    centralize(root, branches, changes, profiles, original, library, target, true);
                    verified = copyAndRead(workspace, changes);
                    verify(original, verified, library, expected, false);
                }
                verified = reuseInheritedVersions(workspace, inputs, changes, original, verified, library, expected, profiles);
            }
            verifyProfiles(workspace, library, inputs, changes, profiles);
            return finish(root, workspace, library, target, scope, inputs, changes, original, verified,
                    watched, trees);
        } finally {
            try (var files = Files.walk(scratch)) {
                for (Path path : files.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(path);
                }
            }
        }
    }

    private static Optional<String> selectedProperty(PomVersionDocument document, MavenProject project,
            ArtifactKey library, Dependency dependency) throws IOException {
        var direct = document.versionExpression(library, false);
        if (direct.isPresent()) {
            return document.propertyName(direct.orElseThrow());
        }
        var source = RawPomCatalog.source(dependency.getLocation("version"));
        if (source.isPresent() && parentDeclares(project, source.orElseThrow().path())) {
            var raw = new RawPomCatalog().versionExpression(source.orElseThrow());
            if (raw.isPresent()) {
                return document.propertyName(raw.orElseThrow());
            }
        }
        return document.versionProperty(library, true);
    }

    private static boolean parentDeclares(MavenProject project, Path source) {
        for (var ancestor = project; ancestor != null && ancestor.getFile() != null; ancestor = ancestor.getParent()) {
            if (ancestor.getFile().toPath().equals(source)) {
                return true;
            }
        }
        return false;
    }

    private static String changeProperty(PomVersionDocument document, MavenProject project, String name,
            ArtifactKey library, String target, String dependencyProfile) throws IOException {
        if (project == null) {
            return document.setProperty(library, name, target);
        }
        var source = propertySource(project, name);
        if (source.filter(location -> location.path().equals(project.getFile().toPath())).isPresent()) {
            String profile = document.profileAt(source.orElseThrow().line()).orElse(null);
            return document.inProfile(profile).setProperty(library, name, target);
        }
        document.inProfile(dependencyProfile);
        if (!project.getProperties().containsKey(name) && document.propertyValue(name).isEmpty()) {
            throw new UnverifiedModels("Das Property " + name + " hat keine bearbeitbare Definition in einer POM.");
        }
        return document.setProperty(library, name, target);
    }

    private static Optional<SourceLocation> propertySource(MavenProject project, String name) {
        if (project == null) {
            return Optional.empty();
        }
        var properties = project.getModel().getLocation("properties");
        return properties == null ? Optional.empty() : RawPomCatalog.source(properties.getLocation(name));
    }

    private static Map<Path, LinkedHashSet<Path>> groupBranches(Path root, Map<Path, MavenProject> original,
            Map<Path, String> inputs, Map<Path, String> profiles, ArtifactKey library, String target,
            Map<Path, String> expected) throws IOException {
        var branches = new LinkedHashMap<Path, LinkedHashSet<Path>>();
        for (var entry : original.entrySet()) {
            var dependency = dependency(entry.getValue(), library);
            if (dependency.isEmpty()) {
                continue;
            }
            expected.put(entry.getKey(), target);
            var chain = parentChain(root, entry.getValue(), inputs, profiles);
            if (chain.isEmpty()) {
                if (!target.equals(dependency.orElseThrow().getVersion())) {
                    throw new UnverifiedModels("Die Modul-POM ist nicht schreibbar: " + entry.getKey());
                }
                continue;
            }
            branches.computeIfAbsent(chain.getLast(), ignored -> new LinkedHashSet<>()).addAll(chain);
        }
        return branches;
    }

    private static void centralize(Path root, Map<Path, LinkedHashSet<Path>> branches, Map<Path, String> changes,
            Map<Path, String> profiles, Map<Path, MavenProject> original,
            ArtifactKey library, String target, boolean retainDirectDeclarations) throws IOException {
        // Parent edits must be applied before profile-specific descendants get their own overrides.
        for (var highest : branches.keySet().stream().sorted(POM_ORDER).toList()) {
            var upper = document(highest, changes.get(highest), profiles);
            boolean localDirect = upper.declaration(library, false).isPresent();
            boolean inheritedDirect = original.containsKey(highest)
                    && dependency(original.get(highest), library).isPresent()
                    && upper.declaration(library, true).isEmpty() && !localDirect;
            var lowerDocuments = new LinkedHashMap<Path, PomVersionDocument>();
            for (Path child : branches.get(highest)) {
                if (!child.equals(highest)) {
                    lowerDocuments.put(child, document(child, changes.get(child), profiles));
                }
            }
            boolean useManagement = (!localDirect && !inheritedDirect)
                    || upper.declaration(library, true).isPresent() || (retainDirectDeclarations && localDirect);
            for (var entry : lowerDocuments.entrySet()) {
                var lower = entry.getValue();
                if (!inheritedDirect && lower.declaration(library, false).isPresent()
                        && lower.removeDirectOverride(library).equals(changes.get(entry.getKey()))) {
                    useManagement = true;
                }
            }
            if (useManagement && localDirect) {
                var directProperty = upper.versionProperty(library, false);
                String directReference = upper.versionExpression(library, false).orElse("");
                if (directProperty.isPresent() && upper.versionProperty(library, true).isEmpty()) {
                    String relocated = upper.setVersion(library, true, directReference);
                    upper = document(highest, document(highest, relocated, profiles).removeDirectVersion(library), profiles);
                } else if (directProperty.isEmpty()) {
                    upper = document(highest, upper.removeDirectVersion(library), profiles);
                } else {
                    changes.put(highest, changeProperty(upper, original.get(highest), directProperty.orElseThrow(),
                            library, target, profiles.get(highest)));
                    upper = document(highest, changes.get(highest), profiles);
                }
            }
            changes.put(highest, setVersion(upper, original.get(highest), library, useManagement, target, profiles.get(highest)));
            for (var entry : lowerDocuments.entrySet()) {
                Path child = entry.getKey();
                var lower = entry.getValue();
                var directProperty = lower.versionProperty(library, false);
                var managedProperty = lower.versionProperty(library, true);
                String withoutVersion;
                if (directProperty.isPresent()) {
                    withoutVersion = setLowerProperty(root, child, lower, original.get(child), library, directProperty.orElseThrow(),
                            target, changes, profiles);
                } else {
                    withoutVersion = useManagement ? lower.removeDirectVersion(library) : lower.removeDirectOverride(library);
                }
                var remaining = document(child, withoutVersion, profiles);
                if (managedProperty.isPresent()) {
                    changes.put(child, setLowerProperty(root, child, remaining, original.get(child), library,
                            managedProperty.orElseThrow(), target, changes, profiles));
                    continue;
                }
                String withoutManagement = remaining.removeManagedVersion(library);
                changes.put(child, withoutManagement.equals(withoutVersion)
                        ? remaining.removeVersion(library, true) : withoutManagement);
            }
        }
    }

    private static String setLowerProperty(Path root, Path child, PomVersionDocument document, MavenProject project,
            ArtifactKey library, String property, String target, Map<Path, String> changes, Map<Path, String> profiles)
            throws IOException {
        var source = propertySource(project, property).filter(location -> location.path().startsWith(root))
                .filter(location -> !location.path().equals(root.resolve(child)));
        if (source.isPresent()) {
            Path parent = root.relativize(source.orElseThrow().path());
            if (changes.containsKey(parent)) {
                var edited = document(parent, changes.get(parent), profiles);
                if (edited.propertyValue(property).filter(target::equals).isPresent()) {
                    return document.text();
                }
            }
        }
        return changeProperty(document, project, property, library, target, profiles.get(child));
    }

    private static String setVersion(PomVersionDocument document, MavenProject project, ArtifactKey library,
            boolean managed, String target, String profile) throws IOException {
        var property = document.versionProperty(library, managed);
        return property.isPresent() ? changeProperty(document, project, property.orElseThrow(), library, target, profile)
                : document.setVersion(library, managed, target);
    }

    private static void copyExternalRelativeParents(Path root, Path scratch, Map<Path, MavenProject> reactor,
            Map<Path, Optional<String>> watched) throws IOException {
        var copied = new LinkedHashSet<Path>();
        for (var project : reactor.values()) {
            for (var child = project; child != null && child.getFile() != null && child.getParentFile() != null;
                    child = child.getParent()) {
                var descriptor = child.getOriginalModel().getParent();
                if (descriptor == null || descriptor.getRelativePath() == null || descriptor.getRelativePath().isBlank()) {
                    continue;
                }
                Path relative = Path.of(descriptor.getRelativePath());
                if (relative.isAbsolute()) {
                    continue;
                }
                Path parent = child.getParentFile().toPath().toAbsolutePath().normalize();
                if (parent.startsWith(root) || !root.getRoot().equals(parent.getRoot()) || copied.contains(parent)) {
                    continue;
                }
                Path candidate = child.getFile().toPath().toAbsolutePath().getParent().resolve(relative).normalize();
                if (Files.isDirectory(candidate)) {
                    candidate = candidate.resolve("pom.xml");
                }
                if (Files.isRegularFile(candidate) && Files.isSameFile(candidate, parent)) {
                    watch(watched, parent);
                    Path mirror = scratch.resolve(root.getRoot().relativize(candidate));
                    Files.createDirectories(mirror.getParent());
                    Files.copy(parent, mirror);
                    copied.add(parent);
                }
            }
        }
    }

    private static Path scratchRoot(Path root, Path work) {
        Path scratch = work;
        for (int index = 0; index < root.getNameCount(); index++) {
            scratch = scratch.getParent();
        }
        return scratch;
    }

    private Map<Path, MavenProject> reuseInheritedVersions(ModelWorkspace workspace, Map<Path, String> inputs,
            Map<Path, String> changes, Map<Path, MavenProject> original, Map<Path, MavenProject> verified,
            ArtifactKey library, Map<Path, String> expected, Map<Path, String> profiles) throws IOException {
        for (Path path : changes.keySet()) {
            if (!verified.containsKey(path) || !expected.containsKey(path)) {
                continue;
            }
            var local = document(path, changes.get(path), profiles);
            if (local.versionProperty(library, false).isPresent() || local.versionProperty(library, true).isPresent()) {
                continue;
            }
            String managed = local.removeManagedVersion(library);
            for (String candidate : new LinkedHashSet<>(List.of(inputs.get(path),
                    local.removeDirectVersion(library), managed))) {
                String previous = changes.get(path);
                if (candidate.equals(previous)) {
                    continue;
                }
                changes.put(path, candidate);
                try {
                    var proposed = copyAndRead(workspace, changes);
                    verify(original, proposed, library, expected, false);
                    verifyInheritance(workspace.path(), path, library, proposed);
                    verifyProfiles(workspace, library, inputs, changes, profiles);
                    verified = proposed;
                    break;
                } catch (UnverifiedModels exception) {
                    changes.put(path, previous);
                }
            }
        }
        // A rejected candidate may still be on disk. Resolution always uses the verified inputs.
        return copyAndRead(workspace, changes);
    }

    private static PomVersionDocument document(Path path, String content, Map<Path, String> profiles) throws IOException {
        return new PomVersionDocument(path, content).inProfile(profiles.get(path));
    }

    private static Map<Path, String> activeEditProfiles(Path root, Map<Path, MavenProject> projects,
            Map<Path, String> inputs, ArtifactKey library) throws IOException {
        var scoped = new LinkedHashMap<Path, String>();
        for (var project : projects.values()) {
            for (var model = project; model != null && model.getFile() != null; model = model.getParent()) {
                Path path = model.getFile().toPath();
                if (!path.startsWith(root) || !inputs.containsKey(root.relativize(path))) {
                    break;
                }
                Path relative = root.relativize(path);
                var document = new PomVersionDocument(relative, inputs.get(relative));
                var declared = document.profileDeclarations(library);
                var active = model.getActiveProfiles().stream().map(Profile::getId).filter(declared::contains)
                        .distinct().toList();
                var location = dependency(model, library)
                        .flatMap(item -> RawPomCatalog.source(item.getLocation("version")))
                        .filter(source -> source.path().equals(path));
                if (location.isPresent()) {
                    var sourceProfile = document.profileAt(location.orElseThrow().line());
                    if (sourceProfile.isPresent() && active.contains(sourceProfile.orElseThrow())) {
                        active = List.of(sourceProfile.orElseThrow());
                    } else if (document.declaration(library, false)
                            .filter(element -> !element.value("version").isEmpty()).isPresent()) {
                        active = List.of();
                    }
                }
                if (active.size() > 1 || (active.size() == 1 && scoped.containsKey(relative)
                        && !scoped.get(relative).equals(active.getFirst()))) {
                    throw new UnverifiedModels("Mehrere aktive Profile legen die Bibliothek in " + relative + " fest.");
                }
                if (!active.isEmpty()) {
                    scoped.put(relative, active.getFirst());
                }
            }
        }
        return scoped;
    }

    private void verifyProfiles(ModelWorkspace workspace, ArtifactKey library, Map<Path, String> inputs,
            Map<Path, String> changes, Map<Path, String> profiles) throws IOException {
        if (inputs.equals(changes)) {
            return;
        }
        var changed = new LinkedHashSet<Path>();
        inputs.forEach((path, value) -> {
            if (!value.equals(changes.get(path))) {
                changed.add(path);
            }
        });
        var documents = new ArrayList<PomVersionDocument>();
        for (var input : inputs.entrySet()) {
            documents.add(new PomVersionDocument(input.getKey(), input.getValue()));
        }
        boolean propertyVersion = false;
        for (var doc : documents) {
            propertyVersion |= doc.declaration(library, false)
                    .filter(element -> element.value("version").contains("${")).isPresent()
                    || doc.declaration(library, true)
                    .filter(element -> element.value("version").contains("${")).isPresent();
        }
        var relevant = new LinkedHashSet<String>();
        for (var doc : documents) {
            relevant.addAll(doc.relatedProfiles(library, propertyVersion));
        }
        if (relevant.isEmpty()) {
            return;
        }
        if (relevant.size() > 5 || relevant.contains("")) {
            throw new UnverifiedModels("Die betroffenen Profilkombinationen sind nicht vollständig prüfbar: "
                    + String.join(", ", relevant));
        }
        var ids = List.copyOf(relevant);
        var invocation = workspace.invocation();
        for (int mask = 0; mask < (1 << ids.size()); mask++) {
            var active = new LinkedHashSet<>(invocation.activeProfiles());
            var inactive = new LinkedHashSet<>(invocation.inactiveProfiles());
            for (int index = 0; index < ids.size(); index++) {
                String id = ids.get(index);
                active.remove(id);
                inactive.remove(id);
                ((mask & (1 << index)) != 0 ? active : inactive).add(id);
            }
            var variant = new MavenInvocation(invocation.baseDirectory(), invocation.properties(), List.copyOf(active),
                    List.copyOf(inactive), invocation.offline(), false, invocation.issues());
            try {
                // Profile variants write to the same working copy.
                var variantWorkspace = new ModelWorkspace(workspace.path(), workspace.run(), variant,
                        workspace.installation(), workspace.encodings(), workspace.writtenPoms());
                var old = copyAndRead(variantWorkspace, inputs);
                var next = copyAndRead(variantWorkspace, changes);
                boolean inactiveEdits = changed.stream().allMatch(path -> inactive.contains(profiles.get(path)));
                verify(old, next, library, Map.of(), inactiveEdits);
            } catch (UnverifiedModels exception) {
                throw new UnverifiedModels("Die Änderung ist in den Profilvarianten nicht belegbar: "
                        + String.join(", ", ids) + ". " + exception.getMessage());
            }
        }
        // Restore the active context before reading Maven's dependency tree.
        copyAndRead(workspace, changes);
    }

    private PlanningResult finish(Path root, ModelWorkspace workspace, ArtifactKey library, String target, Scope scope,
            Map<Path, String> inputs, Map<Path, String> changes, Map<Path, MavenProject> before,
            Map<Path, MavenProject> after, Map<Path, Optional<String>> watched,
            TreeRequest trees) throws IOException {
        Path work = workspace.path();
        var resolution = Resolution.unconfirmed();
        Optional<VersionDependencyLookup.Result> dependencies = Optional.empty();
        var beforeTree = trees.baseline();
        if (trees.mode() == Mode.ALTERNATIVE) {
            var afterTree = resolve(work, after, workspace.run(), workspace.invocation(), workspace.installation());
            checkCancelled(workspace.run().cancelled());
            Path module = trees.module();
            var artifact = new ArtifactVersion(library, target);
            var selected = afterTree.modules().stream().filter(tree -> tree.pom().equals(work.resolve(module)))
                    .filter(tree -> tree.entries().stream().anyMatch(entry ->
                            entry.parent() < 0 && !entry.omitted() && entry.artifact().equals(artifact)))
                    .findFirst().orElseThrow(() -> new IOException("Die gewählte Version fehlt im Maven-Baum."));
            dependencies = Optional.of(VersionDependencyLookup.Result.from(
                    new DependencyTreeGraph.Module(root.resolve(module), selected.entries()), afterTree.issue().isPresent()));
        }
        if (beforeTree != null && !inputs.equals(changes) && beforeTree.issue().isEmpty()) {
            var afterTree = resolve(work, after, workspace.run(), workspace.invocation(), workspace.installation());
            resolution = VersionResolutionComparison.compare(work, beforeTree, afterTree);
            if (resolution.confirmed()) {
                for (var entry : after.entrySet()) {
                    var expected = dependency(entry.getValue(), library).map(Dependency::getVersion);
                    if (expected.filter(target::equals).isEmpty()) {
                        continue;
                    }
                    var resolved = VersionResolutionComparison.directVersion(afterTree, work.resolve(entry.getKey()), library);
                    if (resolved.isPresent() && !resolved.equals(expected)) {
                        throw new UnverifiedModels("Maven löst eine andere als die geplante Version auf: " + entry.getKey());
                    }
                    if (resolved.isEmpty()) {
                        resolution = Resolution.unconfirmed();
                    }
                }
            }
        }
        checkCancelled(workspace.run().cancelled());
        for (var projects : List.of(before, after)) {
            for (var project : projects.values()) {
                for (var parent = project.getParent(); parent != null && parent.getFile() != null;
                        parent = parent.getParent()) {
                    watchExternal(watched, root, work, parent.getFile().toPath());
                }
                for (var dependency : management(project, library, true)) {
                    var source = RawPomCatalog.source(dependency.getLocation("version"));
                    if (source.isPresent()) {
                        watchExternal(watched, root, work, source.orElseThrow().path());
                    }
                }
            }
        }
        for (var input : watched.entrySet()) {
            if (!VersionEditWriter.fingerprint(input.getKey()).equals(input.getValue())) {
                throw new IOException("Eine Eingabedatei wurde während der Prüfung geändert: " + input.getKey());
            }
        }
        return new PlanningResult(result(root, workspace, library, target, scope, inputs, changes, before, after,
                watched, resolution), dependencies);
    }

    private enum Mode { MODEL, COMPARE, ALTERNATIVE }

    private record TreeRequest(Mode mode, Path module, MavenTreeCommand.Result baseline) {}

    private record PlanningResult(VersionEditPlan plan, Optional<VersionDependencyLookup.Result> dependencies) {}

    private static void watchExternal(Map<Path, Optional<String>> watched, Path root, Path work, Path path)
            throws IOException {
        if (!path.startsWith(root) && !path.startsWith(scratchRoot(root, work))) {
            watch(watched, path);
        }
    }

    private static void watch(Map<Path, Optional<String>> watched, Path path) throws IOException {
        if (!watched.containsKey(path)) {
            watched.put(path, VersionEditWriter.fingerprint(path));
        }
    }

    private MavenTreeCommand.Result resolve(Path work, Map<Path, MavenProject> projects, AnalysisRun run,
            MavenInvocation invocation, MavenInstallation installation) throws IOException {
        var settings = inWorkspace(work, invocation);
        try (var context = models.openContext(run, settings, installation)) {
            var absolute = new LinkedHashMap<Path, MavenProject>();
            projects.forEach((path, project) -> absolute.put(work.resolve(path), project));
            return models.readTree(absolute, work.resolve(ROOT_POM), settings, run, installation, context.localRepository());
        } catch (PlexusContainerException | ComponentLookupException | SettingsBuildingException
                | MavenExecutionRequestPopulationException exception) {
            throw new IOException("Der Maven-Kontext konnte nicht geöffnet werden.");
        }
    }

    private Map<Path, MavenProject> copyAndRead(ModelWorkspace workspace, Map<Path, String> contents) throws IOException {
        Path work = workspace.path();
        for (var entry : contents.entrySet()) {
            checkCancelled(workspace.run().cancelled());
            Path relative = entry.getKey();
            String content = entry.getValue();
            if (content.equals(workspace.writtenPoms().get(relative))) {
                continue;
            }
            Path file = work.resolve(relative);
            Files.createDirectories(file.getParent());
            Files.writeString(file, content, workspace.encodings().get(relative));
            workspace.writtenPoms().put(relative, content);
        }
        return readModels(work, workspace.run(), inWorkspace(work, workspace.invocation()), workspace.installation());
    }

    private static MavenInvocation inWorkspace(Path work, MavenInvocation invocation) {
        return new MavenInvocation(work, invocation.properties(), invocation.activeProfiles(),
                invocation.inactiveProfiles(), invocation.offline(), false, invocation.issues());
    }

    private Map<Path, MavenProject> readModels(Path root, AnalysisRun run, MavenInvocation invocation,
            MavenInstallation installation) throws IOException {
        var reactor = new LinkedHashMap<Path, MavenProject>();
        try (var context = models.openContext(run, invocation, installation)) {
            var results = context.buildProjects(List.of(localPom(root, ROOT_POM)), true);
            for (var result : results) {
                checkCancelled(run.cancelled());
                if (result.getPomFile() == null || result.getProject() == null
                        || result.getProblems().stream().anyMatch(problem ->
                                problem.getSeverity() != ModelProblem.Severity.WARNING
                                        || problem.getMessage().contains("must be unique"))) {
                    throw new UnverifiedModels("Der Reactor enthält ein fehlendes oder mehrdeutiges Maven-Modell.");
                }
                Path relative = relativePom(root, result.getPomFile().toPath());
                localPom(root, relative);
                if (reactor.put(relative, result.getProject()) != null) {
                    throw new UnverifiedModels("Mehrfache Modul-POM: " + relative);
                }
            }
        } catch (ProjectBuildingException exception) {
            throw new UnverifiedModels("Maven konnte die Projektmodelle nicht vollständig bilden.");
        } catch (PlexusContainerException | ComponentLookupException | SettingsBuildingException
                | MavenExecutionRequestPopulationException exception) {
            throw new IOException("Der Maven-Kontext konnte nicht geöffnet werden.");
        }
        if (!reactor.containsKey(ROOT_POM)) {
            throw new UnverifiedModels("Die Root-POM fehlt im Maven-Modell.");
        }
        return reactor;
    }

    private static Map<Path, String> readInputs(Path root, Map<Path, MavenProject> reactor,
            Map<Path, Charset> encodings, Map<Path, Optional<String>> watched, BooleanSupplier cancelled) throws IOException {
        var contents = new LinkedHashMap<Path, String>();
        for (var project : reactor.values()) {
            for (var ancestor = project; ancestor != null && ancestor.getFile() != null; ancestor = ancestor.getParent()) {
                Path file = ancestor.getFile().toPath().toAbsolutePath().normalize();
                if (!file.startsWith(root)) {
                    break;
                }
                Path relative = relativePom(root, file);
                if (contents.containsKey(relative)) {
                    break;
                }
                checkCancelled(cancelled);
                byte[] original = Files.readAllBytes(localPom(root, relative));
                Charset charset;
                try (var reader = new XmlStreamReader(new ByteArrayInputStream(original), false)) {
                    charset = Charset.forName(reader.getEncoding());
                } catch (IllegalArgumentException exception) {
                    throw new UnverifiedModels("Die Kodierung dieser POM wird nicht unterstützt: " + relative);
                }
                String text = charset.newDecoder().decode(ByteBuffer.wrap(original)).toString();
                if (!Arrays.equals(original, text.getBytes(charset))) {
                    throw new UnverifiedModels("Die Kodierung kann nicht unverändert gespeichert werden: " + relative);
                }
                new PomVersionDocument(relative, text);
                contents.put(relative, text);
                encodings.put(relative, charset);
                watched.put(file, Optional.of(VersionEditWriter.fingerprint(original)));
            }
        }
        return contents;
    }

    private static List<Path> parentChain(Path root, MavenProject project, Map<Path, String> inputs,
            Map<Path, String> profiles)
            throws IOException {
        var chain = new ArrayList<Path>();
        for (var ancestor = project; ancestor != null && ancestor.getFile() != null; ancestor = ancestor.getParent()) {
            Path source = ancestor.getFile().toPath().toAbsolutePath().normalize();
            if (!source.startsWith(root) || !inputs.containsKey(root.relativize(source)) || !editable(source)) {
                break;
            }
            Path relative = relativePom(root, source);
            chain.add(relative);
            if (profiles.containsKey(relative)) {
                break;
            }
        }
        return chain;
    }

    private static boolean editable(Path source) throws IOException {
        if (Files.getFileAttributeView(source, PosixFileAttributeView.class) != null) {
            return Files.isWritable(source) && Files.isWritable(source.getParent());
        }
        var attributes = Files.getFileAttributeView(source, DosFileAttributeView.class);
        // Windows ACLs are checked when the confirmed write stages its adjacent files.
        return attributes == null || !attributes.readAttributes().isReadOnly();
    }

    private static void verify(Map<Path, MavenProject> before, Map<Path, MavenProject> after, ArtifactKey library,
            Map<Path, String> expected, boolean baseline) throws IOException {
        if (!before.keySet().equals(after.keySet())) {
            throw new UnverifiedModels("Der aktive Reactor hat sich bei der Modellprüfung geändert.");
        }
        for (var entry : before.entrySet()) {
            var oldModel = entry.getValue();
            var newModel = after.get(entry.getKey());
            if (!oldModel.getId().equals(newModel.getId())
                    || !oldModel.getInjectedProfileIds().equals(newModel.getInjectedProfileIds())
                    || !sameDependencies(oldModel.getDependencies(), newModel.getDependencies(), library, baseline)
                    || !sameDependencies(management(oldModel, library, baseline),
                            management(newModel, library, baseline), library, baseline)) {
                throw new UnverifiedModels("Unerwartete Modelländerung in " + entry.getKey());
            }
            String target = expected.get(entry.getKey());
            if (target != null && dependency(newModel, library).filter(dep -> target.equals(dep.getVersion())).isEmpty()) {
                throw new UnverifiedModels("Die Zielversion ist im effektiven Modell nicht wirksam: " + entry.getKey());
            }
        }
    }

    private static List<Dependency> management(MavenProject project, ArtifactKey library, boolean baseline) {
        return Optional.ofNullable(project.getDependencyManagement()).stream()
                .flatMap(management -> management.getDependencies().stream())
                .filter(dependency -> baseline || !artifact(dependency).equals(library)).toList();
    }

    private static void verifyInheritance(Path work, Path selected, ArtifactKey library, Map<Path, MavenProject> reactor)
            throws IOException {
        var dependency = dependency(reactor.get(selected), library).orElseThrow();
        var location = RawPomCatalog.source(dependency.getLocation("version"));
        if (location.isEmpty() || location.orElseThrow().path().equals(work.resolve(selected))) {
            throw new UnverifiedModels("Die geerbte Versionsquelle ist in " + selected + " nicht belegt.");
        }
    }

    private static boolean sameDependencies(List<Dependency> before, List<Dependency> after, ArtifactKey library,
            boolean includeTargetVersion) {
        if (before.size() != after.size()) {
            return false;
        }
        for (int i = 0; i < before.size(); i++) {
            var old = before.get(i);
            var next = after.get(i);
            var key = artifact(old);
            if (!key.equals(artifact(next))
                    || ((includeTargetVersion || !key.equals(library)) && !Objects.equals(old.getVersion(), next.getVersion()))
                    || !Objects.equals(old.getScope(), next.getScope()) || old.isOptional() != next.isOptional()
                    || !Objects.equals(old.getSystemPath(), next.getSystemPath())
                    || !exclusions(old).equals(exclusions(next))) {
                return false;
            }
        }
        return true;
    }

    private static List<List<String>> exclusions(Dependency dependency) {
        return dependency.getExclusions().stream()
                .map(exclusion -> List.of(exclusion.getGroupId(), exclusion.getArtifactId())).toList();
    }

    private static VersionEditPlan result(Path root, ModelWorkspace workspace, ArtifactKey library, String target, Scope scope,
            Map<Path, String> inputs, Map<Path, String> changes, Map<Path, MavenProject> before,
            Map<Path, MavenProject> after, Map<Path, Optional<String>> watched, Resolution resolution) {
        var files = inputs.entrySet().stream()
                .filter(entry -> !entry.getValue().equals(changes.get(entry.getKey())))
                .map(entry -> new FileEdit(entry.getKey(), entry.getValue(), changes.get(entry.getKey()),
                        workspace.encodings().get(entry.getKey())))
                .sorted(Comparator.comparing(FileEdit::pom, POM_ORDER)).toList();
        Path work = workspace.path();
        Path scratch = scratchRoot(root, work);
        var modules = before.keySet().stream().sorted(POM_ORDER)
                .flatMap(path -> dependency(before.get(path), library).stream().map(old -> {
                    var proposed = dependency(after.get(path), library).orElseThrow();
                    var source = RawPomCatalog.source(proposed.getLocation("version")).map(location -> location.path())
                            .map(file -> {
                                if (file.startsWith(work)) {
                                    return work.relativize(file);
                                }
                                return file.startsWith(scratch) ? root.getRoot().resolve(scratch.relativize(file)) : file;
                            });
                    return new ModuleVersion(path, old.getVersion(), proposed.getVersion(), source);
                })).toList();
        return new VersionEditPlan(root, library, target, scope, files, modules, watched, resolution);
    }

    private static Optional<Dependency> dependency(MavenProject project, ArtifactKey library) {
        return project.getDependencies().stream().filter(dependency -> artifact(dependency).equals(library)).findFirst();
    }

    private static ArtifactKey artifact(Dependency dependency) {
        return new ArtifactKey(dependency.getGroupId(), dependency.getArtifactId(), dependency.getType(),
                Optional.ofNullable(dependency.getClassifier()));
    }

    private static Path relativePom(Path root, Path file) throws IOException {
        Path path = file.toAbsolutePath().normalize();
        if (!path.startsWith(root)) {
            throw new UnverifiedModels("Eine Modul-POM liegt außerhalb des Projektordners: " + path);
        }
        return root.relativize(path);
    }

    private static Path localPom(Path root, Path relative) throws IOException {
        Path path = root.resolve(relative).normalize();
        if (!path.startsWith(root) || !path.getFileName().toString().equals("pom.xml")
                || !Files.isRegularFile(path) || !path.toRealPath().equals(path)) {
            throw new UnverifiedModels("Keine reguläre lokale pom.xml: " + relative);
        }
        return path;
    }

    private static void checkCancelled(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) {
            throw new CancellationException();
        }
    }

    private static final class UnverifiedModels extends IOException {
        UnverifiedModels(String message) {
            super(message);
        }
    }

    private record ModelWorkspace(Path path, AnalysisRun run, MavenInvocation invocation,
                                  MavenInstallation installation, Map<Path, Charset> encodings,
                                  Map<Path, String> writtenPoms) {}
}
