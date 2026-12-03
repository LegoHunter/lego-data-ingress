package io.legohunter.ingress.source.bricklink.catalog.load;

import io.legohunter.data.dao.ExternalCatalogItemDao;
import io.legohunter.data.dto.ExternalService;
import io.legohunter.ingress.source.bricklink.catalog.load.BricklinkCatalogLoadReport.ItemTypeResult;
import io.legohunter.ingress.source.bricklink.catalog.load.BricklinkCatalogLoadReport.Outcome;
import io.legohunter.ingress.source.load.CatalogLoadMetrics;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Keeps the tally of each BrickLink catalog file being loaded, entry by entry, and ends it with a report.
 *
 * <ul>
 *   <li>The entries of a file are stored by several consumers in parallel and in no fixed order, so no message
 *       can mark the end. Each entry carries its file, its position and how many entries the file has; the load
 *       is finished when every position has been stored.</li>
 *   <li>Only then is the load recorded for each item type the file carried. From that moment a row of the type
 *       that the file did not carry is no longer listed. Recording it earlier would mark rows that are still
 *       waiting to be stored.</li>
 *   <li>A load is not recorded for an item type when the file carries less than half of the known items of the
 *       type (BrickLink's download can be narrowed to one category), or when an entry of the type could not be
 *       stored (its row would wrongly read as no longer listed).</li>
 *   <li>Several files can be loading at once: sets and books are separate files.</li>
 * </ul>
 *
 * <p>The tally is in memory. A load whose entries stop arriving before all are stored, for example because this
 * instance restarted, is reported as incomplete after {@code idle-timeout} and records nothing; uploading the file
 * again is safe.
 */
@Slf4j
@Service
public class BricklinkCatalogLoadService {
    public static final String METRIC_SOURCE = "bricklink";
    static final List<String> ENTRY_RESULTS = List.of("added", "changed", "unchanged", "rejected", "no_longer_listed");
    /**
     * A file is taken as the whole catalog of an item type only when it carries at least this share of the
     * rows the catalog already has of that type.
     */
    static final double WHOLE_CATALOG_SHARE = 0.5;
    static final int REPORTS_KEPT = 10;
    private static final int BRICKLINK = ExternalService.Service.BRICKLINK.getExternalServiceId();

    public enum EntryOutcome { ADDED, CHANGED, UNCHANGED, REJECTED }

    private final ExternalCatalogItemDao externalCatalogItemDao;
    private final CatalogLoadMetrics metrics;
    private final Clock clock;
    private final Duration idleTimeout;

    private final Map<String, Run> runs = new LinkedHashMap<>();
    private final Deque<BricklinkCatalogLoadReport> reports = new ArrayDeque<>();

    @Autowired
    public BricklinkCatalogLoadService(ExternalCatalogItemDao externalCatalogItemDao, CatalogLoadMetrics metrics,
                                       @Value("${lego.catalog-load.bricklink.idle-timeout:15m}") Duration idleTimeout) {
        this(externalCatalogItemDao, metrics, idleTimeout, Clock.systemUTC());
    }

    BricklinkCatalogLoadService(ExternalCatalogItemDao externalCatalogItemDao, CatalogLoadMetrics metrics,
                                Duration idleTimeout, Clock clock) {
        this.externalCatalogItemDao = externalCatalogItemDao;
        this.metrics = metrics;
        this.idleTimeout = idleTimeout;
        this.clock = clock;
        metrics.register(METRIC_SOURCE, ENTRY_RESULTS, List.of());
    }

    /** A file being loaded: how many of its entries are stored so far. */
    public record Loading(String fileKey, int entriesSeen, int entriesInFile) {
    }

    /**
     * The loads in progress and the reports of the last ones.
     *
     * @param loading     files being loaded now
     * @param lastReport  the newest report since this instance started, or null
     * @param lastReports the newest reports, newest first; sets, gear and books are separate files and reports
     */
    public record Status(List<Loading> loading, BricklinkCatalogLoadReport lastReport,
                         List<BricklinkCatalogLoadReport> lastReports) {
    }

    public synchronized Status status() {
        List<Loading> loading = runs.values().stream()
                .map(run -> new Loading(run.fileKey, run.stored, run.total))
                .toList();
        return new Status(loading, reports.peekFirst(), List.copyOf(reports));
    }

    /**
     * Counts one entry that a consumer has handled, and finishes the load when it was the last one.
     *
     * @param loadKey       identifies the load: the same on every entry of one file
     * @param fileKey       key of the catalog file
     * @param loadEpochSecond the load time the entry was stored with
     * @param position      position of the entry in the file, from 0
     * @param total         entries in the file
     * @param itemType      the entry's item type; may be null for a rejected entry
     * @param rejection     why the entry was not stored; null unless the outcome is REJECTED
     */
    public synchronized void record(String loadKey, String fileKey, long loadEpochSecond, int position, int total,
                                    String itemType, EntryOutcome outcome, String rejection) {
        Run run = runs.get(loadKey);
        if (run == null) {
            run = new Run(fileKey, loadEpochSecond, total, clock.instant());
            runs.put(loadKey, run);
            log.info("bricklink.catalog.load.started fileKey=\"{}\" entriesInFile={}", fileKey, total);
        }
        run.lastEntryAt = clock.instant();
        if (!run.markStored(position)) {
            return; // delivered a second time
        }
        run.add(itemType, outcome, rejection);
        if (run.stored >= run.total) {
            runs.remove(loadKey);
            finish(run);
        }
    }

    /** Reports a catalog file that could not be read or that lists no entry. Nothing of it was loaded. */
    public synchronized void fileRejected(String fileKey, String reason) {
        Instant now = clock.instant();
        publish(new BricklinkCatalogLoadReport(Outcome.FILE_REJECTED, reason, fileKey, null, now, now,
                0, 0, 0, 0, 0, 0, List.of(), List.of()));
    }

    /**
     * Gives up on a load whose entries stopped arriving. Runs on this instance only, without a shared lock: the
     * tally it looks at is in this instance's memory.
     */
    @Scheduled(fixedDelayString = "${lego.catalog-load.bricklink.idle-check-ms:60000}",
            initialDelayString = "${lego.catalog-load.bricklink.idle-check-ms:60000}")
    public synchronized void expireIdle() {
        Instant now = clock.instant();
        List<String> idle = runs.entrySet().stream()
                .filter(entry -> Duration.between(entry.getValue().lastEntryAt, now).compareTo(idleTimeout) > 0)
                .map(Map.Entry::getKey)
                .toList();
        for (String loadKey : idle) {
            Run run = runs.remove(loadKey);
            String message = ("this instance stored %d of the %d entries and no more arrived for %s; "
                    + "no load was recorded. Upload the file again").formatted(run.stored, run.total,
                    idleTimeout);
            publish(report(run, Outcome.INCOMPLETE, message, run.itemTypeResults(Map.of(), Map.of(), Map.of())));
        }
    }

    private void finish(Run run) {
        Map<String, String> notRecorded = new TreeMap<>();
        Map<String, Integer> known = new TreeMap<>();
        Map<String, Integer> gone = new TreeMap<>();
        String message = "";
        for (Map.Entry<String, TypeTally> type : run.types.entrySet()) {
            String itemType = type.getKey();
            TypeTally tally = type.getValue();
            try {
                int knownItems = externalCatalogItemDao.countByExternalServiceIdAndItemTypeCode(BRICKLINK, itemType);
                known.put(itemType, knownItems);
                if (tally.rejected > 0) {
                    notRecorded.put(itemType, "%d of its entries could not be stored".formatted(tally.rejected));
                } else if (tally.entries() < knownItems * WHOLE_CATALOG_SHARE) {
                    notRecorded.put(itemType, ("the file carries %d of the %d known items, less than half, so it "
                            + "is not taken as the whole catalog of this item type").formatted(tally.entries(),
                            knownItems));
                } else {
                    externalCatalogItemDao.recordCatalogLoad(BRICKLINK, itemType,
                            Instant.ofEpochSecond(run.loadEpochSecond).atZone(ZoneOffset.UTC));
                }
                gone.put(itemType, externalCatalogItemDao.countNoLongerListed(BRICKLINK, itemType));
            } catch (RuntimeException e) {
                log.warn("bricklink.catalog.load.not_recorded itemType={} fileKey=\"{}\"", itemType, run.fileKey, e);
                notRecorded.put(itemType, "the load could not be recorded: " + reason(e));
            }
        }
        if (run.untypedRejected > 0) {
            message = "%d entries have no item type".formatted(run.untypedRejected);
        }
        boolean problems = !notRecorded.isEmpty() || !run.rejectedEntries.isEmpty() || run.rejectedCount > 0;
        publish(report(run, problems ? Outcome.COMPLETED_WITH_PROBLEMS : Outcome.COMPLETED, message,
                run.itemTypeResults(notRecorded, known, gone)));
    }

    private BricklinkCatalogLoadReport report(Run run, Outcome outcome, String message, List<ItemTypeResult> itemTypes) {
        return new BricklinkCatalogLoadReport(outcome, message, run.fileKey, Instant.ofEpochSecond(run.loadEpochSecond),
                run.startedAt, clock.instant(), run.total, run.stored, run.added, run.changed,
                run.unchanged, run.rejectedCount, itemTypes, List.copyOf(run.rejectedEntries));
    }

    private void publish(BricklinkCatalogLoadReport report) {
        reports.addFirst(report);
        while (reports.size() > REPORTS_KEPT) {
            reports.removeLast();
        }
        if (report.outcome() == Outcome.COMPLETED) {
            log.info("bricklink.catalog.load.result {}", report);
        } else {
            log.warn("bricklink.catalog.load.result {}", report);
        }
        Map<String, Long> entries = new LinkedHashMap<>();
        entries.put("added", (long) report.entriesAdded());
        entries.put("changed", (long) report.entriesChanged());
        entries.put("unchanged", (long) report.entriesUnchanged());
        entries.put("rejected", (long) report.entriesRejected());
        entries.put("no_longer_listed",
                report.itemTypes().stream().mapToLong(ItemTypeResult::noLongerListed).sum());
        metrics.recordLoad(METRIC_SOURCE, report.outcome().metricValue(), report.outcome().failure(),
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
        /** One bit per position of the file that has been stored: small even for the largest catalog file. */
        private final BitSet positions = new BitSet();
        int stored;
        final Map<String, TypeTally> types = new TreeMap<>();
        int added;
        int changed;
        int unchanged;
        int rejectedCount;
        int untypedRejected;
        final List<String> rejectedEntries = new ArrayList<>();

        Run(String fileKey, long loadEpochSecond, int total, Instant startedAt) {
            this.fileKey = fileKey;
            this.loadEpochSecond = loadEpochSecond;
            this.total = total;
            this.startedAt = startedAt;
            this.lastEntryAt = startedAt;
        }

        /** Marks a position as stored. False when it already was: the entry was delivered a second time. */
        boolean markStored(int position) {
            if (positions.get(position)) {
                return false;
            }
            positions.set(position);
            stored++;
            return true;
        }

        void add(String itemType, EntryOutcome outcome, String rejection) {
            TypeTally tally = itemType == null || itemType.isBlank() ? null
                    : types.computeIfAbsent(itemType, ignored -> new TypeTally());
            switch (outcome) {
                case ADDED -> {
                    added++;
                    if (tally != null) {
                        tally.added++;
                    }
                }
                case CHANGED -> {
                    changed++;
                    if (tally != null) {
                        tally.changed++;
                    }
                }
                case UNCHANGED -> {
                    unchanged++;
                    if (tally != null) {
                        tally.unchanged++;
                    }
                }
                case REJECTED -> {
                    rejectedCount++;
                    if (tally != null) {
                        tally.rejected++;
                    } else {
                        untypedRejected++;
                    }
                    if (rejectedEntries.size() < BricklinkCatalogLoadReport.MAX_LISTED_REJECTIONS) {
                        rejectedEntries.add(rejection);
                    }
                    log.warn("bricklink.catalog.load.entry_rejected reason=\"{}\"", rejection);
                }
            }
        }

        List<ItemTypeResult> itemTypeResults(Map<String, String> notRecorded, Map<String, Integer> known,
                                             Map<String, Integer> gone) {
            List<ItemTypeResult> results = new ArrayList<>();
            types.forEach((itemType, tally) -> {
                // An unfinished load passes no maps: nothing was recorded for any item type.
                boolean finished = known.containsKey(itemType) || notRecorded.containsKey(itemType);
                String reason = notRecorded.getOrDefault(itemType, finished ? "" : "the load did not finish");
                results.add(new ItemTypeResult(itemType, tally.entries(), tally.added, tally.changed, tally.unchanged,
                        tally.rejected, reason.isEmpty(), reason, known.getOrDefault(itemType, 0),
                        gone.getOrDefault(itemType, 0)));
            });
            return results;
        }
    }
}
