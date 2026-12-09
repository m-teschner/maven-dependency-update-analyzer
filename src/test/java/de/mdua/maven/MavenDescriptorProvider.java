package de.mdua.maven;

import de.mdua.app.AnalysisMetrics;
import de.mdua.app.AnalysisMetrics.Phase;

import de.mdua.domain.ArtifactKey;
import de.mdua.domain.ArtifactVersion;
import de.mdua.domain.DependencyDeclaration;
import de.mdua.domain.SourceLocation;
import de.mdua.graph.DescriptorProvider;
import de.mdua.graph.ReferenceGraph.IssueCode;
import de.mdua.maven.MavenDescriptorCache.CheckedModelInput;
import de.mdua.maven.MavenDescriptorCache.PomInput;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import org.apache.maven.artifact.repository.ArtifactRepository;
import org.apache.maven.execution.DefaultMavenExecutionRequest;
import org.apache.maven.execution.MavenExecutionRequest;
import org.apache.maven.model.Parent;
import org.apache.maven.model.building.ModelSource;
import org.apache.maven.project.DefaultProjectBuildingRequest;
import org.apache.maven.project.MavenProject;
import org.apache.maven.project.ProjectBuilder;
import org.apache.maven.project.ProjectBuildingException;
import org.apache.maven.project.ProjectBuildingRequest;
import org.codehaus.plexus.DefaultPlexusContainer;
import org.codehaus.plexus.PlexusContainerException;
import org.codehaus.plexus.component.repository.exception.ComponentLookupException;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.repository.WorkspaceRepository;
import org.eclipse.aether.resolution.ArtifactRequest;
import org.eclipse.aether.resolution.ArtifactResolutionException;
import org.eclipse.aether.resolution.ArtifactResult;
import org.eclipse.aether.util.listener.ChainedRepositoryListener;

/** Resolves POMs only and builds each foreign model with its own dependency management. */
final class MavenDescriptorProvider implements DescriptorProvider {
    private final DefaultPlexusContainer container;
    private final RepositorySystem resolver;
    private final ProjectBuilder builder;
    private final ProjectBuildingRequest request;
    private final MavenWorkspace workspace;
    private final boolean multipleRootRepositories;
    private final Map<Path, Integer> roots = new HashMap<>();
    private final List<RepositoryContext> contexts = new ArrayList<>();
    private final AnalysisMetrics metrics;
    private final SharedPomFiles pomFiles;
    private final MavenDescriptorCache descriptorCache;
    private final Optional<String> descriptorContext;
    private final BooleanSupplier cancelled;

    static Factory factory(MavenExecutionRequest execution, Map<Path, MavenProject> models,
            BooleanSupplier cancelled, AnalysisMetrics metrics, SharedPomFiles pomFiles,
            MavenDescriptorCache descriptorCache, Optional<String> descriptorContext) {
        Map<Path, Repositories> repositories = new HashMap<>();
        models.forEach((path, model) -> repositories.put(path, Repositories.of(model)));
        var workspace = new MavenWorkspace(models);
        return () -> open(execution, repositories, workspace, cancelled, metrics, pomFiles, descriptorCache,
                descriptorContext);
    }

    private static Optional<DescriptorProvider> open(
            MavenExecutionRequest execution, Map<Path, Repositories> repositories, MavenWorkspace workspace,
            BooleanSupplier cancelled, AnalysisMetrics metrics, SharedPomFiles pomFiles,
            MavenDescriptorCache descriptorCache, Optional<String> descriptorContext) {
        try {
            var container = MavenContext.newContainer();
            try {
                return Optional.of(new MavenDescriptorProvider(container, execution, repositories, workspace,
                        cancelled, metrics, pomFiles, descriptorCache, descriptorContext));
            } catch (ComponentLookupException | RuntimeException | Error failure) {
                container.dispose();
                throw failure;
            }
        } catch (PlexusContainerException | ComponentLookupException exception) {
            return Optional.empty();
        }
    }

    private MavenDescriptorProvider(DefaultPlexusContainer container, MavenExecutionRequest execution,
            Map<Path, Repositories> repositories, MavenWorkspace workspace, BooleanSupplier cancelled,
            AnalysisMetrics metrics, SharedPomFiles pomFiles, MavenDescriptorCache descriptorCache,
            Optional<String> descriptorContext)
            throws ComponentLookupException {
        this.container = container;
        this.workspace = workspace;
        this.metrics = metrics;
        this.pomFiles = pomFiles;
        this.descriptorCache = descriptorCache;
        this.descriptorContext = descriptorContext;
        this.cancelled = cancelled;
        resolver = container.lookup(RepositorySystem.class);
        builder = container.lookup(ProjectBuilder.class);
        var setup = DefaultMavenExecutionRequest.copy(execution);
        setup.setWorkspaceReader(workspace);
        request = setup.getProjectBuildingRequest();
        request.setProcessPlugins(false);
        request.setResolveDependencies(false);
        request.setResolveVersionRanges(false);
        request.setRepositorySession(MavenContext.newSession(container, setup, cancelled, metrics, pomFiles::observe));
        multipleRootRepositories = repositories.values().stream().flatMap(repos -> repos.remote().stream())
                .distinct().limit(2).count() > 1;
        repositories.forEach((path, repositoryContext) -> roots.put(path, intern(repositoryContext)));
    }

