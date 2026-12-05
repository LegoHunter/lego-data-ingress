package io.legohunter.ingress.source.bricklink.categories.kafka;

import io.legohunter.data.dao.ExternalCategoryDao;
import io.legohunter.data.dto.ExternalCategory;
import io.legohunter.data.dto.ExternalService;
import io.legohunter.ingress.source.bricklink.categories.model.CategoryEntry;
import io.legohunter.ingress.source.load.CatalogFileLoadTracker;
import io.legohunter.ingress.source.load.CatalogFileLoadTracker.EntryOutcome;
import io.legohunter.ingress.source.load.CatalogFileLoads;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.stereotype.Component;

import java.util.Objects;
import java.util.Optional;

/**
 * Stores one category of a BrickLink categories file and tells the load tracker how it went. A category that
 * cannot be stored is counted as rejected, with its reason. This never throws, so one bad entry does not stop
 * the rest.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BricklinkCategoryEntryConsumer {
    private static final int BRICKLINK = ExternalService.Service.BRICKLINK.getExternalServiceId();

    private final ExternalCategoryDao externalCategoryDao;
    private final CatalogFileLoads loads;

    @KafkaListener(
            topics = "${kafka.topic-configuration.bricklink-category-entry.topic}",
            groupId = "${kafka.topic-configuration.bricklink-category-entry.consumer.group-id}",
            containerFactory = "bricklinkCategoryEntryContainerFactory")
    public void listen(@Payload CategoryEntry entry) {
        EntryOutcome outcome;
        String rejection = null;
        try {
            if (entry.getCategory() == null) {
                outcome = EntryOutcome.REJECTED;
                rejection = "category \"%s\": it has no category id".formatted(entry.getCategoryName());
            } else {
                outcome = store(entry);
            }
        } catch (Exception e) {
            log.error("Failed to process Bricklink Category entry {},  message: {}", entry, e.getMessage(), e);
            outcome = EntryOutcome.REJECTED;
            rejection = "category %s: %s".formatted(entry.getCategory(), CatalogFileLoadTracker.reason(e));
        }
        loads.bricklinkCategories().record(entry, null, outcome, rejection);
    }

    private EntryOutcome store(CategoryEntry entry) {
        String key = String.valueOf(entry.getCategory());
        Optional<ExternalCategory> stored = externalCategoryDao.findByExternalServiceIdAndExternalCategoryKey(BRICKLINK, key);
        externalCategoryDao.upsert(ExternalCategory.builder()
                .externalServiceId(BRICKLINK)
                .externalCategoryKey(key)
                .categoryName(entry.getCategoryName())
                .parentExternalCategoryId(null)
                .build());
        if (stored.isEmpty()) {
            return EntryOutcome.ADDED;
        }
        return Objects.equals(stored.get().getCategoryName(), entry.getCategoryName())
                ? EntryOutcome.UNCHANGED : EntryOutcome.CHANGED;
    }
}
