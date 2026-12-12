package de.mdua.ui;

import de.mdua.app.AnalysisOptions;
import de.mdua.app.SelectedDependencies.Coordinate;
import de.mdua.app.VersionEditWorkflow;
import de.mdua.app.VersionEditWorkflow.Request;
import de.mdua.domain.ArtifactKey;
import de.mdua.domain.VersionEditPlan;
import de.mdua.domain.VersionEditPlan.FileEdit;
import de.mdua.domain.VersionEditPlan.ModuleVersion;
import de.mdua.domain.VersionEditPlan.ResolvedChange;
import de.mdua.domain.VersionEditPlan.Scope;
import de.mdua.security.OsvAdvisory;
import de.mdua.security.OsvScanner.Check;
import de.mdua.security.VulnerabilityLookup;
import de.mdua.versions.VersionSelectionPolicy;
import java.io.IOException;
import java.nio.file.Path;
import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.ResourceBundle;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.Function;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.concurrent.Task;
import javafx.event.ActionEvent;
import javafx.fxml.FXML;
import javafx.fxml.FXMLLoader;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar.ButtonData;
import javafx.scene.control.ButtonType;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressIndicator;
import javafx.scene.control.RadioButton;
import javafx.scene.control.TabPane;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.layout.VBox;
import javafx.stage.Window;
import javafx.util.StringConverter;

final class VersionEditDialog {
    private final VersionEditWorkflow workflow;
    private final Executor executor;
    private final VulnerabilityLookup vulnerabilityLookup;
    private final Executor vulnerabilityExecutor;
    private final BackgroundActivities activities;
    private final ResourceBundle messages;
    private final Dialog<Void> dialog = new Dialog<>();
    private final Path root;
    private final Path pom;
    private final ArtifactKey key;
    private final String currentVersion;
    private final AnalysisOptions options;
    private final Consumer<VersionEditPlan> applied;
    private final Button next;
    private final Button back;
    private final Button cancel;
    private Task<?> task;
    private Task<Map<Coordinate, Check>> vulnerabilityTask;
    private Map<Coordinate, Check> vulnerabilityChecks = Map.of();
    private boolean saving;
    private VersionEditPlan plan;

    @FXML private Label artifact;
    @FXML private Label selectedPom;
    @FXML private Label current;
    @FXML private Label targetLabel;
    @FXML private TextField target;
    @FXML private Label relation;
    @FXML private RadioButton selectedScope;
    @FXML private RadioButton reactorScope;
    @FXML private VBox entry;
    @FXML private VBox preview;
    @FXML private Label summary;
    @FXML private Label notice;
    @FXML private ProgressIndicator progress;
    @FXML private TabPane previewTabs;
    @FXML private TableView<ModuleVersion> modules;
    @FXML private TableColumn<ModuleVersion, String> modulePom;
    @FXML private TableColumn<ModuleVersion, String> moduleBefore;
    @FXML private TableColumn<ModuleVersion, String> moduleAfter;
    @FXML private TableColumn<ModuleVersion, String> moduleSource;
    @FXML private TableView<ResolvedChange> transitives;
    @FXML private TableColumn<ResolvedChange, String> transitivePom;
    @FXML private TableColumn<ResolvedChange, String> transitiveLibrary;
    @FXML private TableColumn<ResolvedChange, String> transitiveBefore;
    @FXML private TableColumn<ResolvedChange, String> transitiveAfter;
    @FXML private Label previewVulnerabilityStatus;
    @FXML private TableView<Finding> previewVulnerabilities;
    @FXML private TableColumn<Finding, String> findingIdentifier;
    @FXML private TableColumn<Finding, String> findingLibrary;
    @FXML private TableColumn<Finding, String> findingVersion;
    @FXML private TableColumn<Finding, String> findingFixed;
    @FXML private TableColumn<Finding, String> findingSummary;
    @FXML private ComboBox<FileEdit> files;
    @FXML private TextArea diff;

