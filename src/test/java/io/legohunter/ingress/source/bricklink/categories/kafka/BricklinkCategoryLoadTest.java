package io.legohunter.ingress.source.bricklink.categories.kafka;

import com.fasterxml.jackson.dataformat.xml.XmlMapper;
import io.legohunter.data.dao.ExternalCatalogItemDao;
import io.legohunter.data.dao.ExternalCategoryDao;
import io.legohunter.data.dto.ExternalCategory;
import io.legohunter.ingress.source.bricklink.categories.model.CategoryEntry;
import io.legohunter.ingress.source.load.CatalogFileLoadReport;
import io.legohunter.ingress.source.load.CatalogFileLoads;
import io.legohunter.ingress.source.load.CatalogLoadMetrics;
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
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** The categories file from the listener through the consumer to the report. */
@ExtendWith(MockitoExtension.class)
class BricklinkCategoryLoadTest {
    private static final int BRICKLINK = 2;
    private static final String FILE = "bricklink/category/20261203T212443Z-categories.xml";
    private static final String CATEGORIES = """
            <?xml version="1.0" encoding="UTF-8"?>
            <CATALOG>
               <ITEM>
                  <CATEGORY>143</CATEGORY>
                  <CATEGORYNAME>(Other)</CATEGORYNAME>
               </ITEM>
               <ITEM>
                  <CATEGORY>124</CATEGORY>
                  <CATEGORYNAME>Train</CATEGORYNAME>
               </ITEM>
            </CATALOG>
            """;

    @Mock MinioClient s3Client;
    @Mock KafkaTemplate<String, CategoryEntry> kafkaTemplate;
    @Mock ExternalCatalogItemDao externalCatalogItemDao;
    @Mock ExternalCategoryDao externalCategoryDao;

    private CatalogFileLoads loads;
    private BricklinkCategoryS3EventListener listener;
    private BricklinkCategoryEntryConsumer consumer;

    @BeforeEach
    void setUp() {
        Clock clock = Clock.fixed(Instant.parse("2026-12-03T21:24:43Z"), ZoneOffset.UTC);
        loads = new CatalogFileLoads(new CatalogLoadMetrics(new SimpleMeterRegistry()), externalCatalogItemDao,
                Duration.ofMinutes(15), clock);
        listener = new BricklinkCategoryS3EventListener(s3Client, new XmlMapper(), kafkaTemplate, loads, clock);
        ReflectionTestUtils.setField(listener, "topic", "category-entries");
        consumer = new BricklinkCategoryEntryConsumer(externalCategoryDao, loads);
    }

    private List<CategoryEntry> published(String xml) throws IOException {
        int count = listener.load(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)), FILE);
        ArgumentCaptor<CategoryEntry> entries = ArgumentCaptor.forClass(CategoryEntry.class);
        verify(kafkaTemplate, times(count)).send(eq("category-entries"), entries.capture());
        return entries.getAllValues();
    }

    @Test
    void theLoadEndsWithAReportWhenEveryCategoryIsStored() throws Exception {
        when(externalCategoryDao.findByExternalServiceIdAndExternalCategoryKey(BRICKLINK, "143"))
                .thenReturn(Optional.of(ExternalCategory.builder().categoryName("(Other)").build()));
        when(externalCategoryDao.findByExternalServiceIdAndExternalCategoryKey(BRICKLINK, "124"))
                .thenReturn(Optional.of(ExternalCategory.builder().categoryName("Trains").build()));
        List<CategoryEntry> entries = published(CATEGORIES);
        assertThat(entries).extracting(CategoryEntry::getCatalogLoadPosition, CategoryEntry::getCatalogLoadEntries,
                        CategoryEntry::getCatalogLoadFileKey)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(0, 2, FILE),
                        org.assertj.core.groups.Tuple.tuple(1, 2, FILE));

        consumer.listen(entries.get(1));
        assertThat(loads.bricklinkCategories().status().lastReport()).isNull();
        consumer.listen(entries.get(0));

        CatalogFileLoadReport report = loads.bricklinkCategories().status().lastReport();
        assertThat(report.outcome()).isEqualTo(CatalogFileLoadReport.Outcome.COMPLETED);
        assertThat(report.source()).isEqualTo("bricklink_category");
        assertThat(List.of(report.entriesInFile(), report.entriesAdded(), report.entriesChanged(),
                report.entriesUnchanged(), report.entriesRejected())).containsExactly(2, 0, 1, 1, 0);
        verify(externalCategoryDao, times(2)).upsert(any());
    }

    @Test
    void aFileCutShortPublishesNothing() {
        String cut = CATEGORIES.substring(0, CATEGORIES.length() - 30);

        assertThatThrownBy(() -> listener.load(new ByteArrayInputStream(cut.getBytes(StandardCharsets.UTF_8)), FILE))
                .isInstanceOf(IOException.class);
        verifyNoInteractions(kafkaTemplate);
    }

    @Test
    void aFileWithNoCategoryIsReportedAsRejected() throws Exception {
        published("<CATALOG></CATALOG>");

        CatalogFileLoadReport report = loads.bricklinkCategories().status().lastReport();
        assertThat(report.outcome()).isEqualTo(CatalogFileLoadReport.Outcome.FILE_REJECTED);
    }
}
