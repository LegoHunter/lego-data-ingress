package io.legohunter.egress.imagehosting.description;

import io.legohunter.data.dto.ExternalCatalogItem;

import java.util.Set;

/**
 * The catalog entry that names an item's album: the item's primary catalog link, of any catalog.
 *
 * @param catalogItem  the catalog item the primary link points to
 * @param title        the album title the entry gives
 * @param subtitle     what follows the title in the first line of the description when the title does not name
 *                     the item, as a wooden toy's English Title does; null when the title says it all
 * @param factsLeftOut the item facts that do not apply to this kind of entry and stay out of the description,
 *                     whatever the item holds for them
 */
public record AlbumCatalogEntry(
        ExternalCatalogItem catalogItem,
        String title,
        String subtitle,
        Set<ItemFact> factsLeftOut
) {
    /** The facts of an item that an entry can declare not applicable. */
    public enum ItemFact {
        INSTRUCTIONS_CONDITION,
        BUILT_ONCE
    }

    public AlbumCatalogEntry {
        factsLeftOut = factsLeftOut == null ? Set.of() : Set.copyOf(factsLeftOut);
    }

    /** An entry whose title names the item and to which every fact applies. */
    public static AlbumCatalogEntry titled(ExternalCatalogItem catalogItem, String title) {
        return new AlbumCatalogEntry(catalogItem, title, null, Set.of());
    }

    public boolean leavesOut(ItemFact fact) {
        return factsLeftOut.contains(fact);
    }
}
