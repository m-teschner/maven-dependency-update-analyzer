package de.mdua.ui;

import de.mdua.app.AnalysisOptions;
import de.mdua.app.SelectedDependencies.Coordinate;
import de.mdua.app.VersionDependencyCache;
import de.mdua.app.VersionDependencyCache.Subscription;
import de.mdua.app.VersionDependencyLookup.Request;
import de.mdua.domain.ArtifactKey;
import de.mdua.domain.ArtifactVersion;
import de.mdua.domain.DependencyDeclaration;
import de.mdua.security.OsvScanner.Check;
import de.mdua.security.OsvScanner.State;
import de.mdua.security.VulnerabilityHighlights;
import de.mdua.security.VulnerabilityHighlights.Mark;
import de.mdua.security.VulnerabilityLookup;
import de.mdua.versions.CentralVersionLookup;
import de.mdua.versions.ReleaseType;
import de.mdua.versions.VersionSelectionPolicy;
import java.nio.file.Path;
import java.text.MessageFormat;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.ResourceBundle;
import java.util.Set;
import java.util.StringJoiner;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import javafx.application.Platform;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.concurrent.Task;
import javafx.fxml.FXML;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;

public final class VersionPaneController {
    private final ResourceBundle messages;
    private final VersionSelectionPolicy policy = new VersionSelectionPolicy();
    private final Optional<VersionDependencyCache> dependencyLookup;
    private Set<ReleaseType> releaseTypes = EnumSet.allOf(ReleaseType.class);
    private VersionSelectionPolicy.Selection selection;
    private VulnerabilityHighlights highlights = VulnerabilityHighlights.EMPTY;
    private Set<ArtifactVersion> currentDependencies = Set.of();
    private boolean currentTransitiveCve;
    private final Map<Coordinate, Cve> vulnerabilityChecks = new HashMap<>();
    private Set<Coordinate> directCoordinates = Set.of();
    private VulnerabilityLookup vulnerabilityLookup;
    private Executor vulnerabilityExecutor;
    private Task<Map<Coordinate, Check>> vulnerabilityTask;
    private final Map<String, Subscription> transitiveTasks = new HashMap<>();
    private final Map<String, Candidate> candidates = new HashMap<>();
    private List<String> visibleAlternatives = List.of();
    private Context context;
    private ArtifactKey selectedKey;
    private Path selectedModule;
    private Consumer<String> editAction;
    private Consumer<Optional<String>> versionSelectionListener = ignored -> { };
    private boolean replacingRows;

    @FXML private Label selectedArtifact;
    @FXML private Label catalogStatus;
    @FXML private Label catalogCveStatus;
    @FXML private Button editVersion;
    @FXML private TableView<VersionSelectionPolicy.Row> versions;
    @FXML private TableColumn<VersionSelectionPolicy.Row, String> catalogVersionColumn;
    @FXML private TableColumn<VersionSelectionPolicy.Row, String> relationColumn;
    @FXML private TableColumn<VersionSelectionPolicy.Row, String> releaseColumn;

    public VersionPaneController(ResourceBundle messages) {
        this(messages, null);
    }

    public VersionPaneController(ResourceBundle messages, VersionDependencyCache lookup) {
        this.messages = messages;
        dependencyLookup = Optional.ofNullable(lookup);
    }

    @FXML
    private void initialize() {
        column(catalogVersionColumn, row -> row.version().version());
        column(relationColumn, row -> messages.getString("catalog.relation." + row.relation()));
        column(releaseColumn, row -> messages.getString("catalog.release." + row.version().releaseType()));
        versions.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
        catalogCveStatus.visibleProperty().bind(catalogCveStatus.textProperty().isNotEmpty());
        catalogCveStatus.managedProperty().bind(catalogCveStatus.visibleProperty());
        VulnerabilityRowStyle.install(versions, this::highlight);
        versions.getSelectionModel().selectedItemProperty().addListener((property, before, selected) ->
                notifyVersionSelection());
    }

    void setVersionSelectionListener(Consumer<Optional<String>> listener) {
        versionSelectionListener = listener;
    }

    private void notifyVersionSelection() {
        if (!replacingRows && selection != null) {
            String current = selection.current().version().version();
            versionSelectionListener.accept(Optional.ofNullable(versions.getSelectionModel().getSelectedItem())
                    .map(row -> row.version().version()).filter(version -> !version.equals(current)));
        }
    }

    void setVulnerabilityLookup(VulnerabilityLookup lookup, Executor executor) {
        vulnerabilityLookup = lookup;
        vulnerabilityExecutor = executor;
    }

    private Mark highlight(VersionSelectionPolicy.Row row) {
        if (selectedKey == null) {
            return Mark.NONE;
        }
        var artifact = new ArtifactVersion(selectedKey, row.version().version());
        var direct = vulnerabilityChecks.get(Coordinate.from(artifact));
        if (direct == null ? highlights.affects(artifact) : direct.hasCve()) {
            return Mark.DIRECT;
        }
        var candidate = candidates.get(artifact.version());
        boolean affected = candidate != null && candidate.coordinates().stream().map(vulnerabilityChecks::get)
                .anyMatch(check -> check != null && check.hasCve());
        return (row.equals(selection.current()) && currentTransitiveCve) || affected ? Mark.TRANSITIVE : Mark.NONE;
    }

