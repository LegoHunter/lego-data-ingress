package io.legohunter.ingress.source.load;

import io.legohunter.ingress.source.load.CatalogFileLoadReport.ItemTypeResult;
import io.legohunter.ingress.source.load.CatalogFileLoadReport.Outcome;
import io.legohunter.ingress.source.load.CatalogFileLoadTracker.EntryOutcome;
import io.legohunter.ingress.source.load.CatalogFileLoadTracker.Loading;
import io.legohunter.ingress.source.load.CatalogFileLoadTracker.Recording;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class CatalogFileLoadTrackerTest {
    private static final String FILE = "bricklink/catalog/Gear.xml";
    private static final long LOAD = Instant.parse("2026-12-02T14:30:55Z").getEpochSecond();

    private static class Entry extends LoadStampedEntry {
    }

    /** A clock the test moves. */
    private static class MovingClock extends Clock {
        Instant now = Instant.parse("2026-12-02T14:31:00Z");

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final CatalogLoadMetrics metrics = new CatalogLoadMetrics(registry);
    private final MovingClock clock = new MovingClock();
    private final List<String> recorderCalls = new ArrayList<>();
    /** What the recorder answers per item type; a type not listed is recorded. */
    private final Map<String, Recording> recordings = new HashMap<>();

    /** A kind that is recorded per item type, like the BrickLink item catalog. */
    private CatalogFileLoadTracker recorded() {
        return new CatalogFileLoadTracker("bricklink", "bricklink", "bricklink.catalog.load", metrics,
                Duration.ofMinutes(15), clock, (itemType, loadTime, entries, rejected) -> {
            recorderCalls.add("%s %s entries=%d rejected=%d".formatted(itemType, loadTime, entries, rejected));
            return recordings.getOrDefault(itemType, new Recording(true, "", 4, 1));
        });
    }

    /** A kind that is never recorded, like categories. */
    private CatalogFileLoadTracker unrecorded() {
        return new CatalogFileLoadTracker("rebrickable_theme", "rebrickable-themes", "catalog.load", metrics,
                Duration.ofMinutes(15), clock, null);
    }

    private static Entry entry(String file, int position, int total) {
        Entry entry = new Entry();
        entry.setCatalogLoadEpochSecond(LOAD);
        entry.setCatalogLoadFileKey(file);
        entry.setCatalogLoadPosition(position);
        entry.setCatalogLoadEntries(total);
        return entry;
    }

    private double gauge(String name, String source, String result) {
        var search = registry.get(name).tag("source", source);
        return (result == null ? search : search.tag("result", result)).gauge().value();
    }

    @Test
    void theLoadIsRecordedOnlyWhenTheLastEntryIsInWhateverTheOrder() {
        CatalogFileLoadTracker tracker = recorded();

        // Entries arrive in no fixed order, from several consumers.
        tracker.record(entry(FILE, 2, 3), "G", EntryOutcome.UNCHANGED, null);
        tracker.record(entry(FILE, 0, 3), "G", EntryOutcome.ADDED, null);
        assertThat(recorderCalls).isEmpty();
        assertThat(tracker.status().loading()).containsExactly(new Loading(FILE, 2, 3));
        assertThat(tracker.status().lastReport()).isNull();

        tracker.record(entry(FILE, 1, 3), "G", EntryOutcome.CHANGED, null);

        assertThat(recorderCalls).containsExactly("G 2026-12-02T14:30:55Z entries=3 rejected=0");
        assertThat(tracker.status().loading()).isEmpty();
        CatalogFileLoadReport report = tracker.status().lastReport();
        assertThat(report.outcome()).isEqualTo(Outcome.COMPLETED);
        assertThat(report.source()).isEqualTo("bricklink");
        assertThat(report.fileKey()).isEqualTo(FILE);
        assertThat(report.loadTime()).isEqualTo(Instant.ofEpochSecond(LOAD));
        assertThat(List.of(report.entriesInFile(), report.entriesSeen(), report.entriesAdded(),
                report.entriesChanged(), report.entriesUnchanged(), report.entriesRejected()))
                .containsExactly(3, 3, 1, 1, 1, 0);
        assertThat(report.itemTypes()).containsExactly(new ItemTypeResult("G", 3, 1, 1, 1, 0, true, "", 4, 1));
        assertThat(gauge("catalog_load_last_run_failed", "bricklink", null)).isZero();
        assertThat(gauge("catalog_load_entries_current", "bricklink", "no_longer_listed")).isEqualTo(1);
    }

    @Test
    void anEntryDeliveredTwiceIsCountedOnce() {
        CatalogFileLoadTracker tracker = recorded();

        tracker.record(entry(FILE, 0, 2), "G", EntryOutcome.ADDED, null);
        tracker.record(entry(FILE, 0, 2), "G", EntryOutcome.UNCHANGED, null);
        assertThat(tracker.status().loading()).containsExactly(new Loading(FILE, 1, 2));
        assertThat(recorderCalls).isEmpty();

        tracker.record(entry(FILE, 1, 2), "G", EntryOutcome.ADDED, null);
        assertThat(tracker.status().lastReport().entriesAdded()).isEqualTo(2);
        assertThat(tracker.status().lastReport().entriesUnchanged()).isZero();
    }

    @Test
    void anEntryWithoutALoadStampIsNotCounted() {
        CatalogFileLoadTracker tracker = recorded();

        tracker.record(new Entry(), "G", EntryOutcome.ADDED, null);

        assertThat(tracker.status().loading()).isEmpty();
        assertThat(tracker.status().lastReports()).isEmpty();
    }

    @Test
    void twoFilesLoadingAtOnceAreTalliedApartAndEachGetsItsReport() {
        CatalogFileLoadTracker tracker = recorded();
        String books = "bricklink/catalog/Books.xml";

        tracker.record(entry(FILE, 0, 2), "G", EntryOutcome.UNCHANGED, null);
        tracker.record(entry(books, 0, 1), "B", EntryOutcome.UNCHANGED, null);
        tracker.record(entry(FILE, 1, 2), "G", EntryOutcome.UNCHANGED, null);

        assertThat(recorderCalls).containsExactly("B 2026-12-02T14:30:55Z entries=1 rejected=0",
                "G 2026-12-02T14:30:55Z entries=2 rejected=0");
        assertThat(tracker.status().lastReports()).extracting(CatalogFileLoadReport::fileKey)
                .containsExactly(FILE, books);
    }

    @Test
    void anItemTypeThatIsNotRecordedMakesTheLoadEndWithProblemsAndSaysWhy() {
        recordings.put("G", new Recording(false, "the file carries 2 of the 5 known items", 5, 0));
        CatalogFileLoadTracker tracker = recorded();

        tracker.record(entry(FILE, 0, 2), "G", EntryOutcome.UNCHANGED, null);
        tracker.record(entry(FILE, 1, 2), "G", EntryOutcome.UNCHANGED, null);

        CatalogFileLoadReport report = tracker.status().lastReport();
        assertThat(report.outcome()).isEqualTo(Outcome.COMPLETED_WITH_PROBLEMS);
        assertThat(report.itemTypes().get(0).loadRecorded()).isFalse();
        assertThat(report.itemTypes().get(0).notRecordedReason()).contains("carries 2 of the 5 known items");
    }

    @Test
    void aRejectedEntryIsListedAndCountedForItsItemType() {
        CatalogFileLoadTracker tracker = recorded();

        tracker.record(entry(FILE, 0, 3), "G", EntryOutcome.UNCHANGED, null);
        tracker.record(entry(FILE, 1, 3), "G", EntryOutcome.REJECTED, "G crane: database is away");
        tracker.record(entry(FILE, 2, 3), "B", EntryOutcome.UNCHANGED, null);

        // The recorder is told how many of the type were rejected; it decides not to record that type.
        assertThat(recorderCalls).containsExactly("B 2026-12-02T14:30:55Z entries=1 rejected=0",
                "G 2026-12-02T14:30:55Z entries=2 rejected=1");
        CatalogFileLoadReport report = tracker.status().lastReport();
        assertThat(report.outcome()).isEqualTo(Outcome.COMPLETED_WITH_PROBLEMS);
        assertThat(report.entriesRejected()).isEqualTo(1);
        assertThat(report.rejectedEntries()).containsExactly("G crane: database is away");
        assertThat(report.itemTypes()).extracting(ItemTypeResult::itemType, ItemTypeResult::rejected)
                .containsExactly(Tuple.tuple("B", 0), Tuple.tuple("G", 1));
        // Not a failed load, but the rejected count is what the alert reads.
        assertThat(gauge("catalog_load_last_run_failed", "bricklink", null)).isZero();
        assertThat(gauge("catalog_load_entries_current", "bricklink", "rejected")).isEqualTo(1);
    }

    @Test
    void aRejectedEntryWithoutAnItemTypeIsCountedAndMentioned() {
        CatalogFileLoadTracker tracker = recorded();

        tracker.record(entry(FILE, 0, 1), null, EntryOutcome.REJECTED, "? (no number): it has no item type");

        CatalogFileLoadReport report = tracker.status().lastReport();
        assertThat(report.outcome()).isEqualTo(Outcome.COMPLETED_WITH_PROBLEMS);
        assertThat(report.message()).isEqualTo("1 entries have no item type");
        assertThat(report.itemTypes()).isEmpty();
        assertThat(recorderCalls).isEmpty();
    }

    @Test
    void aRecorderThatFailsDoesNotLoseTheReport() {
        CatalogFileLoadTracker tracker = new CatalogFileLoadTracker("rebrickable_set", "x", "catalog.load", metrics,
                Duration.ofMinutes(15), clock, (itemType, loadTime, entries, rejected) -> {
            throw new IllegalStateException("database is away");
        });

        tracker.record(entry(FILE, 0, 1), "S", EntryOutcome.ADDED, null);

        CatalogFileLoadReport report = tracker.status().lastReport();
        assertThat(report.outcome()).isEqualTo(Outcome.COMPLETED_WITH_PROBLEMS);
        assertThat(report.itemTypes().get(0).notRecordedReason()).contains("database is away");
    }

    @Test
    void aLoadWhoseEntriesStopArrivingIsReportedAsIncompleteAndRecordsNothing() {
        CatalogFileLoadTracker tracker = recorded();
        tracker.record(entry(FILE, 0, 3), "G", EntryOutcome.UNCHANGED, null);

        clock.now = clock.now.plus(Duration.ofMinutes(14));
        tracker.expireIdle();
        assertThat(tracker.status().lastReport()).isNull();

        clock.now = clock.now.plus(Duration.ofMinutes(2));
        tracker.expireIdle();

        assertThat(recorderCalls).isEmpty();
        CatalogFileLoadReport report = tracker.status().lastReport();
        assertThat(tracker.status().loading()).isEmpty();
        assertThat(report.outcome()).isEqualTo(Outcome.INCOMPLETE);
        assertThat(report.message()).startsWith("this instance stored 1 of the 3 entries");
        assertThat(report.itemTypes().get(0).loadRecorded()).isFalse();
        assertThat(report.itemTypes().get(0).notRecordedReason()).isEqualTo("the load did not finish");
        assertThat(gauge("catalog_load_last_run_failed", "bricklink", null)).isEqualTo(1);
    }

    @Test
    void aRejectedFileIsAFailedLoad() {
        CatalogFileLoadTracker tracker = recorded();

        tracker.fileRejected(FILE, "the file lists no entry");

        CatalogFileLoadReport report = tracker.status().lastReport();
        assertThat(report.outcome()).isEqualTo(Outcome.FILE_REJECTED);
        assertThat(report.message()).isEqualTo("the file lists no entry");
        assertThat(registry.get("catalog_load_job").tag("source", "bricklink").tag("outcome", "file_rejected")
                .counter().count()).isEqualTo(1);
        assertThat(gauge("catalog_load_last_run_failed", "bricklink", null)).isEqualTo(1);
    }

    @Test
    void aKindThatIsNeverRecordedTalliesWithoutItemTypes() {
        CatalogFileLoadTracker tracker = unrecorded();

        tracker.record(entry(FILE, 0, 2), null, EntryOutcome.ADDED, null);
        tracker.record(entry(FILE, 1, 2), null, EntryOutcome.REJECTED, "theme 7: database is away");

        CatalogFileLoadReport report = tracker.status().lastReport();
        assertThat(report.outcome()).isEqualTo(Outcome.COMPLETED_WITH_PROBLEMS);
        assertThat(report.source()).isEqualTo("rebrickable_theme");
        assertThat(report.itemTypes()).isEmpty();
        // No item type is expected of such a kind, so none is reported missing.
        assertThat(report.message()).isEmpty();
        assertThat(report.entriesAdded()).isEqualTo(1);
        assertThat(report.rejectedEntries()).containsExactly("theme 7: database is away");
    }

    @Test
    void onlyTheLastTenReportsAreKept() {
        CatalogFileLoadTracker tracker = unrecorded();
        for (int i = 0; i < 12; i++) {
            tracker.record(entry("file-" + i, 0, 1), null, EntryOutcome.ADDED, null);
        }

        assertThat(tracker.status().lastReports()).hasSize(10);
        assertThat(tracker.status().lastReport().fileKey()).isEqualTo("file-11");
    }

    @Test
    void aFinishedLoadCarriesItsNoticesAndAnUnfinishedOneHasNone() {
        List<java.util.Set<String>> asked = new ArrayList<>();
        CatalogFileLoadTracker tracker = new CatalogFileLoadTracker("bricklink", "bricklink", "bricklink.catalog.load",
                metrics, Duration.ofMinutes(15), clock, (itemType, loadTime, entries, rejected) -> new Recording(true, "", 1, 0),
                itemTypes -> {
                    asked.add(itemTypes);
                    return List.of("item 982 has no BrickLink link");
                });

        tracker.record(entry("bricklink/catalog/Gear.xml", 0, 2), "G", EntryOutcome.UNCHANGED, null);
        assertThat(asked).isEmpty();
        tracker.record(entry("bricklink/catalog/Gear.xml", 1, 2), "B", EntryOutcome.UNCHANGED, null);

        assertThat(asked).containsExactly(java.util.Set.of("B", "G"));
        assertThat(tracker.status().lastReport().notices()).containsExactly("item 982 has no BrickLink link");
        assertThat(tracker.status().lastReport().outcome()).isEqualTo(CatalogFileLoadReport.Outcome.COMPLETED);

        tracker.record(entry("bricklink/catalog/Books.xml", 0, 2), "B", EntryOutcome.UNCHANGED, null);
        clock.now = clock.now.plus(Duration.ofMinutes(16));
        tracker.expireIdle();
        assertThat(tracker.status().lastReport().outcome()).isEqualTo(CatalogFileLoadReport.Outcome.INCOMPLETE);
        assertThat(tracker.status().lastReport().notices()).isEmpty();
    }

    @Test
    void noticesThatCannotBeWorkedOutDoNotLoseTheReport() {
        CatalogFileLoadTracker tracker = new CatalogFileLoadTracker("bricklink", "bricklink", "bricklink.catalog.load",
                metrics, Duration.ofMinutes(15), clock, (itemType, loadTime, entries, rejected) -> new Recording(true, "", 1, 0),
                itemTypes -> {
                    throw new IllegalStateException("database is away");
                });

        tracker.record(entry("bricklink/catalog/Gear.xml", 0, 1), "G", EntryOutcome.UNCHANGED, null);

        assertThat(tracker.status().lastReport().outcome()).isEqualTo(CatalogFileLoadReport.Outcome.COMPLETED);
        assertThat(tracker.status().lastReport().notices())
                .containsExactly("the notices could not be worked out: IllegalStateException: database is away");
    }
}
