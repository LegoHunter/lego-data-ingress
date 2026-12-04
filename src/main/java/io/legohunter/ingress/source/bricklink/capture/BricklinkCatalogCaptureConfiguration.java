package io.legohunter.ingress.source.bricklink.capture;

import io.legohunter.data.dao.ExternalCatalogItemDao;
import io.legohunter.data.dao.ExternalCategoryDao;
import io.legohunter.ingress.config.storage.S3BucketProperties;
import io.legohunter.ingress.marketplace.bricklink.BricklinkWebGatewayProperties;
import io.legohunter.ingress.s3.api.S3Service;
import io.legohunter.ingress.source.capture.CatalogCaptureMetrics;
import io.legohunter.ingress.source.capture.CatalogCaptureRunner;
import io.legohunter.ingress.source.capture.Pauser;
import io.legohunter.ingress.source.capture.file.CatalogFileCaptureResult;
import io.legohunter.ingress.source.capture.file.CatalogFileCaptureService;
import io.legohunter.ingress.source.capture.file.DaoCatalogFileState;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/** Creates the capture of BrickLink's catalog files when it is enabled in this environment. */
@Configuration
@ConditionalOnProperty(prefix = BricklinkCatalogCaptureProperties.PREFIX, name = "enabled", havingValue = "true")
public class BricklinkCatalogCaptureConfiguration {
    public static final String RUNNER = "bricklinkCatalogCaptureRunner";

    @Bean(RUNNER)
    CatalogCaptureRunner<CatalogFileCaptureResult> bricklinkCatalogCaptureRunner(
            BricklinkCatalogCaptureProperties properties,
            BricklinkWebGatewayProperties gatewayProperties,
            ExternalCatalogItemDao externalCatalogItemDao,
            ExternalCategoryDao externalCategoryDao,
            S3Service s3Service,
            S3BucketProperties s3BucketProperties,
            CatalogCaptureMetrics metrics
    ) {
        GatewayCatalogDownloader downloader = new GatewayCatalogDownloader(gatewayProperties,
                properties.getConnectTimeout(), properties.getRequestTimeout(), properties.getMaxFileBytes());
        CatalogFileCaptureService capture = new CatalogFileCaptureService(
                new BricklinkCatalogFileSource(properties, downloader),
                properties,
                new DaoCatalogFileState(externalCatalogItemDao, externalCategoryDao),
                s3Service,
                s3BucketProperties.uploadsBucket(),
                Pauser.sleeping(),
                Clock.systemUTC());
        Executor executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "bricklink-catalog-capture");
            thread.setDaemon(true);
            return thread;
        });
        return new CatalogCaptureRunner<>(capture, metrics, executor);
    }
}
