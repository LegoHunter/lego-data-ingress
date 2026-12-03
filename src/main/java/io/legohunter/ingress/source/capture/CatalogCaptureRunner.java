package io.legohunter.ingress.source.capture;

import lombok.extern.slf4j.Slf4j;

import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Runs one capture, one run at a time in this instance, records its metrics and keeps the last result. A
 * scheduled job and the on-demand endpoint both start a run in the background through {@link #start}, because
 * a capture can take far longer than a request or the scheduler's shared thread should be held.
 *
 * @param <R> the capture's result
 */
@Slf4j
public class CatalogCaptureRunner<R> {
    private final CatalogCapture<R> capture;
    private final CatalogCaptureMetrics metrics;
    private final Executor executor;
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicReference<R> lastResult = new AtomicReference<>();

    public CatalogCaptureRunner(CatalogCapture<R> capture, CatalogCaptureMetrics metrics, Executor executor) {
        this.capture = capture;
        this.metrics = metrics;
        this.executor = executor;
        metrics.register(capture.metricSource(), capture.attentionKinds().toArray(String[]::new));
    }

    public String endpointName() {
        return capture.endpointName();
    }

    /** Runs a capture and waits for it. Empty when a run is already under way. */
    public Optional<R> run(boolean apply, boolean force) {
        if (!running.compareAndSet(false, true)) {
            log.warn("catalog_capture.already_running source={}", capture.metricSource());
            return Optional.empty();
        }
        return Optional.of(runHoldingTheFlag(apply, force));
    }

    /** Starts a capture in the background. False when a run is already under way. */
    public boolean start(boolean apply, boolean force) {
        if (!running.compareAndSet(false, true)) {
            return false;
        }
        try {
            executor.execute(() -> runHoldingTheFlag(apply, force));
        } catch (RuntimeException e) {
            running.set(false);
            throw e;
        }
        return true;
    }

    public Status<R> status() {
        return new Status<>(running.get(), lastResult.get());
    }

    private R runHoldingTheFlag(boolean apply, boolean force) {
        try {
            R result = capture.capture(apply, force);
            lastResult.set(result);
            CaptureSummary summary = capture.summarize(result);
            metrics.recordRun(capture.metricSource(), summary.outcomeTag(), !apply || summary.countOnly(),
                    summary.failed(), summary.finishedAt(), summary.entries(), summary.attention());
            return result;
        } finally {
            running.set(false);
        }
    }

    /**
     * @param running    whether a run is under way in this instance
     * @param lastResult the last finished run of this instance since it started, or null
     */
    public record Status<R>(boolean running, R lastResult) {
    }
}
