package io.legohunter.ingress.source.bricklink.catalog.kafka;

import com.fasterxml.jackson.dataformat.xml.XmlMapper;
import io.legohunter.data.dao.ExternalCatalogItemDao;
import io.legohunter.ingress.source.bricklink.catalog.model.CatalogEntry;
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
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BricklinkCatalogS3EventListenerTest {
    private static final Instant LOAD_START = Instant.parse("2026-12-01T10:00:00.750Z");
    private static final ZonedDateTime LOAD_TIME = ZonedDateTime.of(2026, 12, 1, 10, 0, 0, 0, ZoneOffset.UTC);
    private static final int BRICKLINK = 2;

    @Mock MinioClient s3Client;
    @Mock KafkaTemplate<String, CatalogEntry> kafkaTemplate;
    @Mock ExternalCatalogItemDao externalCatalogItemDao;

    private BricklinkCatalogS3EventListener listener;

    @BeforeEach
    void setUp() {
        listener = new BricklinkCatalogS3EventListener(s3Client, new XmlMapper(), kafkaTemplate, externalCatalogItemDao,
                Clock.fixed(LOAD_START, ZoneOffset.UTC));
        ReflectionTestUtils.setField(listener, "topic", "catalog-entries");
    }

    @Test
    void everyEntryCarriesTheLoadAndTheLoadIsRecordedPerItemType() throws Exception {
        when(externalCatalogItemDao.countByExternalServiceIdAndItemTypeCode(BRICKLINK, "G")).thenReturn(3);
        when(externalCatalogItemDao.countByExternalServiceIdAndItemTypeCode(BRICKLINK, "B")).thenReturn(0);

        Map<String, Integer> entries = listener.load(catalog(item("G", "330", "Wooden Ferry"), item("G", "crane", "Crane"),
                item("B", "b01", "Idea Book")));

        assertThat(entries).containsExactly(Map.entry("B", 1), Map.entry("G", 2));
        ArgumentCaptor<CatalogEntry> published = ArgumentCaptor.forClass(CatalogEntry.class);
        verify(kafkaTemplate, times(3)).send(eq("catalog-entries"), published.capture());
        assertThat(published.getAllValues())
                .extracting(CatalogEntry::getItemId, CatalogEntry::getCatalogLoadEpochSecond)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("330", LOAD_TIME.toEpochSecond()),
                        org.assertj.core.groups.Tuple.tuple("crane", LOAD_TIME.toEpochSecond()),
                        org.assertj.core.groups.Tuple.tuple("b01", LOAD_TIME.toEpochSecond()));
        // Whole seconds: the load record and the rows of the load must hold the same value.
        verify(externalCatalogItemDao).recordCatalogLoad(BRICKLINK, "G", LOAD_TIME);
        verify(externalCatalogItemDao).recordCatalogLoad(BRICKLINK, "B", LOAD_TIME);
    }

    @Test
    void aFileThatCarriesLessThanHalfOfTheKnownItemsIsNotTakenAsTheWholeCatalog() throws Exception {
        // BrickLink's download can be narrowed to one category. Such a file must not mark the rest as gone.
        when(externalCatalogItemDao.countByExternalServiceIdAndItemTypeCode(BRICKLINK, "G")).thenReturn(5);

        listener.load(catalog(item("G", "330", "Wooden Ferry"), item("G", "crane", "Crane")));

        verify(kafkaTemplate, times(2)).send(eq("catalog-entries"), any(CatalogEntry.class));
        verify(externalCatalogItemDao, never()).recordCatalogLoad(any(), anyString(), any());
    }

    @Test
    void aFileThatCannotBeReadToItsEndRecordsNoLoad() {
        String cutOff = "<CATALOG>" + item("G", "330", "Wooden Ferry") + "<ITEM><ITEMTYPE>G</ITEMTYPE><ITEMID>cra";

        assertThatThrownBy(() -> listener.load(stream(cutOff))).isInstanceOf(Exception.class);

        verify(externalCatalogItemDao, never()).recordCatalogLoad(any(), anyString(), any());
    }

    @Test
    void loadTimeIsNullForAnEntryPublishedBeforeLoadsWereStamped() {
        assertThat(BricklinkCatalogLoad.toLoadTime(null)).isNull();
        assertThat(BricklinkCatalogLoad.toLoadTime(LOAD_TIME.toEpochSecond())).isEqualTo(LOAD_TIME);
    }

    private static InputStream catalog(String... items) {
        return stream("<CATALOG>" + String.join("", items) + "</CATALOG>");
    }

    private static InputStream stream(String xml) {
        return new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8));
    }

    private static String item(String itemType, String itemId, String itemName) {
        return "<ITEM><ITEMTYPE>" + itemType + "</ITEMTYPE><ITEMID>" + itemId + "</ITEMID><ITEMNAME>" + itemName
                + "</ITEMNAME><CATEGORY>645</CATEGORY><ITEMYEAR>1957</ITEMYEAR><ITEMWEIGHT>671</ITEMWEIGHT>"
                + "<ITEMDIMX>0</ITEMDIMX><ITEMDIMY>0</ITEMDIMY><ITEMDIMZ>0</ITEMDIMZ></ITEM>";
    }
}
