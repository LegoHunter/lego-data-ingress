package io.legohunter.ingress.source.load;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Prometheus metrics for the load of a captured catalog, one set per {@code source} label. A load runs when a
 * capture file arrives, which is rare, so an alert reads the state of the last load and not a rate.
 *
 * <ul>
 *   <li>{@code catalog_load_job_total{source,outcome}}: loads by outcome</li>
 *   <li>{@code catalog_load_last_run_failed{source}}: 1 when the last load was rejected or incomplete, else 0</li>
 *   <li>{@code catalog_load_last_success_timestamp_seconds{source}}: when the last load ended well</li>
 *   <li>{@code catalog_load_entries_current{source,result}}: entries of the last load that ended well, by
 *       result</li>
 *   <li>{@code catalog_load_pictures_current{source,result}}: pictures of that load, by result</li>
 * </ul>
 */
@Component
public class CatalogLoadMetrics {
    static final String JOB = "catalog_load_job";
    static final String LAST_RUN_FAILED = "catalog_load_last_run_failed";
    static final String LAST_SUCCESS = "catalog_load_last_success_timestamp_seconds";
    static final String ENTRIES = "catalog_load_entries_current";
    static final String PICTURES = "catalog_load_pictures_current";

    private final MeterRegistry meterRegistry;
    private final Map<String, AtomicLong> values = new ConcurrentHashMap<>();

    public CatalogLoadMetrics(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    /** Registers a source's gauges at zero, so they exist before its first load. */
    public void register(String source, Iterable<String> entryResults, Iterable<String> pictureResults) {
        gauge(LAST_RUN_FAILED, source, null, "1 when the last catalog load was rejected or incomplete.");
        gauge(LAST_SUCCESS, source, null, "Epoch seconds when the last catalog load ended well.");
        entryResults.forEach(result -> gauge(ENTRIES, source, result, "Entries of the last catalog load, by result."));
        pictureResults.forEach(result ->
                gauge(PICTURES, source, result, "Pictures of the last catalog load, by result."));
    }

    /** Counts a load. A failed one changes only the failed gauge. */
    public void recordLoad(String source, String outcome, boolean failed, Instant finishedAt,
                           Map<String, Long> entries, Map<String, Long> pictures) {
        Counter.builder(JOB)
                .description("Catalog loads by outcome.")
                .tag("source", source)
                .tag("outcome", outcome)
                .register(meterRegistry)
                .increment();
        gauge(LAST_RUN_FAILED, source, null, "").set(failed ? 1 : 0);
        if (failed) {
            return;
        }
        gauge(LAST_SUCCESS, source, null, "").set(finishedAt.getEpochSecond());
        entries.forEach((result, count) -> gauge(ENTRIES, source, result, "").set(count));
        pictures.forEach((result, count) -> gauge(PICTURES, source, result, "").set(count));
    }

    private AtomicLong gauge(String name, String source, String result, String description) {
        return values.computeIfAbsent(name + "|" + source + "|" + result, ignored -> {
            AtomicLong value = new AtomicLong();
            Gauge.Builder<AtomicLong> builder = Gauge.builder(name, value, AtomicLong::get)
                    .description(description)
                    .tag("source", source);
            if (result != null) {
                builder.tag("result", result);
            }
            builder.register(meterRegistry);
            return value;
        });
    }
}
