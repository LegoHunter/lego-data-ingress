package io.legohunter.ingress.source.capture.file;

import java.util.Set;

/** What the database holds of the catalogs a file capture refreshes. */
public interface CatalogFileState {

    /** Rows the database holds of the catalog this file carries. */
    int knownRows(CatalogFile file);

    /** Keys of the categories the database holds for a catalog service. */
    Set<String> categoryKeys(int externalServiceId);
}
