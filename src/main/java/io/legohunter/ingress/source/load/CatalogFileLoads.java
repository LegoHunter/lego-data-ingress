package io.legohunter.ingress.source.load;

import io.legohunter.data.dao.ExternalCatalogItemDao;
import io.legohunter.data.dto.ExternalService;
import io.legohunter.ingress.source.load.CatalogFileLoadTracker.Recording;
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
 * The trackers of the catalog file loads that report alike: BrickLink's categories, and Rebrickable's themes
 * and sets. (The BrickLink item catalog and the wooden toys catalog have their own.)
 *
 * <p>Only the Rebrickable sets load is recorded: Rebrickable removes and renumbers sets, and its file only says
 * what exists now. Every set of one file is stamped with the load time, and the finished load is recorded, so
 * a set the file did not carry reads as no longer listed. Categories and themes are not recorded: nothing
 * reads a category as no longer listed.
 */
@Component
public class CatalogFileLoads {
    /**
     * A sets file is taken as the whole catalog only when it carries at least this share of the sets already
     * known, as for BrickLink.
     */
    static final double WHOLE_CATALOG_SHARE = 0.5;
    static final String SET = "S";
    private static final int REBRICKABLE = ExternalService.Service.REBRICKABLE.getExternalServiceId();

    private final CatalogFileLoadTracker bricklinkCategories;
    private final CatalogFileLoadTracker rebrickableThemes;
    private final CatalogFileLoadTracker rebrickableSets;
    private final ExternalCatalogItemDao externalCatalogItemDao;

    public CatalogFileLoads(CatalogLoadMetrics metrics, ExternalCatalogItemDao externalCatalogItemDao,
                            @Value("${lego.catalog-load.idle-timeout:15m}") Duration idleTimeout, Clock clock) {
        this.externalCatalogItemDao = externalCatalogItemDao;
        this.bricklinkCategories = new CatalogFileLoadTracker("bricklink_category", "bricklink-categories",
                metrics, idleTimeout, clock, null);
        this.rebrickableThemes = new CatalogFileLoadTracker("rebrickable_theme", "rebrickable-themes",
                metrics, idleTimeout, clock, null);
        this.rebrickableSets = new CatalogFileLoadTracker("rebrickable_set", "rebrickable-sets",
                metrics, idleTimeout, clock, this::recordRebrickableSets);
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
        return List.of(bricklinkCategories, rebrickableThemes, rebrickableSets);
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

    private Recording recordRebrickableSets(Instant loadedAt, int entries, int rejected) {
        int known = externalCatalogItemDao.countByExternalServiceIdAndItemTypeCode(REBRICKABLE, SET);
        String reason = "";
        if (rejected > 0) {
            // A set that could not be stored would wrongly read as no longer listed.
            reason = "%d of its entries could not be stored".formatted(rejected);
        } else if (entries < known * WHOLE_CATALOG_SHARE) {
            reason = ("the file carries %d of the %d known sets, less than half, so it is not taken as the whole "
                    + "catalog").formatted(entries, known);
        } else {
            externalCatalogItemDao.recordCatalogLoad(REBRICKABLE, SET, loadedAt.atZone(ZoneOffset.UTC));
        }
        return new Recording(reason.isEmpty(), reason, known,
                externalCatalogItemDao.countNoLongerListed(REBRICKABLE, SET));
    }
}
