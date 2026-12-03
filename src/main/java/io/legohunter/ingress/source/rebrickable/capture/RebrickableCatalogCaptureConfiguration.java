package io.legohunter.ingress.source.rebrickable.capture;

import io.legohunter.data.dao.ExternalCatalogItemDao;
import io.legohunter.data.dao.ExternalCategoryDao;
import io.legohunter.ingress.config.storage.S3BucketProperties;
import io.legohunter.ingress.s3.api.S3Service;
import io.legohunter.ingress.source.capture.CatalogCaptureMetrics;
import io.legohunter.ingress.source.capture.CatalogCaptureRunner;
import io.legohunter.ingress.source.capture.Pauser;
import io.legohunter.ingress.source.capture.file.CatalogFileCaptureResult;
import io.legohunter.ingress.source.capture.file.CatalogFileCaptureService;
import io.legohunter.ingress.source.capture.file.DaoCatalogFileState;
import io.legohunter.ingress.source.capture.file.HttpFileFetcher;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/** Creates the capture of Rebrickable's sets and themes files when it is enabled in this environment. */
@Configuration
@ConditionalOnProperty(prefix = RebrickableCatalogCaptureProperties.PREFIX, name = "enabled", havingValue = "true")
public class RebrickableCatalogCaptureConfiguration {
    public static final String RUNNER = "rebrickableCatalogCaptureRunner";

    @Bean(RUNNER)
    CatalogCaptureRunner<CatalogFileCaptureResult> rebrickableCatalogCaptureRunner(
            RebrickableCatalogCaptureProperties properties,
            ExternalCatalogItemDao externalCatalogItemDao,
            ExternalCategoryDao externalCategoryDao,
            S3Service s3Service,
            S3BucketProperties s3BucketProperties,
            CatalogCaptureMetrics metrics
    ) {
        Pauser pauser = Pauser.sleeping();
        HttpFileFetcher fetcher = new HttpFileFetcher(properties.getUserAgent(), properties.getConnectTimeout(),
                properties.getRequestTimeout(), properties.getMaxAttempts(), properties.getRetryPause(),
                properties.getMaxFileBytes(), pauser);
        CatalogFileCaptureService capture = new CatalogFileCaptureService(
                new RebrickableCatalogFileSource(properties, fetcher::get),
                properties,
                new DaoCatalogFileState(externalCatalogItemDao, externalCategoryDao),
                s3Service,
                s3BucketProperties.uploadsBucket(),
                pauser,
                Clock.systemUTC());
        Executor executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "rebrickable-catalog-capture");
            thread.setDaemon(true);
            return thread;
        });
        return new CatalogCaptureRunner<>(capture, metrics, executor);
    }
}
