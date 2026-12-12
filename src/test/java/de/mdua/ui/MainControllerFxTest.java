package de.mdua.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mdua.MainApplication;
import de.mdua.app.AnalysisOptions;
import de.mdua.app.AnalysisProgress;
import de.mdua.app.ProjectAnalysisService;
import de.mdua.app.ProjectTreeReader;
import de.mdua.app.VersionDependencyLookup;
import de.mdua.app.VersionDependencyCache;
import de.mdua.app.VersionEditWorkflow;
import de.mdua.app.VersionEditWriter;
import de.mdua.config.CentralVersionCache;
import de.mdua.domain.ArtifactKey;
import de.mdua.domain.ArtifactVersion;
import de.mdua.domain.DependencyDeclaration;
import de.mdua.domain.ModelStatus;
import de.mdua.domain.ProjectPom;
import de.mdua.domain.VersionEditPlan;
import de.mdua.domain.VersionEditPlan.FileEdit;
import de.mdua.domain.VersionEditPlan.ModuleVersion;
import de.mdua.domain.VersionEditPlan.Resolution;
import de.mdua.domain.VersionEditPlan.ResolvedChange;
import de.mdua.graph.DependencyTreeGraph;
import de.mdua.security.OsvAdvisory;
import de.mdua.security.OsvScanner;
import de.mdua.security.VulnerabilityHighlights.Mark;
import de.mdua.versions.CentralVersionLookup;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.ResourceBundle;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;
import javafx.application.Platform;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.css.PseudoClass;
import javafx.fxml.FXMLLoader;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.IndexedCell;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.RadioButton;
import javafx.scene.control.TabPane;
import javafx.scene.control.TableCell;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.control.TreeItem;
import javafx.scene.control.TreeTableColumn;
import javafx.scene.control.TreeTableView;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.stage.Stage;
import javafx.stage.Window;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

@EnabledIfSystemProperty(named = "mdua.ui-tests", matches = "true")
class MainControllerFxTest {
    @TempDir Path directory;
    private final ScheduledExecutorService dependencyScheduler = Executors.newSingleThreadScheduledExecutor();

    @AfterEach
    void stopDependencyScheduler() {
        dependencyScheduler.shutdownNow();
    }

    @BeforeAll
    static void startToolkit() {
        Platform.startup(() -> Platform.setImplicitExit(false));
    }

    @AfterAll
    static void stopToolkit() {
        Platform.exit();
    }

    @Test
    void resolvesTwoVisibleAlternativesAndRefillsTheFirstFinishedSlot() throws Exception {
        var tasks = new LinkedBlockingQueue<Runnable>();
        var resolved = new ArrayList<String>();
        var allowNewestToFinish = new CountDownLatch(1);
        var pom = directory.resolve("pom.xml");
        var cache = new VersionDependencyCache((request, cancelled) -> {
            String version = request.artifact().version();
            if (version.equals("4")) {
                try {
                    allowNewestToFinish.await();
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new java.io.InterruptedIOException();
                }
            }
            resolved.add(version);
            var root = new DependencyTreeGraph.Entry(-1, request.artifact(), "compile",
                    Optional.empty(), false, Optional.empty());
            return VersionDependencyLookup.Result.from(new DependencyTreeGraph.Module(pom, List.of(root)), false);
        }, tasks::add, dependencyScheduler);
        var controller = fx(() -> {
            var messages = ResourceBundle.getBundle("de.mdua.messages", Locale.GERMAN);
            var pane = new VersionPaneController(messages, cache);
            var loader = new FXMLLoader(MainApplication.class.getResource("version-pane.fxml"), messages);
            loader.setControllerFactory(type -> pane);
            loader.load();
            var dependency = new DependencyDeclaration("fixture", "library", "jar", Optional.empty(), "1",
                    Optional.empty(), "compile", false, Optional.empty(), Optional.empty(), Optional.empty(), false,
                    List.of());
            pane.showResult(directory, pom, dependency,
                    new CentralVersionLookup.Result(CentralVersionLookup.Status.LOADED, Set.of("1", "2", "3", "4")),
                    AnalysisOptions.DEFAULT);
            return pane;
        });
        Thread newest = Thread.ofPlatform().daemon().start(tasks.remove());
        try {
            var second = tasks.poll(5, TimeUnit.SECONDS);
            assertNotNull(second);
            second.run();
            fx(() -> null);
            assertEquals(List.of("3"), resolved);

            var third = tasks.poll(5, TimeUnit.SECONDS);
            assertNotNull(third);
            third.run();
            allowNewestToFinish.countDown();
            assertTrue(newest.join(Duration.ofSeconds(5)));
            fx(() -> null);
            assertEquals(List.of("3", "2", "4"), resolved);
            assertTrue(tasks.isEmpty());
        } finally {
            allowNewestToFinish.countDown();
            fx(() -> {
                controller.clear();
                return null;
            });
        }
    }

