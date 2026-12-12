package de.mdua.ui;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.ResourceBundle;
import java.util.concurrent.Executor;
import java.util.function.Function;
import javafx.application.Platform;
import javafx.beans.Observable;
import javafx.beans.property.ReadOnlyIntegerWrapper;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.beans.property.SimpleObjectProperty;
import javafx.beans.value.ObservableValue;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.collections.transformation.SortedList;
import javafx.concurrent.Task;
import javafx.scene.control.TableCell;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.control.Tab;
import javafx.scene.control.Tooltip;

public final class BackgroundActivities {
    private static final int HISTORY_LIMIT = 60;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss");

    public enum State {
        QUEUED, RUNNING, COMPLETE, PARTIAL, FAILED, CANCELLED;

        private boolean finished() {
            return this != QUEUED && this != RUNNING;
        }
    }

    private final ResourceBundle messages;
    private final ObservableList<Activity> entries = FXCollections.observableArrayList(
            activity -> new Observable[] {activity.state});
    private final ArrayDeque<Activity> history = new ArrayDeque<>();
    private final ReadOnlyIntegerWrapper activeCount = new ReadOnlyIntegerWrapper();
    private long nextSequence;

    public BackgroundActivities(ResourceBundle messages) {
        this.messages = messages;
    }

    void showIn(Tab tab, TableView<Activity> table, TableColumn<Activity, String> time,
            TableColumn<Activity, String> name, TableColumn<Activity, String> state,
            TableColumn<Activity, String> detail) {
        var sorted = new SortedList<>(entries, Comparator
                .comparing((Activity activity) -> activity.state.get().finished())
                .thenComparing(Comparator.comparingLong((Activity activity) -> activity.sequence).reversed()));
        table.setItems(sorted);
        table.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
        column(time, activity -> new ReadOnlyStringWrapper(activity.time));
        column(name, activity -> new ReadOnlyStringWrapper(activity.name));
        column(state, activity -> activity.state.map(value -> text("activities.state." + value)));
        column(detail, activity -> activity.detail);
        tab.textProperty().bind(activeCount.map(count -> count.intValue() == 0 ? text("activities.title")
                : text("activities.title.active").formatted(count.intValue())));
    }

    private static void column(TableColumn<Activity, String> column,
            Function<Activity, ObservableValue<String>> value) {
        column.setSortable(false);
        column.setCellValueFactory(cell -> value.apply(cell.getValue()));
        column.setCellFactory(ignored -> new TableCell<>() {
            @Override
            protected void updateItem(String item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty ? null : item);
                setTooltip(empty || item == null || item.isBlank() ? null : new Tooltip(item));
            }
        });
    }

    public Activity add(String nameKey, String detail) {
        var activity = new Activity(text(nameKey), detail);
        onFx(() -> {
            activity.sequence = ++nextSequence;
            entries.add(activity);
            activeCount.set(activeCount.get() + 1);
        });
        return activity;
    }

    public <T> void track(Task<T> task, String nameKey, String detail) {
        track(task, nameKey, detail, result -> State.COMPLETE);
    }

    <T> void track(Task<T> task, String nameKey, String detail, Function<T, State> outcome) {
        var activity = add(nameKey, detail);
        task.messageProperty().addListener((property, previous, message) -> {
            if (!message.isBlank()) {
                activity.update(State.RUNNING, message);
            }
        });
        task.stateProperty().addListener((property, previous, state) -> {
            switch (state) {
                case RUNNING -> activity.update(State.RUNNING);
                case SUCCEEDED -> activity.update(outcome.apply(task.getValue()));
                case FAILED -> activity.update(State.FAILED);
                case CANCELLED -> activity.update(State.CANCELLED);
                default -> { }
            }
        });
    }

    public Executor tracking(Executor executor, String nameKey) {
        return command -> {
            if (command instanceof Task<?> task) {
                track(task, nameKey, "");
            }
            executor.execute(command);
        };
    }

    private String text(String key) {
        return messages.getString(key);
    }

    private static void onFx(Runnable action) {
        if (Platform.isFxApplicationThread()) {
            action.run();
        } else {
            Platform.runLater(action);
        }
    }

    public final class Activity {
        private final String time = LocalTime.now().format(TIME);
        private final String name;
        private final SimpleObjectProperty<State> state = new SimpleObjectProperty<>(State.QUEUED);
        private final ReadOnlyStringWrapper detail;
        private long sequence;

        private Activity(String name, String detail) {
            this.name = name;
            this.detail = new ReadOnlyStringWrapper(detail);
        }

        public void update(State state) {
            update(state, null);
        }

        public void update(State state, String detail) {
            onFx(() -> {
                if (this.state.get().finished()) {
                    return;
                }
                if (detail != null) {
                    this.detail.set(detail);
                }
                this.state.set(state);
                if (state.finished()) {
                    activeCount.set(activeCount.get() - 1);
                    history.addLast(this);
                    if (history.size() > HISTORY_LIMIT) {
                        entries.remove(history.removeFirst());
                    }
                }
            });
        }
    }
}
