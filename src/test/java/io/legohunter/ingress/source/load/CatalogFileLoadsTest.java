package io.legohunter.ingress.source.load;

import io.legohunter.data.dao.ExternalCatalogItemDao;
import io.legohunter.ingress.source.load.CatalogFileLoadReport.Outcome;
import io.legohunter.ingress.source.load.CatalogFileLoadTracker.EntryOutcome;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CatalogFileLoadsTest {
    private static final int REBRICKABLE = 9;
    private static final ZonedDateTime LOAD_TIME = ZonedDateTime.of(2026, 12, 3, 20, 41, 1, 0, ZoneOffset.UTC);

    private static class Entry extends LoadStampedEntry {
    }

    @Mock ExternalCatalogItemDao externalCatalogItemDao;

    private CatalogFileLoads loads;

    @BeforeEach
    void setUp() {
        loads = new CatalogFileLoads(new CatalogLoadMetrics(new SimpleMeterRegistry()), externalCatalogItemDao,
                Duration.ofMinutes(15), Clock.fixed(Instant.parse("2026-12-03T20:41:02Z"), ZoneOffset.UTC));
    }

    private static Entry entry(int position, int total) {
        Entry entry = new Entry();
        entry.setCatalogLoadEpochSecond(LOAD_TIME.toEpochSecond());
        entry.setCatalogLoadFileKey("rebrickable/catalog/sets.csv.gz");
        entry.setCatalogLoadPosition(position);
        entry.setCatalogLoadEntries(total);
        return entry;
    }

    @Test
    void eachLoadHasItsOwnNameAndMetricSource() {
        assertThat(loads.all()).extracting(CatalogFileLoadTracker::endpointName, CatalogFileLoadTracker::metricSource)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("bricklink-categories", "bricklink_category"),
                        org.assertj.core.groups.Tuple.tuple("rebrickable-themes", "rebrickable_theme"),
                        org.assertj.core.groups.Tuple.tuple("rebrickable-sets", "rebrickable_set"));
        assertThat(loads.byEndpointName("rebrickable-sets")).contains(loads.rebrickableSets());
        assertThat(loads.byEndpointName("bricklink")).isEmpty();
    }

    @Test
    void aWholeRebrickableSetsFileIsRecordedWithTheLoadTimeOfItsRows() {
        when(externalCatalogItemDao.countByExternalServiceIdAndItemTypeCode(REBRICKABLE, "S")).thenReturn(3);
        when(externalCatalogItemDao.countNoLongerListed(REBRICKABLE, "S")).thenReturn(1);

        loads.rebrickableSets().record(entry(0, 2), EntryOutcome.ADDED, null);
        loads.rebrickableSets().record(entry(1, 2), EntryOutcome.UNCHANGED, null);

        verify(externalCatalogItemDao).recordCatalogLoad(REBRICKABLE, "S", LOAD_TIME);
        CatalogFileLoadReport report = loads.rebrickableSets().status().lastReport();
        assertThat(report.outcome()).isEqualTo(Outcome.COMPLETED);
        assertThat(report.recorded()).isTrue();
        assertThat(report.knownItems()).isEqualTo(3);
        assertThat(report.noLongerListed()).isEqualTo(1);
    }

    @Test
    void aFileWithLessThanHalfOfTheKnownSetsIsLoadedButNotRecorded() {
        when(externalCatalogItemDao.countByExternalServiceIdAndItemTypeCode(REBRICKABLE, "S")).thenReturn(100);

        loads.rebrickableSets().record(entry(0, 1), EntryOutcome.UNCHANGED, null);

        verify(externalCatalogItemDao, never()).recordCatalogLoad(anyInt(), anyString(), any());
        CatalogFileLoadReport report = loads.rebrickableSets().status().lastReport();
        assertThat(report.outcome()).isEqualTo(Outcome.COMPLETED_WITH_PROBLEMS);
        assertThat(report.notRecordedReason()).contains("1 of the 100 known sets");
    }

    @Test
    void aSetThatCouldNotBeStoredKeepsTheLoadFromBeingRecorded() {
        when(externalCatalogItemDao.countByExternalServiceIdAndItemTypeCode(REBRICKABLE, "S")).thenReturn(2);

        loads.rebrickableSets().record(entry(0, 2), EntryOutcome.UNCHANGED, null);
        loads.rebrickableSets().record(entry(1, 2), EntryOutcome.REJECTED, "set 7750-1: it could not be stored");

        verify(externalCatalogItemDao, never()).recordCatalogLoad(anyInt(), anyString(), any());
        assertThat(loads.rebrickableSets().status().lastReport().notRecordedReason())
                .isEqualTo("1 of its entries could not be stored");
    }

    @Test
    void categoriesAndThemesAreNeverRecorded() {
        loads.bricklinkCategories().record(entry(0, 1), EntryOutcome.ADDED, null);
        loads.rebrickableThemes().record(entry(0, 1), EntryOutcome.ADDED, null);

        verify(externalCatalogItemDao, never()).recordCatalogLoad(anyInt(), anyString(), any());
        assertThat(loads.bricklinkCategories().status().lastReport().recorded()).isNull();
        assertThat(loads.rebrickableThemes().status().lastReport().outcome()).isEqualTo(Outcome.COMPLETED);
    }
}
