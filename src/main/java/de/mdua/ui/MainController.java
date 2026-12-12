package de.mdua.ui;

import de.mdua.app.AnalysisSnapshot;
import de.mdua.app.AnalysisOptions;
import de.mdua.app.AnalysisRun;
import de.mdua.app.ProjectAnalysisService;
import de.mdua.app.SelectedDependencies;
import de.mdua.app.VersionEditWorkflow;
import de.mdua.security.VulnerabilityHighlights;
import de.mdua.security.VulnerabilityHighlights.Mark;
import de.mdua.domain.ArtifactKey;
import de.mdua.domain.ArtifactVersion;
import de.mdua.domain.AnalysisStatus;
import de.mdua.domain.DependencyDeclaration;
import de.mdua.domain.ProjectPom;
import de.mdua.domain.SourceLocation;
import de.mdua.graph.ReferenceGraph;
import de.mdua.graph.ResolutionAnalysis;
import de.mdua.versions.CentralVersionLookup;
import de.mdua.versions.ReleaseType;
import de.mdua.versions.VersionSelectionPolicy;
import java.io.File;
import java.io.IOException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.ResourceBundle;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.concurrent.Task;
import javafx.fxml.FXML;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.ProgressIndicator;
import javafx.scene.control.Tab;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.control.Tooltip;
import javafx.scene.control.TreeItem;
import javafx.scene.control.TreeTableCell;
import javafx.scene.control.TreeTableColumn;
import javafx.scene.control.TreeTableView;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.stage.DirectoryChooser;
import javafx.stage.FileChooser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class MainController {
    private static final Logger LOG = LoggerFactory.getLogger(MainController.class);

    private final ProjectAnalysisService analysis;
    private final Executor executor;
    private final Executor versionExecutor;
    private final CentralVersionLookup central;
    private final ResourceBundle messages;
    private final List<String> projectHistory;
    private final Consumer<List<String>> saveProjectHistory;
    private final Optional<VersionEditWorkflow> versionEdits;
    private final BackgroundActivities activities;
    private final Map<SelectionKey, ReadOnlyStringWrapper> updateStatuses = new HashMap<>();
    private final Map<CatalogKey, List<SelectionKey>> queuedCatalogs = new LinkedHashMap<>();
    private final Map<CatalogKey, CheckedCatalog> checkedCatalogs = new HashMap<>();
    private final VersionSelectionPolicy versionPolicy = new VersionSelectionPolicy();
    private Set<ReleaseType> releaseTypes;
    private Task<?> runningTask;
    private Task<CheckedCatalog> catalogTask;
    private BackgroundActivities.Activity catalogActivity;
    private int catalogTotal;
    private int catalogFailures;
    private AnalysisView currentView;
    private FilteredDependencies displayedDependencies;
    private boolean snapshotStale;
    private boolean rebuilding;
    private SelectionKey savedVersion;
    private VulnerabilityHighlights highlights = VulnerabilityHighlights.EMPTY;

    @FXML private ProjectFolderPicker projectPath;
    @FXML private Label projectLabel;
    @FXML private Button chooseButton;
    @FXML private Button scanButton;
    @FXML private Button cancelButton;
    @FXML private Label status;
    @FXML private Label snapshotNotice;
    @FXML private ProgressIndicator scanProgress;
    @FXML private TextField settingsPath;
    @FXML private Button chooseSettingsButton;
    @FXML private TextField localRepositoryPath;
    @FXML private Button chooseLocalRepositoryButton;
    @FXML private Label localRepositoryStatus;
    @FXML private TextField profiles;
    @FXML private CheckBox offline;
    @FXML private TextField search;
    @FXML private ComboBox<String> moduleFilter;
    @FXML private ComboBox<String> scopeFilter;
    @FXML private CheckBox groupArtifacts;
    @FXML private CheckBox showStable;
    @FXML private CheckBox showPreReleases;
    @FXML private CheckBox showSnapshots;
    @FXML private TreeTableView<DependencyRow> dependencies;
    @FXML private TreeTableColumn<DependencyRow, String> groupColumn;
    @FXML private TreeTableColumn<DependencyRow, String> artifactColumn;
    @FXML private TreeTableColumn<DependencyRow, String> versionColumn;
    @FXML private TreeTableColumn<DependencyRow, String> expressionColumn;
    @FXML private TreeTableColumn<DependencyRow, String> moduleColumn;
    @FXML private TreeTableColumn<DependencyRow, String> scopeColumn;
    @FXML private TreeTableColumn<DependencyRow, String> originColumn;
    @FXML private TreeTableColumn<DependencyRow, String> updateColumn;
    @FXML private ListView<String> projectList;
    @FXML private ListView<DiagnosticRow> diagnostics;
    @FXML private TextArea diagnosticDetail;
    @FXML private Tab activitiesTab;
    @FXML private TableView<BackgroundActivities.Activity> activitiesTable;
    @FXML private TableColumn<BackgroundActivities.Activity, String> activityTime;
    @FXML private TableColumn<BackgroundActivities.Activity, String> activityName;
    @FXML private TableColumn<BackgroundActivities.Activity, String> activityState;
    @FXML private TableColumn<BackgroundActivities.Activity, String> activityDetail;
    @FXML private VersionPaneController versionPaneController;
    @FXML private ReferencePaneController referencePaneController;
    @FXML private VulnerabilityPaneController vulnerabilityPaneController;

    public MainController(ProjectAnalysisService analysis, Executor executor, ResourceBundle messages,
            Executor versionExecutor, CentralVersionLookup central,
            List<String> projectHistory, Consumer<List<String>> saveProjectHistory) {
        this(analysis, executor, messages, versionExecutor, central, projectHistory, saveProjectHistory,
                Optional.empty());
    }

    public MainController(ProjectAnalysisService analysis, Executor executor, ResourceBundle messages,
            Executor versionExecutor, CentralVersionLookup central, List<String> projectHistory,
            Consumer<List<String>> saveProjectHistory, Optional<VersionEditWorkflow> versionEdits) {
        this(analysis, executor, messages, versionExecutor, central, projectHistory, saveProjectHistory, versionEdits,
                new BackgroundActivities(messages));
    }

    public MainController(ProjectAnalysisService analysis, Executor executor, ResourceBundle messages,
            Executor versionExecutor, CentralVersionLookup central, List<String> projectHistory,
            Consumer<List<String>> saveProjectHistory, Optional<VersionEditWorkflow> versionEdits,
            BackgroundActivities activities) {
        this.analysis = analysis;
        this.executor = executor;
        this.messages = messages;
        this.versionExecutor = versionExecutor;
        this.central = central;
        this.projectHistory = List.copyOf(projectHistory);
        this.saveProjectHistory = saveProjectHistory;
        this.versionEdits = versionEdits;
        this.activities = activities;
    }

    @FXML
    private void initialize() {
        activities.showIn(activitiesTab, activitiesTable, activityTime, activityName, activityState, activityDetail);
        projectLabel.setLabelFor(projectPath.getEditor());
        projectPath.configure(projectHistory, saveProjectHistory, messages.getString("project.history.remove"),
                this::clearProject);
        projectPath.addEventFilter(KeyEvent.KEY_PRESSED, event -> {
            if (event.getCode() == KeyCode.ENTER && !projectPath.isShowing()) {
                event.consume();
                startAnalysis();
            }
        });
        column(groupColumn, row -> row.declaration().groupId(), true);
        column(artifactColumn, row -> row.groupSize() == 0 ? row.declaration().artifactId()
                : format("filter.group", row.declaration().artifactId(), row.groupSize()), true);
        column(versionColumn, row -> row.declaration().effectiveVersion(), false);
        column(expressionColumn, row -> row.declaration().versionExpression().orElse(messages.getString("missing")), false);
        column(moduleColumn, DependencyRow::module, false);
        column(scopeColumn, row -> row.declaration().scope(), false);
        column(originColumn, DependencyRow::origin, false);
        updateColumn.setCellValueFactory(cell -> {
            var row = cell.getValue().getValue();
            return row.groupSize() == 0 ? updateLabel(row.key()).getReadOnlyProperty()
                    : new ReadOnlyStringWrapper("").getReadOnlyProperty();
        });
        dependencies.getSelectionModel().selectedItemProperty().addListener((property, before, selected) -> {
            if (!rebuilding) {
                selectDependency(selected == null ? null : selected.getValue());
            }
        });
        for (var detailColumn : List.of(expressionColumn, moduleColumn, originColumn)) {
            detailColumn.setCellFactory(column -> new TreeTableCell<>() {
                @Override
                protected void updateItem(String item, boolean empty) {
                    super.updateItem(item, empty);
                    setText(empty ? null : item);
                    setTooltip(empty || item == null ? null : new Tooltip(item));
                }
            });
        }
        dependencies.setColumnResizePolicy(TreeTableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
        VulnerabilityRowStyle.install(dependencies, this::dependencyHighlight);
        vulnerabilityPaneController.setActivities(activities);
        var alternativeChecks = activities.tracking(vulnerabilityPaneController.executor(), "activities.osv.alternative");
        versionPaneController.setVulnerabilityLookup(vulnerabilityPaneController.lookup(), alternativeChecks);
        referencePaneController.setVulnerabilityLookup(vulnerabilityPaneController.lookup(), alternativeChecks);
        versionPaneController.setVersionSelectionListener(referencePaneController::selectAlternative);
        vulnerabilityPaneController.setHighlightsListener(this::applyHighlights);
        dependencies.setRoot(new TreeItem<>());
        search.textProperty().addListener((property, before, value) -> applyFilters());
        for (var releaseFilter : List.of(showStable, showPreReleases, showSnapshots)) {
            releaseFilter.selectedProperty().addListener((property, before, selected) -> applyReleaseFilters());
        }
        applyReleaseFilters();
        resetFilters(List.of());
        for (TextField field : List.of(settingsPath, localRepositoryPath, profiles)) {
            field.textProperty().addListener((property, before, value) -> invalidateContext());
        }
        offline.selectedProperty().addListener((property, before, value) -> invalidateContext());
        diagnostics.getSelectionModel().selectedItemProperty().addListener((property, before, selected) ->
                diagnosticDetail.setText(selected == null ? "" : selected.detail()));
    }

    @FXML
    private void chooseDirectory() {
        DirectoryChooser chooser = new DirectoryChooser();
        chooser.setTitle(messages.getString("choose.title"));
        File selected = chooser.showDialog(projectPath.getScene().getWindow());
        if (selected != null) {
            projectPath.setValue(selected.getAbsolutePath());
            projectPath.getEditor().setText(selected.getAbsolutePath());
        }
    }

    @FXML
    private void chooseSettings() {
        var chooser = new FileChooser();
        chooser.setTitle(messages.getString("settings.choose.title"));
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter(messages.getString("settings.xml"), "*.xml"));
        var selected = chooser.showOpenDialog(projectPath.getScene().getWindow());
        if (selected != null) {
            settingsPath.setText(selected.getAbsolutePath());
        }
    }

    @FXML
    private void chooseLocalRepository() {
        var chooser = new DirectoryChooser();
        chooser.setTitle(messages.getString("settings.repository.choose"));
        File selected = chooser.showDialog(localRepositoryPath.getScene().getWindow());
        if (selected != null) {
            localRepositoryPath.setText(selected.getAbsolutePath());
        }
    }

    @FXML
    private void startAnalysis() {
        if (runningTask != null) {
            return;
        }
        String entered = projectPath.getEditor().getText();
        if (entered.isBlank()) {
            status.setText(messages.getString("scan.invalidPath"));
            return;
        }
        final Path directory;
        final AnalysisOptions options;
        try {
            directory = Path.of(entered.strip());
            options = options();
        } catch (InvalidPathException exception) {
            status.setText(messages.getString("scan.invalidContext"));
            return;
        }

        invalidateContext();
        Task<AnalysisView> task = new Task<>() {
            @Override
            protected AnalysisView call() {
                var run = new AnalysisRun(options, this::isCancelled, progress ->
                        updateMessage(format("scan.progress." + progress.stage(), progress.processed())));
                return toView(analysis.analyze(directory, run));
            }
        };
        runningTask = task;
        setRunning(true);
        status.setText(withSaveStatus(messages.getString("scan.running")));
        task.messageProperty().addListener((property, before, message) -> {
            if (runningTask == task && !message.isBlank()) {
                status.setText(withSaveStatus(message));
            }
        });
        task.setOnSucceeded(event -> {
            if (runningTask == task) {
                var result = task.getValue();
                if (result.analysisStatus() == AnalysisStatus.COMPLETE
                        || result.analysisStatus() == AnalysisStatus.PARTIAL) {
                    projectPath.remember(result.root());
                }
                publish(result);
                savedVersion = null;
                finish(task);
            }
        });
        task.setOnFailed(event -> {
            if (runningTask == task) {
                LOG.error("Project analysis failed ({})", task.getException().getClass().getName());
                status.setText(withSaveStatus(messages.getString("scan.failed")));
                savedVersion = null;
                finish(task);
            }
        });
        task.setOnCancelled(event -> {
            if (runningTask == task) {
                status.setText(withSaveStatus(messages.getString("analysis.CANCELLED")));
                savedVersion = null;
                finish(task);
            }
        });
        activities.track(task, "activities.analysis", messages.getString("scan.running"),
                result -> BackgroundActivities.State.valueOf(result.analysisStatus().name()));
        executor.execute(task);
    }

    @FXML
    private void cancelAnalysis() {
        if (runningTask != null) {
            runningTask.cancel(true);
        } else {
            cancelCatalogChecks();
            refreshUpdateLabels();
            showVersions(selectedRow());
        }
    }

    public void refreshVulnerabilities() {
        vulnerabilityPaneController.refresh();
        versionPaneController.refreshVulnerabilities();
        referencePaneController.refreshVulnerabilities();
    }

    public void close() {
        var task = runningTask;
        runningTask = null;
        if (task != null) {
            task.cancel(true);
        }
        cancelCatalogChecks();
        versionPaneController.clear();
        referencePaneController.clear();
        versionPaneController.invalidateDependencyCache();
        vulnerabilityPaneController.clear();
    }

    private void finish(Task<?> task) {
        if (runningTask != task) {
            return;
        }
        runningTask = null;
        setRunning(false);
    }

    private void setRunning(boolean running) {
        projectPath.setDisable(running);
        chooseButton.setDisable(running);
        scanButton.setDisable(running);
        settingsPath.setDisable(running);
        chooseSettingsButton.setDisable(running);
        localRepositoryPath.setDisable(running);
        chooseLocalRepositoryButton.setDisable(running);
        profiles.setDisable(running);
        offline.setDisable(running);
        cancelButton.setDisable(!running && catalogTask == null);
        scanProgress.setVisible(running);
        scanProgress.setManaged(running);
        updateVersionEditAction(selectedRow());
    }

    private AnalysisOptions options() {
        Optional<Path> settings = settingsPath.getText().isBlank() ? Optional.empty()
                : Optional.of(Path.of(settingsPath.getText().strip()).toAbsolutePath().normalize());
        Optional<Path> repository = localRepositoryPath.getText().isBlank() ? Optional.empty()
                : Optional.of(Path.of(localRepositoryPath.getText().strip()));
        var selectedProfiles = new LinkedHashMap<String, Boolean>();
        for (String token : profiles.getText().split("[,\\s]+")) {
            if (!token.isBlank()) {
                char first = token.charAt(0);
                boolean inactive = first == '!' || first == '-';
                String name = inactive || first == '+' ? token.substring(1) : token;
                if (!name.isEmpty()) {
                    selectedProfiles.put(name, !inactive);
                }
            }
        }
        var active = selectedProfiles.entrySet().stream().filter(Map.Entry::getValue).map(Map.Entry::getKey).toList();
        var inactive = selectedProfiles.entrySet().stream().filter(entry -> !entry.getValue()).map(Map.Entry::getKey).toList();
        return new AnalysisOptions(settings, active, inactive, offline.isSelected(), true, repository);
    }

    private void clearProject() {
        currentView = null;
        displayedDependencies = null;
        updateStatuses.clear();
        dependencies.setRoot(new TreeItem<>());
        resetFilters(List.of());
        projectList.getItems().clear();
        diagnostics.getItems().clear();
        status.setText(messages.getString("scan.ready"));
        invalidateContext();
    }

    private void invalidateContext() {
        snapshotStale = currentView != null;
        versionPaneController.invalidateDependencyCache();
        cancelCatalogChecks();
        checkedCatalogs.clear();
        refreshUpdateLabels();
        snapshotNotice.setVisible(snapshotStale);
        snapshotNotice.setManaged(snapshotStale);
        localRepositoryStatus.setText(messages.getString("settings.repository.pending"));
        versionPaneController.setCurrentDependencies(Set.of());
        showVersions(selectedRow());
        referencePaneController.clear();
        vulnerabilityPaneController.clear();
    }

    private void publish(AnalysisView result) {
        var oldSelection = dependencies.getSelectionModel().getSelectedItem();
        var previousKey = oldSelection != null && oldSelection.getValue().groupSize() == 0
                ? Optional.of(oldSelection.getValue().key()) : Optional.<SelectionKey>empty();
        versionPaneController.clear();
        referencePaneController.clear();
        rebuilding = true;
        try {
            dependencies.getSelectionModel().clearSelection();
            updateStatuses.clear();
            currentView = result;
            displayedDependencies = null;
            snapshotStale = false;
            snapshotNotice.setVisible(false);
            snapshotNotice.setManaged(false);
            resetFilters(result.dependencies());
        } finally {
            rebuilding = false;
        }
        result.dependencies().stream().map(DependencyRow::key).distinct().forEach(key ->
                queuedCatalogs.computeIfAbsent(key.catalog(), unused -> new ArrayList<>()).add(key));
        refreshUpdateLabels();
        applyFilters();
        Optional.ofNullable(savedVersion).or(() -> previousKey).ifPresent(this::restoreSelection);
        projectList.getItems().setAll(result.projects());
        diagnostics.getItems().setAll(result.issues());
        localRepositoryStatus.setText(result.localRepositoryStatus());
        status.setText(withSaveStatus(result.status()));
        vulnerabilityPaneController.show(result.root(), result.analysisStatus(),
                result.selectedDependencies());
        checkNextCatalog();
    }

    private DependencyRow selectedRow() {
        var item = dependencies.getSelectionModel().getSelectedItem();
        return item == null ? null : item.getValue();
    }

    private void checkNextCatalog() {
        if (queuedCatalogs.isEmpty()) {
            cancelButton.setDisable(runningTask == null);
            return;
        }
        var selected = selectedRow();
        var preferred = selected == null ? null : selected.key().catalog();
        var key = queuedCatalogs.containsKey(preferred) ? preferred : queuedCatalogs.keySet().iterator().next();
        var rows = List.copyOf(queuedCatalogs.get(key));
        boolean offlineMode = currentView.offline();
        if (catalogActivity == null) {
            catalogTotal = queuedCatalogs.size();
            catalogFailures = 0;
            catalogActivity = activities.add(offlineMode ? "activities.catalog.offline" : "activities.catalog",
                    catalogProgress());
        }
        Task<CheckedCatalog> task = new Task<>() {
            @Override
            protected CheckedCatalog call() throws InterruptedException {
                if (offlineMode) {
                    return new CheckedCatalog(central.loadCached(rows.getFirst().artifact()), Map.of());
                }
                var result = central.load(rows.getFirst().artifact());
                var updates = rows.stream().collect(Collectors.toUnmodifiableMap(Function.identity(),
                        row -> versionPolicy.centralUpdates(row.version(), result)));
                return new CheckedCatalog(result, updates);
            }
        };
        catalogTask = task;
        task.runningProperty().addListener((property, previous, running) -> {
            if (running && catalogTask == task) {
                catalogActivity.update(BackgroundActivities.State.RUNNING, catalogProgress());
            }
        });
        cancelButton.setDisable(false);
        task.setOnSucceeded(event -> finishCatalog(task, key, task.getValue()));
        task.setOnFailed(event -> {
            LOG.error("Maven Central lookup failed ({})", task.getException().getClass().getName());
            var failure = new CentralVersionLookup.Result(CentralVersionLookup.Status.UNAVAILABLE, Set.of());
            finishCatalog(task, key, new CheckedCatalog(failure, Map.of()));
        });
        versionExecutor.execute(task);
    }

    private void finishCatalog(Task<CheckedCatalog> task, CatalogKey key, CheckedCatalog result) {
        if (catalogTask != task) {
            return;
        }
        catalogTask = null;
        var rows = queuedCatalogs.remove(key);
        switch (result.result().status()) {
            case UNAVAILABLE, INVALID_METADATA, UNSUPPORTED_COORDINATES, OFFLINE -> catalogFailures++;
            default -> { }
        }
        if (queuedCatalogs.isEmpty()) {
            var outcome = catalogFailures == 0 ? BackgroundActivities.State.COMPLETE
                    : catalogFailures == catalogTotal ? BackgroundActivities.State.FAILED
                    : BackgroundActivities.State.PARTIAL;
            catalogActivity.update(outcome, catalogProgress());
            catalogActivity = null;
        } else {
            catalogActivity.update(BackgroundActivities.State.RUNNING, catalogProgress());
        }
        checkedCatalogs.put(key, result);
        rows.forEach(this::refreshUpdateLabel);
        var selected = selectedRow();
        if (selected != null && selected.key().catalog().equals(key)) {
            showVersions(selected);
        }
        checkNextCatalog();
    }

    private void cancelCatalogChecks() {
        if (catalogTask != null) {
            catalogTask.cancel(true);
            catalogTask = null;
        }
        if (catalogActivity != null) {
            catalogActivity.update(BackgroundActivities.State.CANCELLED, catalogProgress());
            catalogActivity = null;
        }
        queuedCatalogs.clear();
        cancelButton.setDisable(runningTask == null);
    }

    private String catalogProgress() {
        return format("activities.catalog.progress", catalogTotal - queuedCatalogs.size(), catalogTotal,
                catalogFailures);
    }

    private void restoreSelection(SelectionKey key) {
        for (var entry : dependencies.getRoot().getChildren()) {
            if (entry.getValue().groupSize() == 0 && entry.getValue().key().equals(key)) {
                dependencies.getSelectionModel().select(entry);
                return;
            }
            for (var child : entry.getChildren()) {
                if (child.getValue().key().equals(key)) {
                    entry.setExpanded(true);
                    dependencies.getSelectionModel().select(child);
                    return;
                }
            }
        }
    }

    private void selectDependency(DependencyRow selected) {
        if (selected == null || selected.groupSize() != 0 || currentView == null || snapshotStale) {
            versionPaneController.setCurrentDependencies(Set.of());
            referencePaneController.clear();
        } else {
            var artifact = new ArtifactVersion(selected.declaration().artifactKey(),
                    selected.declaration().effectiveVersion());
            var branch = currentView.references()
                    .map(graph -> currentView.resolution().branch(graph, selected.pom(), artifact)).orElse(null);
            versionPaneController.setCurrentDependencies(branch == null ? Set.of() : branch.artifacts());
            referencePaneController.show(currentView.references(), currentView.analysisStatus(), currentView.root(),
                    selected.pom(), artifact, currentView.resolution(), branch, options());
        }
        showVersions(selected);
    }

    private void showVersions(DependencyRow row) {
        if (row == null || row.groupSize() != 0 || currentView == null) {
            versionPaneController.clear();
        } else if (snapshotStale) {
            versionPaneController.showCurrent(row.pom(), row.declaration(), "pending");
        } else {
            var key = row.key().catalog();
            var checked = checkedCatalogs.get(key);
            if (checked != null) {
                versionPaneController.showResult(currentView.root(), row.pom(), row.declaration(), checked.result(), options());
            } else {
                versionPaneController.showCurrent(row.pom(), row.declaration(), catalogState(key));
            }
        }
        updateVersionEditAction(row);
    }

    private void updateVersionEditAction(DependencyRow row) {
        boolean available = versionEdits.isPresent() && row != null && row.groupSize() == 0 && currentView != null
                && !snapshotStale && runningTask == null;
        versionPaneController.setEditAction(available ? target -> editVersion(row, target) : null);
    }

    private void editVersion(DependencyRow row, String target) {
        var root = currentView.root();
        try {
            var dialog = new VersionEditDialog(versionEdits.orElseThrow(), executor, messages,
                    vulnerabilityPaneController.lookup(), activities.tracking(vulnerabilityPaneController.executor(),
                            "activities.osv.preview"), activities,
                    projectPath.getScene().getWindow(), root, row.pom(), row.declaration().artifactKey(),
                    row.declaration().effectiveVersion(), target, options(), plan -> {
                        savedVersion = new SelectionKey(row.pom(), plan.library(), plan.targetVersion());
                        startAnalysis();
                    });
            dialog.show();
        } catch (IOException | InvalidPathException exception) {
            LOG.error("Version edit dialog failed ({})", exception.getClass().getName());
            status.setText(messages.getString("version.edit.open.failed"));
        }
    }

    private String withSaveStatus(String message) {
        return savedVersion == null ? message : format("version.edit.saved", message);
    }

    private void applyHighlights(VulnerabilityHighlights result) {
        if (highlights != result) {
            highlights = result;
            dependencies.refresh();
            versionPaneController.setHighlights(result);
            referencePaneController.setHighlights(result);
        }
    }

    private Mark dependencyHighlight(TreeItem<DependencyRow> item) {
        if (item.getValue().groupSize() != 0) {
            return item.getChildren().stream().map(child -> dependencyHighlight(child.getValue()))
                    .max(Comparator.naturalOrder()).orElse(Mark.NONE);
        }
        return dependencyHighlight(item.getValue());
    }

    private Mark dependencyHighlight(DependencyRow row) {
        var declaration = row.declaration();
        return highlights.root(row.pom(), new ArtifactVersion(declaration.artifactKey(),
                declaration.effectiveVersion()));
    }

    private void applyReleaseFilters() {
        var selected = EnumSet.noneOf(ReleaseType.class);
        if (showStable.isSelected()) {
            selected.add(ReleaseType.STABLE);
        }
        if (showPreReleases.isSelected()) {
            selected.add(ReleaseType.PRE_RELEASE);
        }
        if (showSnapshots.isSelected()) {
            selected.add(ReleaseType.SNAPSHOT);
        }
        releaseTypes = selected;
        refreshUpdateLabels();
        versionPaneController.setReleaseTypes(selected);
    }

    private void refreshUpdateLabels() {
        if (currentView == null) {
            return;
        }
        for (var row : currentView.dependencies()) {
            refreshUpdateLabel(row.key());
        }
    }

    private void refreshUpdateLabel(SelectionKey row) {
        var checked = checkedCatalogs.get(row.catalog());
        String state;
        if (checked != null && !currentView.offline()) {
            var update = checked.updates().get(row);
            state = update == null ? "UNDETERMINED" : update.status(releaseTypes).name();
        } else {
            state = catalogState(row.catalog());
        }
        updateLabel(row).set(messages.getString("update." + state));
    }

    private String catalogState(CatalogKey key) {
        if (!snapshotStale && currentView.offline()) {
            return "offline";
        }
        return queuedCatalogs.containsKey(key) ? "loading" : "notChecked";
    }

    private void resetFilters(List<DependencyRow> rows) {
        String allModules = messages.getString("filter.allModules");
        String allScopes = messages.getString("filter.allScopes");
        setFilterOptions(moduleFilter, allModules, rows.stream().map(DependencyRow::module).distinct().sorted().toList());
        setFilterOptions(scopeFilter, allScopes, rows.stream().map(row -> row.declaration().scope()).distinct().sorted().toList());
    }

    private static void setFilterOptions(ComboBox<String> combo, String all, List<String> values) {
        String previous = combo.getValue();
        combo.getItems().setAll(Stream.concat(Stream.of(all), values.stream()).toList());
        combo.setValue(combo.getItems().contains(previous) ? previous : all);
    }

    @FXML
    private void applyFilters() {
        if (currentView == null || rebuilding) {
            return;
        }
        String query = search.getText().strip().toLowerCase(Locale.ROOT);
        var rows = currentView.dependencies().stream()
                .filter(row -> matchesFilter(moduleFilter, row.module()))
                .filter(row -> matchesFilter(scopeFilter, row.declaration().scope()))
                .filter(row -> row.searchText().contains(query)).toList();
        var filtered = new FilteredDependencies(rows, groupArtifacts.isSelected());
        if (filtered.equals(displayedDependencies)) {
            return;
        }
        var selected = selectedRow();
        rebuilding = true;
        try {
            var root = new TreeItem<DependencyRow>();
            root.setExpanded(true);
            TreeItem<DependencyRow> restore = null;
            if (filtered.grouped()) {
                var groups = rows.stream().collect(Collectors.groupingBy(row -> row.declaration().artifactKey(),
                        LinkedHashMap::new, Collectors.toList()));
                for (var group : groups.values()) {
                    var header = new TreeItem<>(group.getFirst().asGroup(group.size()));
                    root.getChildren().add(header);
                    for (var row : group) {
                        var item = new TreeItem<>(row);
                        header.getChildren().add(item);
                        if (row.equals(selected)) {
                            header.setExpanded(true);
                            restore = item;
                        }
                    }
                }
            } else {
                for (var row : rows) {
                    var item = new TreeItem<>(row);
                    root.getChildren().add(item);
                    if (row.equals(selected)) {
                        restore = item;
                    }
                }
            }
            dependencies.setRoot(root);
            dependencies.getSelectionModel().clearSelection();
            if (restore == null) {
                selectDependency(null);
            } else {
                dependencies.getSelectionModel().select(restore);
            }
            displayedDependencies = filtered;
        } finally {
            rebuilding = false;
        }
    }

    private static boolean matchesFilter(ComboBox<String> filter, String value) {
        return filter.getSelectionModel().getSelectedIndex() <= 0 || value.equals(filter.getValue());
    }

    private AnalysisView toView(AnalysisSnapshot snapshot) {
        Path root = snapshot.root();
        var rows = snapshot.projects().stream()
                .flatMap(project -> project.dependencies().stream().map(dependency -> DependencyRow.leaf(
                        dependency, project.path(), displayPath(root, project.path()), origin(root, project, dependency))))
                .toList();
        var declared = snapshot.projects().stream().flatMap(project -> project.declaredModules().stream())
                .collect(Collectors.toUnmodifiableSet());
        var projects = snapshot.projects().stream()
                .map(project -> format("project.entry", displayPath(root, project.path()),
                        project.coordinates().orElse(messages.getString("missing")),
                        messages.getString("model." + project.status()))
                        + (declared.contains(project.path()) ? messages.getString("project.declared") : ""))
                .toList();
        var modelIssues = snapshot.issues().stream()
                .map(issue -> {
                    String line = issue.line().isPresent() ? ":" + issue.line().getAsInt() : "";
                    String message = messages.getString("issue." + issue.code());
                    return new DiagnosticRow(format("issue.entry", displayPath(root, issue.path()) + line, message),
                            format("diagnostics.detail", issue.code(), issue.path() + line, message));
                });
        var referenceIssues = snapshot.references().stream().flatMap(graph -> graph.issues().stream())
                .map(issue -> {
                    var key = issue.key();
                    String coordinate = key.groupId() + ":" + key.artifactId()
                            + issue.version().map(version -> ":" + version).orElse("");
                    String message = format("reference.issue." + issue.code(), issue.pending());
                    String location = issue.pom().map(path -> " · " + displayPath(root, path)).orElse("");
                    String fullLocation = issue.pom().map(path -> coordinate + "\n" + path).orElse(coordinate);
                    return new DiagnosticRow(format("issue.entry", coordinate + location, message),
                            format("diagnostics.detail", issue.code(), fullLocation, message));
                });
        var issues = Stream.concat(modelIssues, referenceIssues).toList();
        String summary = format("scan.summary", messages.getString("analysis." + snapshot.status()),
                projects.size(), rows.size(), issues.size());
        if (snapshot.referencesCachedAt().isPresent()) {
            var formatter = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM)
                    .withLocale(messages.getLocale()).withZone(ZoneId.systemDefault());
            summary += " · " + format("scan.referencesCached", formatter.format(snapshot.referencesCachedAt().orElseThrow()));
        }
        String repositoryStatus = snapshot.localRepositories().isEmpty()
                ? messages.getString("settings.repository.unavailable")
                : format("settings.repository.used", snapshot.localRepositories().stream()
                        .sorted().map(Path::toString).collect(Collectors.joining("\n")));
        return new AnalysisView(rows, projects, issues, summary, repositoryStatus, root, snapshot.status(),
                snapshot.references(), snapshot.resolution(), snapshot.offline(), snapshot.selectedDependencies());
    }

    private String origin(Path root, ProjectPom project, DependencyDeclaration dependency) {
        String source = dependency.declarationSource()
                .map(location -> format(
                        location.path().equals(project.path()) ? "origin.direct" : "origin.inherited",
                        displaySource(root, location)))
                .orElse(messages.getString("origin.unknown"));
        String profile = dependency.profile().map(name -> format("origin.profile", name)).orElse("");
        String version = dependency.versionSource().filter(location ->
                        dependency.managed() || dependency.declarationSource()
                                .map(declaration -> !declaration.path().equals(location.path())).orElse(true))
                .map(location -> format(dependency.managed() ? "origin.managed" : "origin.version",
                        displaySource(root, location)))
                .orElse("");
        return source + profile + version;
    }

    private String format(String key, Object... args) {
        return new MessageFormat(messages.getString(key), messages.getLocale()).format(args);
    }

    private static String displaySource(Path root, SourceLocation source) {
        return displayPath(root, source.path()) + ":" + source.line();
    }

    private static String displayPath(Path root, Path path) {
        if (path.equals(root)) {
            return root.toString();
        }
        return path.startsWith(root) ? root.relativize(path).toString() : path.toString();
    }

    private static void column(TreeTableColumn<DependencyRow, String> column, Function<DependencyRow, String> value,
                               boolean showGroup) {
        column.setCellValueFactory(cell -> {
            var row = cell.getValue().getValue();
            return new ReadOnlyStringWrapper(row.groupSize() == 0 || showGroup ? value.apply(row) : "");
        });
    }

    private ReadOnlyStringWrapper updateLabel(SelectionKey key) {
        return updateStatuses.computeIfAbsent(key,
                unused -> new ReadOnlyStringWrapper(messages.getString("update.notChecked")));
    }

    private record DependencyRow(
            DependencyDeclaration declaration, Path pom, String module, String origin,
            int groupSize, String searchText) {
        SelectionKey key() {
            return new SelectionKey(pom, declaration.artifactKey(), declaration.effectiveVersion());
        }

        DependencyRow asGroup(int size) {
            return new DependencyRow(declaration, pom, module, origin, size, searchText);
        }

        static DependencyRow leaf(DependencyDeclaration declaration, Path pom, String module, String origin) {
            String searchable = String.join(" ", declaration.groupId(), declaration.artifactId(), declaration.type(),
                    declaration.classifier().orElse(""), declaration.effectiveVersion(),
                    declaration.versionExpression().orElse(""), declaration.scope(), module, origin)
                    .toLowerCase(Locale.ROOT);
            return new DependencyRow(declaration, pom, module, origin, 0, searchable);
        }
    }

    private record SelectionKey(Path pom, ArtifactKey artifact, String version) {
        CatalogKey catalog() {
            return new CatalogKey(artifact.groupId(), artifact.artifactId());
        }
    }

    private record CatalogKey(String groupId, String artifactId) {
    }

    private record CheckedCatalog(CentralVersionLookup.Result result,
                                  Map<SelectionKey, VersionSelectionPolicy.UpdateAvailability> updates) {
    }

    private record DiagnosticRow(String summary, String detail) {
        @Override
        public String toString() {
            return summary;
        }
    }

    private record FilteredDependencies(List<DependencyRow> rows, boolean grouped) {
    }

    private record AnalysisView(
            List<DependencyRow> dependencies, List<String> projects, List<DiagnosticRow> issues, String status,
            String localRepositoryStatus, Path root, AnalysisStatus analysisStatus, Optional<ReferenceGraph> references,
            ResolutionAnalysis resolution, boolean offline,
            Map<SelectedDependencies.Coordinate, List<SelectedDependencies.Use>> selectedDependencies) {
    }
}
