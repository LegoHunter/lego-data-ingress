package io.legohunter.ingress.source.bricklink.catalog.kafka;

import io.legohunter.data.dao.ExternalCatalogItemCategoryDao;
import io.legohunter.data.dao.ExternalCatalogItemDao;
import io.legohunter.data.dao.ExternalCategoryDao;
import io.legohunter.data.dto.ExternalCatalogItem;
import io.legohunter.data.dto.ExternalCatalogItemCategory;
import io.legohunter.data.dto.ExternalService;
import io.legohunter.ingress.source.bricklink.catalog.load.BricklinkCatalogLoadService;
import io.legohunter.ingress.source.bricklink.catalog.load.BricklinkCatalogLoadService.EntryOutcome;
import io.legohunter.ingress.source.bricklink.catalog.model.CatalogEntry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.stereotype.Component;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.Optional;

/**
 * Stores one entry of a BrickLink catalog file and tells {@link BricklinkCatalogLoadService} how it went.
 *
 * <p>An entry that cannot be stored is not dropped silently: it is counted as rejected, with its reason, and
 * the load of its item type is then not recorded. This never throws, so one bad entry does not stop the rest.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BricklinkCatalogEntryConsumer {
    private static final int BRICKLINK = ExternalService.Service.BRICKLINK.getExternalServiceId();

    private final ExternalCatalogItemDao externalCatalogItemDao;
    private final ExternalCategoryDao externalCategoryDao;
    private final ExternalCatalogItemCategoryDao externalCatalogItemCategoryDao;
    private final BricklinkCatalogLoadService loadService;

    @KafkaListener(
            topics = "${kafka.topic-configuration.bricklink-catalog-entry.topic}",
            groupId = "${kafka.topic-configuration.bricklink-catalog-entry.consumer.group-id}",
            containerFactory = "bricklinkCatalogEntryContainerFactory")
    public void listen(@Payload CatalogEntry entry) {
        EntryOutcome outcome;
        String rejection = null;
        try {
            if (blank(entry.getItemType()) || blank(entry.getItemId())) {
                outcome = EntryOutcome.REJECTED;
                rejection = "%s: it has no item type or no item number".formatted(label(entry));
            } else {
                outcome = store(entry);
            }
        } catch (Exception e) {
            log.error("Failed to process Bricklink entry {},  message: {}", entry, e.getMessage(), e);
            outcome = EntryOutcome.REJECTED;
            rejection = "%s: %s".formatted(label(entry), BricklinkCatalogLoadService.reason(e));
        }
        if (entry.getCatalogLoadFileKey() == null || entry.getCatalogLoadPosition() == null
                || entry.getCatalogLoadEntries() == null || entry.getCatalogLoadEpochSecond() == null) {
            return; // published before loads were tallied: stored, not counted
        }
        try {
            loadService.record(entry.getCatalogLoadFileKey() + "@" + entry.getCatalogLoadEpochSecond(),
                    entry.getCatalogLoadFileKey(), entry.getCatalogLoadEpochSecond(), entry.getCatalogLoadPosition(),
                    entry.getCatalogLoadEntries(), entry.getItemType(), outcome, rejection);
        } catch (RuntimeException e) {
            log.error("bricklink.catalog.load.tally_failed entry={}", label(entry), e);
        }
    }

    private EntryOutcome store(CatalogEntry entry) {
        Optional<ExternalCatalogItem> stored = externalCatalogItemDao
                .findByExternalServiceIdAndItemTypeCodeAndExternalItemKey(BRICKLINK, entry.getItemType(), entry.getItemId());
        ExternalCatalogItem externalCatalogItem = ExternalCatalogItem.builder()
                .externalServiceId(BRICKLINK)
                .externalItemKey(entry.getItemId())
                .externalUniqueKey(null)
                .itemName(entry.getItemName())
                .itemTypeCode(entry.getItemType())
                .yearReleased(entry.getItemYear())
                .itemUrl(bricklinkItemUrl(entry.getItemType(), entry.getItemId()))
                .lastSeenAt(BricklinkCatalogLoad.toLoadTime(entry.getCatalogLoadEpochSecond()))
                .build();

        // An unchanged row is still written: the load renews its last seen time.
        externalCatalogItem = externalCatalogItemDao.upsert(externalCatalogItem);
        final Integer externalCatalogItemId = externalCatalogItem.getExternalCatalogItemId();

        if (entry.getCategory() != null) {
            externalCategoryDao.findByExternalServiceIdAndExternalCategoryKey(BRICKLINK, Integer.toString(entry.getCategory()))
                    .ifPresent(externalCategory -> externalCatalogItemCategoryDao.upsert(ExternalCatalogItemCategory.builder()
                            .externalCatalogItemId(externalCatalogItemId)
                            .externalCategoryId(externalCategory.getExternalCategoryId())
                            .primary(true)
                            .build()));
        }
        if (stored.isEmpty()) {
            return EntryOutcome.ADDED;
        }
        ExternalCatalogItem before = stored.get();
        boolean same = Objects.equals(before.getItemName(), entry.getItemName())
                && Objects.equals(before.getYearReleased(), entry.getItemYear())
                && Objects.equals(before.getItemUrl(), bricklinkItemUrl(entry.getItemType(), entry.getItemId()));
        return same ? EntryOutcome.UNCHANGED : EntryOutcome.CHANGED;
    }

    /**
     * The item's catalog page. BrickLink names the item type in the address: {@code ?S=} for a set,
     * {@code ?G=} for gear, {@code ?B=} for a book.
     */
    static String bricklinkItemUrl(String itemType, String itemId) {
        if (itemId == null) {
            return null;
        }
        String type = itemType != null && itemType.matches("[A-Z]") ? itemType : "S";
        return "https://www.bricklink.com/v2/catalog/catalogitem.page?%s=%s"
                .formatted(type, URLEncoder.encode(itemId, StandardCharsets.UTF_8));
    }

    private static String label(CatalogEntry entry) {
        return "%s %s".formatted(blank(entry.getItemType()) ? "?" : entry.getItemType(),
                blank(entry.getItemId()) ? "(no number)" : entry.getItemId());
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
