package io.legohunter.ingress.source.bricklink.catalog.load;

import io.legohunter.data.dao.ExternalCatalogItemDao;
import io.legohunter.ingress.source.bricklink.catalog.load.BricklinkCatalogLoadReport.ItemTypeResult;
import io.legohunter.ingress.source.bricklink.catalog.load.BricklinkCatalogLoadReport.Outcome;
import io.legohunter.ingress.source.bricklink.catalog.load.BricklinkCatalogLoadService.EntryOutcome;
import io.legohunter.ingress.source.load.CatalogLoadMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BricklinkCatalogLoadServiceTest {
    private static final int BRICKLINK = 2;
    private static final long LOAD = Instant.parse("2026-12-02T14:30:55Z").getEpochSecond();
    private static final ZonedDateTime LOAD_TIME = ZonedDateTime.of(2026, 12, 2, 14, 30, 55, 0, ZoneOffset.UTC);
    private static final String GEAR = "bricklink/catalog/Gear.xml";
    private static final String BOOKS = "bricklink/catalog/Books.xml";

    @Mock ExternalCatalogItemDao externalCatalogItemDao;

    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-02T14:31:00Z"));
    private SimpleMeterRegistry meterRegistry;
    private BricklinkCatalogLoadService service;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        Clock clock = new Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return now.get(); }
        };
        service = new BricklinkCatalogLoadService(externalCatalogItemDao, new CatalogLoadMetrics(meterRegistry),
                Duration.ofMinutes(15), clock);
    }

    @Test
    void theLoadIsRecordedOnlyWhenTheLastEntryIsStored() {
        when(externalCatalogItemDao.countByExternalServiceIdAndItemTypeCode(BRICKLINK, "G")).thenReturn(4);
        when(externalCatalogItemDao.countNoLongerListed(BRICKLINK, "G")).thenReturn(1);

        // Entries arrive in no fixed order, from several consumers.
        record(GEAR, 2, 3, "G", EntryOutcome.UNCHANGED);
        record(GEAR, 0, 3, "G", EntryOutcome.ADDED);
        verify(externalCatalogItemDao, never()).recordCatalogLoad(any(), anyString(), any());
        assertThat(service.status().loading())
                .containsExactly(new BricklinkCatalogLoadService.Loading(GEAR, 2, 3));
        assertThat(service.status().lastReport()).isNull();

        record(GEAR, 1, 3, "G", EntryOutcome.CHANGED);

        verify(externalCatalogItemDao).recordCatalogLoad(BRICKLINK, "G", LOAD_TIME);
        BricklinkCatalogLoadReport report = service.status().lastReport();
        assertThat(service.status().loading()).isEmpty();
        assertThat(report.outcome()).isEqualTo(Outcome.COMPLETED);
        assertThat(report.fileKey()).isEqualTo(GEAR);
        assertThat(report.loadTime()).isEqualTo(LOAD_TIME.toInstant());
        assertThat(report.entriesInFile()).isEqualTo(3);
        assertThat(report.entriesSeen()).isEqualTo(3);
        assertThat(report.entriesAdded()).isEqualTo(1);
        assertThat(report.entriesChanged()).isEqualTo(1);
        assertThat(report.entriesUnchanged()).isEqualTo(1);
        assertThat(report.entriesRejected()).isZero();
        assertThat(report.itemTypes()).containsExactly(new ItemTypeResult("G", 3, 1, 1, 1, 0, true, "", 4, 1));
        assertThat(meterRegistry.get("catalog_load_last_run_failed").tag("source", "bricklink").gauge().value()).isZero();
        assertThat(meterRegistry.get("catalog_load_entries_current").tag("source", "bricklink")
                .tag("result", "no_longer_listed").gauge().value()).isEqualTo(1);
    }

    @Test
    void anEntryDeliveredTwiceIsCountedOnce() {
        when(externalCatalogItemDao.countByExternalServiceIdAndItemTypeCode(BRICKLINK, "G")).thenReturn(2);

        record(GEAR, 0, 2, "G", EntryOutcome.ADDED);
        record(GEAR, 0, 2, "G", EntryOutcome.UNCHANGED);
        assertThat(service.status().loading()).containsExactly(new BricklinkCatalogLoadService.Loading(GEAR, 1, 2));
        verify(externalCatalogItemDao, never()).recordCatalogLoad(any(), anyString(), any());

        record(GEAR, 1, 2, "G", EntryOutcome.ADDED);
        assertThat(service.status().lastReport().entriesAdded()).isEqualTo(2);
        assertThat(service.status().lastReport().entriesUnchanged()).isZero();
    }

    @Test
    void twoFilesLoadingAtOnceAreTalliedApartAndEachGetsItsReport() {
        when(externalCatalogItemDao.countByExternalServiceIdAndItemTypeCode(anyInt(), anyString())).thenReturn(1);

        record(GEAR, 0, 2, "G", EntryOutcome.UNCHANGED);
        record(BOOKS, 0, 1, "B", EntryOutcome.UNCHANGED);
        record(GEAR, 1, 2, "G", EntryOutcome.UNCHANGED);

        verify(externalCatalogItemDao).recordCatalogLoad(BRICKLINK, "B", LOAD_TIME);
        verify(externalCatalogItemDao).recordCatalogLoad(BRICKLINK, "G", LOAD_TIME);
        assertThat(service.status().lastReports()).extracting(BricklinkCatalogLoadReport::fileKey)
                .containsExactly(GEAR, BOOKS);
        assertThat(service.status().lastReport().fileKey()).isEqualTo(GEAR);
    }

    @Test
    void aFileThatCarriesLessThanHalfOfTheKnownItemsIsNotTakenAsTheWholeCatalog() {
        // BrickLink's download can be narrowed to one category. Such a file must not mark the rest as gone.
        when(externalCatalogItemDao.countByExternalServiceIdAndItemTypeCode(BRICKLINK, "G")).thenReturn(5);

        record(GEAR, 0, 2, "G", EntryOutcome.UNCHANGED);
        record(GEAR, 1, 2, "G", EntryOutcome.UNCHANGED);

        verify(externalCatalogItemDao, never()).recordCatalogLoad(any(), anyString(), any());
        BricklinkCatalogLoadReport report = service.status().lastReport();
        assertThat(report.outcome()).isEqualTo(Outcome.COMPLETED_WITH_PROBLEMS);
        assertThat(report.itemTypes().get(0).loadRecorded()).isFalse();
        assertThat(report.itemTypes().get(0).notRecordedReason()).contains("carries 2 of the 5 known items");
    }

    @Test
    void anEntryThatCouldNotBeStoredIsListedAndItsItemTypeIsNotRecorded() {
        when(externalCatalogItemDao.countByExternalServiceIdAndItemTypeCode(anyInt(), anyString())).thenReturn(1);

        record(GEAR, 0, 3, "G", EntryOutcome.UNCHANGED);
        service.record(GEAR + "@" + LOAD, GEAR, LOAD, 1, 3, "G", EntryOutcome.REJECTED, "G crane: database is away");
        record(GEAR, 2, 3, "B", EntryOutcome.UNCHANGED);

        // The crane's row was not stamped, so recording the gear load would mark it as no longer listed.
        verify(externalCatalogItemDao, never()).recordCatalogLoad(BRICKLINK, "G", LOAD_TIME);
        verify(externalCatalogItemDao).recordCatalogLoad(BRICKLINK, "B", LOAD_TIME);
        BricklinkCatalogLoadReport report = service.status().lastReport();
        assertThat(report.outcome()).isEqualTo(Outcome.COMPLETED_WITH_PROBLEMS);
        assertThat(report.entriesRejected()).isEqualTo(1);
        assertThat(report.rejectedEntries()).containsExactly("G crane: database is away");
        assertThat(report.itemTypes()).extracting(ItemTypeResult::itemType, ItemTypeResult::loadRecorded)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("B", true),
                        org.assertj.core.groups.Tuple.tuple("G", false));
    }

    @Test
    void aLoadWhoseEntriesStopArrivingIsReportedAsIncompleteAndRecordsNothing() {
        record(GEAR, 0, 3, "G", EntryOutcome.UNCHANGED);

        now.set(now.get().plus(Duration.ofMinutes(14)));
        service.expireIdle();
        assertThat(service.status().lastReport()).isNull();

        now.set(now.get().plus(Duration.ofMinutes(2)));
        service.expireIdle();

        verify(externalCatalogItemDao, never()).recordCatalogLoad(any(), anyString(), any());
        BricklinkCatalogLoadReport report = service.status().lastReport();
        assertThat(service.status().loading()).isEmpty();
        assertThat(report.outcome()).isEqualTo(Outcome.INCOMPLETE);
        assertThat(report.message()).startsWith("this instance stored 1 of the 3 entries");
        assertThat(report.itemTypes().get(0).loadRecorded()).isFalse();
        assertThat(meterRegistry.get("catalog_load_last_run_failed").tag("source", "bricklink").gauge().value())
                .isEqualTo(1);
    }

    @Test
    void aRejectedFileIsReported() {
        service.fileRejected(GEAR, "the file lists no entry");

        BricklinkCatalogLoadReport report = service.status().lastReport();
        assertThat(report.outcome()).isEqualTo(Outcome.FILE_REJECTED);
        assertThat(report.message()).isEqualTo("the file lists no entry");
        assertThat(meterRegistry.get("catalog_load_job").tag("source", "bricklink").tag("outcome", "file_rejected")
                .counter().count()).isEqualTo(1);
    }

    private void record(String file, int position, int total, String itemType, EntryOutcome outcome) {
        service.record(file + "@" + LOAD, file, LOAD, position, total, itemType, outcome, null);
    }
}