    VersionEditDialog(VersionEditWorkflow workflow, Executor executor, ResourceBundle messages,
            VulnerabilityLookup vulnerabilityLookup, Executor vulnerabilityExecutor, BackgroundActivities activities,
            Window owner, Path root, Path pom, ArtifactKey key, String currentVersion, String destination, AnalysisOptions options,
            Consumer<VersionEditPlan> applied) throws IOException {
        this.workflow = workflow;
        this.executor = executor;
        this.messages = messages;
        this.vulnerabilityLookup = vulnerabilityLookup;
        this.vulnerabilityExecutor = vulnerabilityExecutor;
        this.activities = activities;
        this.root = root;
        this.pom = pom;
        this.key = key;
        this.currentVersion = currentVersion;
        this.options = options;
        this.applied = applied;
        var loader = new FXMLLoader(VersionEditDialog.class.getResource("/de/mdua/version-edit.fxml"), messages);
        loader.setController(this);
        dialog.getDialogPane().setContent(loader.load());
        dialog.getDialogPane().getStylesheets().add(Objects.requireNonNull(
                VersionEditDialog.class.getResource("/de/mdua/app.css")).toExternalForm());
        dialog.getDialogPane().setPrefWidth(690);
        dialog.initOwner(owner);
        dialog.setTitle(messages.getString("version.edit.title"));
        dialog.setResizable(true);
        var previous = new ButtonType(messages.getString("version.edit.back"), ButtonData.BACK_PREVIOUS);
        var abort = new ButtonType(messages.getString("scan.cancel"), ButtonData.CANCEL_CLOSE);
        var advance = new ButtonType(messages.getString("version.edit.preview"), ButtonData.OK_DONE);
        var pane = dialog.getDialogPane();
        pane.getButtonTypes().setAll(previous, abort, advance);
        back = (Button) pane.lookupButton(previous);
        cancel = (Button) pane.lookupButton(abort);
        next = (Button) pane.lookupButton(advance);
        next.setId("versionEditNext");
        back.setId("versionEditBack");
        cancel.setId("versionEditCancel");
        next.addEventFilter(ActionEvent.ACTION, event -> {
            event.consume();
            if (plan == null) {
                requestPreview();
            } else {
                apply();
            }
        });
        back.addEventFilter(ActionEvent.ACTION, event -> {
            event.consume();
            showEntry();
        });
        dialog.setOnCloseRequest(event -> {
            if (saving) {
                event.consume();
            }
        });
        dialog.setOnHidden(event -> {
            cancelVulnerabilityCheck();
            if (task != null && !saving) {
                var previousTask = task;
                task = null;
                previousTask.cancel(true);
            }
        });
        artifact.setText(coordinates(key));
        selectedPom.setText(format("version.edit.selected", root.relativize(pom)));
        current.setText(format("version.edit.current", currentVersion));
        targetLabel.setLabelFor(target);
        target.textProperty().addListener((property, before, value) -> updateRelation());
        target.setText(destination);
        showEntry();
    }

    @FXML
    private void initialize() {
        column(modulePom, value -> value.pom().toString());
        column(moduleBefore, ModuleVersion::before);
        column(moduleAfter, ModuleVersion::after);
        column(moduleSource, value -> value.versionSource().map(Path::toString).orElseGet(this::missing));
        column(transitivePom, value -> value.pom().toString());
        column(transitiveLibrary, value -> coordinates(value.library()));
        column(transitiveBefore, value -> versions(value.before()));
        column(transitiveAfter, value -> versions(value.after()));
        VulnerabilityRowStyle.installCell(moduleBefore, row -> affected(key, row.before()));
        VulnerabilityRowStyle.installCell(moduleAfter, row -> affected(key, row.after()));
        VulnerabilityRowStyle.installCell(transitiveLibrary, row ->
                row.before().stream().anyMatch(version -> affected(row.library(), version))
                || row.after().stream().anyMatch(version -> affected(row.library(), version)));
        column(findingIdentifier, row -> String.join(", ", row.advisory().identifiers()));
        column(findingLibrary, row -> row.coordinate().packageName());
        column(findingVersion, row -> row.coordinate().version());
        column(findingFixed, row -> versions(row.advisory().fixedVersions()));
        column(findingSummary, row -> row.advisory().summary());
        previewVulnerabilities.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
        modules.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
        transitives.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
        files.setConverter(new StringConverter<>() {
            @Override
            public String toString(FileEdit edit) {
                return edit == null ? "" : edit.pom().toString();
            }

            @Override
            public FileEdit fromString(String value) {
                throw new UnsupportedOperationException();
            }
        });
        files.valueProperty().addListener((property, before, value) ->
                diff.setText(value == null ? "" : PomDiff.between(value.original(), value.replacement())));
    }

