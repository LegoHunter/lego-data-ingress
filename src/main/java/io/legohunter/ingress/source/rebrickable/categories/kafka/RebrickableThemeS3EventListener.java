package io.legohunter.ingress.source.rebrickable.categories.kafka;

import io.legohunter.ingress.common.kafka.event.ObjectUploadedEvent;
import io.legohunter.ingress.source.load.CatalogFileLoadTracker;
import io.legohunter.ingress.source.load.CatalogFileLoads;
import io.legohunter.ingress.source.load.LoadStampedEntry;
import io.legohunter.ingress.source.rebrickable.categories.model.RebrickableThemeEntry;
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
 * Reads a Rebrickable themes file (gzip CSV) that was put in the object store and publishes one message per
 * theme. The file is read to its end first, so that every theme can say which file it is from, its position
 * and how many themes the file has; the load tracker ends the load with a report when the last one is stored.
 *
 * <p>A file that cannot be read to its end publishes nothing and is reported as rejected.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class RebrickableThemeS3EventListener {

    private final MinioClient s3Client;
    private final KafkaTemplate<String, RebrickableThemeEntry> rebrickableThemeEntryKafkaTemplate;
    private final CatalogFileLoads loads;
    private final Clock clock;

    @Value("${kafka.topic-configuration.rebrickable-theme-entry.topic}")
    private String topic;

    @KafkaListener(
            topics = "${kafka.topic-configuration.upload-rebrickable-theme.topic}",
            groupId = "${kafka.topic-configuration.upload-rebrickable-theme.consumer.group-id}",
            containerFactory = "uploadRebrickableThemeContainerFactory")
    public void listen(@Payload ObjectUploadedEvent event) {
        String bucket = event.getBucket();
        String key = event.getKey();
        log.info("Processing S3 PUT: bucket={}, key={}", bucket, key);
        try (InputStream inputStream = s3Client.getObject(
                GetObjectArgs.builder().bucket(bucket).object(key).build())) {
            load(inputStream, key);
        } catch (Exception e) {
            log.error("Failed to load Rebrickable themes file bucket={}, key={}", bucket, key, e);
            loads.rebrickableThemes().fileRejected(key, "the file could not be read: " + CatalogFileLoadTracker.reason(e));
        }
    }

    /**
     * Reads a themes file to its end, then publishes every theme of it.
     *
     * @return how many themes were published
     */
    int load(InputStream inputStream, String fileKey) throws IOException {
        long loadEpochSecond = clock.instant().getEpochSecond();
        List<RebrickableThemeEntry> entries = new ArrayList<>();
        try (CSVParser csvParser = new CSVParser(
                new InputStreamReader(new GZIPInputStream(inputStream), StandardCharsets.UTF_8),
                CSVFormat.DEFAULT.withFirstRecordAsHeader().withIgnoreHeaderCase().withTrim())) {
            for (CSVRecord csvRecord : csvParser) {
                entries.add(mapRecord(csvRecord));
            }
        }
        if (entries.isEmpty()) {
            loads.rebrickableThemes().fileRejected(fileKey, "the file lists no entry");
            return 0;
        }
        LoadStampedEntry.stampAll(entries, fileKey, loadEpochSecond);
        entries.forEach(entry -> rebrickableThemeEntryKafkaTemplate.send(topic, entry));
        log.info("Processed {} Rebrickable category entries.", entries.size());
        return entries.size();
    }

    private RebrickableThemeEntry mapRecord(CSVRecord csvRecord) {
        RebrickableThemeEntry entry = new RebrickableThemeEntry();
        entry.setId(parseInteger(csvRecord.get("ID")));
        entry.setName(csvRecord.get("NAME"));
        entry.setParentId(parseInteger(csvRecord.get("PARENT_ID")));
        return entry;
    }

    private Integer parseInteger(String value) {
        try {
            return value == null || value.isBlank() ? null : Integer.parseInt(value);
        } catch (NumberFormatException e) {
            log.warn("Unable to parse integer: {}", value);
            return null;
        }
    }
}
