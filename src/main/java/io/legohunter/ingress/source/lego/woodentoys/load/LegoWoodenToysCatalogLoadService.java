package io.legohunter.ingress.source.lego.woodentoys.load;

import io.legohunter.data.dao.LegoWoodenToyCatalogDao;
import io.legohunter.data.dto.LegoWoodenToyCatalogEntryKey;
import io.legohunter.data.dto.LegoWoodenToyCatalogItem;
import io.legohunter.ingress.source.lego.woodentoys.load.LegoWoodenToysCatalogEntryLoader.EntryResult;
import io.legohunter.ingress.source.lego.woodentoys.load.LegoWoodenToysCatalogLoadReport.Outcome;
import io.legohunter.ingress.source.load.CatalogLoadMetrics;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Keeps the tally of the load of a wooden toys catalog capture, message by message, and ends it with a report.
 *
 * <p>The messages of one capture arrive in order: one per entry, then one that ends the capture. Each entry is
 * loaded by {@link LegoWoodenToysCatalogEntryLoader}. The last message brings the id of every entry the capture
 * lists; stored entries from lego.com that are not among them are reported as missing and kept, because an owned
 * item may point at one. The report is logged, counted in metrics and kept for the status endpoint.
 *
 * <p>The tally is in memory. An instance that restarts during a load handles the remaining entries, and its report
 * says it is incomplete; loading the same capture file again is safe and changes nothing that is already loaded.
 */
@Slf4j
@Service
public class LegoWoodenToysCatalogLoadService {
    public static final String METRIC_SOURCE = "lego_wooden_toys";
    static final List<String> ENTRY_RESULTS = List.of("added", "changed", "unchanged", "missing", "rejected");
    static final List<String> PICTURE_RESULTS = List.of("added", "removed", "rejected");

    private final LegoWoodenToysCatalogEntryLoader entryLoader;
    private final LegoWoodenToyCatalogDao woodenToyCatalogDao;
    private final CatalogLoadMetrics metrics;
    private final Clock clock;

    private Run current;
    private LegoWoodenToysCatalogLoadReport lastReport;

    @Autowired
    public LegoWoodenToysCatalogLoadService(LegoWoodenToysCatalogEntryLoader entryLoader,
                                            LegoWoodenToyCatalogDao woodenToyCatalogDao,
                                            CatalogLoadMetrics metrics) {
        this(entryLoader, woodenToyCatalogDao, metrics, Clock.systemUTC());
    }

    LegoWoodenToysCatalogLoadService(LegoWoodenToysCatalogEntryLoader entryLoader,
                                     LegoWoodenToyCatalogDao woodenToyCatalogDao,
                                     CatalogLoadMetrics metrics,
                                     Clock clock) {
        this.entryLoader = entryLoader;
        this.woodenToyCatalogDao = woodenToyCatalogDao;
        this.metrics = metrics;
        this.clock = clock;
        metrics.register(METRIC_SOURCE, ENTRY_RESULTS, PICTURE_RESULTS);
    }

    /**
     * The load in progress and the report of the last one.
     *
     * @param loading     key of the capture file being loaded, or null
     * @param entriesSeen entries of it handled so far
     * @param lastReport  the last report since this instance started, or null
     */
    public record Status(String loading, int entriesSeen, int entriesInFile, LegoWoodenToysCatalogLoadReport lastReport) {
    }

    public synchronized Status status() {
        return current == null
                ? new Status(null, 0, 0, lastReport)
                : new Status(current.captureKey, current.positions.size(), current.total, lastReport);
    }

    /** Handles one message of a capture. Never throws: a failure is counted and reported. */
    public synchronized void accept(WoodenToysCatalogEntryMessage message) {
        Run run = current;
        if (run == null || !run.captureKey.equals(message.captureKey())) {
            if (run != null) {
                log.warn("lego_wooden_toys.load.superseded captureKey={} entriesSeen={} entriesInFile={} by={}",
                        run.captureKey, run.positions.size(), run.total, message.captureKey());
            }
            run = new Run(message.captureKey(), message.capturedAt(), message.total(), clock.instant());
            current = run;
            log.info("lego_wooden_toys.load.started captureKey={} entriesInFile={}", run.captureKey, run.total);
        }
        if (message.endsCapture()) {
            current = null;
            finish(run, message);
            return;
        }
        if (!run.positions.add(message.position())) {
            return; // delivered a second time
        }
        EntryResult result;
        try {
            result = entryLoader.load(message.bucket(), message.capturedAt(), message.entry());
        } catch (RuntimeException e) {
            log.warn("lego_wooden_toys.load.entry_failed position={}", message.position(), e);
            result = EntryResult.rejected("entry at position %d: %s".formatted(message.position(),
                    LegoWoodenToysCatalogEntryLoader.reason(e)));
        }
        run.add(result);
    }

