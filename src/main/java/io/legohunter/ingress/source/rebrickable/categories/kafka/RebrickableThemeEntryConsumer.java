package io.legohunter.ingress.source.rebrickable.categories.kafka;

import io.legohunter.data.dao.ExternalCategoryDao;
import io.legohunter.data.dto.ExternalCategory;
import io.legohunter.data.dto.ExternalService;
import io.legohunter.ingress.source.load.CatalogFileLoadTracker;
import io.legohunter.ingress.source.load.CatalogFileLoadTracker.EntryOutcome;
import io.legohunter.ingress.source.load.CatalogFileLoads;
import io.legohunter.ingress.source.rebrickable.categories.model.RebrickableThemeEntry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.stereotype.Component;

import java.util.Objects;
import java.util.Optional;

/**
 * Stores one theme of a Rebrickable themes file and tells the load tracker how it went. A theme that cannot be
 * stored is counted as rejected, with its reason. This never throws, so one bad entry does not stop the rest.
 *
 * <p>A theme is linked to its parent only when the parent is already stored. The themes of one file are stored
 * in no fixed order, so the first load into an empty database can leave a theme without its parent; the next
 * load repairs it and counts the theme as changed.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RebrickableThemeEntryConsumer {
    private static final int REBRICKABLE = ExternalService.Service.REBRICKABLE.getExternalServiceId();

    private final ExternalCategoryDao externalCategoryDao;
    private final CatalogFileLoads loads;

    @KafkaListener(
            topics = "${kafka.topic-configuration.rebrickable-theme-entry.topic}",
            groupId = "${kafka.topic-configuration.rebrickable-theme-entry.consumer.group-id}",
            containerFactory = "rebrickableThemeEntryContainerFactory")
    public void listen(@Payload RebrickableThemeEntry entry) {
        EntryOutcome outcome;
        String rejection = null;
        try {
            if (entry.getId() == null) {
                outcome = EntryOutcome.REJECTED;
                rejection = "theme \"%s\": it has no id".formatted(entry.getName());
            } else {
                outcome = store(entry);
            }
        } catch (Exception e) {
            log.error("Failed to process Rebrickable Theme entry {} message: {}", entry, e.getMessage(), e);
            outcome = EntryOutcome.REJECTED;
            rejection = "theme %s: %s".formatted(entry.getId(), CatalogFileLoadTracker.reason(e));
        }
        loads.rebrickableThemes().record(entry, null, outcome, rejection);
    }

    private EntryOutcome store(RebrickableThemeEntry entry) {
        String key = String.valueOf(entry.getId());
        Optional<ExternalCategory> stored = externalCategoryDao.findByExternalServiceIdAndExternalCategoryKey(REBRICKABLE, key);
        Integer parentExternalCategoryId = parentExternalCategoryId(entry.getParentId());
        externalCategoryDao.upsert(ExternalCategory.builder()
                .externalServiceId(REBRICKABLE)
                .externalCategoryKey(key)
                .categoryName(entry.getName())
                .parentExternalCategoryId(parentExternalCategoryId)
                .build());
        if (stored.isEmpty()) {
            return EntryOutcome.ADDED;
        }
        boolean same = Objects.equals(stored.get().getCategoryName(), entry.getName())
                && Objects.equals(stored.get().getParentExternalCategoryId(), parentExternalCategoryId);
        return same ? EntryOutcome.UNCHANGED : EntryOutcome.CHANGED;
    }

    private Integer parentExternalCategoryId(Integer parentId) {
        if (parentId == null) {
            return null;
        }
        return externalCategoryDao.findByExternalServiceIdAndExternalCategoryKey(REBRICKABLE, String.valueOf(parentId))
                .map(ExternalCategory::getExternalCategoryId)
                .orElse(null);
    }
}
