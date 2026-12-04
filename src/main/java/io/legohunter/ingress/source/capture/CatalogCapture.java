package io.legohunter.ingress.source.capture;

import java.util.List;

/**
 * One hands-off capture of a catalog from its source into the uploads bucket. The shared
 * {@link CatalogCaptureRunner} runs it, and {@link CatalogCaptureController} starts it by hand.
 *
 * @param <R> the result of a run, shown by the status endpoint as it is
 */
public interface CatalogCapture<R> {

    /** The {@code source} label of this capture's metrics, for example {@code lego_wooden_toys}. */
    String metricSource();

    /** The last part of this capture's endpoint address, for example {@code lego-wooden-toys}. */
    String endpointName();

    /** Kinds of things a run can report for a person to look at; each gets a gauge. */
    default List<String> attentionKinds() {
        return List.of();
    }

    /**
     * Runs the capture and waits for it.
     *
     * @param apply false for a dry run, which reads the source and the database and writes nothing
     * @param force for a capture that can find nothing changed: write anyway
     */
    R capture(boolean apply, boolean force);

    CaptureSummary summarize(R result);
}
