package de.mdua.ui;

import java.util.List;
import java.util.Objects;
import javafx.scene.image.Image;
import javafx.stage.Stage;

public final class ApplicationIcon {
    private static final List<Image> IMAGES = List.of(16, 24, 32, 48, 64, 128, 256).stream()
            .map(size -> "/de/mdua/icons/app-" + size + ".png")
            .map(path -> Objects.requireNonNull(ApplicationIcon.class.getResource(path), path))
            .map(resource -> new Image(resource.toExternalForm()))
            .toList();

    private ApplicationIcon() {
    }

    public static void installOn(Stage stage) {
        stage.getIcons().setAll(IMAGES);
    }
}
