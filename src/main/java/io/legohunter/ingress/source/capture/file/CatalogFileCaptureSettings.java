package io.legohunter.ingress.source.capture.file;

import lombok.Getter;
import lombok.Setter;

import java.time.Duration;

/** The settings every file capture has. A source's own properties class extends this. */
@Getter
@Setter
public class CatalogFileCaptureSettings {
    private boolean enabled = false;
    private Scheduled scheduled = new Scheduled();

    /** Wait between two requests to the source. */
    private Duration requestPause = Duration.ofSeconds(5);
    /** The run stops when a file carries fewer rows than this share of the rows the database holds. */
    private double minimumRowRatio = 0.9d;
    /** After a category file is put, how long to wait for its categories to be in the database. */
    private Duration categoryLoadTimeout = Duration.ofMinutes(10);
    /** How often to look whether the categories are in the database. */
    private Duration categoryLoadPoll = Duration.ofSeconds(5);
    /**
     * Fetched files kept in the bucket per kind, the newest first; older ones the capture wrote are removed.
     * Zero or less keeps all. A file uploaded by hand is never removed.
     */
    private int keepFiles = 2;

    @Getter
    @Setter
    public static class Scheduled {
        private boolean enabled = false;
        private String cron;
        private String lockAtMostFor = "15m";
        private String lockAtLeastFor = "10m";
    }
}
