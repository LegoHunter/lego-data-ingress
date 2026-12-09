package io.legohunter.ingress.source.load;

import io.legohunter.data.dao.ExternalCatalogItemDao;
import io.legohunter.data.dao.LegoWoodenToyBricklinkPairDao;
import io.legohunter.data.dto.ExternalService;
import io.legohunter.ingress.source.load.CatalogFileLoadTracker.Recording;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

/**
 * The trackers of the catalog file loads: BrickLink's items and categories, and Rebrickable's themes and sets.
 * (The wooden toys catalog has its own load.)
 *
 * <p>The two item loads are recorded: BrickLink and Rebrickable remove and renumber items, and their files only
 * say what exists now. Every item of one file is stamped with the load time, and the finished load is recorded
 * per item type, so an item the file did not carry reads as no longer listed. Categories and themes are not
 * recorded: nothing reads a category as no longer listed.
 */
@Component
public class CatalogFileLoads {
    /**
     * A file is taken as the whole catalog of an item type only when it carries at least this share of the
     * rows the catalog already has of that type. BrickLink's download can be narrowed to one category, and
     * such a file must not mark the rest of the item type.
     */
    static final double WHOLE_CATALOG_SHARE = 0.5;
    /** The item type of every Rebrickable set. */
    public static final String SET = "S";
    private static final int BRICKLINK = ExternalService.Service.BRICKLINK.getExternalServiceId();
    private static final int REBRICKABLE = ExternalService.Service.REBRICKABLE.getExternalServiceId();

    private final CatalogFileLoadTracker bricklinkItems;
    private final CatalogFileLoadTracker bricklinkCategories;
    private final CatalogFileLoadTracker rebrickableThemes;
    private final CatalogFileLoadTracker rebrickableSets;
    private final ExternalCatalogItemDao externalCatalogItemDao;

    /** Without notices: a BrickLink gear load then says nothing about wooden toys. */
    public CatalogFileLoads(CatalogLoadMetrics metrics, ExternalCatalogItemDao externalCatalogItemDao,
                            Duration idleTimeout, Clock clock) {
        this(metrics, externalCatalogItemDao, idleTimeout, clock, null);
    }

    @Autowired
    public CatalogFileLoads(CatalogLoadMetrics metrics, ExternalCatalogItemDao externalCatalogItemDao,
                            @Value("${lego.catalog-load.idle-timeout:15m}") Duration idleTimeout, Clock clock,
                            WoodenToyBricklinkNotices woodenToyBricklinkNotices) {
        this.externalCatalogItemDao = externalCatalogItemDao;
        this.bricklinkItems = new CatalogFileLoadTracker("bricklink", "bricklink", "bricklink.catalog.load",
                metrics, idleTimeout, clock,
                (itemType, loadTime, entries, rejected) -> recordItemLoad(BRICKLINK, itemType, loadTime, entries, rejected),
                // BrickLink keeps its early wooden toys under gear: a gear load can drop or add one.
                woodenToyBricklinkNotices == null ? null : itemTypes ->
                        itemTypes.contains(LegoWoodenToyBricklinkPairDao.BRICKLINK_GEAR_ITEM_TYPE)
                                ? woodenToyBricklinkNotices.notices() : List.of());
        this.bricklinkCategories = new CatalogFileLoadTracker("bricklink_category", "bricklink-categories",
                "catalog.load", metrics, idleTimeout, clock, null);
        this.rebrickableThemes = new CatalogFileLoadTracker("rebrickable_theme", "rebrickable-themes",
                "catalog.load", metrics, idleTimeout, clock, null);
        this.rebrickableSets = new CatalogFileLoadTracker("rebrickable_set", "rebrickable-sets",
                "catalog.load", metrics, idleTimeout, clock,
                (itemType, loadTime, entries, rejected) -> recordItemLoad(REBRICKABLE, itemType, loadTime, entries, rejected));
    }

    public CatalogFileLoadTracker bricklinkItems() {
        return bricklinkItems;
    }

    public CatalogFileLoadTracker bricklinkCategories() {
        return bricklinkCategories;
    }

    public CatalogFileLoadTracker rebrickableThemes() {
        return rebrickableThemes;
    }

    public CatalogFileLoadTracker rebrickableSets() {
        return rebrickableSets;
    }

    public List<CatalogFileLoadTracker> all() {
        return List.of(bricklinkItems, bricklinkCategories, rebrickableThemes, rebrickableSets);
    }

    public Optional<CatalogFileLoadTracker> byEndpointName(String name) {
        return all().stream().filter(tracker -> tracker.endpointName().equals(name)).findFirst();
    }

    /**
     * Gives up on loads whose entries stopped arriving. Runs on this instance only, without a shared lock: the
     * tallies are in this instance's memory.
     */
    @Scheduled(fixedDelayString = "${lego.catalog-load.idle-check-ms:60000}",
            initialDelayString = "${lego.catalog-load.idle-check-ms:60000}")
    public void expireIdle() {
        all().forEach(CatalogFileLoadTracker::expireIdle);
    }

    /** Records a finished load as the whole catalog of one item type of a service, or says why not. */
    private Recording recordItemLoad(int externalServiceId, String itemType, Instant loadTime, int entries, int rejected) {
        int known = externalCatalogItemDao.countByExternalServiceIdAndItemTypeCode(externalServiceId, itemType);
        String reason = "";
        if (rejected > 0) {
            // An item that could not be stored was not stamped, and would wrongly read as no longer listed.
            reason = "%d of its entries could not be stored".formatted(rejected);
        } else if (entries < known * WHOLE_CATALOG_SHARE) {
            reason = ("the file carries %d of the %d known items, less than half, so it is not taken as the whole "
                    + "catalog of this item type").formatted(entries, known);
        } else {
            externalCatalogItemDao.recordCatalogLoad(externalServiceId, itemType, loadTime.atZone(ZoneOffset.UTC));
        }
        return new Recording(reason.isEmpty(), reason, known,
                externalCatalogItemDao.countNoLongerListed(externalServiceId, itemType));
    }
}
