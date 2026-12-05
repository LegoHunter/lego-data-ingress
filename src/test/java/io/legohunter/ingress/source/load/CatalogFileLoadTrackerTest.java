package io.legohunter.ingress.source.load;

import io.legohunter.ingress.source.load.CatalogFileLoadReport.Outcome;
import io.legohunter.ingress.source.load.CatalogFileLoadTracker.EntryOutcome;
import io.legohunter.ingress.source.load.CatalogFileLoadTracker.Recording;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class CatalogFileLoadTrackerTest {
    private static final String FILE = "rebrickable/category/20261203T204101Z-themes.csv.gz";
    private static final long LOAD = Instant.parse("2026-12-03T20:41:01Z").getEpochSecond();

    private static class Entry extends LoadStampedEntry {
    }

    /** A clock the test moves. */
    private static class MovingClock extends Clock {
        Instant now = Instant.parse("2026-12-03T20:41:02Z");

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
    private Recording recording = new Recording(true, "", 3, 1);

    private CatalogFileLoadTracker tracker(boolean recorded) {
        return new CatalogFileLoadTracker(recorded ? "rebrickable_set" : "rebrickable_theme", "x", metrics,
                Duration.ofMinutes(15), clock, recorded ? (loadedAt, entries, rejected) -> {
            recorderCalls.add("%s entries=%d rejected=%d".formatted(loadedAt, entries, rejected));
            return recording;
        } : null);
    }

    private static Entry entry(int position, int total) {
        Entry entry = new Entry();
        entry.setCatalogLoadEpochSecond(LOAD);
        entry.setCatalogLoadFileKey(FILE);
        entry.setCatalogLoadPosition(position);
        entry.setCatalogLoadEntries(total);
        return entry;
    }

    private double gauge(String name, String source, String result) {
        var search = registry.get(name).tag("source", source);
        return (result == null ? search : search.tag("result", result)).gauge().value();
    }

    @Test
    void theLoadEndsWithOneReportWhenEveryPositionIsInWhateverTheOrder() {
        CatalogFileLoadTracker tracker = tracker(false);

        tracker.record(entry(2, 3), EntryOutcome.ADDED, null);
        tracker.record(entry(0, 3), EntryOutcome.UNCHANGED, null);
        assertThat(tracker.status().loading()).extracting("fileKey", "entriesSeen", "entriesInFile")
                .containsExactly(org.assertj.core.groups.Tuple.tuple(FILE, 2, 3));
        assertThat(tracker.status().lastReport()).isNull();

        tracker.record(entry(1, 3), EntryOutcome.CHANGED, null);

        assertThat(tracker.status().loading()).isEmpty();
        CatalogFileLoadReport report = tracker.status().lastReport();
        assertThat(report.outcome()).isEqualTo(Outcome.COMPLETED);
        assertThat(report.source()).isEqualTo("rebrickable_theme");
        assertThat(report.fileKey()).isEqualTo(FILE);
        assertThat(report.loadedAt()).isEqualTo(Instant.ofEpochSecond(LOAD));
        assertThat(List.of(report.entriesInFile(), report.entriesSeen(), report.entriesAdded(),
                report.entriesChanged(), report.entriesUnchanged(), report.entriesRejected()))
                .containsExactly(3, 3, 1, 1, 1, 0);
        // A kind that is never recorded says nothing about recording.
        assertThat(report.recorded()).isNull();
        assertThat(gauge("catalog_load_last_run_failed", "rebrickable_theme", null)).isZero();
        assertThat(gauge("catalog_load_entries_current", "rebrickable_theme", "added")).isEqualTo(1);
    }

    @Test
    void anEntryDeliveredTwiceIsCountedOnce() {
        CatalogFileLoadTracker tracker = tracker(false);

        tracker.record(entry(0, 2), EntryOutcome.ADDED, null);
        tracker.record(entry(0, 2), EntryOutcome.ADDED, null);

        assertThat(tracker.status().loading().get(0).entriesSeen()).isEqualTo(1);
        assertThat(tracker.status().lastReport()).isNull();
    }

    @Test
    void anEntryWithoutALoadStampIsNotCounted() {
        CatalogFileLoadTracker tracker = tracker(false);

        tracker.record(new Entry(), EntryOutcome.ADDED, null);

        assertThat(tracker.status().loading()).isEmpty();
        assertThat(tracker.status().lastReports()).isEmpty();
    }

    @Test
    void aRejectedEntryMakesTheLoadEndWithProblemsAndIsListed() {
        CatalogFileLoadTracker tracker = tracker(false);

        tracker.record(entry(0, 2), EntryOutcome.ADDED, null);
        tracker.record(entry(1, 2), EntryOutcome.REJECTED, "theme 7: DataIntegrityViolationException");

        CatalogFileLoadReport report = tracker.status().lastReport();
        assertThat(report.outcome()).isEqualTo(Outcome.COMPLETED_WITH_PROBLEMS);
        assertThat(report.entriesRejected()).isEqualTo(1);
        assertThat(report.rejectedEntries()).containsExactly("theme 7: DataIntegrityViolationException");
        // Not a failed load, but the rejected count is what the alert reads.
        assertThat(gauge("catalog_load_last_run_failed", "rebrickable_theme", null)).isZero();
        assertThat(gauge("catalog_load_entries_current", "rebrickable_theme", "rejected")).isEqualTo(1);
    }

    @Test
    void aRecordedKindIsRecordedOnceWhenTheLastEntryIsIn() {
        CatalogFileLoadTracker tracker = tracker(true);

        tracker.record(entry(0, 2), EntryOutcome.ADDED, null);
        assertThat(recorderCalls).isEmpty();
        tracker.record(entry(1, 2), EntryOutcome.UNCHANGED, null);

        assertThat(recorderCalls).containsExactly("2026-12-03T20:41:01Z entries=2 rejected=0");
        CatalogFileLoadReport report = tracker.status().lastReport();
        assertThat(report.outcome()).isEqualTo(Outcome.COMPLETED);
        assertThat(report.recorded()).isTrue();
        assertThat(report.knownItems()).isEqualTo(3);
        assertThat(report.noLongerListed()).isEqualTo(1);
        assertThat(gauge("catalog_load_entries_current", "rebrickable_set", "no_longer_listed")).isEqualTo(1);
    }

    @Test
    void aLoadThatIsNotRecordedEndsWithProblemsAndSaysWhy() {
        recording = new Recording(false, "the file carries 2 of the 100 known sets", 100, 0);
        CatalogFileLoadTracker tracker = tracker(true);

        tracker.record(entry(0, 1), EntryOutcome.ADDED, null);

        CatalogFileLoadReport report = tracker.status().lastReport();
        assertThat(report.outcome()).isEqualTo(Outcome.COMPLETED_WITH_PROBLEMS);
        assertThat(report.recorded()).isFalse();
        assertThat(report.notRecordedReason()).contains("2 of the 100");
    }

    @Test
    void aRecorderThatFailsDoesNotLoseTheReport() {
        CatalogFileLoadTracker tracker = new CatalogFileLoadTracker("rebrickable_set", "x", metrics,
                Duration.ofMinutes(15), clock, (loadedAt, entries, rejected) -> {
            throw new IllegalStateException("database is away");
        });

        tracker.record(entry(0, 1), EntryOutcome.ADDED, null);

        CatalogFileLoadReport report = tracker.status().lastReport();
        assertThat(report.outcome()).isEqualTo(Outcome.COMPLETED_WITH_PROBLEMS);
        assertThat(report.notRecordedReason()).contains("database is away");
    }

    @Test
    void aLoadWhoseEntriesStopArrivingIsGivenUpAsIncomplete() {
        CatalogFileLoadTracker tracker = tracker(true);
        tracker.record(entry(0, 3), EntryOutcome.ADDED, null);

        clock.now = clock.now.plus(Duration.ofMinutes(14));
        tracker.expireIdle();
        assertThat(tracker.status().lastReport()).isNull();

        clock.now = clock.now.plus(Duration.ofMinutes(2));
        tracker.expireIdle();

        CatalogFileLoadReport report = tracker.status().lastReport();
        assertThat(report.outcome()).isEqualTo(Outcome.INCOMPLETE);
        assertThat(report.message()).contains("handled 1 of the 3 entries");
        assertThat(report.recorded()).isFalse();
        assertThat(recorderCalls).isEmpty();
        assertThat(tracker.status().loading()).isEmpty();
        assertThat(gauge("catalog_load_last_run_failed", "rebrickable_set", null)).isEqualTo(1);
    }

    @Test
    void aRejectedFileIsAFailedLoad() {
        CatalogFileLoadTracker tracker = tracker(false);

        tracker.fileRejected(FILE, "the file could not be read: ZipException: Not in GZIP format");

        CatalogFileLoadReport report = tracker.status().lastReport();
        assertThat(report.outcome()).isEqualTo(Outcome.FILE_REJECTED);
        assertThat(report.message()).contains("Not in GZIP format");
        assertThat(gauge("catalog_load_last_run_failed", "rebrickable_theme", null)).isEqualTo(1);
    }

    @Test
    void twoFilesOfOneKindAreTalliedApartAndOnlyTheLastTenReportsAreKept() {
        CatalogFileLoadTracker tracker = tracker(false);
        for (int i = 0; i < 12; i++) {
            Entry entry = entry(0, 1);
            entry.setCatalogLoadFileKey("file-" + i);
            tracker.record(entry, EntryOutcome.ADDED, null);
        }

        assertThat(tracker.status().lastReports()).hasSize(10);
        assertThat(tracker.status().lastReport().fileKey()).isEqualTo("file-11");
    }
}
