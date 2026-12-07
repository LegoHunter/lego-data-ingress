package io.legohunter.ingress.source.bricklink.categories.kafka;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.dataformat.xml.XmlMapper;
import io.legohunter.ingress.common.kafka.event.ObjectUploadedEvent;
import io.legohunter.ingress.source.bricklink.categories.model.CategoryEntry;
import io.legohunter.ingress.source.load.CatalogFileLoadTracker;
import io.legohunter.ingress.source.load.CatalogFileLoads;
import io.legohunter.ingress.source.load.LoadStampedEntry;
import io.minio.GetObjectArgs;
import io.minio.MinioClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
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
 * Reads a BrickLink categories file (XML) that was put in the object store and publishes one message per
 * category. The file is read to its end first, so that every category can say which file it is from, its
 * position and how many categories the file has; the load tracker ends the load with a report when the last
 * one is stored.
 *
 * <p>A file that cannot be read to its end publishes nothing and is reported as rejected.
 */
@Component
@Slf4j
public class BricklinkCategoryS3EventListener {

    private final MinioClient s3Client;
    private final XmlMapper xmlMapper;
    private final KafkaTemplate<String, CategoryEntry> bricklinkCategoryEntryKafkaTemplate;
    private final CatalogFileLoads loads;
    private final Clock clock;

    @Value("${kafka.topic-configuration.bricklink-category-entry.topic}")
    private String topic;

    public BricklinkCategoryS3EventListener(
            MinioClient s3Client,
            XmlMapper xmlMapper,
            @Qualifier("bricklinkCategoryEntryKafkaTemplate") KafkaTemplate<String, CategoryEntry> bricklinkCategoryEntryKafkaTemplate,
            CatalogFileLoads loads,
            Clock clock) {
        this.s3Client = s3Client;
        this.xmlMapper = xmlMapper;
        this.bricklinkCategoryEntryKafkaTemplate = bricklinkCategoryEntryKafkaTemplate;
        this.loads = loads;
        this.clock = clock;
    }

    @KafkaListener(
            topics = "${kafka.topic-configuration.upload-bricklink-category.topic}",
            groupId = "${kafka.topic-configuration.upload-bricklink-category.consumer.group-id}",
            containerFactory = "uploadBricklinkCategoryContainerFactory")
    public void listen(@Payload ObjectUploadedEvent event) {
        String bucket = event.getBucket();
        String key = event.getKey();
        log.info("Processing S3 PUT: bucket={}, key={}", bucket, key);
        try (InputStream inputStream = s3Client.getObject(
                GetObjectArgs.builder().bucket(bucket).object(key).build())) {
            load(inputStream, key);
        } catch (Exception e) {
            log.error("Failed to load Bricklink categories file bucket={}, key={}", bucket, key, e);
            loads.bricklinkCategories().fileRejected(key, "the file could not be read: " + CatalogFileLoadTracker.reason(e));
        }
    }

    /**
     * Reads a categories file to its end, then publishes every category of it.
     *
     * @return how many categories were published
     */
    int load(InputStream inputStream, String fileKey) throws IOException {
        long loadEpochSecond = clock.instant().getEpochSecond();
        List<CategoryEntry> entries = new ArrayList<>();
        try (JsonParser parser = xmlMapper.getFactory().createParser(inputStream)) {
            while (parser.nextToken() != null) {
                if (parser.currentToken() == JsonToken.FIELD_NAME && "ITEM".equals(parser.currentName())) {
                    parser.nextToken();
                    entries.add(xmlMapper.readValue(parser, CategoryEntry.class));
                }
            }
        }
        if (entries.isEmpty()) {
            loads.bricklinkCategories().fileRejected(fileKey, "the file lists no entry");
            return 0;
        }
        LoadStampedEntry.stampAll(entries, fileKey, loadEpochSecond);
        entries.forEach(entry -> bricklinkCategoryEntryKafkaTemplate.send(topic, entry));
        log.info("Processed {} Bricklink category entries.", entries.size());
        return entries.size();
    }
}
