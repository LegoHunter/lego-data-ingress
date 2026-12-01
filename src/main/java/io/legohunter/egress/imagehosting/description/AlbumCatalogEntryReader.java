package io.legohunter.egress.imagehosting.description;

import io.legohunter.data.dao.ExternalCatalogItemDao;
import io.legohunter.data.dao.ItemInventoryExternalCatalogItemDao;
import io.legohunter.data.dao.LegoWoodenToyCatalogDao;
import io.legohunter.data.dto.ExternalCatalogItem;
import io.legohunter.data.dto.ExternalService;
import io.legohunter.data.dto.ItemInventoryExternalCatalogItem;
import io.legohunter.data.dto.LegoWoodenToyCatalogItem;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Reads the catalog entry that names an item's album (HOMELAB-169).
 *
 * <p>It is the item's primary catalog link, whatever catalog it belongs to. A wooden toy is titled
 * {@code Lego Wooden Toy - <Product Number>}, with its English Title as the subtitle. The Product Number is the
 * number LEGO printed, not the entry key, and LEGO reused numbers, so two albums can share a title; the item
 * reference line of the description tells them apart. A wooden toy has no instructions and is not built, so
 * those two facts stay out of its description. Any other entry is titled {@code <item number> - <item name>}
 * and every fact applies to it.
 */
@Service
@RequiredArgsConstructor
public class AlbumCatalogEntryReader {
    static final String WOODEN_TOY_TITLE_PREFIX = "Lego Wooden Toy - ";
    static final Set<AlbumCatalogEntry.ItemFact> WOODEN_TOY_FACTS_LEFT_OUT = Set.of(
            AlbumCatalogEntry.ItemFact.INSTRUCTIONS_CONDITION,
            AlbumCatalogEntry.ItemFact.BUILT_ONCE
    );

    private final ItemInventoryExternalCatalogItemDao itemInventoryExternalCatalogItemDao;
    private final ExternalCatalogItemDao externalCatalogItemDao;
    private final LegoWoodenToyCatalogDao legoWoodenToyCatalogDao;

    /** Empty when the item has no primary link, or its catalog item lacks what a title needs. */
    public Optional<AlbumCatalogEntry> read(Integer itemInventoryId) {
        return itemInventoryExternalCatalogItemDao.findByItemInventoryId(itemInventoryId).stream()
                .filter(link -> Boolean.TRUE.equals(link.getPrimary()))
                .map(ItemInventoryExternalCatalogItem::getExternalCatalogItemId)
                .map(externalCatalogItemDao::findByExternalCatalogItemId)
                .flatMap(Optional::stream)
                .findFirst()
                .flatMap(this::entry);
    }

    private Optional<AlbumCatalogEntry> entry(ExternalCatalogItem catalogItem) {
        return woodenToyEntry(catalogItem).or(() -> numberAndNameEntry(catalogItem));
    }

    private Optional<AlbumCatalogEntry> woodenToyEntry(ExternalCatalogItem catalogItem) {
        if (!isWoodenToy(catalogItem)) {
            return Optional.empty();
        }
        return legoWoodenToyCatalogDao.findItem(catalogItem.getExternalCatalogItemId())
                .filter(detail -> hasText(detail.getProductNumber()))
                .map(detail -> new AlbumCatalogEntry(
                        catalogItem,
                        WOODEN_TOY_TITLE_PREFIX + detail.getProductNumber().trim(),
                        woodenToySubtitle(catalogItem, detail),
                        WOODEN_TOY_FACTS_LEFT_OUT
                ));
    }

    /** The English Title; an entry without one falls back to its original title, then to the catalog item's name. */
    private String woodenToySubtitle(ExternalCatalogItem catalogItem, LegoWoodenToyCatalogItem detail) {
        return Stream.of(detail.getEnglishTitle(), detail.getOriginalTitle(), catalogItem.getItemName())
                .filter(this::hasText)
                .map(String::trim)
                .findFirst()
                .orElse(null);
    }

    private Optional<AlbumCatalogEntry> numberAndNameEntry(ExternalCatalogItem catalogItem) {
        if (!hasText(catalogItem.getExternalItemKey()) || !hasText(catalogItem.getItemName())) {
            return Optional.empty();
        }
        return Optional.of(AlbumCatalogEntry.titled(
                catalogItem,
                "%s - %s".formatted(catalogItem.getExternalItemKey(), catalogItem.getItemName())
        ));
    }

    private boolean isWoodenToy(ExternalCatalogItem catalogItem) {
        return Objects.equals(ExternalService.Service.LEGO.getExternalServiceId(), catalogItem.getExternalServiceId())
                && LegoWoodenToyCatalogItem.ITEM_TYPE_CODE.equals(catalogItem.getItemTypeCode());
    }

    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
