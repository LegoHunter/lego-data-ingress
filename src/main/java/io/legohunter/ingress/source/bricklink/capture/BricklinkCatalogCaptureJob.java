package io.legohunter.ingress.source.bricklink.capture;

import io.legohunter.ingress.source.capture.CatalogCaptureRunner;
import io.legohunter.ingress.source.capture.file.CatalogFileCaptureResult;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * The scheduled capture of BrickLink's catalog files. It starts the run in the background and returns, so the
 * downloads and the wait for the categories to load do not hold the scheduler's thread, which the other jobs
 * share. The lock is therefore held only for {@code lock-at-least-for}: long enough that a second instance
 * does not start the same run.
 */
@Component
@ConditionalOnProperty(
        prefix = BricklinkCatalogCaptureProperties.PREFIX,
        name = {"enabled", "scheduled.enabled"},
        havingValue = "true"
)
public class BricklinkCatalogCaptureJob {
    private final CatalogCaptureRunner<CatalogFileCaptureResult> runner;

    public BricklinkCatalogCaptureJob(
            @Qualifier(BricklinkCatalogCaptureConfiguration.RUNNER)
            CatalogCaptureRunner<CatalogFileCaptureResult> runner) {
        this.runner = runner;
    }

    /** The default is 05:45 every Sunday, half an hour after the Rebrickable capture. */
    @Scheduled(cron = "${lego.catalog-capture.bricklink.scheduled.cron:0 45 5 * * SUN}")
    @SchedulerLock(
            name = "BricklinkCatalogCaptureJob",
            lockAtMostFor = "${lego.catalog-capture.bricklink.scheduled.lock-at-most-for:15m}",
            lockAtLeastFor = "${lego.catalog-capture.bricklink.scheduled.lock-at-least-for:10m}"
    )
    public void runScheduled() {
        runner.start(true, false);
    }
}
