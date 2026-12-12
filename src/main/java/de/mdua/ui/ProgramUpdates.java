package de.mdua.ui;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.ResourceBundle;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import javafx.application.Platform;
import javafx.concurrent.Task;
import javafx.scene.Parent;
import javafx.scene.control.Alert;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Dialog;
import javafx.scene.control.Menu;
import javafx.scene.control.MenuBar;
import javafx.scene.control.MenuItem;
import javafx.scene.control.ProgressBar;
import javafx.stage.Stage;

/** Connects installed launches to the setup and update launcher. */
public final class ProgramUpdates {
    private static final Pattern VERSION = Pattern.compile("(0|[1-9][0-9]{0,8})(\\.(0|[1-9][0-9]{0,8})){2}");
    private static final String RELEASES = "https://github.com/m-teschner/maven-dependency-update-analyzer/releases/tag/v";

    private final Path root;
    private final Path session;
    private final String version;
    private final Stage stage;
    private final Parent content;
    private final ResourceBundle messages;
    private final BackgroundActivities activities;
    private final Consumer<String> openDocument;
    private final MenuItem check;
    private Task<String> running;
    private Dialog<Void> progress;

    public ProgramUpdates(Stage stage, Parent content, ResourceBundle messages, Consumer<String> openDocument,
            BackgroundActivities activities) {
        this.stage = stage;
        this.content = content;
        this.messages = messages;
        this.openDocument = openDocument;
        this.activities = activities;
        root = propertyPath("mdua.install.root");
        session = propertyPath("mdua.install.session");
        version = System.getProperty("mdua.install.version", "");
        check = new MenuItem(text("programUpdate.check"));
        check.setOnAction(event -> check());
    }

    public boolean installed() {
        return root != null && session != null && VERSION.matcher(version).matches();
    }

    public MenuBar menu() {
        return new MenuBar(new Menu(text("programUpdate.help"), null, check));
    }

    public void afterShow(Runnable startBackgroundWork) {
        if (installed()) {
            long supervisor = Long.getLong("mdua.install.supervisor", -1L);
            if (supervisor > 0) {
                ProcessHandle.of(supervisor).ifPresentOrElse(
                        handle -> handle.onExit().thenRun(() -> Platform.runLater(Platform::exit)), Platform::exit);
            }
        }
        if (!installed() || !Boolean.getBoolean("mdua.install.activation")) {
            startBackgroundWork.run();
            String failedVersion = System.getProperty("mdua.install.failedVersion", "");
            if (installed() && VERSION.matcher(failedVersion).matches()) {
                Platform.runLater(() -> show(Alert.AlertType.WARNING,
                        text("programUpdate.restarted").formatted(failedVersion, version)));
            }
            return;
        }
        content.setDisable(true);
        Platform.runLater(() -> runTask(new Task<>() {
            @Override
            protected String call() throws Exception {
                signal("ready", version);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(50);
                Path pointer = root.resolve("current-version.txt");
                while (System.nanoTime() < deadline) {
                    if (Files.isRegularFile(pointer) && Files.size(pointer) <= 128
                            && Files.readAllLines(pointer).stream().findFirst().orElse("").equals(version)) {
                        return version;
                    }
                    Thread.sleep(100);
                }
                throw new IOException(text("programUpdate.activationFailed"));
            }
        }, "activities.program.activation", "", ignored -> startBackgroundWork.run(), failure -> Platform.exit()));
    }

    public void close() {
        if (running != null) {
            running.cancel(true);
        }
    }

    private void check() {
        runWithProgress(command("check", ""), "activities.program.check", text("programUpdate.checking"), result -> {
            switch (result) {
                case "current" -> show(Alert.AlertType.INFORMATION, text("programUpdate.current").formatted(version));
                case "unpublished" -> show(Alert.AlertType.INFORMATION, text("programUpdate.unpublished"));
                default -> offer(result);
            }
        });
    }

    private void offer(String candidate) {
        if (!VERSION.matcher(candidate).matches()) {
            showFailure(null);
            return;
        }
        var install = new ButtonType(text("programUpdate.install"));
        var notes = new ButtonType(text("programUpdate.notes"));
        var offer = alert(Alert.AlertType.CONFIRMATION, text("programUpdate.available").formatted(version, candidate),
                install, notes, ButtonType.CANCEL);
        offer.showAndWait().ifPresent(choice -> {
            if (choice == notes) {
                openDocument.accept(RELEASES + candidate);
            } else if (choice == install) {
                runWithProgress(command("prepare", candidate), "activities.program.prepare",
                        text("programUpdate.preparing"), ignored -> requestRestart(candidate));
            }
        });
    }