    @Test
    void rendersWhiteTextOnBlueTableRows() throws Exception {
        fx(() -> {
            var table = new TableView<Mark>();
            var column = new TableColumn<Mark, String>();
            column.setCellValueFactory(cell -> new ReadOnlyStringWrapper(cell.getValue().name()));
            table.getColumns().add(column);
            table.getItems().setAll(Mark.NONE, Mark.DIRECT);
            VulnerabilityRowStyle.install(table, mark -> mark);

            var tree = new TreeTableView<>(new TreeItem<>(Mark.NONE));
            var treeColumn = new TreeTableColumn<Mark, String>();
            treeColumn.setCellValueFactory(cell -> new ReadOnlyStringWrapper(cell.getValue().getValue().name()));
            tree.getColumns().add(treeColumn);
            tree.getRoot().getChildren().setAll(List.of(new TreeItem<>(Mark.NONE), new TreeItem<>(Mark.TRANSITIVE)));
            tree.setShowRoot(false);
            VulnerabilityRowStyle.install(tree, item -> item.getValue());

            var stage = new Stage();
            var root = new VBox(table, tree);
            root.getStylesheets().add(MainApplication.class.getResource("app.css").toExternalForm());
            stage.setScene(new Scene(root, 400, 400));
            stage.show();
            try {
                table.getSelectionModel().selectFirst();
                tree.getSelectionModel().selectFirst();
                table.requestFocus();
                assertBackground(table, ".table-row-cell", 0, "#385f83");
                assertEquals(Color.WHITE, renderedCell(table, 0).getTextFill());

                tree.requestFocus();
                assertBackground(tree, ".tree-table-row-cell", 0, "#385f83");
                var treeRow = renderedRow(tree, ".tree-table-row-cell", 0);
                assertEquals(Color.WHITE, ((IndexedCell<?>) treeRow.lookup(".tree-table-cell")).getTextFill());
                assertBackground(table, ".table-row-cell", 0, "#d3d3d3");
                assertEquals(Color.web("#303631"), renderedCell(table, 0).getTextFill());

                tree.getSelectionModel().select(1);
                assertBackground(tree, ".tree-table-row-cell", 1, "#f9bf79");
                var markedTreeRow = renderedRow(tree, ".tree-table-row-cell", 1);
                assertEquals(Color.web("#303631"),
                        ((IndexedCell<?>) markedTreeRow.lookup(".tree-table-cell")).getTextFill());
                table.requestFocus();
                table.getSelectionModel().select(1);
                assertBackground(table, ".table-row-cell", 1, "#f5a3a3");
                assertEquals(Color.web("#303631"), renderedCell(table, 0, 1).getTextFill());
            } finally {
                stage.close();
            }
            return null;
        });
    }

