package io.legohunter.ingress.source.load;

import io.legohunter.data.dao.ExternalCatalogItemDao;
import io.legohunter.ingress.source.load.CatalogFileLoadReport.ItemTypeResult;
import io.legohunter.ingress.source.load.CatalogFileLoadReport.Outcome;
import io.legohunter.ingress.source.load.CatalogFileLoadTracker.EntryOutcome;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.assertj.core.groups.Tuple;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CatalogFileLoadsTest {
    private static final int BRICKLINK = 2;
    private static final int REBRICKABLE = 9;
    private static final ZonedDateTime LOAD_TIME = ZonedDateTime.of(2026, 12, 2, 14, 30, 55, 0, ZoneOffset.UTC);
    private static final String FILE = "bricklink/catalog/Gear.xml";

    private static class Entry extends LoadStampedEntry {
    }

    @Mock ExternalCatalogItemDao externalCatalogItemDao;

    private CatalogFileLoads loads;

    @BeforeEach
    void setUp() {
        loads = new CatalogFileLoads(new CatalogLoadMetrics(new SimpleMeterRegistry()), externalCatalogItemDao,
                Duration.ofMinutes(15), Clock.fixed(Instant.parse("2026-12-02T14:31:00Z"), ZoneOffset.UTC));
    }

    private static Entry entry(int position, int total) {
        Entry entry = new Entry();
        entry.setCatalogLoadEpochSecond(LOAD_TIME.toEpochSecond());
        entry.setCatalogLoadFileKey(FILE);
        entry.setCatalogLoadPosition(position);
        entry.setCatalogLoadEntries(total);
        return entry;
    }

    @Test
    void eachLoadHasItsOwnNameAndMetricSource() {
        assertThat(loads.all()).extracting(CatalogFileLoadTracker::endpointName, CatalogFileLoadTracker::metricSource)
                .containsExactly(Tuple.tuple("bricklink", "bricklink"),
                        Tuple.tuple("bricklink-categories", "bricklink_category"),
                        Tuple.tuple("rebrickable-themes", "rebrickable_theme"),
                        Tuple.tuple("rebrickable-sets", "rebrickable_set"));
        assertThat(loads.byEndpointName("bricklink")).contains(loads.bricklinkItems());
        assertThat(loads.byEndpointName("rebrickable-sets")).contains(loads.rebrickableSets());
        assertThat(loads.byEndpointName("lego-wooden-toys")).isEmpty();
    }

    @Test
    void aWholeBricklinkFileIsRecordedForItsItemTypeWithTheLoadTimeOfItsRows() {
        when(externalCatalogItemDao.countByExternalServiceIdAndItemTypeCode(BRICKLINK, "G")).thenReturn(4);
        when(externalCatalogItemDao.countNoLongerListed(BRICKLINK, "G")).thenReturn(1);

        loads.bricklinkItems().record(entry(0, 2), "G", EntryOutcome.ADDED, null);
        verify(externalCatalogItemDao, never()).recordCatalogLoad(any(), anyString(), any());
        loads.bricklinkItems().record(entry(1, 2), "G", EntryOutcome.UNCHANGED, null);

        verify(externalCatalogItemDao).recordCatalogLoad(BRICKLINK, "G", LOAD_TIME);
        CatalogFileLoadReport report = loads.bricklinkItems().status().lastReport();
        assertThat(report.outcome()).isEqualTo(Outcome.COMPLETED);
        assertThat(report.itemTypes()).containsExactly(new ItemTypeResult("G", 2, 1, 0, 1, 0, true, "", 4, 1));
    }

    @Test
    void aFileThatCarriesLessThanHalfOfTheKnownItemsIsNotTakenAsTheWholeCatalog() {
        // BrickLink's download can be narrowed to one category. Such a file must not mark the rest as gone.
        when(externalCatalogItemDao.countByExternalServiceIdAndItemTypeCode(BRICKLINK, "G")).thenReturn(5);

        loads.bricklinkItems().record(entry(0, 2), "G", EntryOutcome.UNCHANGED, null);
        loads.bricklinkItems().record(entry(1, 2), "G", EntryOutcome.UNCHANGED, null);

        verify(externalCatalogItemDao, never()).recordCatalogLoad(any(), anyString(), any());
        CatalogFileLoadReport report = loads.bricklinkItems().status().lastReport();
        assertThat(report.outcome()).isEqualTo(Outcome.COMPLETED_WITH_PROBLEMS);
        assertThat(report.itemTypes().get(0).loadRecorded()).isFalse();
        assertThat(report.itemTypes().get(0).notRecordedReason()).contains("carries 2 of the 5 known items");
    }

    @Test
    void anEntryThatCouldNotBeStoredKeepsItsItemTypeFromBeingRecordedButNotTheOthers() {
        when(externalCatalogItemDao.countByExternalServiceIdAndItemTypeCode(anyInt(), anyString())).thenReturn(1);

        loads.bricklinkItems().record(entry(0, 3), "G", EntryOutcome.UNCHANGED, null);
        loads.bricklinkItems().record(entry(1, 3), "G", EntryOutcome.REJECTED, "G crane: database is away");
        loads.bricklinkItems().record(entry(2, 3), "B", EntryOutcome.UNCHANGED, null);

        // The crane's row was not stamped, so recording the gear load would mark it as no longer listed.
        verify(externalCatalogItemDao, never()).recordCatalogLoad(BRICKLINK, "G", LOAD_TIME);
        verify(externalCatalogItemDao).recordCatalogLoad(BRICKLINK, "B", LOAD_TIME);
        CatalogFileLoadReport report = loads.bricklinkItems().status().lastReport();
        assertThat(report.itemTypes()).extracting(ItemTypeResult::itemType, ItemTypeResult::loadRecorded,
                        ItemTypeResult::notRecordedReason)
                .containsExactly(Tuple.tuple("B", true, ""),
                        Tuple.tuple("G", false, "1 of its entries could not be stored"));
    }

    @Test
    void aWholeRebrickableSetsFileIsRecordedUnderRebrickable() {
        when(externalCatalogItemDao.countByExternalServiceIdAndItemTypeCode(REBRICKABLE, "S")).thenReturn(3);
        when(externalCatalogItemDao.countNoLongerListed(REBRICKABLE, "S")).thenReturn(1);

        loads.rebrickableSets().record(entry(0, 2), CatalogFileLoads.SET, EntryOutcome.ADDED, null);
        loads.rebrickableSets().record(entry(1, 2), CatalogFileLoads.SET, EntryOutcome.UNCHANGED, null);

        verify(externalCatalogItemDao).recordCatalogLoad(REBRICKABLE, "S", LOAD_TIME);
        verify(externalCatalogItemDao, never()).recordCatalogLoad(BRICKLINK, "S", LOAD_TIME);
        CatalogFileLoadReport report = loads.rebrickableSets().status().lastReport();
        assertThat(report.outcome()).isEqualTo(Outcome.COMPLETED);
        assertThat(report.itemTypes()).containsExactly(new ItemTypeResult("S", 2, 1, 0, 1, 0, true, "", 3, 1));
    }

    @Test
    void categoriesAndThemesAreNeverRecorded() {
        loads.bricklinkCategories().record(entry(0, 1), null, EntryOutcome.ADDED, null);
        loads.rebrickableThemes().record(entry(0, 1), null, EntryOutcome.ADDED, null);

        verify(externalCatalogItemDao, never()).recordCatalogLoad(anyInt(), anyString(), any());
        assertThat(loads.bricklinkCategories().status().lastReport().itemTypes()).isEmpty();
        assertThat(loads.rebrickableThemes().status().lastReport().outcome()).isEqualTo(Outcome.COMPLETED);
    }
}