    @Override
    public int contextOf(Path pom) {
        return roots.get(pom);
    }

    @Override
    public Descriptor load(ArtifactVersion artifact, int context) {
        metrics.descriptor();
        var key = artifact.key();
        if (!MavenCoordinates.validKey(key) || !MavenCoordinates.safeVersion(artifact.version())) {
            return failure(context, Optional.empty(), IssueCode.INVALID_COORDINATES);
        }
        if (workspace.isAmbiguous(key.groupId(), key.artifactId(), artifact.version())) {
            return failure(context, Optional.empty(), IssueCode.AMBIGUOUS_WORKSPACE_ARTIFACT);
        }
        var repositoryContext = contexts.get(context);
        var repos = repositoryContext.repositories();
        ArtifactResult result;
        try {
            var pom = new DefaultArtifact(key.groupId(), key.artifactId(), "pom", artifact.version());
            result = metrics.measure(Phase.DESCRIPTOR_RESOLUTION, () -> resolver.resolveArtifact(
                    repositoryContext.session(), new ArtifactRequest(pom, repos.remote(), "project")));
        } catch (ArtifactResolutionException exception) {
            return failure(context, Optional.empty(), IssueCode.DESCRIPTOR_UNAVAILABLE);
        }
        Path path = result.getArtifact().getFile().toPath().toAbsolutePath().normalize();
        boolean localProject = result.getRepository() instanceof WorkspaceRepository;
        var candidate = descriptorContext.flatMap(invocation -> PomInput.from(result).map(pom -> new CacheCandidate(
                new MavenDescriptorCache.Key(artifact, repositoryContext.session().getLocalRepository().getBasedir()
                        .toPath().toAbsolutePath().normalize(), repositoryContext.session().isOffline(), invocation,
                        repositoryContext.repositoryKeys()), pom)));
        if (candidate.isPresent()) {
            var cached = candidate.orElseThrow();
            var previous = descriptorCache.get(cached.key());
            if (previous.isPresent()) {
                var entry = previous.orElseThrow();
                if (entry.matches(cached.pom(), resolver, repositoryContext.session(), repos.remote())) {
                    metrics.reuseDescriptorModel();
                    return new Descriptor(context, Optional.of(path), entry.dependencies(), entry.relocation(), List.of());
                }
                descriptorCache.discard(cached.key(), entry);
            }
        }
        return metrics.measure(Phase.DESCRIPTOR_MODEL,
                () -> readDescriptor(artifact, context, repositoryContext, path, localProject, candidate));
    }

    private Descriptor readDescriptor(ArtifactVersion artifact, int context, RepositoryContext repositoryContext,
            Path path, boolean localProject, Optional<CacheCandidate> candidate) {
        // Resolver may reuse the same local filename for artifacts from different repositories.
        var catalog = new RawPomCatalog();
        RawPomCatalog.RawPom raw;
        try {
            raw = catalog.read(path);
        } catch (IOException exception) {
            return failure(context, Optional.of(path), IssueCode.DESCRIPTOR_INVALID);
        }
        if (raw.modelVersion() != null && !raw.modelVersion().equals("4.0.0")) {
            return failure(context, Optional.of(path), IssueCode.DESCRIPTOR_UNSUPPORTED);
        }
        try (var capture = repositoryContext.inputs().collect()) {
            var descriptorRequest = new DefaultProjectBuildingRequest(request)
                    .setRemoteRepositories(repositoryContext.repositories().legacy())
                    .setRepositorySession(repositoryContext.session());
            // Repository POMs have no checkout to resolve relative parent paths against.
            var result = localProject ? builder.build(path.toFile(), descriptorRequest)
                    : builder.build(new RepositoryPom(path), descriptorRequest);
            var project = result.getProject();
            var dependencies = MavenDependencies.descriptor(project, path, raw, catalog);
            var problems = new ArrayList<IssueCode>();
            if (!result.getProblems().isEmpty() || !raw.issues().isEmpty()
                    || dependencies.stream().anyMatch(dep -> dep.declarationSource().isEmpty()
                            || dep.declarationSource().flatMap(catalog::declaration).isEmpty())) {
                problems.add(IssueCode.DESCRIPTOR_PARTIAL);
            }
            int childContext = intern(Repositories.of(project));
            var relocation = relocation(project, artifact);
            if (candidate.isPresent() && problems.isEmpty() && childContext == context
                    && !cancelled.getAsBoolean() && !Thread.currentThread().isInterrupted()) {
                storeDescriptor(candidate.orElseThrow(), raw, catalog, capture.inputs(), dependencies, relocation);
            }
            return new Descriptor(childContext, Optional.of(path), dependencies, relocation, problems);
        } catch (ProjectBuildingException exception) {
            return new Descriptor(context, Optional.of(path), MavenDependencies.knownRawDeclarations(raw),
                    Optional.empty(), List.of(IssueCode.DESCRIPTOR_INVALID));
        }
    }

