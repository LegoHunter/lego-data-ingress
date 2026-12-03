package io.legohunter.ingress.source.bricklink.catalog.kafka;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.dataformat.xml.XmlMapper;
import io.legohunter.ingress.common.kafka.event.ObjectUploadedEvent;
import io.legohunter.ingress.source.bricklink.catalog.load.BricklinkCatalogLoadService;
import io.legohunter.ingress.source.bricklink.catalog.model.CatalogEntry;
import io.minio.GetObjectArgs;
import io.minio.MinioClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;

/**
 * Reads a BrickLink catalog file that was uploaded to the object store and publishes one message per entry.
 *
 * <p>BrickLink renumbers and removes catalog items, and its file only says what exists now. So every entry
 * of one file is stamped with the start of this load. The file is read to its end before anything is published,
 * so that every entry can also say which file it is from, its position and how many entries the file has.
 * {@link BricklinkCatalogLoadService} counts the entries as they are stored and records the load when the last
 * one is in. Nothing is recorded here, and nothing is deleted.
 *
 * <p>A file that cannot be read to its end publishes nothing and is reported as rejected.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class BricklinkCatalogS3EventListener {

    private final MinioClient s3Client;
    private final XmlMapper xmlMapper;
    private final KafkaTemplate<String, CatalogEntry> bricklinkCatalogEntryKafkaTemplate;
    private final BricklinkCatalogLoadService loadService;
    private final Clock clock;

    @Value("${kafka.topic-configuration.bricklink-catalog-entry.topic}")
    private String topic;

    @KafkaListener(
            topics = "${kafka.topic-configuration.upload-bricklink-catalog.topic}",
            groupId = "${kafka.topic-configuration.upload-bricklink-catalog.consumer.group-id}",
            containerFactory = "uploadBricklinkCatalogContainerFactory")
    public void listen(@Payload ObjectUploadedEvent event) {
        String bucket = event.getBucket();
        String key = event.getKey();
        log.info("Processing S3 PUT: bucket={}, key={}", bucket, key);
        try (InputStream inputStream = s3Client.getObject(
                GetObjectArgs.builder().bucket(bucket).object(key).build())) {
            load(inputStream, key);
        } catch (Exception e) {
            log.error("Failed to load Bricklink catalog file bucket={}, key={}", bucket, key, e);
            loadService.fileRejected(key, "the file could not be read: " + BricklinkCatalogLoadService.reason(e));
        }
    }

    /**
     * Reads a catalog file to its end, then publishes every entry of it.
     *
     * @return how many entries were published
     */
    int load(InputStream inputStream, String fileKey) throws IOException {
        long loadEpochSecond = clock.instant().getEpochSecond();
        List<CatalogEntry> entries = new ArrayList<>();
        try (JsonParser parser = xmlMapper.getFactory().createParser(inputStream)) {
            while (parser.nextToken() != null) {
                if (parser.currentToken() == JsonToken.FIELD_NAME && "ITEM".equals(parser.currentName())) {
                    parser.nextToken();
                    entries.add(xmlMapper.readValue(parser, CatalogEntry.class));
                }
            }
        }
        if (entries.isEmpty()) {
            loadService.fileRejected(fileKey, "the file lists no entry");
            return 0;
        }
        for (int position = 0; position < entries.size(); position++) {
            CatalogEntry entry = entries.get(position);
            entry.setCatalogLoadEpochSecond(loadEpochSecond);
            entry.setCatalogLoadFileKey(fileKey);
            entry.setCatalogLoadPosition(position);
            entry.setCatalogLoadEntries(entries.size());
            bricklinkCatalogEntryKafkaTemplate.send(topic, entry);
        }
        log.info("bricklink.catalog.load.published fileKey=\"{}\" entries={}", fileKey, entries.size());
        return entries.size();
    }
}
