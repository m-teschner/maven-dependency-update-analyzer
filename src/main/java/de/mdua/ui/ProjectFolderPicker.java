package de.mdua.ui;

import java.nio.file.Path;
import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.Skin;
import javafx.scene.control.Tooltip;
import javafx.scene.control.skin.ComboBoxListViewSkin;
import javafx.scene.input.MouseButton;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;

public final class ProjectFolderPicker extends ComboBox<String> {
    private boolean updatingHistory;
    private Consumer<List<String>> saveHistory;

    void configure(List<String> folders, Consumer<List<String>> saveHistory, String removeLabel,
            Runnable onInputChanged) {
        this.saveHistory = saveHistory;
        getItems().setAll(folders);
        setCellFactory(list -> new HistoryCell(removeLabel));
        getEditor().textProperty().addListener((property, before, value) -> {
            if (!updatingHistory) {
                onInputChanged.run();
            }
        });
    }

    void remember(Path folder) {
        String path = folder.toString();
        var folders = new ArrayList<>(getItems());
        folders.removeIf(entry -> folder.equals(Path.of(entry)));
        folders.addFirst(path);
        updateHistory(folders);
    }

    @Override
    protected Skin<?> createDefaultSkin() {
        var skin = new ComboBoxListViewSkin<>(this);
        skin.setHideOnClick(false);
        ((Region) skin.getPopupContent()).prefWidthProperty().bind(widthProperty());
        return skin;
    }

    private void updateHistory(List<String> folders) {
        if (getItems().equals(folders)) {
            return;
        }
        var editor = getEditor();
        String text = editor.getText();
        int anchor = editor.getAnchor();
        int caret = editor.getCaretPosition();
        updatingHistory = true;
        try {
            getItems().setAll(folders);
            if (!text.equals(editor.getText())) {
                editor.setText(text);
                editor.selectRange(anchor, caret);
            }
        } finally {
            updatingHistory = false;
        }
        saveHistory.accept(List.copyOf(folders));
    }

    private final class HistoryCell extends ListCell<String> {
        private final Label folder = new Label();
        private final Button remove = new Button("×");
        private final HBox row = new HBox(8, folder, remove);
        private final String removeLabel;

        private HistoryCell(String removeLabel) {
            this.removeLabel = removeLabel;
            folder.getStyleClass().add("project-history-path");
            folder.setMinWidth(0);
            folder.setMaxWidth(Double.MAX_VALUE);
            HBox.setHgrow(folder, Priority.ALWAYS);
            row.setAlignment(Pos.CENTER_LEFT);
            remove.setFocusTraversable(false);
            remove.getStyleClass().add("project-history-remove");
            remove.setOnAction(event -> {
                var folders = new ArrayList<>(getItems());
                folders.remove(getItem());
                updateHistory(folders);
            });
            setOnMouseReleased(event -> {
                if (!isEmpty() && event.getButton() == MouseButton.PRIMARY) {
                    hide();
                }
            });
        }

        @Override
        protected void updateItem(String item, boolean empty) {
            super.updateItem(item, empty);
            folder.setText(item);
            setAccessibleText(item);
            setGraphic(empty ? null : row);
            String label = empty ? null : MessageFormat.format(removeLabel, item);
            remove.setAccessibleText(label);
            remove.setTooltip(empty ? null : new Tooltip(label));
            folder.setTooltip(empty ? null : new Tooltip(item));
        }
    }
}
