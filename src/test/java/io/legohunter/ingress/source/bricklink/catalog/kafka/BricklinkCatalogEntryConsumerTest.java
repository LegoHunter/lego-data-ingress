package io.legohunter.ingress.source.bricklink.catalog.kafka;

import io.legohunter.data.dao.ExternalCatalogItemCategoryDao;
import io.legohunter.data.dao.ExternalCatalogItemDao;
import io.legohunter.data.dao.ExternalCategoryDao;
import io.legohunter.data.dto.ExternalCatalogItem;
import io.legohunter.data.dto.ExternalCatalogItemCategory;
import io.legohunter.data.dto.ExternalCategory;
import io.legohunter.ingress.source.bricklink.catalog.load.BricklinkCatalogLoadService;
import io.legohunter.ingress.source.bricklink.catalog.load.BricklinkCatalogLoadService.EntryOutcome;
import io.legohunter.ingress.source.bricklink.catalog.model.CatalogEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BricklinkCatalogEntryConsumerTest {
    private static final int BRICKLINK = 2;
    private static final long LOAD = Instant.parse("2026-12-02T14:30:55Z").getEpochSecond();
    private static final String FILE = "bricklink/catalog/Gear.xml";
    private static final String LOAD_KEY = FILE + "@" + LOAD;
    private static final String FERRY_URL = "https://www.bricklink.com/v2/catalog/catalogitem.page?G=330";

    @Mock ExternalCatalogItemDao externalCatalogItemDao;
    @Mock ExternalCategoryDao externalCategoryDao;
    @Mock ExternalCatalogItemCategoryDao externalCatalogItemCategoryDao;
    @Mock BricklinkCatalogLoadService loadService;

    @InjectMocks BricklinkCatalogEntryConsumer consumer;

    @Test
    void aNewEntryIsStoredWithTheLoadTimeAndCountedAsAdded() {
        when(externalCatalogItemDao.findByExternalServiceIdAndItemTypeCodeAndExternalItemKey(BRICKLINK, "G", "330"))
                .thenReturn(Optional.empty());
        when(externalCatalogItemDao.upsert(any())).thenAnswer(invocation -> {
            ExternalCatalogItem item = invocation.getArgument(0);
            item.setExternalCatalogItemId(77);
            return item;
        });
        when(externalCategoryDao.findByExternalServiceIdAndExternalCategoryKey(BRICKLINK, "645"))
                .thenReturn(Optional.of(ExternalCategory.builder().externalCategoryId(9).build()));

        consumer.listen(entry("G", "330", "Wooden Ferry", 1957, 4, 10));

        ArgumentCaptor<ExternalCatalogItem> stored = ArgumentCaptor.forClass(ExternalCatalogItem.class);
        verify(externalCatalogItemDao).upsert(stored.capture());
        assertThat(stored.getValue().getItemTypeCode()).isEqualTo("G");
        assertThat(stored.getValue().getItemUrl()).isEqualTo(FERRY_URL);
        assertThat(stored.getValue().getLastSeenAt().toEpochSecond()).isEqualTo(LOAD);
        ArgumentCaptor<ExternalCatalogItemCategory> category = ArgumentCaptor.forClass(ExternalCatalogItemCategory.class);
        verify(externalCatalogItemCategoryDao).upsert(category.capture());
        assertThat(category.getValue().getExternalCatalogItemId()).isEqualTo(77);
        assertThat(category.getValue().getExternalCategoryId()).isEqualTo(9);
        verify(loadService).record(eq(LOAD_KEY), eq(FILE), eq(LOAD), eq(4), eq(10), eq("G"), eq(EntryOutcome.ADDED),
                isNull());
    }

    @Test
    void aStoredEntryIsUnchangedOrChangedAndIsWrittenEitherWay() {
        ExternalCatalogItem ferry = ExternalCatalogItem.builder().externalCatalogItemId(77).itemName("Wooden Ferry")
                .yearReleased(1957).itemUrl(FERRY_URL).build();
        when(externalCatalogItemDao.findByExternalServiceIdAndItemTypeCodeAndExternalItemKey(BRICKLINK, "G", "330"))
                .thenReturn(Optional.of(ferry));
        when(externalCatalogItemDao.upsert(any())).thenReturn(ferry);
        when(externalCategoryDao.findByExternalServiceIdAndExternalCategoryKey(BRICKLINK, "645")).thenReturn(Optional.empty());

        consumer.listen(entry("G", "330", "Wooden Ferry", 1957, 0, 2));
        consumer.listen(entry("G", "330", "Wooden Ferry, renamed", 1957, 1, 2));

        // The unchanged row is written too: the load renews its last seen time.
        verify(externalCatalogItemDao, org.mockito.Mockito.times(2)).upsert(any());
        verify(loadService).record(eq(LOAD_KEY), eq(FILE), eq(LOAD), eq(0), eq(2), eq("G"), eq(EntryOutcome.UNCHANGED),
                isNull());
        verify(loadService).record(eq(LOAD_KEY), eq(FILE), eq(LOAD), eq(1), eq(2), eq("G"), eq(EntryOutcome.CHANGED),
                isNull());
    }

    @Test
    void anEntryThatCannotBeStoredIsCountedAsRejectedWithItsReason() {
        when(externalCatalogItemDao.findByExternalServiceIdAndItemTypeCodeAndExternalItemKey(BRICKLINK, "G", "crane"))
                .thenThrow(new IllegalStateException("database is away"));

        consumer.listen(entry("G", "crane", "Wooden Crane", 1950, 3, 10));
        consumer.listen(entry(null, "crane", "Wooden Crane", 1950, 5, 10));

        verify(externalCatalogItemDao, never()).upsert(any());
        verify(loadService).record(eq(LOAD_KEY), eq(FILE), eq(LOAD), eq(3), eq(10), eq("G"), eq(EntryOutcome.REJECTED),
                eq("G crane: IllegalStateException: database is away"));
        verify(loadService).record(eq(LOAD_KEY), eq(FILE), eq(LOAD), eq(5), eq(10), isNull(), eq(EntryOutcome.REJECTED),
                contains("no item type"));
    }

    @Test
    void anEntryPublishedBeforeLoadsWereTalliedIsStoredAndNotCounted() {
        when(externalCatalogItemDao.findByExternalServiceIdAndItemTypeCodeAndExternalItemKey(BRICKLINK, "S", "7750-1"))
                .thenReturn(Optional.empty());
        when(externalCatalogItemDao.upsert(any())).thenAnswer(invocation -> invocation.getArgument(0));
        CatalogEntry old = entry("S", "7750-1", "Steam Engine", 1980, 0, 1);
        old.setCatalogLoadFileKey(null);
        old.setCatalogLoadPosition(null);
        old.setCatalogLoadEntries(null);

        consumer.listen(old);

        verify(externalCatalogItemDao).upsert(any());
        verifyNoInteractions(loadService);
        verify(loadService, never()).record(anyString(), anyString(), anyLong(), anyInt(), anyInt(), any(), any(), any());
    }

    @Test
    void theItemAddressNamesTheItemType() {
        assertThat(BricklinkCatalogEntryConsumer.bricklinkItemUrl("S", "7750-1"))
                .isEqualTo("https://www.bricklink.com/v2/catalog/catalogitem.page?S=7750-1");
        assertThat(BricklinkCatalogEntryConsumer.bricklinkItemUrl("G", "330")).isEqualTo(FERRY_URL);
        assertThat(BricklinkCatalogEntryConsumer.bricklinkItemUrl("B", "b 01"))
                .isEqualTo("https://www.bricklink.com/v2/catalog/catalogitem.page?B=b+01");
        assertThat(BricklinkCatalogEntryConsumer.bricklinkItemUrl("G", null)).isNull();
    }

    private static CatalogEntry entry(String itemType, String itemId, String name, Integer year, int position, int total) {
        CatalogEntry entry = new CatalogEntry();
        entry.setItemType(itemType);
        entry.setItemId(itemId);
        entry.setItemName(name);
        entry.setItemYear(year);
        entry.setCategory(645);
        entry.setCatalogLoadEpochSecond(LOAD);
        entry.setCatalogLoadFileKey(FILE);
        entry.setCatalogLoadPosition(position);
        entry.setCatalogLoadEntries(total);
        return entry;
    }
}
