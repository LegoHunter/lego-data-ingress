package io.legohunter.ingress.source.load;

import io.legohunter.data.dao.ExternalCatalogItemDao;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.lenient;

@ExtendWith(MockitoExtension.class)
class CatalogLastLoadedMetricsTest {
    private static final ZonedDateTime LOADED = ZonedDateTime.of(2026, 12, 3, 21, 25, 36, 0, ZoneOffset.UTC);

    @Mock ExternalCatalogItemDao externalCatalogItemDao;

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private double gauge(String service, String itemType) {
        return registry.get("catalog_last_loaded_timestamp_seconds").tag("catalog", service)
                .tag("item_type", itemType).gauge().value();
    }

    @Test
    void everyRecordedCatalogHasAGaugeFromTheStartAndZeroMeansNeverLoaded() {
        new CatalogLastLoadedMetrics(registry, externalCatalogItemDao);

        assertThat(gauge("bricklink", "S")).isZero();
        assertThat(gauge("bricklink", "G")).isZero();
        assertThat(gauge("bricklink", "B")).isZero();
        assertThat(gauge("rebrickable", "S")).isZero();
    }

    @Test
    void aRefreshReadsTheLoadRecordsAndAFailedReadKeepsTheLastValue() {
        CatalogLastLoadedMetrics metrics = new CatalogLastLoadedMetrics(registry, externalCatalogItemDao);
        lenient().when(externalCatalogItemDao.findLastCatalogLoad(2, "S")).thenReturn(Optional.of(LOADED));
        lenient().when(externalCatalogItemDao.findLastCatalogLoad(2, "G")).thenReturn(Optional.empty());
        lenient().when(externalCatalogItemDao.findLastCatalogLoad(2, "B")).thenReturn(Optional.empty());
        lenient().when(externalCatalogItemDao.findLastCatalogLoad(9, "S")).thenReturn(Optional.of(LOADED.plusHours(1)));

        metrics.refresh();

        assertThat(gauge("bricklink", "S")).isEqualTo(LOADED.toEpochSecond());
        assertThat(gauge("bricklink", "G")).isZero();
        assertThat(gauge("rebrickable", "S")).isEqualTo(LOADED.toEpochSecond() + 3600);

        lenient().when(externalCatalogItemDao.findLastCatalogLoad(2, "S")).thenThrow(new IllegalStateException("away"));
        metrics.refresh();

        assertThat(gauge("bricklink", "S")).isEqualTo(LOADED.toEpochSecond());
    }
}
