package de.mdua.ui;

import de.mdua.app.AnalysisOptions;
import de.mdua.app.VersionDependencyCache;
import de.mdua.app.VersionDependencyCache.Subscription;
import de.mdua.app.VersionDependencyLookup;
import de.mdua.domain.AnalysisStatus;
import de.mdua.domain.ArtifactVersion;
import de.mdua.domain.SourceLocation;
import de.mdua.graph.ReferenceGraph;
import de.mdua.graph.ReferencePaths;
import de.mdua.graph.ReferenceVersion;
import de.mdua.graph.ResolutionAnalysis;
import de.mdua.graph.ResolutionEvidence;
import de.mdua.graph.ResolvedBranch;
import de.mdua.security.VulnerabilityHighlights;
import de.mdua.security.VulnerabilityHighlights.Mark;
import de.mdua.security.VulnerabilityLookup;
import java.nio.file.Path;
import java.text.MessageFormat;
import java.util.Optional;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.ResourceBundle;
import java.util.Set;
import java.util.StringJoiner;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.stream.Collectors;
import javafx.application.Platform;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.concurrent.Task;
import javafx.fxml.FXML;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.RadioButton;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.control.TextArea;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ReferencePaneController {
    private static final Logger LOG = LoggerFactory.getLogger(ReferencePaneController.class);
    private final ResourceBundle messages;
    private final Optional<VersionDependencyCache> dependencyLookup;
    private Optional<ReferenceGraph> graph = Optional.empty();
    private Path workspace;
    private Path selectedModule;
    private ResolutionAnalysis resolution;
    private ReferencePaths cursor;
    private String declarationDetails;
    private AnalysisStatus analysisStatus;
    private ArtifactVersion selected;
    private ResolvedBranch dependencies;
    private Set<ReferenceGraph.Node> affectedAncestors = Set.of();
    private List<ReferenceGraph.Edge> visibleReferences = List.of();
    private boolean updatingGroups;
    private VulnerabilityHighlights highlights = VulnerabilityHighlights.EMPTY;
    private AnalysisOptions options;
    private Optional<String> alternative = Optional.empty();
    private String alternativeStatus;
    private VersionDependencyCache.Result alternativeResult;
    private Subscription dependencyTask;
    private Task<BranchHighlights> vulnerabilityTask;
    private BranchHighlights alternativeHighlights = BranchHighlights.EMPTY;
    private VulnerabilityLookup vulnerabilityLookup;
    private Executor vulnerabilityExecutor;

    @FXML private TableView<ReferenceGraph.Edge> references;
    @FXML private TableColumn<ReferenceGraph.Edge, String> referenceVersionColumn;
    @FXML private TableColumn<ReferenceGraph.Edge, String> resolvedVersionColumn;
    @FXML private TableColumn<ReferenceGraph.Edge, String> referrerColumn;
    @FXML private TableColumn<ReferenceGraph.Edge, String> referenceScopeColumn;
    @FXML private TableColumn<ReferenceGraph.Edge, String> referenceResolutionColumn;
    @FXML private Label referenceStatus;
    @FXML private TextArea referenceDetails;
    @FXML private Button morePaths;
    @FXML private CheckBox onlySelectedModule;
    @FXML private ComboBox<VersionGroup> referenceGroups;
    @FXML private RadioButton outgoingReferences;

    public ReferencePaneController(ResourceBundle messages) {
        this(messages, null);
    }

    public ReferencePaneController(ResourceBundle messages, VersionDependencyCache lookup) {
        this.messages = messages;
        dependencyLookup = Optional.ofNullable(lookup);
    }

    @FXML
    private void initialize() {
        column(referenceVersionColumn, this::version);
        column(resolvedVersionColumn, edge -> resolvedVersion(edge).orElseGet(() -> messages.getString("missing")));
        column(referrerColumn, this::library);
        column(referenceScopeColumn, edge -> edge.declaration().scope()
                + (edge.declaration().optional() ? messages.getString("reference.optional") : ""));
        column(referenceResolutionColumn, edge -> state(activeResolution().evidence(selectedModule, edge.id())));
        references.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
        VulnerabilityRowStyle.install(references, this::rowMark);
        VulnerabilityRowStyle.installMarkedCell(resolvedVersionColumn, edge -> outgoingReferences.isSelected()
                && versionsDiffer(edge) ? resolvedMark(edge) : Mark.NONE);
        references.getSelectionModel().selectedItemProperty()
                .addListener((property, before, edge) -> showDetails(edge));
        onlySelectedModule.managedProperty().bind(onlySelectedModule.visibleProperty());
        referenceGroups.managedProperty().bind(referenceGroups.visibleProperty());
        refreshDirection();
    }

    private Optional<String> resolvedVersion(ReferenceGraph.Edge edge) {
        return activeResolution().evidence(selectedModule, edge.id()).selectedVersion();
    }

    private boolean versionsDiffer(ReferenceGraph.Edge edge) {
        return resolvedVersion(edge).filter(version -> !version.equals(version(edge))).isPresent();
    }

    private Mark rowMark(ReferenceGraph.Edge edge) {
        if (!outgoingReferences.isSelected()) {
            return highlights.occurrence(edge.from());
        }
        return versionsDiffer(edge) ? Mark.NONE : resolvedMark(edge);
    }

    private Mark resolvedMark(ReferenceGraph.Edge edge) {
        var branch = activeBranch();
        if (branch == null) {
            return Mark.NONE;
        }
        var currentHighlights = showingAlternative() ? alternativeHighlights.direct() : highlights;
        var affected = showingAlternative() ? alternativeHighlights.ancestors() : affectedAncestors;
        var chosen = branch.selected().get(edge.id());
        if (chosen != null && currentHighlights.affects(chosen)) {
            return Mark.DIRECT;
        }
        var target = branch.targets().get(edge.id());
        return target != null && affected.contains(target) ? Mark.TRANSITIVE : Mark.NONE;
    }

    void setVulnerabilityLookup(VulnerabilityLookup lookup, Executor executor) {
        vulnerabilityLookup = lookup;
        vulnerabilityExecutor = executor;
    }

    void setHighlights(VulnerabilityHighlights highlights) {
        this.highlights = highlights;
        affectedAncestors = dependencies == null ? Set.of() : dependencies.affectedAncestors(highlights::affects);
        references.refresh();
    }

    void clear() {
        resetAlternative();
        alternative = Optional.empty();
        graph = Optional.empty();
        references.getItems().clear();
        resolution = null;
        selected = null;
        dependencies = null;
        affectedAncestors = Set.of();
        visibleReferences = List.of();
        updatingGroups = true;
        referenceGroups.getItems().clear();
        updatingGroups = false;
        showDetails(null);
        referenceStatus.setText("");
    }

    void show(Optional<ReferenceGraph> graph, AnalysisStatus status, Path workspace, Path module,
              ArtifactVersion selected, ResolutionAnalysis resolution, ResolvedBranch branch, AnalysisOptions options) {
        clear();
        this.graph = graph;
        this.workspace = workspace;
        this.selectedModule = module;
        this.resolution = resolution;
        this.analysisStatus = status;
        this.selected = selected;
        dependencies = branch;
        affectedAncestors = branch == null ? Set.of() : branch.affectedAncestors(highlights::affects);
        this.options = options;
        refreshGroups();
    }

    void selectAlternative(Optional<String> version) {
        if (selected == null || version.equals(alternative)) {
            return;
        }
        resetAlternative();
        alternative = version;
        if (version.isEmpty()) {
            refreshGroups();
            return;
        }
        outgoingReferences.setSelected(true);
        alternativeStatus = dependencyLookup.isPresent() ? "reference.alternative.loading" : "reference.alternative.failed";
        refreshDirection();
        dependencyLookup.ifPresent(lookup -> startAlternative(lookup, version.orElseThrow()));
    }

    private void startAlternative(VersionDependencyCache lookup, String version) {
        var artifact = new ArtifactVersion(selected.key(), version);
        var request = new VersionDependencyLookup.Request(workspace, selectedModule, artifact, options);
        var task = lookup.request(request, true);
        dependencyTask = task;
        task.result().whenComplete((result, failure) -> Platform.runLater(() -> {
            if (dependencyTask == task) {
                dependencyTask = null;
                task.close();
                if (failure == null) {
                    alternativeResult = result;
                    refreshVulnerabilities();
                } else {
                    LOG.warn("Maven lookup of alternative dependencies failed ({})", failure.getMessage());
                    alternativeStatus = "reference.alternative.failed";
                }
                if (showingAlternative()) {
                    refreshGroups();
                }
            }
        }));
    }

    void refreshVulnerabilities() {
        cancelVulnerabilityCheck();
        alternativeHighlights = BranchHighlights.EMPTY;
        if (showingAlternative()) {
            references.refresh();
        }
        if (alternativeResult == null || alternativeResult.branch().artifacts().isEmpty()) {
            return;
        }
        var result = alternativeResult;
        var task = new Task<BranchHighlights>() {
            @Override
            protected BranchHighlights call() throws InterruptedException {
                var direct = VulnerabilityHighlights.from(Map.of(), vulnerabilityLookup.scan(result.coordinates()));
                return new BranchHighlights(direct, result.branch().affectedAncestors(direct::affects));
            }
        };
        vulnerabilityTask = task;
        task.setOnSucceeded(event -> {
            if (vulnerabilityTask == task) {
                vulnerabilityTask = null;
                alternativeHighlights = task.getValue();
                if (showingAlternative()) {
                    references.refresh();
                }
            }
        });
        task.setOnFailed(event -> {
            if (vulnerabilityTask == task) {
                vulnerabilityTask = null;
                LOG.warn("OSV lookup of alternative dependencies failed ({})", task.getException().getClass().getName());
            }
        });
        vulnerabilityExecutor.execute(task);
    }

    private void resetAlternative() {
        if (dependencyTask != null) {
            var task = dependencyTask;
            dependencyTask = null;
            task.close();
        }
        cancelVulnerabilityCheck();
        alternativeResult = null;
        alternativeHighlights = BranchHighlights.EMPTY;
    }

    private void cancelVulnerabilityCheck() {
        if (vulnerabilityTask != null) {
            var task = vulnerabilityTask;
            vulnerabilityTask = null;
            task.cancel(true);
        }
    }

    private boolean showingAlternative() {
        return outgoingReferences.isSelected() && alternative.isPresent();
    }

    private Optional<ReferenceGraph> activeGraph() {
        return showingAlternative() ? Optional.ofNullable(alternativeResult).map(VersionDependencyCache.Result::graph) : graph;
    }

    private ResolutionAnalysis activeResolution() {
        return showingAlternative() && alternativeResult != null ? alternativeResult.resolution() : resolution;
    }

    private ResolvedBranch activeBranch() {
        if (showingAlternative()) {
            return alternativeResult == null ? null : alternativeResult.branch();
        }
        return dependencies;
    }

    @FXML
    private void refreshDirection() {
        boolean outgoing = outgoingReferences.isSelected();
        referrerColumn.setText(messages.getString(outgoing ? "reference.dependency" : "reference.referrer"));
        resolvedVersionColumn.setVisible(outgoing);
        onlySelectedModule.setVisible(!outgoing);
        referenceGroups.setVisible(!outgoing);
        refreshGroups();
        references.refresh();
    }

    @FXML
    private void refreshGroups() {
        if (graph.isEmpty()) {
            return;
        }
        if (showingAlternative()) {
            if (alternativeResult == null) {
                references.getSelectionModel().clearSelection();
                references.getItems().clear();
                referenceStatus.setText(format(alternativeStatus, alternative.orElseThrow()));
            } else {
                showRows(alternativeResult.branch().rows(), "reference.alternative.summary");
            }
            return;
        }
        if (outgoingReferences.isSelected()) {
            showRows(dependencies == null ? List.of() : dependencies.rows(), "reference.dependencies.summary");
            return;
        }
        var allReferences = graph.orElseThrow().index().references(selected.key());
        visibleReferences = onlySelectedModule.isSelected()
                ? allReferences.stream().filter(edge -> resolution.reaches(selectedModule, edge)).toList()
                : allReferences;
        var counts = new LinkedHashMap<GroupKey, Long>();
        for (var edge : visibleReferences) {
            counts.merge(GroupKey.from(edge), 1L, Long::sum);
        }
        updatingGroups = true;
        referenceGroups.getItems().clear();
        referenceGroups.getItems().add(new VersionGroup(Optional.empty(), messages.getString("reference.allVersions")));
        counts.forEach((key, count) -> referenceGroups.getItems().add(new VersionGroup(Optional.of(key),
                format("reference.group", version(key), count))));
        referenceGroups.getSelectionModel().selectFirst();
        updatingGroups = false;
        applyGroup();
    }

    @FXML
    private void applyGroup() {
        if (updatingGroups || graph.isEmpty() || outgoingReferences.isSelected()) {
            return;
        }
        var group = referenceGroups.getValue();
        var rows = group == null || group.key().isEmpty() ? visibleReferences
                : visibleReferences.stream().filter(edge -> group.key().orElseThrow().equals(GroupKey.from(edge))).toList();
        showRows(rows, "reference.summary");
    }

    private void showRows(List<ReferenceGraph.Edge> rows, String summary) {
        references.getSelectionModel().clearSelection();
        references.getItems().setAll(rows);
        var status = showingAlternative() ? alternativeResult.graph().status() : analysisStatus;
        if (outgoingReferences.isSelected() && status == AnalysisStatus.COMPLETE
                && activeBranch() != null && !activeBranch().complete()) {
            status = AnalysisStatus.PARTIAL;
        }
        referenceStatus.setText(format(summary, messages.getString("reference.tree." + status),
                references.getItems().size(), path(selectedModule), alternative.orElse(""))
                + "\n" + messages.getString("reference.tree.coverage"));
    }

    private String library(ReferenceGraph.Edge edge) {
        if (!outgoingReferences.isSelected()) {
            return edge.from().artifact().toString();
        }
        var key = edge.declaration().artifactKey();
        return key.groupId() + ":" + key.artifactId() + ":" + key.type()
                + key.classifier().map(classifier -> ":" + classifier).orElse("");
    }

    private String version(ReferenceGraph.Edge edge) {
        return version(GroupKey.from(edge));
    }

    private String version(GroupKey key) {
        String value = key.version().orElse(messages.getString("missing"));
        return key.kind() == ReferenceVersion.Kind.EXACT || key.kind() == ReferenceVersion.Kind.MAVEN_TREE ? value
                : format("reference.versionKind", value, messages.getString("reference.kind." + key.kind()));
    }

    private void showDetails(ReferenceGraph.Edge edge) {
        cursor = null;
        referenceDetails.clear();
        morePaths.setDisable(true);
        if (edge == null || activeGraph().isEmpty()) {
            return;
        }
        String declaration = edge.declaration().declarationSource().map(this::location)
                .or(() -> edge.descriptorPom().map(this::path)).orElse(messages.getString("missing"));
        String versionSource = edge.declaration().versionSource().map(this::location)
                .orElse(messages.getString("missing"));
        String source = format("reference.details", declaration,
                edge.version().expression().orElse(messages.getString("missing")),
                edge.version().descriptorVersion().orElse(messages.getString("missing")),
                (edge.declaration().managed() ? messages.getString("reference.managed") + " " : "") + versionSource);
        if (edge.version().kind() == ReferenceVersion.Kind.MAVEN_TREE) {
            source = format("reference.tree.details", edge.declaration().effectiveVersion(),
                    edge.declaration().managed() ? edge.version().treeVersion().orElseThrow()
                            : messages.getString("missing"));
        }
        String exclusions = edge.declaration().exclusions().stream()
                .map(exclusion -> exclusion.groupId() + ":" + exclusion.artifactId()).collect(Collectors.joining(", "));
        if (!exclusions.isEmpty()) {
            source += "\n" + format("reference.exclusions", exclusions);
        }
        if (edge.declaration().profile().isPresent()) {
            source += "\n" + format("reference.profile", edge.declaration().profile().orElseThrow());
        }
        var evidence = activeResolution().evidence(selectedModule, edge.id());
        source += "\n" + format("reference.resolution.details", path(selectedModule), state(evidence),
                messages.getString("reference.proof." + evidence.proof()),
                evidence.projectManagedVersion().orElse(messages.getString("missing")),
                evidence.selectedVersion().orElse(messages.getString("missing")),
                evidence.effectiveScope().orElse(messages.getString("missing")));
        if (outgoingReferences.isSelected() && activeBranch() != null) {
            var winnerPath = activeBranch().pathThroughWinner(edge);
            if (!winnerPath.isEmpty()) {
                source += "\n" + renderWinnerPath(winnerPath);
            }
        }
        declarationDetails = source;
        cursor = new ReferencePaths(activeGraph().orElseThrow(), edge,
                outgoingReferences.isSelected() || onlySelectedModule.isSelected()
                        ? Optional.of(selectedModule) : Optional.empty());
        nextPaths();
    }

    private String renderWinnerPath(List<ResolvedBranch.Step> steps) {
        var parts = new StringJoiner(" → ");
        parts.add(path(selectedModule));
        parts.add(steps.getFirst().edge().from().artifact().toString());
        for (var step : steps) {
            var edge = step.edge();
            parts.add(edge.target().map(node -> node.artifact().toString())
                    .orElseGet(() -> library(edge) + ":" + version(edge)));
            if (step.redirected()) {
                parts.add(format("reference.path.mavenWinner", step.target().orElseThrow().artifact()));
            }
        }
        return format("reference.path.effective", parts.toString());
    }

    @FXML
    private void nextPaths() {
        if (cursor == null) {
            return;
        }
        var page = cursor.next(5);
        String rendered = page.paths().stream().map(this::renderPath).collect(Collectors.joining("\n"));
        String paths = !rendered.isEmpty() ? rendered : messages.getString(
                page.hasMore() ? "reference.searchMore" : "reference.noPaths");
        referenceDetails.setText(declarationDetails + "\n\n" + paths);
        morePaths.setDisable(!page.hasMore());
    }

    private String renderPath(ReferencePaths.Path path) {
        var parts = new StringJoiner(" → ");
        parts.add(path(path.root().pom()));
        parts.add(withSource(path.root().target().orElseThrow().artifact().toString(),
                path.root().declaration().declarationSource()));
        for (var hop : path.hops()) {
            String target = hop.to().artifact().toString();
            parts.add(hop.relocation() ? format("reference.relocation", target)
                    : withSource(target, hop.reference().orElseThrow().declaration().declarationSource()));
        }
        var key = path.reference().declaration().artifactKey();
        var edge = path.reference();
        parts.add(key.groupId() + ":" + key.artifactId() + ":" + version(edge));
        return parts + " · " + format("reference.path.moduleStatus",
                state(activeResolution().evidence(path.root().pom(), path.reference().id())));
    }

    private String state(ResolutionEvidence evidence) {
        return messages.getString("reference.resolution." + evidence.state());
    }

    private String withSource(String target, Optional<SourceLocation> source) {
        return target + source.map(location -> " [" + location(location) + "]").orElse("");
    }

    private String location(SourceLocation source) {
        return path(source.path()) + ":" + source.line();
    }

    private String path(Path path) {
        return path.startsWith(workspace) ? workspace.relativize(path).toString() : path.toString();
    }

    private String format(String key, Object... args) {
        return new MessageFormat(messages.getString(key), messages.getLocale()).format(args);
    }

    private static void column(TableColumn<ReferenceGraph.Edge, String> column,
            Function<ReferenceGraph.Edge, String> value) {
        column.setCellValueFactory(cell -> new ReadOnlyStringWrapper(value.apply(cell.getValue())));
    }

    private record GroupKey(ReferenceVersion.Kind kind, Optional<String> version) {
        static GroupKey from(ReferenceGraph.Edge edge) {
            var value = edge.version();
            return new GroupKey(value.kind(), value.treeVersion().or(value::descriptorVersion).or(value::expression));
        }
    }

    private record VersionGroup(Optional<GroupKey> key, String label) {
        @Override
        public String toString() {
            return label;
        }
    }

    private record BranchHighlights(VulnerabilityHighlights direct, Set<ReferenceGraph.Node> ancestors) {
        private static final BranchHighlights EMPTY = new BranchHighlights(VulnerabilityHighlights.EMPTY, Set.of());
    }
}
