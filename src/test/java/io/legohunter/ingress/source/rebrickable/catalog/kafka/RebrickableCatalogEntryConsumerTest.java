package io.legohunter.ingress.source.rebrickable.catalog.kafka;

import io.legohunter.data.dao.ExternalCatalogItemCategoryDao;
import io.legohunter.data.dao.ExternalCatalogItemDao;
import io.legohunter.data.dao.ExternalCategoryDao;
import io.legohunter.data.dto.ExternalCatalogItem;
import io.legohunter.data.dto.ExternalCatalogItemCategory;
import io.legohunter.data.dto.ExternalCategory;
import io.legohunter.ingress.source.load.CatalogFileLoadReport;
import io.legohunter.ingress.source.load.CatalogFileLoads;
import io.legohunter.ingress.source.load.CatalogLoadMetrics;
import io.legohunter.ingress.source.load.LoadStampedEntry;
import io.legohunter.ingress.source.rebrickable.catalog.model.RebrickableCatalogEntry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RebrickableCatalogEntryConsumerTest {

    private static final int BRICKLINK_SERVICE_ID = 2;
    private static final int REBRICKABLE_SERVICE_ID = 9;
    private static final ZonedDateTime LOAD_TIME = ZonedDateTime.of(2026, 12, 3, 20, 41, 1, 0, ZoneOffset.UTC);

    @Mock
    private ExternalCatalogItemDao externalCatalogItemDao;
    @Mock
    private ExternalCategoryDao externalCategoryDao;
    @Mock
    private ExternalCatalogItemCategoryDao externalCatalogItemCategoryDao;

    private CatalogFileLoads loads;
    private RebrickableCatalogEntryConsumer consumer;

    @BeforeEach
    void setUp() {
        loads = new CatalogFileLoads(new CatalogLoadMetrics(new SimpleMeterRegistry()), externalCatalogItemDao,
                Duration.ofMinutes(15), Clock.fixed(Instant.parse("2026-12-03T20:41:02Z"), ZoneOffset.UTC));
        consumer = new RebrickableCatalogEntryConsumer(externalCatalogItemDao, externalCategoryDao,
                externalCatalogItemCategoryDao, loads);
        lenient().when(externalCatalogItemDao.upsert(any(ExternalCatalogItem.class)))
                .thenAnswer(invocation -> {
                    ExternalCatalogItem item = invocation.getArgument(0);
                    item.setExternalCatalogItemId(1234);
                    return item;
                });
    }

    @Test
    void linksTheSetToItsRebrickableTheme() {
        ExternalCategory rebrickableTheme = ExternalCategory.builder()
                .externalCategoryId(77)
                .externalServiceId(REBRICKABLE_SERVICE_ID)
                .externalCategoryKey("233")
                .build();
        when(externalCategoryDao.findByExternalServiceIdAndExternalCategoryKey(REBRICKABLE_SERVICE_ID, "233"))
                .thenReturn(Optional.of(rebrickableTheme));

        consumer.listen(entry("10194-1", 233));

        ArgumentCaptor<ExternalCatalogItemCategory> link = ArgumentCaptor.forClass(ExternalCatalogItemCategory.class);
        verify(externalCatalogItemCategoryDao).upsert(link.capture());
        assertThat(link.getValue().getExternalCatalogItemId()).isEqualTo(1234);
        assertThat(link.getValue().getExternalCategoryId()).isEqualTo(77);
    }

    @Test
    void neverLooksTheThemeUpAmongBricklinkCategories() {
        // Rebrickable theme ids and BrickLink category ids are unrelated numbering schemes.
        consumer.listen(entry("10194-1", 233));

        verify(externalCategoryDao).findByExternalServiceIdAndExternalCategoryKey(REBRICKABLE_SERVICE_ID, "233");
        verify(externalCategoryDao, never()).findByExternalServiceIdAndExternalCategoryKey(eq(BRICKLINK_SERVICE_ID), anyString());
    }

    @Test
    void upsertsTheSetAsARebrickableItem() {
        consumer.listen(entry("10194-1", 233));

        ArgumentCaptor<ExternalCatalogItem> item = ArgumentCaptor.forClass(ExternalCatalogItem.class);
        verify(externalCatalogItemDao).upsert(item.capture());
        assertThat(item.getValue().getExternalServiceId()).isEqualTo(REBRICKABLE_SERVICE_ID);
        assertThat(item.getValue().getExternalItemKey()).isEqualTo("10194-1");
    }

    @Test
    void createsNoLinkWhenTheThemeIsNotLoaded() {
        when(externalCategoryDao.findByExternalServiceIdAndExternalCategoryKey(REBRICKABLE_SERVICE_ID, "999"))
                .thenReturn(Optional.empty());

        consumer.listen(entry("10194-1", 999));

        verify(externalCatalogItemCategoryDao, never()).upsert(any());
    }

    @Test
    void theSetIsStampedWithTheLoadTimeOfItsFileAndTheFinishedLoadIsRecorded() {
        when(externalCatalogItemDao.countByExternalServiceIdAndItemTypeCode(REBRICKABLE_SERVICE_ID, "S")).thenReturn(1);
        RebrickableCatalogEntry entry = entry("10194-1", 233);
        LoadStampedEntry.stampAll(List.of(entry), "rebrickable/catalog/sets.csv.gz", LOAD_TIME.toEpochSecond());

        consumer.listen(entry);

        ArgumentCaptor<ExternalCatalogItem> item = ArgumentCaptor.forClass(ExternalCatalogItem.class);
        verify(externalCatalogItemDao).upsert(item.capture());
        assertThat(item.getValue().getLastSeenAt()).isEqualTo(LOAD_TIME);
        assertThat(item.getValue().getItemTypeCode()).isEqualTo("S");
        verify(externalCatalogItemDao).recordCatalogLoad(REBRICKABLE_SERVICE_ID, "S", LOAD_TIME);
        CatalogFileLoadReport report = loads.rebrickableSets().status().lastReport();
        assertThat(report.outcome()).isEqualTo(CatalogFileLoadReport.Outcome.COMPLETED);
        assertThat(report.entriesAdded()).isEqualTo(1);
        assertThat(report.itemTypes().get(0).loadRecorded()).isTrue();
    }

    @Test
    void aSetAlreadyStoredCountsAsUnchangedOrChanged() {
        when(externalCatalogItemDao.countByExternalServiceIdAndItemTypeCode(REBRICKABLE_SERVICE_ID, "S")).thenReturn(2);
        when(externalCatalogItemDao.findByExternalServiceIdAndItemTypeCodeAndExternalItemKey(REBRICKABLE_SERVICE_ID, "S", "10194-1"))
                .thenReturn(Optional.of(ExternalCatalogItem.builder().itemName("Emerald Night").yearReleased(2009)
                        .itemUrl("https://rebrickable.com/sets/10194-1/").build()));
        when(externalCatalogItemDao.findByExternalServiceIdAndItemTypeCodeAndExternalItemKey(REBRICKABLE_SERVICE_ID, "S", "7750-1"))
                .thenReturn(Optional.of(ExternalCatalogItem.builder().itemName("Steam Engine").yearReleased(1980)
                        .itemUrl("https://rebrickable.com/sets/7750-1/").build()));
        List<RebrickableCatalogEntry> entries = List.of(entry("10194-1", 233), entry("7750-1", 233));
        LoadStampedEntry.stampAll(entries, "rebrickable/catalog/sets.csv.gz", LOAD_TIME.toEpochSecond());

        entries.forEach(consumer::listen);

        CatalogFileLoadReport report = loads.rebrickableSets().status().lastReport();
        assertThat(report.entriesUnchanged()).isEqualTo(1);
        assertThat(report.entriesChanged()).isEqualTo(1);
    }

    @Test
    void aSetThatCannotBeStoredIsRejectedWithItsReasonAndTheLoadIsNotRecorded() {
        when(externalCatalogItemDao.upsert(any(ExternalCatalogItem.class))).thenThrow(new IllegalStateException("database is away"));
        RebrickableCatalogEntry entry = entry("10194-1", 233);
        LoadStampedEntry.stampAll(List.of(entry), "rebrickable/catalog/sets.csv.gz", LOAD_TIME.toEpochSecond());

        consumer.listen(entry);

        verify(externalCatalogItemDao, never()).recordCatalogLoad(anyInt(), anyString(), any());
        CatalogFileLoadReport report = loads.rebrickableSets().status().lastReport();
        assertThat(report.outcome()).isEqualTo(CatalogFileLoadReport.Outcome.COMPLETED_WITH_PROBLEMS);
        assertThat(report.rejectedEntries()).containsExactly("set 10194-1: IllegalStateException: database is away");
    }

    @Test
    void aSetWithoutAThemeIsStoredWithoutALink() {
        RebrickableCatalogEntry entry = entry("10194-1", 233);
        entry.setThemeId(null);

        consumer.listen(entry);

        verify(externalCatalogItemDao).upsert(any(ExternalCatalogItem.class));
        verify(externalCatalogItemCategoryDao, never()).upsert(any());
    }

    @Test
    void anEntryPublishedBeforeLoadsWereTalliedIsStoredWithoutAStampAndNotCounted() {
        consumer.listen(entry("10194-1", 233));

        ArgumentCaptor<ExternalCatalogItem> item = ArgumentCaptor.forClass(ExternalCatalogItem.class);
        verify(externalCatalogItemDao).upsert(item.capture());
        assertThat(item.getValue().getLastSeenAt()).isNull();
        assertThat(loads.rebrickableSets().status().lastReports()).isEmpty();
    }

    private static RebrickableCatalogEntry entry(String setNum, int themeId) {
        RebrickableCatalogEntry entry = new RebrickableCatalogEntry();
        entry.setSetNum(setNum);
        entry.setName("Emerald Night");
        entry.setYear(2009);
        entry.setThemeId(themeId);
        return entry;
    }
}