    /** Reports a capture file that could not be read or queued. Nothing of it was loaded. */
    public synchronized void fileRejected(String captureKey, String reason) {
        Instant now = clock.instant();
        publish(new LegoWoodenToysCatalogLoadReport(Outcome.FILE_REJECTED, reason, captureKey, null, now, now,
                0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0L, 0, List.of(), List.of(), List.of()));
    }

    private void finish(Run run, WoodenToysCatalogEntryMessage end) {
        List<String> missing = new ArrayList<>();
        String message = "";
        try {
            Set<String> listed = new HashSet<>(end.listedUids() == null ? List.of() : end.listedUids());
            for (LegoWoodenToyCatalogEntryKey key
                    : woodenToyCatalogDao.findEntryKeys(LegoWoodenToyCatalogItem.SOURCE_LEGO_COM)) {
                if (!listed.contains(key.getExternalUniqueKey())) {
                    missing.add(key.getExternalItemKey());
                }
            }
        } catch (RuntimeException e) {
            log.warn("lego_wooden_toys.load.missing_entries_not_read captureKey={}", run.captureKey, e);
            message = "the stored entries could not be read to find the missing ones: "
                    + LegoWoodenToysCatalogEntryLoader.reason(e);
        }
        boolean complete = run.positions.size() == run.total && message.isEmpty();
        if (run.positions.size() != run.total) {
            message = "this instance handled %d of the %d entries; load the capture file again for a full report"
                    .formatted(run.positions.size(), run.total);
        }
        Outcome outcome = !complete ? Outcome.INCOMPLETE
                : run.rejectedEntries.isEmpty() && run.rejectedPictures.isEmpty() && missing.isEmpty()
                ? Outcome.COMPLETED : Outcome.COMPLETED_WITH_PROBLEMS;
        publish(new LegoWoodenToysCatalogLoadReport(outcome, message, run.captureKey, run.capturedAt, run.startedAt,
                clock.instant(), run.total, run.positions.size(), run.added, run.changed, run.unchanged,
                run.rejectedEntries.size(), missing.size(), run.picturesAdded, run.picturesRemoved, run.picturesMoved,
                run.rejectedPictures.size(), run.bytesAdded, run.pictureObjectsDeleted,
                List.copyOf(run.rejectedEntries), List.copyOf(missing),
                List.copyOf(run.rejectedPictures)));
    }

    private void publish(LegoWoodenToysCatalogLoadReport report) {
        lastReport = report;
        if (report.outcome() == Outcome.COMPLETED) {
            log.info("lego_wooden_toys.load.result {}", report);
        } else {
            log.warn("lego_wooden_toys.load.result {}", report);
        }
        Map<String, Long> entries = new LinkedHashMap<>();
        entries.put("added", (long) report.entriesAdded());
        entries.put("changed", (long) report.entriesChanged());
        entries.put("unchanged", (long) report.entriesUnchanged());
        entries.put("missing", (long) report.entriesMissing());
        entries.put("rejected", (long) report.entriesRejected());
        Map<String, Long> pictures = new LinkedHashMap<>();
        pictures.put("added", (long) report.picturesAdded());
        pictures.put("removed", (long) report.picturesRemoved());
        pictures.put("rejected", (long) report.picturesRejected());
        metrics.recordLoad(METRIC_SOURCE, report.outcome().metricValue(), report.outcome().failure(),
                report.finishedAt(), entries, pictures);
    }

    private static class Run {
        final String captureKey;
        final Instant capturedAt;
        final int total;
        final Instant startedAt;
        final Set<Integer> positions = new HashSet<>();
        int added;
        int changed;
        int unchanged;
        int picturesAdded;
        int picturesRemoved;
        int picturesMoved;
        long bytesAdded;
        int pictureObjectsDeleted;
        final List<String> rejectedEntries = new ArrayList<>();
        final List<String> rejectedPictures = new ArrayList<>();

        Run(String captureKey, Instant capturedAt, int total, Instant startedAt) {
            this.captureKey = captureKey;
            this.capturedAt = capturedAt;
            this.total = total;
            this.startedAt = startedAt;
        }

        void add(EntryResult result) {
            switch (result.outcome()) {
                case ADDED -> added++;
                case CHANGED -> changed++;
                case UNCHANGED -> unchanged++;
                case REJECTED -> {
                    rejectedEntries.add(result.rejection());
                    log.warn("lego_wooden_toys.load.entry_rejected reason=\"{}\"", result.rejection());
                }
            }
            picturesAdded += result.picturesAdded();
            picturesRemoved += result.picturesRemoved();
            picturesMoved += result.picturesMoved();
            bytesAdded += result.bytesAdded();
            pictureObjectsDeleted += result.pictureObjectsDeleted();
            for (String rejected : result.rejectedPictures()) {
                rejectedPictures.add(rejected);
                log.warn("lego_wooden_toys.load.picture_rejected reason=\"{}\"", rejected);
            }
        }
    }
}
