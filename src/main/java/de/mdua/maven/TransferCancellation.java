package de.mdua.maven;

import de.mdua.app.AnalysisMetrics;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.eclipse.aether.transfer.AbstractTransferListener;
import org.eclipse.aether.transfer.TransferCancelledException;
import org.eclipse.aether.transfer.TransferEvent;

final class TransferCancellation extends AbstractTransferListener {
    private final BooleanSupplier cancelled;
    private final AnalysisMetrics metrics;
    private final Consumer<TransferEvent> completed;

    TransferCancellation(BooleanSupplier cancelled, AnalysisMetrics metrics, Consumer<TransferEvent> completed) {
        this.cancelled = cancelled;
        this.metrics = metrics;
        this.completed = completed;
    }

    @Override
    public void transferInitiated(TransferEvent event) throws TransferCancelledException {
        check();
        metrics.transfer();
    }

    @Override
    public void transferStarted(TransferEvent event) throws TransferCancelledException {
        check();
    }

    @Override
    public void transferProgressed(TransferEvent event) throws TransferCancelledException {
        check();
    }

    @Override
    public void transferFailed(TransferEvent event) {
        for (Throwable cause = event.getException(); cause != null; cause = cause.getCause()) {
            if (cause instanceof SocketTimeoutException || cause instanceof HttpTimeoutException) {
                metrics.timeout();
                return;
            }
        }
    }

    @Override
    public void transferSucceeded(TransferEvent event) {
        if (!cancelled.getAsBoolean() && !Thread.currentThread().isInterrupted()) {
            completed.accept(event);
        }
    }

    private void check() throws TransferCancelledException {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
            throw new TransferCancelledException("Analysis cancelled");
        }
    }
}