    private void requestRestart(String candidate) {
        try {
            signal("request", candidate);
            Platform.exit();
        } catch (IOException exception) {
            showFailure(exception);
        }
    }

    private Task<String> command(String action, String candidate) {
        return new Task<>() {
            @Override
            protected String call() throws Exception {
                var args = launcherCommand();
                args.addAll(List.of(action, "-root", root.toString()));
                if (!candidate.isEmpty()) {
                    args.addAll(List.of("-version", candidate));
                }
                Process process = new ProcessBuilder(args).redirectErrorStream(true).start();
                try {
                    if (!process.waitFor(12, TimeUnit.MINUTES)) {
                        throw new IOException(text("programUpdate.timeout"));
                    }
                    String output = new String(process.getInputStream().readNBytes(4096), StandardCharsets.UTF_8).strip();
                    if (process.exitValue() != 0) {
                        throw new IOException(output);
                    }
                    return output;
                } finally {
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly();
                }
            }
        };
    }

    private List<String> launcherCommand() {
        boolean windows = java.io.File.separatorChar == '\\';
        Path launcher = root.resolve(windows ? "mdua.ps1" : "mdua.sh");
        if (!Files.isRegularFile(launcher)) {
            return new ArrayList<>(List.of(root.resolve(windows ? "mdua.exe" : "mdua").toString()));
        }
        if (windows) {
            String powershell = Path.of(System.getenv("SystemRoot"), "System32", "WindowsPowerShell", "v1.0",
                    "powershell.exe").toString();
            return new ArrayList<>(List.of(powershell, "-NoProfile", "-ExecutionPolicy", "Bypass", "-File",
                    launcher.toString()));
        }
        return new ArrayList<>(List.of("/bin/sh", launcher.toString()));
    }

    private void runTask(Task<String> task, String nameKey, String detail,
            Consumer<String> onSuccess, Consumer<Throwable> onFailure) {
        running = task;
        content.setDisable(true);
        check.setDisable(true);
        task.setOnSucceeded(event -> {
            finish();
            onSuccess.accept(task.getValue());
        });
        task.setOnFailed(event -> {
            finish();
            onFailure.accept(task.getException());
        });
        task.setOnCancelled(event -> finish());
        activities.track(task, nameKey, detail);
        Thread.ofVirtual().name("program-update").start(task);
    }

    private void runWithProgress(Task<String> task, String nameKey, String message, Consumer<String> onSuccess) {
        progress = new Dialog<>();
        progress.initOwner(stage);
        progress.setTitle(text("programUpdate.check"));
        progress.setHeaderText(message);
        ProgressBar bar = new ProgressBar();
        bar.setMaxWidth(Double.MAX_VALUE);
        progress.getDialogPane().setContent(bar);
        progress.getDialogPane().getButtonTypes().add(ButtonType.CANCEL);
        progress.setOnCloseRequest(event -> task.cancel(true));
        progress.show();
        runTask(task, nameKey, message, onSuccess, this::showFailure);
    }

    private void finish() {
        running = null;
        if (progress != null) {
            progress.setOnCloseRequest(null);
            progress.close();
            progress = null;
        }
        content.setDisable(false);
        check.setDisable(false);
    }

    private void signal(String name, String value) throws IOException {
        Path temporary = Files.createTempFile(session, "signal-", ".tmp");
        try {
            Files.writeString(temporary, value);
            Files.move(temporary, session.resolve(name), StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private void showFailure(Throwable failure) {
        String header = text("programUpdate.failed");
        show(Alert.AlertType.ERROR, failure == null ? header : header + "\n" + failure.getMessage());
    }

    private void show(Alert.AlertType type, String message) {
        alert(type, message, ButtonType.OK).showAndWait();
    }

    private Alert alert(Alert.AlertType type, String message, ButtonType... buttons) {
        var alert = new Alert(type, message, buttons);
        alert.initOwner(stage);
        alert.setTitle(text("programUpdate.check"));
        alert.setHeaderText(null);
        return alert;
    }

    private String text(String key) {
        return messages.getString(key);
    }

    private static Path propertyPath(String name) {
        String value = System.getProperty(name);
        return value == null || value.isBlank() ? null : Path.of(value);
    }
}
