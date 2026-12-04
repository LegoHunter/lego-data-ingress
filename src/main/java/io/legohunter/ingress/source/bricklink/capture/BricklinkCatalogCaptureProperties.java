package io.legohunter.ingress.source.bricklink.capture;

import io.legohunter.ingress.source.capture.file.CatalogFileCaptureSettings;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Settings for the capture of BrickLink's catalog files through this environment's BrickLink web gateway.
 * {@code enabled} creates the capture and its on-demand endpoint; {@code scheduled.enabled} adds the scheduled
 * run. The gateway's address and caller token are those of {@code lego.bricklink.web-gateway}. The settings
 * every file capture has are in {@link CatalogFileCaptureSettings}.
 */
@Getter
@Setter
@Configuration
@ConfigurationProperties(prefix = BricklinkCatalogCaptureProperties.PREFIX)
public class BricklinkCatalogCaptureProperties extends CatalogFileCaptureSettings {
    public static final String PREFIX = "lego.catalog-capture.bricklink";

    /** BrickLink item types whose catalog is fetched, one file each: S sets, G gear, B books. */
    private List<String> itemTypes = new ArrayList<>(List.of("S", "G", "B"));
    private Duration connectTimeout = Duration.ofSeconds(5);
    /** Longer than the gateway's own two-minute wait for its queue. */
    private Duration requestTimeout = Duration.ofMinutes(3);
    /** A file larger than this is refused and reading it stops. The largest, gear, is about 9.4 MB. */
    private long maxFileBytes = 50_000_000L;

    public BricklinkCatalogCaptureProperties() {
        // Four requests to BrickLink per run, through the owner's session: leave room between them.
        setRequestPause(Duration.ofSeconds(10));
    }
}
