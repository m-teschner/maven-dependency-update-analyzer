package de.mdua.maven;

import de.mdua.app.AnalysisMetrics;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.apache.maven.execution.DefaultMavenExecutionRequest;
import org.apache.maven.execution.MavenExecutionRequest;
import org.apache.maven.execution.MavenExecutionRequestPopulationException;
import org.apache.maven.execution.MavenExecutionRequestPopulator;
import org.apache.maven.internal.aether.DefaultRepositorySystemSessionFactory;
import org.apache.maven.project.DefaultProjectBuildingRequest;
import org.apache.maven.project.ProjectBuilder;
import org.apache.maven.project.ProjectBuildingException;
import org.apache.maven.project.ProjectBuildingRequest;
import org.apache.maven.project.ProjectBuildingResult;
import org.apache.maven.properties.internal.EnvironmentUtils;
import org.apache.maven.settings.Settings;
import org.apache.maven.settings.building.DefaultSettingsBuildingRequest;
import org.apache.maven.settings.building.SettingsBuilder;
import org.apache.maven.settings.building.SettingsBuildingException;
import org.codehaus.plexus.DefaultContainerConfiguration;
import org.codehaus.plexus.DefaultPlexusContainer;
import org.codehaus.plexus.PlexusContainerException;
import org.codehaus.plexus.component.repository.exception.ComponentLookupException;
import org.eclipse.aether.ConfigurationProperties;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.transfer.TransferEvent;
import org.eclipse.aether.util.graph.manager.DependencyManagerUtils;
import org.eclipse.aether.util.repository.SimpleArtifactDescriptorPolicy;

/** Owns the Maven components and one repository session for a project configuration. */
final class MavenContext implements AutoCloseable {
    private final DefaultPlexusContainer container;
    private final RepositorySystem repositorySystem;
    private final ProjectBuilder projectBuilder;
    private final ProjectBuildingRequest projectRequest;
    private final RepositorySystemSession session;
    private final MavenExecutionRequest executionRequest;
    private final Settings settings;

    private MavenContext(
            DefaultPlexusContainer container,
            Optional<Path> userSettings,
            Optional<Path> globalSettings,
            Properties userProperties,
            Optional<MavenInvocation> invocation, Optional<String> localRepositoryOverride,
            BooleanSupplier cancelled, AnalysisMetrics metrics, Consumer<TransferEvent> completed)
            throws ComponentLookupException, SettingsBuildingException,
            MavenExecutionRequestPopulationException, IOException {
        this.container = container;
        repositorySystem = container.lookup(RepositorySystem.class);
        projectBuilder = container.lookup(ProjectBuilder.class);

        Properties systemProperties = new Properties();
        EnvironmentUtils.addEnvVars(systemProperties);
        systemProperties.putAll(System.getProperties());
        invocation.ifPresent(config -> systemProperties.setProperty(
                "maven.multiModuleProjectDirectory", config.baseDirectory().toString()));
        localRepositoryOverride.ifPresent(path -> userProperties.setProperty(
                MavenInstallation.LOCAL_REPOSITORY_PROPERTY, path));
        var settingsRequest = new DefaultSettingsBuildingRequest()
                .setSystemProperties(systemProperties)
                .setUserProperties(userProperties);
        userSettings.ifPresent(path -> settingsRequest.setUserSettingsFile(path.toFile()));
        globalSettings.ifPresent(path -> settingsRequest.setGlobalSettingsFile(path.toFile()));
        var settingsResult = container.lookup(SettingsBuilder.class).build(settingsRequest);
        settings = settingsResult.getEffectiveSettings();
        String localRepository = localRepositoryOverride.orElse(settings.getLocalRepository());
        Optional<Path> repositoryPath = localRepository == null || localRepository.isBlank() ? Optional.empty()
                : Optional.of(validateRepositoryPath(localRepository));

        executionRequest = new DefaultMavenExecutionRequest()
                .setSystemProperties(systemProperties)
                .setUserProperties(userProperties);
        var populator = container.lookup(MavenExecutionRequestPopulator.class);
        populator.populateFromSettings(executionRequest, settings);
        repositoryPath.ifPresent(path -> executionRequest.setLocalRepositoryPath(path.toFile()));
        invocation.ifPresent(config -> {
            executionRequest.addActiveProfiles(config.activeProfiles());
            executionRequest.addInactiveProfiles(config.inactiveProfiles());
            executionRequest.setOffline(executionRequest.isOffline() || config.offline());
            executionRequest.setUpdateSnapshots(config.refresh());
        });
        populator.populateDefaults(executionRequest);

        session = newSession(container, executionRequest, cancelled, metrics, completed);

        projectRequest = executionRequest.getProjectBuildingRequest();
        projectRequest.setProcessPlugins(false);
        projectRequest.setResolveDependencies(false);
        projectRequest.setRepositorySession(session);
    }