    @Test
    void refreshesCentralVersionsAndKeepsSnapshotWhenAnalysisIsCancelled() throws Exception {
        Path pom = Files.writeString(directory.resolve("pom.xml"), "<project/>");
        Path selectedRepository = Files.createDirectory(directory.resolve("local repository"));
        var entered = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var unblock = new CountDownLatch(1);
        var invocations = new AtomicInteger();
        var catalogRequests = new AtomicInteger();
        var candidateRequests = new AtomicInteger();
        var alternativeScans = new AtomicInteger();
        var previousDirectory = directory.resolve("previous").toString();
        var removedDirectory = directory.resolve("remove").toString();
        var savedHistory = new ArrayList<List<String>>();
        var executor = Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().factory());
        var catalogExecutor = Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().factory());
        CentralVersionLookup remote = artifact -> {
            catalogRequests.incrementAndGet();
            return switch (artifact.artifactId()) {
                case "artifact-1198" -> new CentralVersionLookup.Result(CentralVersionLookup.Status.LOADED,
                        Set.of("0.8", invocations.get() == 1 ? "4" : "5"));
                case "artifact-1199" -> new CentralVersionLookup.Result(CentralVersionLookup.Status.LOADED,
                        Set.of("6-RC1"));
                case "artifact-1196" -> new CentralVersionLookup.Result(CentralVersionLookup.Status.LOADED,
                        Set.of("1"));
                default -> new CentralVersionLookup.Result(CentralVersionLookup.Status.UNAVAILABLE, Set.of());
            };
        };
        var central = new CentralVersionCache(remote, directory.resolve("central-versions"),
                Clock.fixed(Instant.parse("2026-12-11T12:00:00Z"), ZoneOffset.UTC));
        var analysis = new ProjectAnalysisService((path, run) -> {
            assertEquals(pom, path);
            assertEquals(Optional.of(selectedRepository), run.options().localRepository());
            assertTrue(run.options().refresh());
            if (invocations.incrementAndGet() == 4) {
                run.report(AnalysisProgress.Stage.MAVEN_TREE, 17);
                entered.countDown();
                try {
                    unblock.await(8, TimeUnit.SECONDS);
                } catch (InterruptedException exception) {
                    interrupted.countDown();
                    Thread.currentThread().interrupt();
                }
            }
            var entries = new ArrayList<>(IntStream.range(0, 1_200)
                    .mapToObj(index -> entry(-1, index, "1")).toList());
            entries.add(entry(0, 1198, "3"));
            entries.add(entry(0, 1198, "0.9"));
            entries.add(entry(0, 1199, "2-RC1"));
            int child = entries.size();
            entries.add(entry(1198, 1200, "7"));
            entries.add(entry(child, 1201, "8"));
            entries.add(entry(1200, 1202, "9"));
            var project = new ProjectPom(path, Optional.of("fixture:app:1"), Optional.of("jar"),
                    List.of(), ModelStatus.RESOLVED, List.of(), List.of());
            return new ProjectTreeReader.Result(List.of(new DependencyTreeGraph.Module(path, entries)),
                    List.of(), Optional.of(selectedRepository), List.of(project), invocations.get() == 3);
        });
        try {
            var view = fx(() -> {
                var messages = ResourceBundle.getBundle("de.mdua.messages", Locale.GERMAN);
                var loader = new FXMLLoader(MainApplication.class.getResource("main-view.fxml"), messages);
                var controller = new MainController(analysis, executor, messages, catalogExecutor, central,
                        List.of(previousDirectory, removedDirectory), savedHistory::add);
                VersionDependencyLookup candidateTrees = (request, cancelled) -> {
                    assertFalse(Platform.isFxApplicationThread());
                    assertEquals(pom, request.module());
                    candidateRequests.incrementAndGet();
                    String version = request.artifact().version();
                    var root = new DependencyTreeGraph.Entry(-1, request.artifact(), "compile",
                            Optional.empty(), false, Optional.empty());
                    var entries = switch (version) {
                        case "0.8" -> List.of(root, entry(0, 1200, "10"), new DependencyTreeGraph.Entry(
                                1, entry(-1, 1201, "11").artifact(), "compile", Optional.of("12"), true,
                                Optional.empty(), true), entry(-1, 1201, "11"));
                        case "4" -> List.of(root, new DependencyTreeGraph.Entry(0, entry(-1, 1203, "9").artifact(),
                                "compile", Optional.empty(), true, Optional.of("11")), entry(-1, 1203, "11"),
                                entry(2, 1201, "11"));
                        default -> List.of(root, entry(-1, 1201, "11"));
                    };
                    return VersionDependencyLookup.Result.from(new DependencyTreeGraph.Module(pom, entries), false);
                };
                var candidates = new VersionDependencyCache(candidateTrees, executor, dependencyScheduler);
                loader.setController(controller);
                loader.setControllerFactory(type -> {
                    if (type == ReferencePaneController.class) {
                        return new ReferencePaneController(messages, candidates);
                    }
                    if (type == VulnerabilityPaneController.class) {
                        return new VulnerabilityPaneController(messages, catalogExecutor, coordinates -> {
                            assertFalse(Platform.isFxApplicationThread());
                            if (coordinates.stream().anyMatch(coordinate -> coordinate.artifactId().equals("artifact-1203"))) {
                                alternativeScans.incrementAndGet();
                            }
                            var hit = new OsvScanner.Check(OsvScanner.State.LOCAL, Optional.empty(),
                                    List.of(new OsvAdvisory(List.of("CVE-2026-1000"), "Fixture", List.of("8"),
                                            List.of(), List.of())));
                            var clean = new OsvScanner.Check(OsvScanner.State.LOCAL, Optional.empty(), List.of());
                            var unavailable = new OsvScanner.Check(OsvScanner.State.UNAVAILABLE, Optional.empty(), List.of());
                            return coordinates.stream().collect(java.util.stream.Collectors.toMap(coordinate -> coordinate,
                                    coordinate -> switch (coordinate.artifactId()) {
                                        case "artifact-0", "artifact-1201" -> hit;
                                        case "artifact-1197" -> unavailable;
                                        case "artifact-1198" -> coordinate.version().equals("0.8") ? hit : clean;
                                        case "artifact-1199" -> Set.of("1", "6-RC1").contains(coordinate.version())
                                                ? hit : clean;
                                        default -> clean;
                                    }));
                        }, url -> { });
                    }
                    return new VersionPaneController(messages, candidates);
                });
                var stage = new Stage();
                var scene = new Scene(loader.load(), 1440, 820);
                stage.setScene(scene);
                stage.show();
                assertEquals("Segoe UI", ((Label) scene.lookup("#status")).getFont().getFamily());
                var scan = (Button) scene.lookup("#scanButton");
                assertEquals(Color.web("#385f83"), scan.getBackground().getFills().getLast().getFill());
                var projectPath = (ComboBox<?>) scene.lookup("#projectPath");
                assertTrue(projectPath.isEditable());
                assertTrue(projectPath.getEditor().getText().isBlank());
                projectPath.getSelectionModel().select(0);
                assertEquals(previousDirectory, projectPath.getEditor().getText());
                projectPath.show();
                var historyPaths = Window.getWindows().stream()
                        .flatMap(window -> window.getScene().getRoot().lookupAll(".project-history-path").stream())
                        .map(Label.class::cast)
                        .toList();
                var selectedPath = historyPaths.stream().filter(label -> previousDirectory.equals(label.getText()))
                        .findFirst().orElseThrow();
                assertEquals(Color.WHITE, selectedPath.getTextFill());
                var hoveredPath = historyPaths.stream().filter(label -> removedDirectory.equals(label.getText()))
                        .findFirst().orElseThrow();
                var hoveredCell = (ListCell<?>) hoveredPath.getParent().getParent();
                assertEquals(Color.web("#303631"), hoveredPath.getTextFill());
                var hover = PseudoClass.getPseudoClass("hover");
                hoveredCell.pseudoClassStateChanged(hover, true);
                hoveredCell.applyCss();
                assertEquals(Color.WHITE, hoveredPath.getTextFill());
                hoveredCell.pseudoClassStateChanged(hover, false);
                hoveredCell.applyCss();
                assertEquals(Color.web("#303631"), hoveredPath.getTextFill());
                var remove = Window.getWindows().stream()
                        .flatMap(window -> window.getScene().getRoot()
                                .lookupAll(".project-history-remove").stream())
                        .map(Button.class::cast)
                        .filter(button -> button.isVisible() && button.getAccessibleText() != null
                                && button.getAccessibleText().contains(removedDirectory))
                        .findFirst().orElseThrow();
                remove.fireEvent(new MouseEvent(MouseEvent.MOUSE_PRESSED, 0, 0, 0, 0, MouseButton.PRIMARY, 1,
                        false, false, false, false, true, false, false, false, false, true, null));
                remove.fireEvent(new MouseEvent(MouseEvent.MOUSE_RELEASED, 0, 0, 0, 0, MouseButton.PRIMARY, 1,
                        false, false, false, false, false, false, false, false, false, true, null));
                assertTrue(projectPath.isShowing());
                assertEquals(List.of(previousDirectory), projectPath.getItems());
                assertEquals(previousDirectory, projectPath.getEditor().getText());
                assertEquals(List.of(List.of(previousDirectory)), savedHistory);
                assertEquals(0, invocations.get());
                projectPath.hide();
                assertNull(scene.lookup("#refreshButton"));
                assertTrue(((CheckBox) scene.lookup("#showStable")).isSelected());
                assertFalse(((CheckBox) scene.lookup("#showPreReleases")).isSelected());
                assertFalse(((CheckBox) scene.lookup("#showSnapshots")).isSelected());
                ((TextField) loader.getNamespace().get("localRepositoryPath")).setText(selectedRepository.toString());
                projectPath.getEditor().setText(directory.toString());
                projectPath.getEditor().fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.ENTER,
                        false, false, false, false));
                return new View(stage, controller, (Label) loader.getNamespace().get("localRepositoryStatus"));
            });
            var scene = fx(view.stage()::getScene);
            var table = fx(() -> (TreeTableView<?>) scene.lookup("#dependencies"));
            var stale = fx(() -> (Label) scene.lookup("#snapshotNotice"));
            var versions = fx(() -> (TableView<?>) scene.lookup("#versions"));
            var catalogStatus = fx(() -> (Label) scene.lookup("#catalogStatus"));
            var cancel = fx(() -> (Button) scene.lookup("#cancelButton"));
            await(() -> table.getRoot().getChildren().size() == 1_200);
            var tabs = fx(() -> (TabPane) scene.lookup(".tab-pane"));
            var vulnerabilities = fx(() -> {
                tabs.getSelectionModel().select(1);
                return (TableView<?>) tabs.getTabs().get(1).getContent().lookup("#vulnerabilityTable");
            });
            await(() -> vulnerabilities.getItems().size() == 3);
            fx(() -> {
                var pane = tabs.getTabs().get(1).getContent();
                assertNull(pane.lookup("#cancelVulnerabilities"));
                assertEquals("CVE-2026-1000", vulnerabilities.getColumns().getFirst().getCellData(2));
                assertEquals("8", vulnerabilities.getColumns().get(2).getCellData(2));
                vulnerabilities.getSelectionModel().select(2);
                var details = (TextArea) pane.lookup("#vulnerabilityDetail");
                assertTrue(details.getText().contains("pom.xml · compile · Transitiv"));
                assertTrue(details.getText().contains(
                        "fixture:artifact-1198:jar:1 → fixture:artifact-1200:jar:7 → fixture:artifact-1201:jar:8"));
                var kind = (ComboBox<?>) pane.lookup("#vulnerabilityKind");
                kind.getSelectionModel().select(1);
                assertEquals(2, vulnerabilities.getItems().size());
                kind.getSelectionModel().select(2);
                assertEquals(1, vulnerabilities.getItems().size());
                tabs.getSelectionModel().selectFirst();
                return null;
            });
            fx(() -> {
                assertFalse(stale.isVisible());
                assertEquals(List.of(directory.toString(), previousDirectory), savedHistory.getLast());
                assertTrue(view.repositoryStatus().getText().contains(selectedRepository.toString()));
                assertNull(scene.lookup("#refreshVersionsButton"));
                assertTrue(table.getSelectionModel().isEmpty());
                var search = (TextField) scene.lookup("#search");
                var references = (TableView<?>) scene.lookup("#references");
                search.setText("artifact-1198");
                assertEquals(1, table.getRoot().getChildren().size());
                assertBackground(table, ".tree-table-row-cell", 0, "#ffe0b5");
                table.getSelectionModel().select(0);
                var matchingRoot = table.getRoot();
                var matchingItem = table.getSelectionModel().getSelectedItem();
                search.setText("artifact-1198 jar");
                assertSame(matchingRoot, table.getRoot());
                assertSame(matchingItem, table.getSelectionModel().getSelectedItem());
                assertEquals("Neuere Versionen", table.getColumns().getLast().getText());
                assertBackground(versions, ".table-row-cell", versionIndex(versions, "1"), "#ffe0b5");
                assertTrue(((RadioButton) scene.lookup("#outgoingReferences")).isSelected());
                assertEquals(2, references.getItems().size());
                assertEquals("7", references.getColumns().getFirst().getCellData(0));
                assertEquals("fixture:artifact-1200:jar", references.getColumns().get(2).getCellData(0));
                assertEquals("8", references.getColumns().getFirst().getCellData(1));
                assertBackground(references, ".table-row-cell", 0, "#ffe0b5");
                assertBackground(references, ".table-row-cell", 1, "#ffd1d1");
                references.getSelectionModel().select(1);
                var details = (TextArea) scene.lookup("#referenceDetails");
                assertTrue(details.getText().contains(
                        "fixture:artifact-1198:jar:1 → fixture:artifact-1200:jar:7 → fixture:artifact-1201:8"));
                ((RadioButton) scene.lookup("#incomingReferences")).fire();
                assertFalse(references.getColumns().get(1).isVisible());
                assertEquals(2, references.getItems().size());
                assertEquals("3", references.getColumns().getFirst().getCellData(0));
                assertBackground(references, ".table-row-cell", 0, "#ffd1d1");
                return null;
            });
            await(() -> "4".equals(versions.getColumns().getFirst().getCellData(2)));
            await(() -> renderedRow(versions, ".table-row-cell", versionIndex(versions, "0.8"))
                    .getBackground().getFills().getLast().getFill().equals(Color.web("#ffd1d1")));
            await(() -> renderedRow(versions, ".table-row-cell", versionIndex(versions, "4"))
                    .getBackground().getFills().getLast().getFill().equals(Color.web("#ffe0b5")));
            int resolved = candidateRequests.get();
            var references = fx(() -> (TableView<?>) scene.lookup("#references"));
            fx(() -> {
                versions.getSelectionModel().select(versionIndex(versions, "4"));
                return null;
            });
            await(() -> references.getItems().size() == 2
                    && "11".equals(references.getColumns().get(1).getCellData(0))
                    && renderedCell(references, 1, 0)
                    .getPseudoClassStates().contains(javafx.css.PseudoClass.getPseudoClass("cve-transitive")));
            int scanned = alternativeScans.get();
            fx(() -> {
                references.getSelectionModel().select(1);
                var details = (TextArea) scene.lookup("#referenceDetails");
                assertTrue(details.getText().contains("Maven-Auswahl fixture:artifact-1203:jar:11"));
                assertTrue(details.getText().contains("Aufgelöster Pfad"));
                assertTrue(renderedRow(references, ".table-row-cell", 1).getPseudoClassStates()
                        .contains(javafx.css.PseudoClass.getPseudoClass("cve-direct")));
                assertEquals(resolved, candidateRequests.get());
                view.controller().refreshVulnerabilities();
                return null;
            });
            await(() -> alternativeScans.get() >= scanned + 2
                    && renderedCell(references, 1, 0)
                    .getPseudoClassStates().contains(javafx.css.PseudoClass.getPseudoClass("cve-transitive")));
            fx(() -> {
                assertEquals(resolved, candidateRequests.get());
                versions.getSelectionModel().select(versionIndex(versions, "0.8"));
                assertTrue(((RadioButton) scene.lookup("#outgoingReferences")).isSelected());
                return null;
            });
            await(() -> references.getItems().size() == 2
                    && "12".equals(references.getColumns().getFirst().getCellData(1))
                    && renderedCell(references, 1, 1)
                    .getPseudoClassStates().contains(javafx.css.PseudoClass.getPseudoClass("cve-direct")));
            fx(() -> {
                assertEquals("10", references.getColumns().getFirst().getCellData(0));
                assertEquals("11", references.getColumns().get(1).getCellData(1));
                assertEquals(Color.web("#ffd1d1"),
                        renderedCell(references, 1, 1).getBackground().getFills().getLast().getFill());
                assertEquals("Duplikat", references.getColumns().get(4).getCellData(1));
                assertUnmarked(references, ".table-row-cell", 1);
                assertFalse(renderedCell(references, 0, 1).getPseudoClassStates().contains(
                        javafx.css.PseudoClass.getPseudoClass("cve-direct")));
                assertBackground(references, ".table-row-cell", 0, "#ffe0b5");
                versions.getSelectionModel().select(versionIndex(versions, "1"));
                assertEquals("7", references.getColumns().getFirst().getCellData(0));
                assertEquals(3, versions.getItems().size());
                assertEquals("Ja", table.getColumns().getLast().getCellData(0));
                assertEquals("0.8", versions.getColumns().getFirst().getCellData(0));
                assertEquals("1", versions.getColumns().getFirst().getCellData(1));
                assertBackground(versions, ".table-row-cell", versionIndex(versions, "4"), "#ffe0b5");
                ((CheckBox) scene.lookup("#showStable")).fire();
                assertEquals("Nein", table.getColumns().getLast().getCellData(0));
                assertEquals(1, versions.getItems().size());
                assertEquals("1", versions.getColumns().getFirst().getCellData(0));
                ((CheckBox) scene.lookup("#showStable")).fire();
                ((TextField) scene.lookup("#search")).setText("artifact-1199");
                table.getSelectionModel().select(0);
                return null;
            });
            await(() -> "Nein".equals(table.getColumns().getLast().getCellData(0)));
            fx(() -> {
                assertEquals(1, versions.getItems().size());
                ((CheckBox) scene.lookup("#showPreReleases")).fire();
                assertEquals("6-RC1", versions.getColumns().getFirst().getCellData(1));
                assertBackground(versions, ".table-row-cell", 0, "#ffd1d1");
                assertBackground(table, ".tree-table-row-cell", 0, "#f5a3a3");
                assertEquals("Ja", table.getColumns().getLast().getCellData(0));
                return null;
            });
            await(() -> renderedRow(versions, ".table-row-cell", versionIndex(versions, "6-RC1"))
                    .getBackground().getFills().getLast().getFill().equals(Color.web("#ffd1d1")));
            fx(() -> {
                ((CheckBox) scene.lookup("#showPreReleases")).fire();
                ((TextField) scene.lookup("#search")).setText("artifact-1196");
                return null;
            });
            await(() -> "Nein".equals(table.getColumns().getLast().getCellData(0)));
            fx(() -> {
                var grouping = (CheckBox) scene.lookup("#groupArtifacts");
                var search = (TextField) scene.lookup("#search");
                var ungroupedRoot = table.getRoot();
                grouping.fire();
                var groupedRoot = table.getRoot();
                assertNotSame(ungroupedRoot, groupedRoot);
                var group = groupedRoot.getChildren().getFirst();
                assertEquals(1, group.getChildren().size());
                group.setExpanded(true);
                table.getSelectionModel().select(0);
                search.setText("artifact-1196 jar");
                assertSame(groupedRoot, table.getRoot());
                assertSame(group, table.getSelectionModel().getSelectedItem());
                assertTrue(group.isExpanded());
                grouping.fire();
                assertNotSame(groupedRoot, table.getRoot());
                var previousRoot = table.getRoot();
                search.setText("artifact-1197");
                assertNotSame(previousRoot, table.getRoot());
                table.getSelectionModel().select(0);
                return null;
            });
            await(() -> catalogStatus.getText().contains("nicht abrufbar"));
            await(() -> ((Label) scene.lookup("#catalogCveStatus")).getText().contains("1 ohne Prüfdaten"));
            fx(() -> {
                assertEquals("Unbekannt", table.getColumns().getLast().getCellData(0));
                assertEquals(1, versions.getItems().size());
                assertEquals("1", versions.getColumns().getFirst().getCellData(0));
                ((TextField) scene.lookup("#search")).setText("artifact-1198");
                table.getSelectionModel().select(0);
                return null;
            });
            await(() -> "4".equals(versions.getColumns().getFirst().getCellData(2)));
            var beforeReanalysis = fx(() -> {
                assertEquals(1, invocations.get());
                ((Button) scene.lookup("#scanButton")).fire();
                assertEquals("1", versions.getColumns().getFirst().getCellData(0));
                assertUnmarked(versions, ".table-row-cell", 0);
                return table.getRoot();
            });
            await(() -> "5".equals(versions.getColumns().getFirst().getCellData(2)));
            await(() -> ((Label) scene.lookup("#catalogCveStatus")).getText()
                    .equals("Eigene CVEs · 3 mit heutigem OSV-Stand geprüft"));
            fx(() -> {
                assertNotSame(beforeReanalysis, table.getRoot());
                assertUnmarked(versions, ".table-row-cell", versionIndex(versions, "5"));
                return null;
            });
            await(cancel::isDisabled);
            fx(() -> {
                var activityTable = (TableView<?>) tabs.getTabs().getLast().getContent();
                assertTrue(IntStream.range(0, activityTable.getItems().size()).anyMatch(index ->
                        "Versionssuche in Maven Central".equals(activityTable.getColumns().get(1).getCellData(index))
                        && "Unvollständig".equals(activityTable.getColumns().get(2).getCellData(index))
                        && activityTable.getColumns().get(3).getCellData(index).toString().contains("von 1.200")));
                return null;
            });
            int beforeOffline = catalogRequests.get();
            fx(() -> {
                ((Button) scene.lookup("#scanButton")).fire();
                return null;
            });
            await(() -> catalogStatus.getText().startsWith("Offline · Gespeicherte Versionen"));
            fx(() -> {
                assertEquals(beforeOffline, catalogRequests.get());
                assertEquals("Offline", table.getColumns().getLast().getCellData(0));
                assertTrue(catalogStatus.getText().contains("Abgerufen am 11.12.2026"));
                assertEquals(3, versions.getItems().size());
                assertEquals("0.8", versions.getColumns().getFirst().getCellData(0));
                assertEquals("1", versions.getColumns().getFirst().getCellData(1));
                assertEquals("5", versions.getColumns().getFirst().getCellData(2));
                ((TextField) scene.lookup("#search")).clear();
                ((Button) scene.lookup("#scanButton")).fire();
                return null;
            });
            assertTrue(entered.await(6, TimeUnit.SECONDS));
            fx(() -> {
                assertTrue(stale.isVisible());
                assertEquals(1_200, table.getRoot().getChildren().size());
                var activityTab = tabs.getTabs().getLast();
                tabs.getSelectionModel().select(activityTab);
                var activityTable = (TableView<?>) activityTab.getContent();
                assertTrue(activityTab.getText().startsWith("Hintergrundprozesse ("));
                assertEquals("Projektanalyse", activityTable.getColumns().get(1).getCellData(0));
                assertEquals("Läuft", activityTable.getColumns().get(2).getCellData(0));
                assertEquals("Maven-Dependency-Bäume · 17 POMs verarbeitet",
                        activityTable.getColumns().get(3).getCellData(0));
                ((Button) scene.lookup("#cancelButton")).fire();
                assertEquals("Abgebrochen", ((Label) scene.lookup("#status")).getText());
                assertEquals("Abgebrochen", activityTable.getColumns().get(2).getCellData(0));
                tabs.getSelectionModel().selectFirst();
                ((ComboBox<?>) scene.lookup("#projectPath")).getEditor().setText(directory.resolve("other").toString());
                assertEquals(2, savedHistory.size());
                assertTrue(table.getRoot().getChildren().isEmpty());
                assertTrue(((TableView<?>) scene.lookup("#versions")).getItems().isEmpty());
                view.controller().close();
                view.stage().close();
                return null;
            });
            assertTrue(interrupted.await(5, TimeUnit.SECONDS));
        } finally {
            unblock.countDown();
            executor.shutdownNow();
            catalogExecutor.shutdownNow();
        }
    }

    @Test
    void previewsDowngradeCancelsAndRefreshesAfterConfirmedSave() throws Exception {
        Path pom = Files.writeString(directory.resolve("pom.xml"), "2.0");
        var invocations = new AtomicInteger();
        var saved = new AtomicInteger();
        var published = new CountDownLatch(1);
        var previewStarted = new CountDownLatch(1);
        var previewCancelled = new CountDownLatch(1);
        var previews = new AtomicInteger();
        var workflow = new VersionEditWorkflow() {
            @Override
            public VersionEditPlan preview(Request request, BooleanSupplier cancelled) {
                assertFalse(Platform.isFxApplicationThread());
                assertEquals("1.5", request.target());
                assertEquals(VersionEditPlan.Scope.SELECTED_POM, request.scope());
                if (previews.incrementAndGet() == 1) {
                    previewStarted.countDown();
                    try {
                        published.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException exception) {
                        previewCancelled.countDown();
                    }
                }
                return new VersionEditPlan(request.root(), request.library(), request.target(), request.scope(),
                        List.of(new FileEdit(Path.of("pom.xml"), "2.0", "1.5")),
                        List.of(new ModuleVersion(Path.of("pom.xml"), "2.0", "1.5", Optional.of(Path.of("pom.xml")))),
                        Map.of(), new Resolution(true, List.of(new ResolvedChange(Path.of("pom.xml"),
                                new ArtifactKey("fixture", "transitive", "jar", Optional.empty()),
                                List.of(), List.of("3")))));
            }

            @Override
            public void apply(VersionEditPlan plan) throws java.io.IOException {
                assertFalse(Platform.isFxApplicationThread());
                new VersionEditWriter().apply(plan);
                saved.incrementAndGet();
            }
        };
        var analysis = new ProjectAnalysisService((path, run) -> {
            String version = saved.get() == 0 ? "2.0" : "1.5";
            invocations.incrementAndGet();
            var project = new ProjectPom(path, Optional.of("fixture:app:1"), Optional.of("jar"),
                    List.of(), ModelStatus.RESOLVED, List.of(), List.of());
            return new ProjectTreeReader.Result(List.of(new DependencyTreeGraph.Module(path,
                    List.of(entry(-1, 0, version)))), List.of(), Optional.empty(), List.of(project), false);
        });
        var executor = Executors.newSingleThreadExecutor();
        var catalogExecutor = Executors.newSingleThreadExecutor();
        View view = fx(() -> {
            var messages = ResourceBundle.getBundle("de.mdua.messages", Locale.GERMAN);
            var loader = new FXMLLoader(MainApplication.class.getResource("main-view.fxml"), messages);
            var controller = new MainController(analysis, executor, messages, catalogExecutor,
                    artifact -> new CentralVersionLookup.Result(CentralVersionLookup.Status.LOADED, Set.of("1.5", "2.0")),
                    List.of(), ignored -> {}, Optional.of(workflow));
            loader.setController(controller);
            loader.setControllerFactory(type -> {
                if (type == ReferencePaneController.class) {
                    return new ReferencePaneController(messages);
                }
                if (type == VulnerabilityPaneController.class) {
                    return new VulnerabilityPaneController(messages, catalogExecutor, keys -> {
                        assertFalse(Platform.isFxApplicationThread());
                        var hit = new OsvScanner.Check(OsvScanner.State.LOCAL, Optional.empty(),
                                List.of(new OsvAdvisory(List.of("CVE-2026-1000"), "Fixture", List.of(),
                                        List.of(), List.of())));
                        return keys.stream().filter(key -> key.version().equals("2.0") || key.version().equals("3"))
                                .collect(java.util.stream.Collectors.toMap(key -> key, key -> hit));
                    }, url -> {});
                }
                return new VersionPaneController(messages);
            });
            var stage = new Stage();
            ApplicationIcon.installOn(stage);
            var scene = new Scene(loader.load(), 1150, 720);
            stage.setScene(scene);
            stage.show();
            ((ComboBox<?>) scene.lookup("#projectPath")).getEditor().setText(directory.toString());
            ((Button) scene.lookup("#scanButton")).fire();
            return new View(stage, controller, (Label) scene.lookup("#localRepositoryStatus"));
        });
        try {
            var scene = fx(view.stage()::getScene);
            var dependencies = fx(() -> (TreeTableView<?>) scene.lookup("#dependencies"));
            await(() -> dependencies.getExpandedItemCount() == 1);
            fx(() -> {
                dependencies.getSelectionModel().selectFirst();
                return null;
            });
            var versions = fx(() -> (TableView<?>) scene.lookup("#versions"));
            await(() -> versions.getItems().size() == 2 && !scene.lookup("#editVersion").isDisabled());
            fx(() -> {
                versions.getSelectionModel().select(versionIndex(versions, "1.5"));
                ((Button) scene.lookup("#editVersion")).fire();
                var dialog = (Stage) versionDialog(view.stage());
                assertEquals(List.of(16, 24, 32, 48, 64, 128, 256), view.stage().getIcons().stream()
                        .map(icon -> (int) icon.getWidth()).toList());
                assertEquals(view.stage().getIcons(), dialog.getIcons());
                var target = (TextField) dialog.getScene().lookup("#target");
                assertEquals("1.5", target.getText());
                assertEquals(Color.web("#fffefa"), target.getBackground().getFills().getLast().getFill());
                ((Button) dialog.getScene().lookup("#versionEditNext")).fire();
                return null;
            });
            assertTrue(previewStarted.await(5, TimeUnit.SECONDS));
            fx(() -> {
                var dialog = versionDialog(view.stage());
                ((Button) dialog.getScene().lookup("#versionEditCancel")).fire();
                return null;
            });
            assertTrue(previewCancelled.await(5, TimeUnit.SECONDS));
            assertEquals("2.0", Files.readString(pom));
            fx(() -> {
                ((Button) scene.lookup("#editVersion")).fire();
                var dialog = versionDialog(view.stage());
                ((Button) dialog.getScene().lookup("#versionEditNext")).fire();
                return null;
            });
            await(() -> {
                var dialog = versionDialog(view.stage());
                return ((Button) dialog.getScene().lookup("#versionEditNext")).getText().equals("Übernehmen");
            });
            await(() -> {
                var dialogScene = versionDialog(view.stage()).getScene();
                var tabs = (TabPane) dialogScene.lookup("#previewTabs");
                var findings = tabs.getTabs().get(3).getContent().lookup("#previewVulnerabilities");
                return ((TableView<?>) findings).getItems().size() == 2;
            });
            fx(() -> {
                var dialog = versionDialog(view.stage());
                var dialogScene = dialog.getScene();
                var tabs = (TabPane) dialogScene.lookup("#previewTabs");
                var modules = (TableView<?>) dialogScene.lookup("#modules");
                assertEquals("1.5", modules.getColumns().get(2).getCellData(0));
                assertEquals(Color.web("#ffd1d1"), renderedCell(modules, 1).getBackground().getFills().getLast().getFill());
                assertFalse(renderedCell(modules, 2).getPseudoClassStates().contains(
                        javafx.css.PseudoClass.getPseudoClass("cve-direct")));
                tabs.getSelectionModel().select(2);
                var transitives = (TableView<?>) tabs.getTabs().get(2).getContent();
                assertEquals(Color.web("#ffd1d1"),
                        renderedCell(transitives, 1).getBackground().getFills().getLast().getFill());
                tabs.getSelectionModel().select(3);
                assertEquals("Schwachstellen", tabs.getSelectionModel().getSelectedItem().getText());
                var findings = (TableView<?>) tabs.getTabs().get(3).getContent().lookup("#previewVulnerabilities");
                assertEquals("CVE-2026-1000", findings.getColumns().getFirst().getCellData(0));
                assertEquals("2.0", findings.getColumns().get(2).getCellData(0));
                assertEquals("fixture:transitive", findings.getColumns().get(1).getCellData(1));
                assertEquals("3", findings.getColumns().get(2).getCellData(1));
                assertEquals(0, saved.get());
                ((Button) dialog.getScene().lookup("#versionEditNext")).fire();
                return null;
            });
            await(() -> ((Label) scene.lookup("#status")).getText().contains("gespeichert")
                    && !scene.lookup("#scanButton").isDisabled());
            assertEquals("1.5", Files.readString(pom));
            assertEquals(2, invocations.get());
        } finally {
            published.countDown();
            fx(() -> {
                view.controller().close();
                view.stage().close();
                return null;
            });
            executor.shutdownNow();
            catalogExecutor.shutdownNow();
        }
    }

    private static Window versionDialog(Stage owner) {
        return Window.getWindows().stream().filter(window -> window != owner && window.isShowing()
                && window.getScene().lookup("#versionEditNext") != null).findFirst().orElseThrow();
    }

    private static int versionIndex(TableView<?> versions, String version) {
        return IntStream.range(0, versions.getItems().size())
                .filter(index -> version.equals(versions.getColumns().getFirst().getCellData(index)))
                .findFirst().orElseThrow();
    }

    private static DependencyTreeGraph.Entry entry(int parent, int artifact, String version) {
        var key = new ArtifactKey("fixture", "artifact-" + artifact, "jar", Optional.empty());
        return new DependencyTreeGraph.Entry(parent, new ArtifactVersion(key, version), "compile",
                Optional.empty(), false, Optional.empty());
    }

    private static void assertBackground(Parent table, String selector, int index, String color) {
        var row = renderedRow(table, selector, index);
        assertEquals(Color.web(color), row.getBackground().getFills().getLast().getFill());
    }

    private static TableCell<?, ?> renderedCell(TableView<?> table, int columnIndex) {
        return renderedCell(table, columnIndex, 0);
    }

    private static TableCell<?, ?> renderedCell(TableView<?> table, int columnIndex, int rowIndex) {
        table.getScene().getRoot().applyCss();
        table.getScene().getRoot().layout();
        var column = table.getColumns().get(columnIndex);
        for (var node : table.lookupAll(".table-cell")) {
            if (node instanceof TableCell<?, ?> cell && cell.getIndex() == rowIndex
                    && cell.getTableColumn() == column && !cell.isEmpty()) {
                return cell;
            }
        }
        throw new AssertionError("Missing rendered cell in column " + column.getText());
    }

    private static void assertUnmarked(Parent table, String selector, int index) {
        var row = renderedRow(table, selector, index);
        assertFalse(row.getPseudoClassStates().stream().anyMatch(state -> state.getPseudoClassName().startsWith("cve-")));
    }

    private static IndexedCell<?> renderedRow(Parent table, String selector, int index) {
        table.getScene().getRoot().applyCss();
        table.getScene().getRoot().layout();
        return table.lookupAll(selector).stream().map(node -> (IndexedCell<?>) node)
                .filter(row -> row.getIndex() == index && !row.isEmpty()).findFirst().orElseThrow();
    }

    private static void await(BooleanSupplier condition) throws Exception {
        for (int attempt = 0; attempt < 120; attempt++) {
            if (fx(condition::getAsBoolean)) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("JavaFX condition did not become true");
    }

    private static <T> T fx(Callable<T> operation) throws Exception {
        var task = new FutureTask<>(operation);
        Platform.runLater(task);
        return task.get(8, TimeUnit.SECONDS);
    }

    private record View(Stage stage, MainController controller, Label repositoryStatus) {
    }
}
