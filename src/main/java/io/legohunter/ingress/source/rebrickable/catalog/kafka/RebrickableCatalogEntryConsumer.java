package io.legohunter.ingress.source.rebrickable.catalog.kafka;

import io.legohunter.data.dao.ExternalCatalogItemCategoryDao;
import io.legohunter.data.dao.ExternalCatalogItemDao;
import io.legohunter.data.dao.ExternalCategoryDao;
import io.legohunter.data.dto.ExternalCatalogItem;
import io.legohunter.data.dto.ExternalCatalogItemCategory;
import io.legohunter.data.dto.ExternalService;
import io.legohunter.ingress.source.load.CatalogFileLoadTracker;
import io.legohunter.ingress.source.load.CatalogFileLoadTracker.EntryOutcome;
import io.legohunter.ingress.source.load.CatalogFileLoads;
import io.legohunter.ingress.source.rebrickable.catalog.model.RebrickableCatalogEntry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Objects;
import java.util.Optional;

/**
 * Stores one set of a Rebrickable sets file and tells the load tracker how it went.
 *
 * <p>The set is stamped with the load time its file carries. When the whole file is stored the load is
 * recorded, and a Rebrickable set without that stamp then reads as no longer listed. A set that cannot be
 * stored is counted as rejected, with its reason, and the load is then not recorded. This never throws, so one
 * bad entry does not stop the rest.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RebrickableCatalogEntryConsumer {
    private static final int REBRICKABLE = ExternalService.Service.REBRICKABLE.getExternalServiceId();
    private static final String SET = CatalogFileLoads.SET;

    private final ExternalCatalogItemDao externalCatalogItemDao;
    private final ExternalCategoryDao externalCategoryDao;
    private final ExternalCatalogItemCategoryDao externalCatalogItemCategoryDao;
    private final CatalogFileLoads loads;

    @KafkaListener(
            topics = "${kafka.topic-configuration.rebrickable-catalog-entry.topic}",
            groupId = "${kafka.topic-configuration.rebrickable-catalog-entry.consumer.group-id}",
            containerFactory = "rebrickableCatalogEntryContainerFactory")
    public void listen(@Payload RebrickableCatalogEntry entry) {
        EntryOutcome outcome;
        String rejection = null;
        try {
            if (entry.getSetNum() == null || entry.getSetNum().isBlank()) {
                outcome = EntryOutcome.REJECTED;
                rejection = "set \"%s\": it has no set number".formatted(entry.getName());
            } else {
                outcome = store(entry);
            }
        } catch (Exception e) {
            log.error("Failed to process Rebrickable entry {},  message: {}", entry, e.getMessage(), e);
            outcome = EntryOutcome.REJECTED;
            rejection = "set %s: %s".formatted(entry.getSetNum(), CatalogFileLoadTracker.reason(e));
        }
        loads.rebrickableSets().record(entry, SET, outcome, rejection);
    }

    private EntryOutcome store(RebrickableCatalogEntry entry) {
        Optional<ExternalCatalogItem> stored = externalCatalogItemDao
                .findByExternalServiceIdAndItemTypeCodeAndExternalItemKey(REBRICKABLE, SET, entry.getSetNum());
        String itemUrl = String.format("https://rebrickable.com/sets/%s/", entry.getSetNum());
        ExternalCatalogItem externalCatalogItem = ExternalCatalogItem.builder()
                .externalServiceId(REBRICKABLE)
                .externalItemKey(entry.getSetNum())
                .externalUniqueKey(null)
                .itemName(entry.getName())
                .itemTypeCode(SET)
                .yearReleased(entry.getYear())
                .itemUrl(itemUrl)
                .lastSeenAt(loadTime(entry.getCatalogLoadEpochSecond()))
                .build();

        // An unchanged row is still written: the load renews its last seen time.
        externalCatalogItem = externalCatalogItemDao.upsert(externalCatalogItem);
        final Integer externalCatalogItemId = externalCatalogItem.getExternalCatalogItemId();

        // A Rebrickable set's theme id is a Rebrickable theme key, so look it up among Rebrickable categories.
        if (entry.getThemeId() != null) {
            externalCategoryDao.findByExternalServiceIdAndExternalCategoryKey(REBRICKABLE, Integer.toString(entry.getThemeId()))
                    .ifPresent(externalCategory -> externalCatalogItemCategoryDao.upsert(ExternalCatalogItemCategory.builder()
                            .externalCatalogItemId(externalCatalogItemId)
                            .externalCategoryId(externalCategory.getExternalCategoryId())
                            .primary(false)
                            .build()));
        }
        if (stored.isEmpty()) {
            return EntryOutcome.ADDED;
        }
        ExternalCatalogItem before = stored.get();
        boolean same = Objects.equals(before.getItemName(), entry.getName())
                && Objects.equals(before.getYearReleased(), entry.getYear())
                && Objects.equals(before.getItemUrl(), itemUrl);
        return same ? EntryOutcome.UNCHANGED : EntryOutcome.CHANGED;
    }

    /** Whole seconds, in UTC: the same value is written to every row of the load and to the load record. */
    private static ZonedDateTime loadTime(Long epochSecond) {
        return epochSecond == null ? null : Instant.ofEpochSecond(epochSecond).atZone(ZoneOffset.UTC);
    }
}
