package de.mdua.maven;

import de.mdua.app.AnalysisMetrics;
import de.mdua.graph.DescriptorProvider;
import de.mdua.graph.EffectiveGraph;
import de.mdua.versions.VersionSource;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import org.apache.maven.execution.MavenExecutionRequestPopulationException;
import org.apache.maven.model.Model;
import org.apache.maven.model.building.ModelBuilder;
import org.apache.maven.model.building.ModelBuildingRequest;
import org.apache.maven.project.DefaultDependencyResolutionRequest;
import org.apache.maven.project.DependencyResolutionException;
import org.apache.maven.project.MavenProject;
import org.apache.maven.project.ProjectBuildingException;
import org.apache.maven.project.ProjectBuildingResult;
import org.apache.maven.project.ProjectDependenciesResolver;
import org.apache.maven.repository.internal.ArtifactDescriptorUtils;
import org.apache.maven.settings.building.SettingsBuildingException;
import org.codehaus.plexus.PlexusContainerException;
import org.codehaus.plexus.component.repository.exception.ComponentLookupException;
import org.eclipse.aether.DefaultRepositoryCache;
import org.eclipse.aether.DefaultRepositorySystemSession;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.graph.DependencyNode;
import org.eclipse.aether.repository.LocalRepository;
import org.eclipse.aether.resolution.ArtifactDescriptorException;
import org.eclipse.aether.resolution.ArtifactDescriptorRequest;
import org.eclipse.aether.resolution.ArtifactDescriptorResult;
import org.eclipse.aether.resolution.ArtifactRequest;
import org.eclipse.aether.resolution.ArtifactResolutionException;
import org.eclipse.aether.resolution.VersionRangeRequest;
import org.eclipse.aether.resolution.VersionRangeResolutionException;
import org.eclipse.aether.resolution.VersionRangeResult;

/** Resolver probes for the historical component tests. */
final class FixtureMavenContext implements AutoCloseable {
    private final MavenContext context;
    private final AnalysisMetrics metrics;
    private final SharedPomFiles pomFiles;

    FixtureMavenContext(MavenContext context, AnalysisMetrics metrics, SharedPomFiles pomFiles) {
        this.context = context;
        this.metrics = metrics;
        this.pomFiles = pomFiles;
    }

    static FixtureMavenContext open(Path settings, Properties properties)
            throws IOException, PlexusContainerException, ComponentLookupException,
            SettingsBuildingException, MavenExecutionRequestPopulationException {
        var metrics = new AnalysisMetrics();
        var files = new SharedPomFiles();
        var context = MavenContext.open(Optional.of(settings), Optional.empty(), properties,
                Optional.empty(), Optional.empty(), () -> false, metrics, files::observe);
        return new FixtureMavenContext(context, metrics, files);
    }

    RepositorySystemSession session() {
        return context.session();
    }

    RepositorySystem resolver() {
        return lookup(RepositorySystem.class);
    }

    private <T> T lookup(Class<T> type) {
        try {
            return context.lookup(type);
        } catch (ComponentLookupException exception) {
            throw new IllegalStateException(exception);
        }
    }

    @Override
    public void close() {
        context.close();
    }

    static DefaultRepositorySystemSession isolatedSession(
            RepositorySystem resolver, RepositorySystemSession base, boolean splitRemote, SharedPomFiles pomFiles,
            AnalysisMetrics metrics) {
        var session = new DefaultRepositorySystemSession(base);
        // Core otherwise aliases repository models by source path across contexts.
        session.setCache(new DefaultRepositoryCache());
        if (splitRemote) {
            session.setConfigProperty("aether.enhancedLocalRepository.split", true);
            session.setConfigProperty("aether.enhancedLocalRepository.splitRemoteRepository", true);
            // An empty prefix would let the split manager accept flat remote files by ID alone.
            if ("".equals(session.getConfigProperties().get("aether.enhancedLocalRepository.localPrefix"))) {
                session.setConfigProperty("aether.enhancedLocalRepository.localPrefix", "installed");
            }
            var local = new LocalRepository(session.getLocalRepository().getBasedir());
            var split = resolver.newLocalRepositoryManager(session, local);
            session.setLocalRepositoryManager(
                    new SplitPomRepositoryManager(split, base.getLocalRepositoryManager(), pomFiles, metrics));
        }
        return session;
    }

    Map<Path, EffectiveGraph> effectiveGraphs(Map<Path, MavenProject> projects, BooleanSupplier cancelled,
                                              IntConsumer progress) {
        return new MavenEffectiveGraphs(lookup(ProjectDependenciesResolver.class), resolver(), session(), pomFiles, metrics)
                .collect(projects, cancelled, progress);
    }

    VersionSource versionSource(MavenProject project, boolean incompleteContext) {
        return new MavenMetadataSource(context.executionRequest(), project.getRemoteProjectRepositories(), incompleteContext);
    }

    DescriptorProvider.Factory descriptorFactory(Map<Path, MavenProject> projects, BooleanSupplier cancelled,
            MavenDescriptorCache descriptorCache) {
        return MavenDescriptorProvider.factory(context.executionRequest(), projects, cancelled, metrics, pomFiles, descriptorCache,
                MavenDescriptorCache.context(context.settings(), context.executionRequest()));
    }

    boolean isOffline() {
        return session().isOffline();
    }

    MavenProject buildProject(Path pom) throws ProjectBuildingException {
        return context.buildProjects(List.of(pom)).getFirst().getProject();
    }

    Model readRawPom(MavenProject project, Artifact artifact)
            throws ArtifactResolutionException, IOException {
        var request = new ArtifactRequest(
                ArtifactDescriptorUtils.toPomArtifact(artifact), project.getRemoteProjectRepositories(), "project");
        var pom = resolver().resolveArtifact(session(), request).getArtifact().getFile();
        var result = lookup(ModelBuilder.class).buildRawModel(pom, ModelBuildingRequest.VALIDATION_LEVEL_MAVEN_3_0, true);
        if (result.hasErrors()) {
            throw new IOException("Could not read the raw artifact POM: " + result.getProblems());
        }
        return result.get();
    }

    ArtifactDescriptorResult readDescriptor(MavenProject project, Artifact artifact)
            throws ArtifactDescriptorException {
        var request = new ArtifactDescriptorRequest(artifact, project.getRemoteProjectRepositories(), "project");
        return resolver().readArtifactDescriptor(session(), request);
    }

    /** Runs Maven's project collection and mediation with all binary resolutions filtered out. */
    DependencyNode collectSelectedDependencies(MavenProject project) throws DependencyResolutionException {
        var request = new DefaultDependencyResolutionRequest(project, session());
        request.setResolutionFilter((node, parents) -> false);
        return lookup(ProjectDependenciesResolver.class).resolve(request).getDependencyGraph();
    }

    VersionRangeResult resolveVersionRange(MavenProject project, Artifact artifact)
            throws VersionRangeResolutionException {
        var request = new VersionRangeRequest(artifact, project.getRemoteProjectRepositories(), "project");
        return resolver().resolveVersionRange(session(), request);
    }

}
