package io.legohunter.ingress.source.load;

import io.legohunter.ingress.source.load.CatalogFileLoadReport.Outcome;
import lombok.extern.slf4j.Slf4j;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Keeps the tally of each file of one kind being loaded, entry by entry, and ends it with a report. One tracker
 * per kind of file (BrickLink categories, Rebrickable themes, Rebrickable sets); the BrickLink item catalog has
 * its own, which also tallies by item type.
 *
 * <ul>
 *   <li>Each entry carries its file, its position and how many entries the file has ({@link LoadStampedEntry}).
 *       The load is finished when every position has been handled.</li>
 *   <li>A kind whose load is recorded has a {@link Recorder}. It runs once, when the last entry is in, and only
 *       then may rows the file did not carry read as no longer listed.</li>
 *   <li>Several files of the kind can be loading at once.</li>
 * </ul>
 *
 * <p>The tally is in memory. A load whose entries stop arriving before all are handled, for example because
 * this instance restarted, is reported as incomplete after the idle timeout and records nothing; putting the
 * file again is safe.
 */
@Slf4j
public class CatalogFileLoadTracker {
    static final int REPORTS_KEPT = 10;

    public enum EntryOutcome { ADDED, CHANGED, UNCHANGED, REJECTED }

    /** Records a finished load as the whole catalog, or says why not. */
    public interface Recorder {
        /**
         * @param loadedAt the load time the rows were stored with
         * @param entries  entries of the file
         * @param rejected how many of them could not be stored
         */
        Recording record(Instant loadedAt, int entries, int rejected);
    }

    /**
     * @param recorded       whether the load was recorded
     * @param reason         why not, or empty
     * @param knownItems     rows the catalog holds
     * @param noLongerListed rows the source no longer lists
     */
    public record Recording(boolean recorded, String reason, int knownItems, int noLongerListed) {
    }

    /** A file being loaded: how many of its entries are handled so far. */
    public record Loading(String fileKey, int entriesSeen, int entriesInFile) {
    }

    /**
     * @param loading     files being loaded now
     * @param lastReport  the newest report since this instance started, or null
     * @param lastReports the newest reports, newest first
     */
    public record Status(List<Loading> loading, CatalogFileLoadReport lastReport, List<CatalogFileLoadReport> lastReports) {
    }

    private final String metricSource;
    private final String endpointName;
    private final CatalogLoadMetrics metrics;
    private final Duration idleTimeout;
    private final Clock clock;
    private final Recorder recorder;

    private final Map<String, Run> runs = new LinkedHashMap<>();
    private final Deque<CatalogFileLoadReport> reports = new ArrayDeque<>();

    /**
     * @param metricSource the {@code source} label of this kind's metrics, for example {@code rebrickable_theme}
     * @param endpointName its name under {@code /internal/catalog-load/}
     * @param recorder     records a finished load, or null for a kind that is never recorded
     */
    public CatalogFileLoadTracker(String metricSource, String endpointName, CatalogLoadMetrics metrics,
                                  Duration idleTimeout, Clock clock, Recorder recorder) {
        this.metricSource = metricSource;
        this.endpointName = endpointName;
        this.metrics = metrics;
        this.idleTimeout = idleTimeout;
        this.clock = clock;
        this.recorder = recorder;
        metrics.register(metricSource, entryResults(), List.of());
    }

    public String metricSource() {
        return metricSource;
    }

    public String endpointName() {
        return endpointName;
    }

    private List<String> entryResults() {
        return recorder == null ? List.of("added", "changed", "unchanged", "rejected")
                : List.of("added", "changed", "unchanged", "rejected", "no_longer_listed");
    }

    public synchronized Status status() {
        List<Loading> loading = runs.values().stream()
                .map(run -> new Loading(run.fileKey, run.seen, run.total))
                .toList();
        return new Status(loading, reports.peekFirst(), List.copyOf(reports));
    }

    /**
     * Counts one entry a consumer has handled, and finishes the load when it was the last one. Never throws: a
     * tally that fails must not stop the entry from being stored.
     *
     * @param rejection why the entry was not stored; null unless the outcome is REJECTED
     */
    public void record(LoadStampedEntry entry, EntryOutcome outcome, String rejection) {
        if (!entry.loadStamped()) {
            return; // published before loads were tallied: stored, not counted
        }
        try {
            tally(entry, outcome, rejection);
        } catch (RuntimeException e) {
            log.error("catalog.load.tally_failed source={} fileKey=\"{}\"", metricSource, entry.getCatalogLoadFileKey(), e);
        }
    }

