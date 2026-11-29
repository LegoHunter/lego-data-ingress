package io.legohunter.ingress.source.lego.woodentoys.load;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.legohunter.ingress.common.kafka.event.ObjectUploadedEvent;
import io.legohunter.ingress.config.storage.S3BucketProperties;
import io.legohunter.ingress.s3.api.S3Service;
import io.legohunter.ingress.source.lego.woodentoys.capture.LegoWoodenToysCaptureProperties;
import io.legohunter.ingress.source.lego.woodentoys.capture.WoodenToysCaptureFile;
import io.legohunter.ingress.source.lego.woodentoys.capture.WoodenToysCaptureFile.Entry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Starts the load of a wooden toys catalog capture: reads the capture file that arrived in the uploads bucket and
 * sends one message per entry, then one that ends the capture ({@link WoodenToysCatalogEntryMessage}).
 *
 * <p>A file that cannot be read, is not a capture this load understands, or cannot be queued is reported as
 * rejected; nothing of it is loaded.
 */
@Slf4j
@Component
public class LegoWoodenToysCatalogS3EventListener {
    private static final long SEND_TIMEOUT_SECONDS = 120;

    private final S3Service s3Service;
    private final S3BucketProperties s3BucketProperties;
    private final LegoWoodenToysCaptureProperties properties;
    private final LegoWoodenToysCatalogLoadService loadService;
    private final KafkaTemplate<String, WoodenToysCatalogEntryMessage> entryKafkaTemplate;
    private final String entryTopic;
    private final ObjectMapper fileMapper = JsonMapper.builder().addModule(new JavaTimeModule()).build();

    public LegoWoodenToysCatalogS3EventListener(
            S3Service s3Service,
            S3BucketProperties s3BucketProperties,
            LegoWoodenToysCaptureProperties properties,
            LegoWoodenToysCatalogLoadService loadService,
            @Qualifier("legoWoodenToysCatalogEntryKafkaTemplate")
            KafkaTemplate<String, WoodenToysCatalogEntryMessage> entryKafkaTemplate,
            @Value("${kafka.topic-configuration.lego-wooden-toys-catalog-entry.topic}") String entryTopic
    ) {
        this.s3Service = s3Service;
        this.s3BucketProperties = s3BucketProperties;
        this.properties = properties;
        this.loadService = loadService;
        this.entryKafkaTemplate = entryKafkaTemplate;
        this.entryTopic = entryTopic;
    }

    @KafkaListener(
            topics = "${kafka.topic-configuration.upload-lego-wooden-toys-catalog.topic}",
            groupId = "${kafka.topic-configuration.upload-lego-wooden-toys-catalog.consumer.group-id}",
            containerFactory = "uploadLegoWoodenToysCatalogContainerFactory")
    public void listen(@Payload ObjectUploadedEvent event) {
        String key = event.getKey();
        try {
            int entries = queue(event.getBucket(), key);
            log.info("lego_wooden_toys.load.queued captureKey={} entries={}", key, entries);
        } catch (FileRejected e) {
            loadService.fileRejected(key, e.getMessage());
        } catch (RuntimeException e) {
            log.error("lego_wooden_toys.load.file_failed captureKey={}", key, e);
            loadService.fileRejected(key, LegoWoodenToysCatalogEntryLoader.reason(e));
        }
    }

    private int queue(String bucket, String key) {
        if (!s3BucketProperties.uploadsBucket().equals(bucket)) {
            throw new FileRejected("it is in bucket " + bucket + ", not in this environment's uploads bucket");
        }
        String catalogPrefix = properties.getObjectPrefix() + "/catalog/";
        if (key == null || !key.startsWith(catalogPrefix) || !key.endsWith(".json")) {
            throw new FileRejected("its key is not " + catalogPrefix + "<capture time>.json");
        }
        WoodenToysCaptureFile file;
        try (InputStream stream = s3Service.getObject(bucket, key)) {
            file = fileMapper.readValue(stream, WoodenToysCaptureFile.class);
        } catch (IOException e) {
            throw new FileRejected("it could not be read as a capture file: "
                    + LegoWoodenToysCatalogEntryLoader.reason(e));
        }
        if (file == null || file.schemaVersion() != WoodenToysCaptureFile.SCHEMA_VERSION) {
            throw new FileRejected("its schema version is %s; this load reads version %d"
                    .formatted(file == null ? "missing" : file.schemaVersion(), WoodenToysCaptureFile.SCHEMA_VERSION));
        }
        if (!WoodenToysCaptureFile.SOURCE.equals(file.source())) {
            throw new FileRejected("its source is " + file.source() + ", not " + WoodenToysCaptureFile.SOURCE);
        }
        if (file.capturedAt() == null) {
            throw new FileRejected("it does not say when the capture was taken");
        }
        if (file.entries() == null || file.entries().isEmpty()) {
            throw new FileRejected("it lists no entries");
        }

        List<Entry> entries = file.entries();
        List<String> uids = new ArrayList<>();
        List<CompletableFuture<?>> sends = new ArrayList<>();
        for (int i = 0; i < entries.size(); i++) {
            Entry entry = entries.get(i);
            if (entry == null) {
                throw new FileRejected("its entry at position %d is empty".formatted(i + 1));
            }
            if (entry.uid() != null) {
                uids.add(entry.uid());
            }
            sends.add(entryKafkaTemplate.send(entryTopic, key, WoodenToysCatalogEntryMessage.ofEntry(
                    bucket, key, file.capturedAt(), i + 1, entries.size(), entry)));
        }
        sends.add(entryKafkaTemplate.send(entryTopic, key, WoodenToysCatalogEntryMessage.ofEnd(
                bucket, key, file.capturedAt(), entries.size(), uids)));
        entryKafkaTemplate.flush();
        try {
            CompletableFuture.allOf(sends.toArray(CompletableFuture[]::new)).get(SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new FileRejected("queueing its entries was interrupted");
        } catch (ExecutionException | TimeoutException e) {
            throw new FileRejected("its entries could not all be queued: "
                    + LegoWoodenToysCatalogEntryLoader.reason(e.getCause() == null ? e : e.getCause()));
        }
        return entries.size();
    }

    /** The capture file is not loaded, for a reason a person can act on. */
    private static class FileRejected extends RuntimeException {
        FileRejected(String message) {
            super(message);
        }
    }
}