    void show() {
        dialog.show();
        target.requestFocus();
        target.selectAll();
    }

    private void requestPreview() {
        var request = new Request(root, pom, key, target.getText(),
                reactorScope.isSelected() ? Scope.REACTOR : Scope.SELECTED_POM, options);
        var previewTask = new Task<VersionEditPlan>() {
            @Override
            protected VersionEditPlan call() throws IOException {
                return workflow.preview(request, this::isCancelled);
            }
        };
        execute(previewTask, "version.edit.checking", result -> {
            plan = result;
            previewTabs.getSelectionModel().selectFirst();
            switchContent(true);
            summary.setText(format("version.edit.summary", scopeLabel(result.scope()), result.targetVersion(),
                    result.files().size(), result.modules().stream().filter(row -> !row.before().equals(row.after())).count()));
            modules.getItems().setAll(result.modules());
            files.getItems().setAll(result.files());
            files.getSelectionModel().selectFirst();
            transitives.getItems().setAll(result.resolution().changes());
            String resolution = result.resolution().confirmed()
                    ? "version.edit.resolution.confirmed" : "version.edit.resolution.unconfirmed";
            transitives.setPlaceholder(new Label(messages.getString(result.resolution().confirmed()
                    ? "version.edit.transitive.none" : resolution)));
            notice.setText(messages.getString(result.files().isEmpty() ? "version.edit.nochanges" : resolution));
            next.setText(messages.getString("version.edit.apply"));
            next.setDisable(result.files().isEmpty());
            checkVulnerabilities(result);
        });
    }

    private void checkVulnerabilities(VersionEditPlan proposal) {
        var coordinates = new LinkedHashSet<Coordinate>();
        coordinates.add(coordinate(proposal.library(), proposal.targetVersion()));
        for (var module : proposal.modules()) {
            coordinates.add(coordinate(proposal.library(), module.before()));
            coordinates.add(coordinate(proposal.library(), module.after()));
        }
        for (var change : proposal.resolution().changes()) {
            change.before().forEach(version -> coordinates.add(coordinate(change.library(), version)));
            change.after().forEach(version -> coordinates.add(coordinate(change.library(), version)));
        }
        var check = new Task<Map<Coordinate, Check>>() {
            @Override
            protected Map<Coordinate, Check> call() throws InterruptedException {
                return vulnerabilityLookup.scan(coordinates);
            }
        };
        vulnerabilityTask = check;
        previewVulnerabilityStatus.setText(messages.getString("vulnerabilities.running"));
        check.setOnSucceeded(event -> {
            if (vulnerabilityTask == check) {
                vulnerabilityTask = null;
                publishVulnerabilities(check.getValue());
            }
        });
        check.setOnFailed(event -> {
            if (vulnerabilityTask == check) {
                vulnerabilityTask = null;
                previewVulnerabilityStatus.setText(messages.getString("vulnerabilities.unavailable"));
            }
        });
        vulnerabilityExecutor.execute(check);
    }

    private void publishVulnerabilities(Map<Coordinate, Check> checks) {
        vulnerabilityChecks = checks;
        var findings = new ArrayList<Finding>();
        checks.forEach((coordinate, check) -> check.advisories().forEach(advisory ->
                findings.add(new Finding(coordinate, advisory))));
        findings.sort(Comparator.comparing((Finding row) -> row.advisory().identifiers().getFirst())
                .thenComparing(row -> row.coordinate().packageName()).thenComparing(row -> row.coordinate().version()));
        previewVulnerabilities.getItems().setAll(findings);
        previewVulnerabilityStatus.setText(VulnerabilityPaneController.summary(messages, checks, findings.size()));
        modules.refresh();
        transitives.refresh();
    }

