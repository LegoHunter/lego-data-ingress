package io.legohunter.ingress.source.bricklink.catalog.kafka;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;

/** The time that identifies one load of a BrickLink catalog file, as carried by its entries. */
final class BricklinkCatalogLoad {
    private BricklinkCatalogLoad() {
    }

    /** Whole seconds, in UTC: the same value is written to every row of the load and to the load record. */
    static ZonedDateTime toLoadTime(Long epochSecond) {
        return epochSecond == null ? null : Instant.ofEpochSecond(epochSecond).atZone(ZoneOffset.UTC);
    }
}
