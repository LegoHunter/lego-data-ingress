package io.legohunter.ingress.source.rebrickable.catalog.kafka;

import io.legohunter.data.dao.ExternalCatalogItemDao;
import io.legohunter.ingress.common.kafka.event.ObjectUploadedEvent;
import io.legohunter.ingress.source.load.CatalogFileLoadReport;
import io.legohunter.ingress.source.load.CatalogFileLoads;
import io.legohunter.ingress.source.load.CatalogLoadMetrics;
import io.legohunter.ingress.source.rebrickable.catalog.model.RebrickableCatalogEntry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.minio.GetObjectArgs;
import io.minio.MinioClient;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RebrickableCatalogS3EventListenerTest {
    private static final Instant LOAD_START = Instant.parse("2026-12-03T20:41:01.750Z");
    private static final long LOAD_SECOND = Instant.parse("2026-12-03T20:41:01Z").getEpochSecond();
    private static final String FILE = "rebrickable/catalog/20261203T204101Z-sets.csv.gz";
    private static final String SETS = """
            set_num,name,year,theme_id,num_parts,img_url
            001-1,Gears,1965,756,43,https://cdn.rebrickable.com/media/sets/001-1.jpg
            7750-1,"Steam Engine with Tender, 12V",1980,235,0,https://cdn.rebrickable.com/media/sets/7750-1.jpg
            """;

    @Mock MinioClient s3Client;
    @Mock KafkaTemplate<String, RebrickableCatalogEntry> kafkaTemplate;
    @Mock ExternalCatalogItemDao externalCatalogItemDao;

    private CatalogFileLoads loads;
    private RebrickableCatalogS3EventListener listener;

    @BeforeEach
    void setUp() {
        Clock clock = Clock.fixed(LOAD_START, ZoneOffset.UTC);
        loads = new CatalogFileLoads(new CatalogLoadMetrics(new SimpleMeterRegistry()), externalCatalogItemDao,
                Duration.ofMinutes(15), clock);
        listener = new RebrickableCatalogS3EventListener(s3Client, kafkaTemplate, loads, clock);
        ReflectionTestUtils.setField(listener, "topic", "rebrickable-entries");
    }

    private static InputStream gzip(String text) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(bytes)) {
            gzip.write(text.getBytes(StandardCharsets.UTF_8));
        }
        return new ByteArrayInputStream(bytes.toByteArray());
    }

    @Test
    void everySetCarriesTheLoadItsFileItsPositionAndTheSizeOfTheFile() throws Exception {
        int published = listener.load(gzip(SETS), FILE);

        assertThat(published).isEqualTo(2);
        ArgumentCaptor<RebrickableCatalogEntry> entries = ArgumentCaptor.forClass(RebrickableCatalogEntry.class);
        verify(kafkaTemplate, times(2)).send(eq("rebrickable-entries"), entries.capture());
        // Whole seconds: the load record and the rows of the load must hold the same value.
        assertThat(entries.getAllValues())
                .extracting(RebrickableCatalogEntry::getSetNum, RebrickableCatalogEntry::getName,
                        RebrickableCatalogEntry::getCatalogLoadEpochSecond, RebrickableCatalogEntry::getCatalogLoadFileKey,
                        RebrickableCatalogEntry::getCatalogLoadPosition, RebrickableCatalogEntry::getCatalogLoadEntries)
                .containsExactly(Tuple.tuple("001-1", "Gears", LOAD_SECOND, FILE, 0, 2),
                        Tuple.tuple("7750-1", "Steam Engine with Tender, 12V", LOAD_SECOND, FILE, 1, 2));
        // Nothing is reported or recorded here: that happens when the last set is stored.
        assertThat(loads.rebrickableSets().status().lastReports()).isEmpty();
        verifyNoInteractions(externalCatalogItemDao);
    }

    @Test
    void aFileWithNoSetIsReportedAsRejected() throws Exception {
        int published = listener.load(gzip("set_num,name,year,theme_id,num_parts,img_url\n"), FILE);

        assertThat(published).isZero();
        verifyNoInteractions(kafkaTemplate);
        CatalogFileLoadReport report = loads.rebrickableSets().status().lastReport();
        assertThat(report.outcome()).isEqualTo(CatalogFileLoadReport.Outcome.FILE_REJECTED);
        assertThat(report.message()).isEqualTo("the file lists no entry");
    }

    @Test
    void aFileThatCannotBeReadPublishesNothingAndIsReportedAsRejected() throws Exception {
        // Not gzip: the load must not publish the part it could read, and must say so.
        when(s3Client.getObject(any(GetObjectArgs.class))).thenAnswer(invocation ->
                new io.minio.GetObjectResponse(null, "bucket", null, FILE,
                        new ByteArrayInputStream(SETS.getBytes(StandardCharsets.UTF_8))));
        ObjectUploadedEvent event = new ObjectUploadedEvent();
        event.setBucket("bucket");
        event.setKey(FILE);

        listener.listen(event);

        verifyNoInteractions(kafkaTemplate);
        CatalogFileLoadReport report = loads.rebrickableSets().status().lastReport();
        assertThat(report.outcome()).isEqualTo(CatalogFileLoadReport.Outcome.FILE_REJECTED);
        assertThat(report.fileKey()).isEqualTo(FILE);
        assertThat(report.message()).startsWith("the file could not be read: ");
    }
}