    void showResult(Path root, Path module, DependencyDeclaration dependency, CentralVersionLookup.Result result,
            AnalysisOptions options) {
        String status = messages.getString("catalog.central." + result.status().name());
        if (result.retrievedAt().isPresent()) {
            var formatter = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM)
                    .withLocale(messages.getLocale()).withZone(ZoneId.systemDefault());
            status += " · " + format("catalog.central.retrievedAt", formatter.format(result.retrievedAt().orElseThrow()));
        }
        show(module, dependency, result.versions(), status, new Context(root, options));
    }

    void showCurrent(Path module, DependencyDeclaration dependency, String status) {
        show(module, dependency, Set.of(), messages.getString("catalog.central." + status), null);
    }

    private void show(Path module, DependencyDeclaration dependency, Set<String> available, String status,
            Context nextContext) {
        var key = dependency.artifactKey();
        boolean changed = !key.equals(selectedKey) || !Objects.equals(module, selectedModule) || selection == null
                || !dependency.effectiveVersion().equals(selection.current().version().version());
        if (changed || !Objects.equals(context, nextContext)) {
            resetChecks();
        }
        context = nextContext;
        selectedKey = key;
        selectedModule = module;
        selectedArtifact.setText(new MessageFormat(messages.getString("catalog.artifact"), messages.getLocale())
                .format(new Object[]{dependency.groupId(), dependency.artifactId(), dependency.effectiveVersion()}));
        selection = policy.observed(dependency.effectiveVersion(), available);
        catalogStatus.setText(status);
        applyFilters(!changed);
        if (changed) {
            versions.refresh();
        }
    }

    void clear() {
        resetChecks();
        context = null;
        currentDependencies = Set.of();
        currentTransitiveCve = false;
        selection = null;
        selectedKey = null;
        selectedModule = null;
        versions.getItems().clear();
        selectedArtifact.setText(messages.getString("catalog.select"));
        catalogStatus.setText("");
        setEditAction(null);
    }

    void setEditAction(Consumer<String> action) {
        editAction = action;
        editVersion.setDisable(action == null);
    }

    @FXML
    private void editVersion() {
        if (editAction != null && selection != null) {
            var row = versions.getSelectionModel().getSelectedItem();
            editAction.accept((row == null ? selection.current() : row).version().version());
        }
    }

    void setHighlights(VulnerabilityHighlights highlights) {
        this.highlights = highlights;
        currentTransitiveCve = currentDependencies.stream().anyMatch(highlights::affects);
        versions.refresh();
    }

    void setCurrentDependencies(Set<ArtifactVersion> dependencies) {
        currentDependencies = dependencies;
        currentTransitiveCve = dependencies.stream().anyMatch(highlights::affects);
    }

    void refreshVulnerabilities() {
        cancelVulnerabilityCheck();
        vulnerabilityChecks.clear();
        scanVulnerabilities();
        versions.refresh();
    }

    void invalidateDependencyCache() {
        dependencyLookup.ifPresent(VersionDependencyCache::clear);
    }

    void setReleaseTypes(Set<ReleaseType> releaseTypes) {
        this.releaseTypes = Set.copyOf(releaseTypes);
        applyFilters(true);
    }

    private void applyFilters(boolean preserveSelection) {
        if (selection != null) {
            var row = preserveSelection ? versions.getSelectionModel().getSelectedItem() : null;
            replacingRows = true;
            try {
                versions.getSelectionModel().clearSelection();
                versions.getItems().setAll(selection.visibleVersions(releaseTypes));
                if (row != null) {
                    versions.getItems().stream().filter(item -> item.version().version().equals(row.version().version()))
                            .findFirst().ifPresent(versions.getSelectionModel()::select);
                }
            } finally {
                replacingRows = false;
            }
            notifyVersionSelection();
            directCoordinates = versions.getItems().stream()
                    .map(item -> new Coordinate(selectedKey.groupId(), selectedKey.artifactId(), item.version().version()))
                    .collect(Collectors.toUnmodifiableSet());
            visibleAlternatives = context == null || dependencyLookup.isEmpty() ? List.of()
                    : versions.getItems().reversed().stream().filter(item -> !item.equals(selection.current()))
                            .map(item -> item.version().version()).toList();
            transitiveTasks.entrySet().removeIf(entry -> {
                if (visibleAlternatives.contains(entry.getKey())) {
                    return false;
                }
                entry.getValue().close();
                return true;
            });
            checkAlternatives();
            scanVulnerabilities();
        }
    }

    private void scanVulnerabilities() {
        updateCveStatus();
        if (vulnerabilityTask != null || vulnerabilityLookup == null) {
            return;
        }
        var coordinates = new HashSet<>(directCoordinates);
        visibleAlternatives.stream().map(candidates::get).filter(Objects::nonNull)
                .forEach(candidate -> coordinates.addAll(candidate.coordinates()));
        coordinates.removeAll(vulnerabilityChecks.keySet());
        if (coordinates.isEmpty()) {
            return;
        }
        var check = new Task<Map<Coordinate, Check>>() {
            @Override
            protected Map<Coordinate, Check> call() throws InterruptedException {
                return vulnerabilityLookup.scan(coordinates);
            }
        };
        vulnerabilityTask = check;
        check.setOnSucceeded(event -> finishVulnerabilities(check, coordinates, check.getValue()));
        check.setOnFailed(event -> finishVulnerabilities(check, coordinates, Map.of()));
        vulnerabilityExecutor.execute(check);
    }

    private void finishVulnerabilities(Task<Map<Coordinate, Check>> task, Set<Coordinate> coordinates,
            Map<Coordinate, Check> checks) {
        if (vulnerabilityTask == task) {
            vulnerabilityTask = null;
            coordinates.forEach(coordinate -> {
                var check = checks.get(coordinate);
                vulnerabilityChecks.put(coordinate, check == null ? Cve.UNAVAILABLE : new Cve(check.state(), check.hasCve()));
            });
            scanVulnerabilities();
            versions.refresh();
        }
    }

    private void cancelVulnerabilityCheck() {
        if (vulnerabilityTask != null) {
            var previous = vulnerabilityTask;
            vulnerabilityTask = null;
            previous.cancel(true);
        }
    }

    private void checkAlternatives() {
        for (String version : visibleAlternatives) {
            if (transitiveTasks.size() == VersionDependencyCache.MAX_CONCURRENT_RESOLUTIONS) {
                return;
            }
            if (!candidates.containsKey(version) && !transitiveTasks.containsKey(version)) {
                checkAlternative(version);
            }
        }
    }

    private void checkAlternative(String version) {
        var request = new Request(context.root(), selectedModule, new ArtifactVersion(selectedKey, version), context.options());
        var task = dependencyLookup.orElseThrow().request(request, false);
        transitiveTasks.put(version, task);
        task.result().whenComplete((result, failure) -> {
            var candidate = result == null ? new Candidate(Set.of(), false)
                    : new Candidate(result.coordinates(), result.branch().complete());
            Platform.runLater(() -> {
                if (transitiveTasks.remove(version, task)) {
                    task.close();
                    candidates.put(version, candidate);
                    checkAlternatives();
                    scanVulnerabilities();
                    versions.refresh();
                }
            });
        });
    }

    private void updateCveStatus() {
        String direct = directStatus();
        int total = visibleAlternatives.size();
        long finished = visibleAlternatives.stream().map(candidates::get).filter(Objects::nonNull)
                .filter(candidate -> vulnerabilityChecks.keySet().containsAll(candidate.coordinates())).count();
        long complete = visibleAlternatives.stream().map(candidates::get).filter(Objects::nonNull)
                .filter(Candidate::complete).filter(candidate -> candidate.coordinates().stream()
                        .map(vulnerabilityChecks::get).allMatch(check -> check != null && check.complete())).count();
        String transitive = finished < total ? format("catalog.cve.running", finished, total)
                : complete < total ? format("catalog.cve.partial", total - complete) : "";
        catalogCveStatus.setText(direct.isEmpty() || transitive.isEmpty() ? direct + transitive
                : direct + "\n" + transitive);
    }

    private String directStatus() {
        if (directCoordinates.isEmpty()) {
            return "";
        }
        var counts = new EnumMap<State, Integer>(State.class);
        int checked = 0;
        for (var coordinate : directCoordinates) {
            var result = vulnerabilityChecks.get(coordinate);
            if (result != null) {
                checked++;
                counts.merge(result.state(), 1, Integer::sum);
            }
        }
        if (checked < directCoordinates.size()) {
            return format("catalog.cve.direct.running", checked, directCoordinates.size());
        }
        var status = new StringJoiner(" · ", messages.getString("catalog.cve.direct.label") + " · ", "");
        counts.forEach((state, count) -> status.add(format("catalog.cve.direct." + state, count)));
        return status.toString();
    }

    private String format(String key, Object... args) {
        return new MessageFormat(messages.getString(key), messages.getLocale()).format(args);
    }

    private void resetChecks() {
        transitiveTasks.values().forEach(Subscription::close);
        transitiveTasks.clear();
        cancelVulnerabilityCheck();
        vulnerabilityChecks.clear();
        directCoordinates = Set.of();
        candidates.clear();
        visibleAlternatives = List.of();
        catalogCveStatus.setText("");
    }

    private static void column(TableColumn<VersionSelectionPolicy.Row, String> column,
            Function<VersionSelectionPolicy.Row, String> value) {
        column.setCellValueFactory(cell -> new ReadOnlyStringWrapper(value.apply(cell.getValue())));
    }

    private record Context(Path root, AnalysisOptions options) {}

    private record Candidate(Set<Coordinate> coordinates, boolean complete) {}

    private record Cve(State state, boolean hasCve) {
        private static final Cve UNAVAILABLE = new Cve(State.UNAVAILABLE, false);

        private boolean complete() {
            return state == State.LOCAL || state == State.CACHED;
        }
    }
}
