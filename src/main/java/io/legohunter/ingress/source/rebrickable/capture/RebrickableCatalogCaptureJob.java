package io.legohunter.ingress.source.rebrickable.capture;

import io.legohunter.ingress.source.capture.CatalogCaptureRunner;
import io.legohunter.ingress.source.capture.file.CatalogFileCaptureResult;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * The scheduled capture of Rebrickable's sets and themes files. It starts the run in the background and
 * returns, so the wait for the themes to load does not hold the scheduler's thread, which the other jobs
 * share. The lock is therefore held only for {@code lock-at-least-for}: long enough that a second instance
 * does not start the same run.
 */
@Component
@ConditionalOnProperty(
        prefix = RebrickableCatalogCaptureProperties.PREFIX,
        name = {"enabled", "scheduled.enabled"},
        havingValue = "true"
)
public class RebrickableCatalogCaptureJob {
    private final CatalogCaptureRunner<CatalogFileCaptureResult> runner;

    public RebrickableCatalogCaptureJob(
            @Qualifier(RebrickableCatalogCaptureConfiguration.RUNNER)
            CatalogCaptureRunner<CatalogFileCaptureResult> runner) {
        this.runner = runner;
    }

    /** The default is 05:15 every Sunday, after the nightly database backup and the wooden toys capture. */
    @Scheduled(cron = "${lego.catalog-capture.rebrickable.scheduled.cron:0 15 5 * * SUN}")
    @SchedulerLock(
            name = "RebrickableCatalogCaptureJob",
            lockAtMostFor = "${lego.catalog-capture.rebrickable.scheduled.lock-at-most-for:15m}",
            lockAtLeastFor = "${lego.catalog-capture.rebrickable.scheduled.lock-at-least-for:10m}"
    )
    public void runScheduled() {
        runner.start(true, false);
    }
}