    private boolean affected(ArtifactKey library, String version) {
        var check = vulnerabilityChecks.get(coordinate(library, version));
        return check != null && !check.advisories().isEmpty();
    }

    private static Coordinate coordinate(ArtifactKey library, String version) {
        return new Coordinate(library.groupId(), library.artifactId(), version);
    }

    private void cancelVulnerabilityCheck() {
        if (vulnerabilityTask != null) {
            var previous = vulnerabilityTask;
            vulnerabilityTask = null;
            previous.cancel(true);
        }
    }

    private void apply() {
        VersionEditPlan confirmed = plan;
        saving = true;
        var writeTask = new Task<Void>() {
            @Override
            protected Void call() throws IOException {
                workflow.apply(confirmed);
                return null;
            }
        };
        execute(writeTask, "version.edit.saving", ignored -> {
            dialog.close();
            applied.accept(confirmed);
        });
    }

    private <T> void execute(Task<T> work, String waitMessage, Consumer<T> success) {
        task = work;
        busy(true);
        notice.setText(messages.getString(waitMessage));
        work.setOnSucceeded(event -> {
            if (task == work) {
                task = null;
                saving = false;
                busy(false);
                success.accept(work.getValue());
            }
        });
        work.setOnFailed(event -> {
            if (task == work) {
                task = null;
                saving = false;
                showEntry();
                var failure = work.getException();
                notice.setText(format("version.edit.failed", failure instanceof IOException
                        || failure instanceof IllegalArgumentException ? failure.getMessage()
                        : messages.getString("version.edit.unexpected")));
            }
        });
        work.setOnCancelled(event -> {
            if (task == work) {
                task = null;
                saving = false;
                showEntry();
            }
        });
        activities.track(work, saving ? "activities.edit.save" : "activities.edit.preview", "");
        executor.execute(work);
    }

    private void showEntry() {
        cancelVulnerabilityCheck();
        vulnerabilityChecks = Map.of();
        previewVulnerabilities.getItems().clear();
        plan = null;
        switchContent(false);
        next.setText(messages.getString("version.edit.preview"));
        notice.setText("");
        busy(false);
    }

    private void switchContent(boolean showPreview) {
        preview.setVisible(showPreview);
        preview.setManaged(showPreview);
        entry.setVisible(!showPreview);
        entry.setManaged(!showPreview);
        back.setVisible(showPreview);
        back.setManaged(showPreview);
        if (dialog.isShowing()) {
            dialog.getDialogPane().getScene().getWindow().sizeToScene();
        }
    }

    private void busy(boolean busy) {
        entry.setDisable(busy);
        progress.setVisible(busy);
        progress.setManaged(busy);
        next.setDisable(busy || (plan == null ? target.getText().isBlank() : plan.files().isEmpty()));
        back.setDisable(busy);
        cancel.setDisable(saving);
    }

    private void updateRelation() {
        var difference = VersionSelectionPolicy.relation(currentVersion, target.getText().strip());
        relation.setText(difference == VersionSelectionPolicy.Relation.UNDETERMINED ? ""
                : messages.getString("version.edit.relation." + difference));
        if (task == null && plan == null) {
            next.setDisable(target.getText().isBlank());
        }
    }

    private String scopeLabel(Scope scope) {
        return scope == Scope.SELECTED_POM ? selectedScope.getText() : reactorScope.getText();
    }

    private String versions(List<String> values) {
        return values.isEmpty() ? missing() : String.join(", ", values);
    }

    private String missing() {
        return messages.getString("missing");
    }

    private String format(String key, Object... args) {
        return new MessageFormat(messages.getString(key), messages.getLocale()).format(args);
    }

    private static String coordinates(ArtifactKey library) {
        return library.groupId() + ":" + library.artifactId() + ":" + library.type()
                + library.classifier().map(value -> ":" + value).orElse("");
    }

    private static <T> void column(TableColumn<T, String> column, Function<T, String> text) {
        column.setCellValueFactory(cell -> new ReadOnlyStringWrapper(text.apply(cell.getValue())));
    }

    private record Finding(Coordinate coordinate, OsvAdvisory advisory) {}
}