    private static Path validateRepositoryPath(String value) throws InvalidLocalRepositoryException {
        final Path path;
        try {
            path = Path.of(value).normalize();
        } catch (InvalidPathException exception) {
            throw new InvalidLocalRepositoryException(Optional.empty());
        }
        if (!path.isAbsolute()) {
            throw new InvalidLocalRepositoryException(Optional.of(path));
        }
        Path existing = path;
        while (existing != null && Files.notExists(existing)) {
            existing = existing.getParent();
        }
        if (existing == null || !Files.isDirectory(existing) || !Files.isReadable(existing)) {
            throw new InvalidLocalRepositoryException(Optional.of(path));
        }
        return path;
    }

    Path localRepository() {
        return session.getLocalRepository().getBasedir().toPath().toAbsolutePath().normalize();
    }

    static final class InvalidLocalRepositoryException extends IOException {
        private final Optional<Path> path;

        InvalidLocalRepositoryException(Optional<Path> path) {
            super("Invalid local Maven repository path");
            this.path = path;
        }

        Optional<Path> path() {
            return path;
        }
    }

    static RepositorySystemSession newSession(DefaultPlexusContainer container, MavenExecutionRequest request,
                                              BooleanSupplier cancelled, AnalysisMetrics metrics,
                                              Consumer<TransferEvent> completed)
            throws ComponentLookupException {
        var repositorySession = container.lookup(DefaultRepositorySystemSessionFactory.class)
                .newRepositorySession(request);
        repositorySession.setConfigProperty(DependencyManagerUtils.CONFIG_PROP_VERBOSE, true);
        repositorySession.setConfigProperty(ConfigurationProperties.CONNECT_TIMEOUT, 5_000);
        repositorySession.setConfigProperty(ConfigurationProperties.REQUEST_TIMEOUT, 10_000);
        repositorySession.setTransferListener(new TransferCancellation(cancelled, metrics, completed));
        if (repositorySession.isOffline()) {
            repositorySession.setLocalRepositoryManager(new OfflineRepositoryAliases(repositorySession.getLocalRepositoryManager()));
            // The offline catalogue reads Maven's local copies even for file: remotes.
            repositorySession.setConfigProperty("aether.offline.protocols", "");
            repositorySession.setConfigProperty("aether.offline.hosts", "");
        }
        repositorySession.setArtifactDescriptorPolicy(new SimpleArtifactDescriptorPolicy(false, false));
        repositorySession.setReadOnly();
        return repositorySession;
    }

    static MavenContext open(Optional<Path> userSettings, Optional<Path> globalSettings, MavenInvocation invocation,
                             Optional<String> localRepositoryOverride, BooleanSupplier cancelled, AnalysisMetrics metrics,
                             Consumer<TransferEvent> completed)
            throws IOException, PlexusContainerException, ComponentLookupException,
            SettingsBuildingException, MavenExecutionRequestPopulationException {
        Properties properties = new Properties();
        properties.putAll(invocation.properties());
        return open(userSettings, globalSettings, properties, Optional.of(invocation), localRepositoryOverride,
                cancelled, metrics, completed);
    }

    static MavenContext open(
            Optional<Path> userSettings,
            Optional<Path> globalSettings,
            Properties userProperties,
            Optional<MavenInvocation> invocation,
            Optional<String> localRepositoryOverride,
            BooleanSupplier cancelled,
            AnalysisMetrics metrics,
            Consumer<TransferEvent> completed)
            throws IOException, PlexusContainerException, ComponentLookupException,
            SettingsBuildingException, MavenExecutionRequestPopulationException {
        Properties properties = new Properties();
        properties.putAll(userProperties);
        var container = newContainer();
        try {
            return new MavenContext(container, userSettings, globalSettings, properties, invocation,
                    localRepositoryOverride, cancelled, metrics, completed);
        } catch (Exception | Error failure) {
            container.dispose();
            throw failure;
        }
    }

    static DefaultPlexusContainer newContainer() throws PlexusContainerException {
        return new DefaultPlexusContainer(new DefaultContainerConfiguration()
                .setClassPathScanning("index")
                .setAutoWiring(true));
    }

    Settings settings() {
        return settings;
    }

    MavenExecutionRequest executionRequest() {
        return DefaultMavenExecutionRequest.copy(executionRequest);
    }

    RepositorySystemSession session() {
        return session;
    }

    <T> T lookup(Class<T> type) throws ComponentLookupException {
        return container.lookup(type);
    }

    List<ProjectBuildingResult> buildProjects(List<Path> poms) throws ProjectBuildingException {
        return buildProjects(poms, false);
    }

    List<ProjectBuildingResult> buildProjects(List<Path> poms, boolean recursive) throws ProjectBuildingException {
        var request = new DefaultProjectBuildingRequest(projectRequest);
        return projectBuilder.build(poms.stream().map(Path::toFile).toList(), recursive, request);
    }

    @Override
    public void close() {
        try {
            repositorySystem.shutdown();
        } finally {
            container.dispose();
        }
    }
}
