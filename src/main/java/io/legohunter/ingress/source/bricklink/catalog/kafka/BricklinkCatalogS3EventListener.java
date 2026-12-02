package io.legohunter.ingress.source.bricklink.catalog.kafka;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.dataformat.xml.XmlMapper;
import io.legohunter.data.dao.ExternalCatalogItemDao;
import io.legohunter.data.dto.ExternalService;
import io.legohunter.ingress.common.kafka.event.ObjectUploadedEvent;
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
import java.util.Map;
import java.util.TreeMap;

/**
 * Reads a BrickLink catalog file that was uploaded to the object store and publishes one message per entry.
 *
 * <p>BrickLink renumbers and removes catalog items, and its file only says what exists now. So every entry
 * of one file is stamped with the start of this load, and when the file was read to its end the load is
 * recorded for each item type the file carried. A catalog row of that item type that does not carry the
 * stamp is from then on no longer listed. Nothing is deleted.
 *
 * <p>The load is recorded when the last entry is published, which is before the consumer has written the
 * last entry. For that short time, rows the file does carry can still read as no longer listed.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class BricklinkCatalogS3EventListener {

    /**
     * A file is taken as the whole catalog of an item type only when it carries at least this share of the
     * rows the catalog already has of that type. BrickLink's download can be narrowed to one category; such a
     * file must not mark the rest of the item type as no longer listed.
     */
    static final double WHOLE_CATALOG_SHARE = 0.5;

    private final MinioClient s3Client;
    private final XmlMapper xmlMapper;
    private final KafkaTemplate<String, CatalogEntry> bricklinkCatalogEntryKafkaTemplate;
    private final ExternalCatalogItemDao externalCatalogItemDao;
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
            load(inputStream);
        } catch (Exception e) {
            // Nothing is recorded for a file that was not read to its end, so no row is marked by it.
            log.error("Failed to load Bricklink catalog file bucket={}, key={}", bucket, key, e);
        }
    }

    /**
     * Publishes every entry of a catalog file, then records the load for each item type the file carried.
     *
     * @return how many entries the file carried, by item type
     */
    Map<String, Integer> load(InputStream inputStream) throws IOException {
        long loadEpochSecond = clock.instant().getEpochSecond();
        Map<String, Integer> entriesByItemType = new TreeMap<>();
        try (JsonParser parser = xmlMapper.getFactory().createParser(inputStream)) {
            while (parser.nextToken() != null) {
                if (parser.currentToken() == JsonToken.FIELD_NAME && "ITEM".equals(parser.currentName())) {
                    parser.nextToken();
                    CatalogEntry entry = xmlMapper.readValue(parser, CatalogEntry.class);
                    entry.setCatalogLoadEpochSecond(loadEpochSecond);
                    bricklinkCatalogEntryKafkaTemplate.send(topic, entry);
                    if (entry.getItemType() != null) {
                        entriesByItemType.merge(entry.getItemType(), 1, Integer::sum);
                    }
                }
            }
        }
        log.info("Processed Bricklink catalog entries by item type: {}", entriesByItemType);
        entriesByItemType.forEach((itemType, entries) -> recordLoad(itemType, entries, loadEpochSecond));
        return entriesByItemType;
    }

    private void recordLoad(String itemType, int entries, long loadEpochSecond) {
        Integer bricklink = ExternalService.Service.BRICKLINK.getExternalServiceId();
        int known = externalCatalogItemDao.countByExternalServiceIdAndItemTypeCode(bricklink, itemType);
        if (entries < known * WHOLE_CATALOG_SHARE) {
            log.warn("bricklink.catalog.load.not_recorded itemType={} entries={} knownItems={} reason=file carries "
                    + "less than half of the known items, so it is not taken as the whole catalog of this item type",
                    itemType, entries, known);
            return;
        }
        externalCatalogItemDao.recordCatalogLoad(bricklink, itemType, BricklinkCatalogLoad.toLoadTime(loadEpochSecond));
        log.info("bricklink.catalog.load.recorded itemType={} entries={} knownItems={}", itemType, entries, known);
    }
}