    private synchronized void tally(LoadStampedEntry entry, EntryOutcome outcome, String rejection) {
        String loadKey = entry.getCatalogLoadFileKey() + "@" + entry.getCatalogLoadEpochSecond();
        Run run = runs.get(loadKey);
        if (run == null) {
            run = new Run(entry.getCatalogLoadFileKey(), entry.getCatalogLoadEpochSecond(),
                    entry.getCatalogLoadEntries(), clock.instant());
            runs.put(loadKey, run);
            log.info("catalog.load.started source={} fileKey=\"{}\" entriesInFile={}", metricSource, run.fileKey, run.total);
        }
        run.lastEntryAt = clock.instant();
        if (!run.markSeen(entry.getCatalogLoadPosition())) {
            return; // delivered a second time
        }
        switch (outcome) {
            case ADDED -> run.added++;
            case CHANGED -> run.changed++;
            case UNCHANGED -> run.unchanged++;
            case REJECTED -> {
                run.rejected++;
                if (run.rejectedEntries.size() < CatalogFileLoadReport.MAX_LISTED_REJECTIONS) {
                    run.rejectedEntries.add(rejection);
                }
                log.warn("catalog.load.entry_rejected source={} reason=\"{}\"", metricSource, rejection);
            }
        }
        if (run.seen >= run.total) {
            runs.remove(loadKey);
            finish(run);
        }
    }

    /** Reports a file that could not be read or that lists no entry. Nothing of it was loaded. */
    public synchronized void fileRejected(String fileKey, String reason) {
        Instant now = clock.instant();
        publish(new CatalogFileLoadReport(metricSource, Outcome.FILE_REJECTED, reason, fileKey, null, now, now,
                0, 0, 0, 0, 0, 0, recorder == null ? null : Boolean.FALSE, "", 0, 0, List.of()));
    }

    /** Gives up on a load whose entries stopped arriving. */
    public synchronized void expireIdle() {
        Instant now = clock.instant();
        List<String> idle = runs.entrySet().stream()
                .filter(entry -> Duration.between(entry.getValue().lastEntryAt, now).compareTo(idleTimeout) > 0)
                .map(Map.Entry::getKey)
                .toList();
        for (String loadKey : idle) {
            Run run = runs.remove(loadKey);
            String message = ("this instance handled %d of the %d entries and no more arrived for %s; "
                    + "no load was recorded. Put the file again").formatted(run.seen, run.total, idleTimeout);
            publish(report(run, Outcome.INCOMPLETE, message,
                    recorder == null ? null : new Recording(false, "the load did not finish", 0, 0)));
        }
    }

    private void finish(Run run) {
        Recording recording = null;
        if (recorder != null) {
            try {
                recording = recorder.record(Instant.ofEpochSecond(run.loadEpochSecond), run.total, run.rejected);
            } catch (RuntimeException e) {
                log.warn("catalog.load.not_recorded source={} fileKey=\"{}\"", metricSource, run.fileKey, e);
                recording = new Recording(false, "the load could not be recorded: " + reason(e), 0, 0);
            }
        }
        boolean problems = run.rejected > 0 || (recording != null && !recording.recorded());
        publish(report(run, problems ? Outcome.COMPLETED_WITH_PROBLEMS : Outcome.COMPLETED, "", recording));
    }

    private CatalogFileLoadReport report(Run run, Outcome outcome, String message, Recording recording) {
        return new CatalogFileLoadReport(metricSource, outcome, message, run.fileKey,
                Instant.ofEpochSecond(run.loadEpochSecond), run.startedAt, clock.instant(), run.total, run.seen,
                run.added, run.changed, run.unchanged, run.rejected,
                recording == null ? null : recording.recorded(),
                recording == null ? "" : recording.reason(),
                recording == null ? 0 : recording.knownItems(),
                recording == null ? 0 : recording.noLongerListed(),
                List.copyOf(run.rejectedEntries));
    }

    private void publish(CatalogFileLoadReport report) {
        reports.addFirst(report);
        while (reports.size() > REPORTS_KEPT) {
            reports.removeLast();
        }
        if (report.outcome() == Outcome.COMPLETED) {
            log.info("catalog.load.result {}", report);
        } else {
            log.warn("catalog.load.result {}", report);
        }
        Map<String, Long> entries = new LinkedHashMap<>();
        entries.put("added", (long) report.entriesAdded());
        entries.put("changed", (long) report.entriesChanged());
        entries.put("unchanged", (long) report.entriesUnchanged());
        entries.put("rejected", (long) report.entriesRejected());
        if (recorder != null) {
            entries.put("no_longer_listed", (long) report.noLongerListed());
        }
        metrics.recordLoad(metricSource, report.outcome().metricValue(), report.outcome().failure(),
                report.finishedAt(), entries, Map.of());
    }

    /** A failure as one short line for a report. */
    public static String reason(Throwable e) {
        String text = e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
        text = text.replaceAll("\\s+", " ");
        return text.length() <= 300 ? text : text.substring(0, 300) + "...";
    }

    private static class Run {
        final String fileKey;
        final long loadEpochSecond;
        final int total;
        final Instant startedAt;
        Instant lastEntryAt;
        /** One bit per position of the file that has been handled. */
        private final BitSet positions = new BitSet();
        int seen;
        int added;
        int changed;
        int unchanged;
        int rejected;
        final List<String> rejectedEntries = new ArrayList<>();

        Run(String fileKey, long loadEpochSecond, int total, Instant startedAt) {
            this.fileKey = fileKey;
            this.loadEpochSecond = loadEpochSecond;
            this.total = total;
            this.startedAt = startedAt;
            this.lastEntryAt = startedAt;
        }

        /** Marks a position as handled. False when it already was: the entry was delivered a second time. */
        boolean markSeen(int position) {
            if (positions.get(position)) {
                return false;
            }
            positions.set(position);
            seen++;
            return true;
        }
    }
}
