package io.legohunter.ingress.source.rebrickable.catalog.kafka;

import io.legohunter.ingress.common.kafka.event.ObjectUploadedEvent;
import io.legohunter.ingress.source.load.CatalogFileLoadTracker;
import io.legohunter.ingress.source.load.CatalogFileLoads;
import io.legohunter.ingress.source.load.LoadStampedEntry;
import io.legohunter.ingress.source.rebrickable.catalog.model.RebrickableCatalogEntry;
import io.minio.GetObjectArgs;
import io.minio.MinioClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPInputStream;

/**
 * Reads a Rebrickable sets file (gzip CSV) that was put in the object store and publishes one message per set.
 *
 * <p>Rebrickable removes and renumbers sets, and its file only says what exists now. So every set of one file is
 * stamped with the start of this load. The file is read to its end before anything is published, so that every
 * set can also say which file it is from, its position and how many sets the file has; the load tracker counts
 * them as they are stored and records the load when the last one is in.
 *
 * <p>A file that cannot be read to its end publishes nothing and is reported as rejected.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class RebrickableCatalogS3EventListener {

    private final MinioClient s3Client;
    private final KafkaTemplate<String, RebrickableCatalogEntry> rebrickableCatalogEntryKafkaTemplate;
    private final CatalogFileLoads loads;
    private final Clock clock;

    @Value("${kafka.topic-configuration.rebrickable-catalog-entry.topic}")
    private String topic;

    @KafkaListener(
            topics = "${kafka.topic-configuration.upload-rebrickable-catalog.topic}",
            groupId = "${kafka.topic-configuration.upload-rebrickable-catalog.consumer.group-id}",
            containerFactory = "uploadRebrickableCatalogContainerFactory")
    public void listen(@Payload ObjectUploadedEvent event) {
        String bucket = event.getBucket();
        String key = event.getKey();
        log.info("Processing S3 PUT: bucket={}, key={}", bucket, key);
        try (InputStream inputStream = s3Client.getObject(
                GetObjectArgs.builder().bucket(bucket).object(key).build())) {
            load(inputStream, key);
        } catch (Exception e) {
            log.error("Failed to load Rebrickable catalog file bucket={}, key={}", bucket, key, e);
            loads.rebrickableSets().fileRejected(key, "the file could not be read: " + CatalogFileLoadTracker.reason(e));
        }
    }

    /**
     * Reads a sets file to its end, then publishes every set of it.
     *
     * @return how many sets were published
     */
    int load(InputStream inputStream, String fileKey) throws IOException {
        long loadEpochSecond = clock.instant().getEpochSecond();
        List<RebrickableCatalogEntry> entries = new ArrayList<>();
        try (CSVParser csvParser = new CSVParser(
                new InputStreamReader(new GZIPInputStream(inputStream), StandardCharsets.UTF_8),
                CSVFormat.DEFAULT.withFirstRecordAsHeader().withIgnoreHeaderCase().withTrim())) {
            for (CSVRecord csvRecord : csvParser) {
                entries.add(mapRecord(csvRecord));
            }
        }
        if (entries.isEmpty()) {
            loads.rebrickableSets().fileRejected(fileKey, "the file lists no entry");
            return 0;
        }
        LoadStampedEntry.stampAll(entries, fileKey, loadEpochSecond);
        entries.forEach(entry -> rebrickableCatalogEntryKafkaTemplate.send(topic, entry));
        log.info("Processed {} Rebrickable catalog entries.", entries.size());
        return entries.size();
    }

    private Integer parseInteger(String value) {
        try {
            return value == null || value.isBlank() ? null : Integer.parseInt(value);
        } catch (NumberFormatException e) {
            log.warn("Unable to parse integer: {}", value);
            return null;
        }
    }

    private RebrickableCatalogEntry mapRecord(CSVRecord csvRecord) {
        RebrickableCatalogEntry entry = new RebrickableCatalogEntry();
        entry.setSetNum(csvRecord.get("SET_NUM"));
        entry.setName(csvRecord.get("NAME"));
        entry.setYear(parseInteger(csvRecord.get("YEAR")));
        entry.setThemeId(parseInteger(csvRecord.get("THEME_ID")));
        entry.setNumParts(parseInteger(csvRecord.get("NUM_PARTS")));
        entry.setImgUrl(csvRecord.get("IMG_URL"));
        return entry;
    }
}
