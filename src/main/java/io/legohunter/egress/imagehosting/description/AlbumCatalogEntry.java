package io.legohunter.egress.imagehosting.description;

import io.legohunter.data.dto.ExternalCatalogItem;

/**
 * The catalog entry that names an item's album: the item's primary catalog link, of any catalog.
 *
 * @param catalogItem the catalog item the primary link points to
 * @param title       the album title the entry gives
 * @param description the whole album description when the catalog decides it, as the wooden toys catalog does;
 *                    null when the description is composed from the item's facts, captions and photo link
 */
public record AlbumCatalogEntry(ExternalCatalogItem catalogItem, String title, String description) {

    public boolean decidesDescription() {
        return description != null;
    }
}
