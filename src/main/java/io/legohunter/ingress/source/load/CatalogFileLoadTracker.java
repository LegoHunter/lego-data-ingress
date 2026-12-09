package io.legohunter.ingress.source.load;

import io.legohunter.ingress.source.load.CatalogFileLoadReport.ItemTypeResult;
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
import java.util.Set;
import java.util.TreeMap;

/**
 * Keeps the tally of each file of one kind being loaded, entry by entry, and ends it with a report. One tracker
 * per kind of file: BrickLink items, BrickLink categories, Rebrickable themes, Rebrickable sets.
 *
 * <ul>
 *   <li>The entries of a file are stored by several consumers in parallel and in no fixed order, so no message
 *       can mark the end. Each entry carries its file, its position and how many entries the file has
 *       ({@link LoadStampedEntry}); the load is finished when every position has been handled.</li>
 *   <li>A kind whose load is recorded has a {@link Recorder}, and is tallied by item type as well. The recorder
 *       runs once per item type, when the last entry is in. Only then may a row of the type that the file did
 *       not carry read as no longer listed; recording earlier would mark rows still waiting to be stored.</li>
 *   <li>Several files of the kind can be loading at once: BrickLink's sets and books are separate files.</li>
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

    /** Records a finished load as the whole catalog of one item type, or says why not. */
    public interface Recorder {
        /**
         * @param itemType the item type
         * @param loadTime the load time the rows were stored with
         * @param entries  entries of that item type in the file
         * @param rejected how many of them could not be stored
         */
        Recording record(String itemType, Instant loadTime, int entries, int rejected);
    }

    /** Says what a finished load means for something outside it. See {@link CatalogFileLoadReport#notices()}. */
    public interface NoticeSource {
        /** @param itemTypes the item types the file carried */
        List<String> notices(Set<String> itemTypes);
    }

    /**
     * @param recorded       whether the load was recorded
     * @param reason         why not, or empty
     * @param knownItems     rows of the item type the catalog holds
     * @param noLongerListed how many of them the source no longer lists
     */
    public record Recording(boolean recorded, String reason, int knownItems, int noLongerListed) {
    }

    /** A file being loaded: how many of its entries are handled so far. */
    public record Loading(String fileKey, int entriesSeen, int entriesInFile) {
    }

    /**
     * @param loading     files being loaded now
     * @param lastReport  the newest report since this instance started, or null
     * @param lastReports the newest reports, newest first; each file has its own
     */
    public record Status(List<Loading> loading, CatalogFileLoadReport lastReport, List<CatalogFileLoadReport> lastReports) {
    }

    private final String metricSource;
    private final String endpointName;
    private final String logName;
    private final CatalogLoadMetrics metrics;
    private final Duration idleTimeout;
    private final Clock clock;
    private final Recorder recorder;
    private final NoticeSource noticeSource;

    private final Map<String, Run> runs = new LinkedHashMap<>();
    private final Deque<CatalogFileLoadReport> reports = new ArrayDeque<>();

    /**
     * @param metricSource the {@code source} label of this kind's metrics, for example {@code rebrickable_theme}
     * @param endpointName its name under {@code /internal/catalog-load/}
     * @param logName      the start of its log lines, for example {@code catalog.load}
     * @param recorder     records a finished load per item type, or null for a kind that is never recorded
     */
    public CatalogFileLoadTracker(String metricSource, String endpointName, String logName,
                                  CatalogLoadMetrics metrics, Duration idleTimeout, Clock clock, Recorder recorder) {
        this(metricSource, endpointName, logName, metrics, idleTimeout, clock, recorder, null);
    }

    /** @param noticeSource adds notices to the report of a finished load, or null */
    public CatalogFileLoadTracker(String metricSource, String endpointName, String logName,
                                  CatalogLoadMetrics metrics, Duration idleTimeout, Clock clock, Recorder recorder,
                                  NoticeSource noticeSource) {
        this.metricSource = metricSource;
        this.endpointName = endpointName;
        this.logName = logName;
        this.metrics = metrics;
        this.idleTimeout = idleTimeout;
        this.clock = clock;
        this.recorder = recorder;
        this.noticeSource = noticeSource;
        metrics.register(metricSource, recorder == null
                ? List.of("added", "changed", "unchanged", "rejected")
                : List.of("added", "changed", "unchanged", "rejected", "no_longer_listed"), List.of());
    }

    public String metricSource() {
        return metricSource;
    }

    public String endpointName() {
        return endpointName;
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
     * @param itemType  the entry's item type, for a kind that is recorded; may be null for a rejected entry, and
     *                  is not used by a kind that is never recorded
     * @param rejection why the entry was not stored; null unless the outcome is REJECTED
     */
    public void record(LoadStampedEntry entry, String itemType, EntryOutcome outcome, String rejection) {
        if (!entry.loadStamped()) {
            return; // published before loads were tallied: stored, not counted
        }
        try {
            tally(entry, itemType, outcome, rejection);
        } catch (RuntimeException e) {
            log.error("{}.tally_failed source={} fileKey=\"{}\"", logName, metricSource, entry.getCatalogLoadFileKey(), e);
        }
    }

    private synchronized void tally(LoadStampedEntry entry, String itemType, EntryOutcome outcome, String rejection) {
        String loadKey = entry.getCatalogLoadFileKey() + "@" + entry.getCatalogLoadEpochSecond();
        Run run = runs.get(loadKey);
        if (run == null) {
            run = new Run(entry.getCatalogLoadFileKey(), entry.getCatalogLoadEpochSecond(),
                    entry.getCatalogLoadEntries(), clock.instant());
            runs.put(loadKey, run);
            log.info("{}.started source={} fileKey=\"{}\" entriesInFile={}", logName, metricSource, run.fileKey, run.total);
        }
        run.lastEntryAt = clock.instant();
        if (!run.markSeen(entry.getCatalogLoadPosition())) {
            return; // delivered a second time
        }
        run.add(recorder != null, itemType, outcome, rejection);
        if (outcome == EntryOutcome.REJECTED) {
            log.warn("{}.entry_rejected source={} reason=\"{}\"", logName, metricSource, rejection);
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
                0, 0, 0, 0, 0, 0, List.of(), List.of(), List.of()));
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
            String message = ("this instance stored %d of the %d entries and no more arrived for %s; "
                    + "no load was recorded. Upload the file again").formatted(run.seen, run.total, idleTimeout);
            publish(report(run, Outcome.INCOMPLETE, message, Map.of(), List.of()));
        }
    }

    private void finish(Run run) {
        Map<String, Recording> recordings = new TreeMap<>();
        for (Map.Entry<String, TypeTally> type : run.types.entrySet()) {
            String itemType = type.getKey();
            TypeTally tally = type.getValue();
            try {
                recordings.put(itemType, recorder.record(itemType, Instant.ofEpochSecond(run.loadEpochSecond),
                        tally.entries(), tally.rejected));
            } catch (RuntimeException e) {
                log.warn("{}.not_recorded source={} itemType={} fileKey=\"{}\"", logName, metricSource, itemType,
                        run.fileKey, e);
                recordings.put(itemType, new Recording(false, "the load could not be recorded: " + reason(e), 0, 0));
            }
        }
        String message = run.untypedRejected > 0 ? "%d entries have no item type".formatted(run.untypedRejected) : "";
        boolean problems = run.rejected > 0 || recordings.values().stream().anyMatch(recording -> !recording.recorded());
        publish(report(run, problems ? Outcome.COMPLETED_WITH_PROBLEMS : Outcome.COMPLETED, message, recordings,
                notices(run)));
    }

    /** The notices of a finished load. Never throws: a notice that cannot be worked out must not lose the report. */
    private List<String> notices(Run run) {
        if (noticeSource == null) {
            return List.of();
        }
        try {
            return List.copyOf(noticeSource.notices(Set.copyOf(run.types.keySet())));
        } catch (RuntimeException e) {
            log.warn("{}.notices_failed source={} fileKey=\"{}\"", logName, metricSource, run.fileKey, e);
            return List.of("the notices could not be worked out: " + reason(e));
        }
    }

    /** @param recordings what the recorder said per item type; empty for a load that did not finish */
    private CatalogFileLoadReport report(Run run, Outcome outcome, String message, Map<String, Recording> recordings,
                                         List<String> notices) {
        List<ItemTypeResult> itemTypes = new ArrayList<>();
        run.types.forEach((itemType, tally) -> {
            Recording recording = recordings.getOrDefault(itemType,
                    new Recording(false, "the load did not finish", 0, 0));
            itemTypes.add(new ItemTypeResult(itemType, tally.entries(), tally.added, tally.changed, tally.unchanged,
                    tally.rejected, recording.recorded(), recording.reason(), recording.knownItems(),
                    recording.noLongerListed()));
        });
        return new CatalogFileLoadReport(metricSource, outcome, message, run.fileKey,
                Instant.ofEpochSecond(run.loadEpochSecond), run.startedAt, clock.instant(), run.total, run.seen,
                run.added, run.changed, run.unchanged, run.rejected, itemTypes, List.copyOf(run.rejectedEntries),
                notices);
    }

    private void publish(CatalogFileLoadReport report) {
        reports.addFirst(report);
        while (reports.size() > REPORTS_KEPT) {
            reports.removeLast();
        }
        if (report.outcome() == Outcome.COMPLETED && report.notices().isEmpty()) {
            log.info("{}.result {}", logName, report);
        } else {
            log.warn("{}.result {}", logName, report);
        }
        Map<String, Long> entries = new LinkedHashMap<>();
        entries.put("added", (long) report.entriesAdded());
        entries.put("changed", (long) report.entriesChanged());
        entries.put("unchanged", (long) report.entriesUnchanged());
        entries.put("rejected", (long) report.entriesRejected());
        if (recorder != null) {
            entries.put("no_longer_listed",
                    report.itemTypes().stream().mapToLong(ItemTypeResult::noLongerListed).sum());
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

    private static class TypeTally {
        int added;
        int changed;
        int unchanged;
        int rejected;

        int entries() {
            return added + changed + unchanged + rejected;
        }
    }

    private static class Run {
        final String fileKey;
        final long loadEpochSecond;
        final int total;
        final Instant startedAt;
        Instant lastEntryAt;
        /** One bit per position of the file that has been handled: small even for the largest catalog file. */
        private final BitSet positions = new BitSet();
        int seen;
        final Map<String, TypeTally> types = new TreeMap<>();
        int added;
        int changed;
        int unchanged;
        int rejected;
        int untypedRejected;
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

        /** @param byItemType whether this kind of load is tallied by item type as well */
        void add(boolean byItemType, String itemType, EntryOutcome outcome, String rejection) {
            boolean typed = byItemType && itemType != null && !itemType.isBlank();
            TypeTally tally = typed ? types.computeIfAbsent(itemType, ignored -> new TypeTally()) : new TypeTally();
            if (byItemType && !typed && outcome == EntryOutcome.REJECTED) {
                untypedRejected++;
            }
            switch (outcome) {
                case ADDED -> {
                    added++;
                    tally.added++;
                }
                case CHANGED -> {
                    changed++;
                    tally.changed++;
                }
                case UNCHANGED -> {
                    unchanged++;
                    tally.unchanged++;
                }
                case REJECTED -> {
                    rejected++;
                    tally.rejected++;
                    if (rejectedEntries.size() < CatalogFileLoadReport.MAX_LISTED_REJECTIONS) {
                        rejectedEntries.add(rejection);
                    }
                }
            }
        }
    }
}
