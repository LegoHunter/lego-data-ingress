package io.legohunter.ingress.source.rebrickable.categories.kafka;

import io.legohunter.data.dao.ExternalCatalogItemDao;
import io.legohunter.data.dao.ExternalCategoryDao;
import io.legohunter.data.dto.ExternalCategory;
import io.legohunter.ingress.source.load.CatalogFileLoadReport;
import io.legohunter.ingress.source.load.CatalogFileLoads;
import io.legohunter.ingress.source.load.CatalogLoadMetrics;
import io.legohunter.ingress.source.rebrickable.categories.model.RebrickableThemeEntry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.minio.MinioClient;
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
import java.util.List;
import java.util.Optional;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The themes file from the listener through the consumer to the report. */
@ExtendWith(MockitoExtension.class)
class RebrickableThemeLoadTest {
    private static final int REBRICKABLE = 9;
    private static final String FILE = "rebrickable/category/20261203T204101Z-themes.csv.gz";
    private static final String THEMES = """
            id,name,parent_id
            1,Technic,
            3,Competition,1
            158,Star Wars,
            """;

    @Mock MinioClient s3Client;
    @Mock KafkaTemplate<String, RebrickableThemeEntry> kafkaTemplate;
    @Mock ExternalCatalogItemDao externalCatalogItemDao;
    @Mock ExternalCategoryDao externalCategoryDao;

    private CatalogFileLoads loads;
    private RebrickableThemeS3EventListener listener;
    private RebrickableThemeEntryConsumer consumer;

    @BeforeEach
    void setUp() {
        Clock clock = Clock.fixed(Instant.parse("2026-12-03T20:41:01Z"), ZoneOffset.UTC);
        loads = new CatalogFileLoads(new CatalogLoadMetrics(new SimpleMeterRegistry()), externalCatalogItemDao,
                Duration.ofMinutes(15), clock);
        listener = new RebrickableThemeS3EventListener(s3Client, kafkaTemplate, loads, clock);
        ReflectionTestUtils.setField(listener, "topic", "theme-entries");
        consumer = new RebrickableThemeEntryConsumer(externalCategoryDao, loads);
    }

    private static InputStream gzip(String text) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(bytes)) {
            gzip.write(text.getBytes(StandardCharsets.UTF_8));
        }
        return new ByteArrayInputStream(bytes.toByteArray());
    }

    private List<RebrickableThemeEntry> published(String themes) throws IOException {
        int count = listener.load(gzip(themes), FILE);
        ArgumentCaptor<RebrickableThemeEntry> entries = ArgumentCaptor.forClass(RebrickableThemeEntry.class);
        verify(kafkaTemplate, times(count)).send(eq("theme-entries"), entries.capture());
        return entries.getAllValues();
    }

    private static ExternalCategory stored(int id, String key, String name, Integer parentId) {
        return ExternalCategory.builder().externalCategoryId(id).externalServiceId(REBRICKABLE)
                .externalCategoryKey(key).categoryName(name).parentExternalCategoryId(parentId).build();
    }

    @Test
    void theLoadEndsWithAReportThatCountsNewChangedAndUnchangedThemes() throws Exception {
        // Technic is stored as it is, Competition under another name, Star Wars not at all.
        when(externalCategoryDao.findByExternalServiceIdAndExternalCategoryKey(REBRICKABLE, "1"))
                .thenReturn(Optional.of(stored(11, "1", "Technic", null)));
        when(externalCategoryDao.findByExternalServiceIdAndExternalCategoryKey(REBRICKABLE, "3"))
                .thenReturn(Optional.of(stored(13, "3", "Contest", 11)));
        when(externalCategoryDao.findByExternalServiceIdAndExternalCategoryKey(REBRICKABLE, "158"))
                .thenReturn(Optional.empty());
        List<RebrickableThemeEntry> entries = published(THEMES);

        // Stored in another order than the file's.
        consumer.listen(entries.get(2));
        consumer.listen(entries.get(0));
        assertThat(loads.rebrickableThemes().status().lastReport()).isNull();
        consumer.listen(entries.get(1));

        CatalogFileLoadReport report = loads.rebrickableThemes().status().lastReport();
        assertThat(report.outcome()).isEqualTo(CatalogFileLoadReport.Outcome.COMPLETED);
        assertThat(report.fileKey()).isEqualTo(FILE);
        assertThat(List.of(report.entriesInFile(), report.entriesAdded(), report.entriesChanged(),
                report.entriesUnchanged(), report.entriesRejected())).containsExactly(3, 1, 1, 1, 0);
        ArgumentCaptor<ExternalCategory> written = ArgumentCaptor.forClass(ExternalCategory.class);
        verify(externalCategoryDao, times(3)).upsert(written.capture());
        assertThat(written.getAllValues()).filteredOn(category -> "3".equals(category.getExternalCategoryKey()))
                .extracting(ExternalCategory::getParentExternalCategoryId).containsExactly(11);
    }

    @Test
    void aThemeThatCannotBeStoredIsRejectedWithItsReason() throws Exception {
        when(externalCategoryDao.upsert(any())).thenThrow(new IllegalStateException("database is away"));
        List<RebrickableThemeEntry> entries = published("id,name,parent_id\n1,Technic,\n");

        consumer.listen(entries.get(0));

        CatalogFileLoadReport report = loads.rebrickableThemes().status().lastReport();
        assertThat(report.outcome()).isEqualTo(CatalogFileLoadReport.Outcome.COMPLETED_WITH_PROBLEMS);
        assertThat(report.rejectedEntries()).containsExactly("theme 1: IllegalStateException: database is away");
    }

    @Test
    void aThemeWithoutAnIdIsRejectedAndNotStoredUnderTheKeyNull() throws Exception {
        List<RebrickableThemeEntry> entries = published("id,name,parent_id\n,Nameless,\n");

        consumer.listen(entries.get(0));

        verify(externalCategoryDao, times(0)).upsert(any());
        assertThat(loads.rebrickableThemes().status().lastReport().rejectedEntries())
                .containsExactly("theme \"Nameless\": it has no id");
    }
}
