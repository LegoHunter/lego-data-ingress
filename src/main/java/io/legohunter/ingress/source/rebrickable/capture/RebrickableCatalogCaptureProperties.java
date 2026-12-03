package io.legohunter.ingress.source.rebrickable.capture;

import io.legohunter.ingress.source.capture.file.CatalogFileCaptureSettings;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

/**
 * Settings for the capture of Rebrickable's sets and themes files. {@code enabled} creates the capture and its
 * on-demand endpoint; {@code scheduled.enabled} adds the scheduled run. The settings every file capture has
 * are in {@link CatalogFileCaptureSettings}.
 */
@Getter
@Setter
@Configuration
@ConfigurationProperties(prefix = RebrickableCatalogCaptureProperties.PREFIX)
public class RebrickableCatalogCaptureProperties extends CatalogFileCaptureSettings {
    public static final String PREFIX = "lego.catalog-capture.rebrickable";

    /** Rebrickable publishes these two files for download and rebuilds them daily. */
    private String themesUrl = "https://cdn.rebrickable.com/media/downloads/themes.csv.gz";
    private String setsUrl = "https://cdn.rebrickable.com/media/downloads/sets.csv.gz";
    private String userAgent = "lego-data-ingress";
    private Duration connectTimeout = Duration.ofSeconds(20);
    private Duration requestTimeout = Duration.ofMinutes(2);
    /** Tries per request, the first included. Only a server error or a connection failure is tried again. */
    private int maxAttempts = 3;
    private Duration retryPause = Duration.ofSeconds(15);
    /** A file larger than this stops the run. The sets file was 0.5 MB on 2026-12-02. */
    private long maxFileBytes = 50_000_000L;
}
