package io.legohunter.ingress.source.load;

import io.legohunter.data.dao.ExternalCatalogItemDao;
import io.legohunter.data.dto.ExternalService;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * {@code catalog_last_loaded_timestamp_seconds{catalog,item_type}}: when each catalog was last loaded whole, in
 * seconds since the epoch, read from the load records in the database; 0 when it never was.
 *
 * <p>The other load metrics are in memory and start again with the pod. This one does not, so an alert on its
 * age catches every way a catalog stops being refreshed: a job switched off, a run put off for weeks, a load
 * that never finished.
 */
@Slf4j
@Component
public class CatalogLastLoadedMetrics {
    static final String LAST_LOADED = "catalog_last_loaded_timestamp_seconds";

    /** A catalog whose loads are recorded. */
    record Catalog(String service, int externalServiceId, String itemType) {
    }

    static final List<Catalog> CATALOGS = List.of(
            new Catalog("bricklink", ExternalService.Service.BRICKLINK.getExternalServiceId(), "S"),
            new Catalog("bricklink", ExternalService.Service.BRICKLINK.getExternalServiceId(), "G"),
            new Catalog("bricklink", ExternalService.Service.BRICKLINK.getExternalServiceId(), "B"),
            new Catalog("rebrickable", ExternalService.Service.REBRICKABLE.getExternalServiceId(), "S"));

    private final ExternalCatalogItemDao externalCatalogItemDao;
    private final Map<Catalog, AtomicLong> values = new LinkedHashMap<>();

    public CatalogLastLoadedMetrics(MeterRegistry meterRegistry, ExternalCatalogItemDao externalCatalogItemDao) {
        this.externalCatalogItemDao = externalCatalogItemDao;
        for (Catalog catalog : CATALOGS) {
            AtomicLong value = new AtomicLong();
            values.put(catalog, value);
            Gauge.builder(LAST_LOADED, value, AtomicLong::get)
                    .description("Epoch seconds when the catalog was last loaded whole; 0 when never.")
                    .tag("catalog", catalog.service())
                    .tag("item_type", catalog.itemType())
                    .register(meterRegistry);
        }
    }

    /** Reads the load records. A catalog that cannot be read keeps its last value. */
    @Scheduled(fixedDelayString = "${lego.catalog-load.last-loaded-refresh-ms:300000}", initialDelay = 30000)
    public void refresh() {
        values.forEach((catalog, value) -> {
            try {
                value.set(externalCatalogItemDao.findLastCatalogLoad(catalog.externalServiceId(), catalog.itemType())
                        .map(loadedAt -> loadedAt.toInstant().getEpochSecond())
                        .orElse(0L));
            } catch (RuntimeException e) {
                log.warn("catalog.last_loaded.read_failed service={} itemType={} error={}", catalog.service(),
                        catalog.itemType(), e.getClass().getSimpleName());
            }
        });
    }
}
