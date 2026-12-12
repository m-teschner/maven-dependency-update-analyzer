package de.mdua;

import de.mdua.app.ProjectAnalysisService;
import de.mdua.app.VersionDependencyCache;
import de.mdua.config.CentralVersionCache;
import de.mdua.config.ProjectFolderHistory;
import de.mdua.maven.MavenCentralVersions;
import de.mdua.maven.MavenProjectModels;
import de.mdua.maven.MavenVersionPlanner;
import de.mdua.security.OsvScanner;
import de.mdua.ui.ApplicationIcon;
import de.mdua.ui.BackgroundActivities;
import de.mdua.ui.BackgroundActivities.State;
import de.mdua.ui.MainController;
import de.mdua.ui.ProgramUpdates;
import de.mdua.ui.ReferencePaneController;
import de.mdua.ui.VersionPaneController;
import de.mdua.ui.VulnerabilityPaneController;
import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.ResourceBundle;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.fxml.FXMLLoader;
import javafx.scene.Scene;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;

public final class MainApplication extends Application {
    private MainController controller;
    private ProgramUpdates programUpdates;
    private final ExecutorService analysisExecutor = new ThreadPoolExecutor(
            1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1),
            Thread.ofPlatform().daemon().name("project-analysis").factory(),
            new ThreadPoolExecutor.DiscardOldestPolicy());
    private final ExecutorService versionExecutor = new ThreadPoolExecutor(
            1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1),
            Thread.ofPlatform().daemon().name("maven-central-versions").factory(),
            new ThreadPoolExecutor.DiscardOldestPolicy());
    private final ScheduledExecutorService dependencyExecutor = Executors.newScheduledThreadPool(
            VersionDependencyCache.MAX_CONCURRENT_RESOLUTIONS,
            Thread.ofPlatform().daemon().name("version-dependency-tree-", 1).factory());
    private final HttpClient centralHttp = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final ExecutorService vulnerabilityExecutor = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("osv-vulnerabilities").factory());
    private final ScheduledExecutorService osvRefreshExecutor = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("osv-refresh").factory());
    private final HttpClient osvHttp = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final ProjectFolderHistory projectHistory = new ProjectFolderHistory(
            Path.of(System.getProperty("user.home"), ".mdua", "project-folders.properties"));
    // Each pending write contains the entire history, so a newer write supersedes an older queued write.
    private final ExecutorService historyExecutor = new ThreadPoolExecutor(
            1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1),
            Thread.ofPlatform().name("project-folder-history").factory(),
            new ThreadPoolExecutor.DiscardOldestPolicy());
    private List<String> savedProjects;

    @Override
    public void init() {
        savedProjects = projectHistory.load();
    }

    @Override
    public void start(Stage stage) throws IOException {
        ResourceBundle messages = ResourceBundle.getBundle("de.mdua.messages", Locale.GERMAN);
        var activities = new BackgroundActivities(messages);
        FXMLLoader loader = new FXMLLoader(MainApplication.class.getResource("main-view.fxml"), messages);
        var models = MavenProjectModels.forCurrentUser();
        var analysis = new ProjectAnalysisService(models);
        var planner = new MavenVersionPlanner(models);
        var candidates = new VersionDependencyCache(planner, dependencyExecutor, dependencyExecutor, request -> {
            var module = request.module().startsWith(request.root())
                    ? request.root().relativize(request.module()) : request.module();
            var activity = activities.add("activities.candidate", request.artifact() + " · " + module);
            return state -> activity.update(switch (state) {
                case RUNNING -> State.RUNNING;
                case COMPLETE -> State.COMPLETE;
                case PARTIAL -> State.PARTIAL;
                case FAILED -> State.FAILED;
                case CANCELLED -> State.CANCELLED;
            });
        });
        var clock = Clock.systemDefaultZone();
        var versions = new CentralVersionCache(new MavenCentralVersions(centralHttp),
                Path.of(System.getProperty("user.home"), ".mdua", "central-versions"), clock);
        var main = new MainController(analysis, analysisExecutor, messages,
                versionExecutor, versions, savedProjects,
                folders -> historyExecutor.execute(() -> {
                    var activity = activities.add("activities.history", "");
                    activity.update(State.RUNNING);
                    try {
                        activity.update(projectHistory.save(folders) ? State.COMPLETE : State.FAILED);
                    } catch (RuntimeException exception) {
                        activity.update(State.FAILED);
                        throw exception;
                    }
                }), Optional.of(planner), activities);
        var lookup = new OsvScanner(osvHttp, Path.of(System.getProperty("user.home"), ".mdua", "osv-maven.zip"), clock);
        var vulnerabilities = new VulnerabilityPaneController(messages, vulnerabilityExecutor, lookup,
                getHostServices()::showDocument);
        loader.setController(main);
        loader.setControllerFactory(type -> {
            if (type == VersionPaneController.class) {
                return new VersionPaneController(messages, candidates);
            }
            if (type == ReferencePaneController.class) {
                return new ReferencePaneController(messages, candidates);
            }
            if (type == VulnerabilityPaneController.class) {
                return vulnerabilities;
            }
            throw new IllegalArgumentException(type.getName());
        });
        stage.setTitle(messages.getString("app.title"));
        ApplicationIcon.installOn(stage);
        stage.setMinWidth(840);
        stage.setMinHeight(460);
        VBox content = loader.load();
        programUpdates = new ProgramUpdates(stage, content, messages, getHostServices()::showDocument, activities);
        stage.setScene(new Scene(content, 1440, 820));
        if (programUpdates.installed()) {
            content.getChildren().addFirst(programUpdates.menu());
        }
        controller = main;
        stage.show();
        if (getParameters().getRaw().contains("--runtime-check")) {
            programUpdates.afterShow(Platform::exit);
            return;
        }
        programUpdates.afterShow(() -> osvRefreshExecutor.scheduleWithFixedDelay(new Runnable() {
            private LocalDate lastDate = LocalDate.now(clock);

            @Override
            public void run() {
                var today = LocalDate.now(clock);
                var activity = activities.add("activities.osv.refresh", "");
                activity.update(State.RUNNING);
                try {
                    var result = lookup.refreshStatus();
                    activity.update(result == OsvScanner.RefreshStatus.FAILED ? State.FAILED : State.COMPLETE,
                            messages.getString("activities.osv.refresh." + result));
                    if (result == OsvScanner.RefreshStatus.UPDATED || !today.equals(lastDate)) {
                        Platform.runLater(main::refreshVulnerabilities);
                    }
                    lastDate = today;
                } catch (InterruptedException exception) {
                    activity.update(State.CANCELLED);
                    Thread.currentThread().interrupt();
                } catch (RuntimeException exception) {
                    activity.update(State.FAILED);
                    throw exception;
                }
            }
        }, 0, 15, TimeUnit.MINUTES));
    }

    @Override
    public void stop() {
        osvRefreshExecutor.shutdownNow();
        if (programUpdates != null) {
            programUpdates.close();
        }
        if (controller != null) {
            controller.close();
        }
        analysisExecutor.shutdownNow();
        versionExecutor.shutdownNow();
        dependencyExecutor.shutdownNow();
        vulnerabilityExecutor.shutdownNow();
        historyExecutor.shutdown();
        centralHttp.shutdownNow();
        osvHttp.shutdownNow();
    }

    public static void main(String[] args) {
        launch(args);
    }
}