    private void storeDescriptor(CacheCandidate candidate, RawPomCatalog.RawPom root, RawPomCatalog catalog,
            Optional<List<PomInput>> captured, List<DependencyDeclaration> dependencies,
            Optional<ArtifactVersion> relocation) {
        if (captured.isEmpty() || dependencies.size() > MavenDescriptorCache.MAX_DECLARATIONS) {
            return;
        }
        try {
            if (!MavenDescriptorCache.stableModel(root) || !candidate.pom().isUnchanged()) {
                return;
            }
            var checked = new ArrayList<CheckedModelInput>();
            var verifiedPaths = new HashSet<Path>();
            verifiedPaths.add(candidate.pom().path());
            for (var input : captured.orElseThrow()) {
                var raw = catalog.read(input.path());
                var parent = Optional.ofNullable(raw.model().getParent())
                        .map(Parent::getRelativePath).filter(value -> !value.isEmpty());
                var modelInput = new CheckedModelInput(input, parent);
                if (!input.isUnchanged() || !modelInput.hasNoRelativeParent() || !MavenDescriptorCache.stableModel(raw)) {
                    return;
                }
                verifiedPaths.add(input.path());
                checked.add(modelInput);
            }
            for (var dependency : dependencies) {
                if (dependency.effectiveVersion() == null || dependency.effectiveVersion().contains("${")
                        || dependency.declarationSource().map(SourceLocation::path).filter(verifiedPaths::contains).isEmpty()
                        || dependency.versionSource().stream().map(SourceLocation::path)
                                .anyMatch(path -> !verifiedPaths.contains(path))) {
                    return;
                }
            }
            descriptorCache.put(candidate.key(), new MavenDescriptorCache.Entry(candidate.pom(), checked,
                    dependencies, relocation, System.currentTimeMillis()));
        } catch (IOException exception) {
            // Analysis has already succeeded. A missing verification input only disables reuse.
        }
    }

    private int intern(Repositories repositories) {
        for (int index = 0; index < contexts.size(); index++) {
            if (contexts.get(index).repositories().remote().equals(repositories.remote())) {
                return index;
            }
        }
        var session = FixtureMavenContext.isolatedSession(resolver, request.getRepositorySession(),
                multipleRootRepositories || repositories.remote().size() > 1, pomFiles, metrics);
        var keys = MavenDescriptorCache.repositories(repositories.remote());
        var inputs = new DescriptorModelInputs(session.getCache(), keys);
        session.setCache(inputs);
        session.setRepositoryListener(ChainedRepositoryListener.newInstance(session.getRepositoryListener(), inputs));
        session.setReadOnly();
        contexts.add(new RepositoryContext(repositories, session, keys, inputs));
        return contexts.size() - 1;
    }

    private static Optional<ArtifactVersion> relocation(MavenProject project, ArtifactVersion artifact) {
        var management = project.getDistributionManagement();
        if (management == null || management.getRelocation() == null) {
            return Optional.empty();
        }
        var relocation = management.getRelocation();
        var key = artifact.key();
        return Optional.of(new ArtifactVersion(new ArtifactKey(
                valueOr(relocation.getGroupId(), key.groupId()), valueOr(relocation.getArtifactId(), key.artifactId()),
                key.type(), key.classifier()), valueOr(relocation.getVersion(), artifact.version())));
    }

    private static String valueOr(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private static Descriptor failure(int context, Optional<Path> pom, IssueCode reason) {
        return new Descriptor(context, pom, List.of(), Optional.empty(), List.of(reason));
    }

    @Override
    public void close() {
        try {
            resolver.shutdown();
        } finally {
            container.dispose();
        }
    }

    private record Repositories(List<ArtifactRepository> legacy, List<RemoteRepository> remote) {
        static Repositories of(MavenProject project) {
            return new Repositories(List.copyOf(project.getRemoteArtifactRepositories()),
                    List.copyOf(project.getRemoteProjectRepositories()));
        }
    }

    private record RepositoryContext(Repositories repositories, RepositorySystemSession session,
                                     List<String> repositoryKeys, DescriptorModelInputs inputs) {
    }

    private record CacheCandidate(MavenDescriptorCache.Key key, PomInput pom) {
    }

    private record RepositoryPom(Path path) implements ModelSource {
        @Override
        public InputStream getInputStream() throws IOException {
            return Files.newInputStream(path);
        }

        @Override
        public String getLocation() {
            return path.toString();
        }
    }

}
