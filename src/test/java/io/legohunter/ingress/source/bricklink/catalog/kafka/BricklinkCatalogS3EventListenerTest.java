package io.legohunter.ingress.source.bricklink.catalog.kafka;

import com.fasterxml.jackson.dataformat.xml.XmlMapper;
import io.legohunter.ingress.source.bricklink.catalog.model.CatalogEntry;
import io.legohunter.ingress.source.load.CatalogFileLoadTracker;
import io.legohunter.ingress.source.load.CatalogFileLoads;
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
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class BricklinkCatalogS3EventListenerTest {
    private static final Instant LOAD_START = Instant.parse("2026-12-01T10:00:00.750Z");
    private static final ZonedDateTime LOAD_TIME = ZonedDateTime.of(2026, 12, 1, 10, 0, 0, 0, ZoneOffset.UTC);
    private static final String FILE = "bricklink/catalog/Gear.xml";

    @Mock MinioClient s3Client;
    @Mock KafkaTemplate<String, CatalogEntry> kafkaTemplate;
    @Mock CatalogFileLoads loads;
    @Mock CatalogFileLoadTracker tracker;

    private BricklinkCatalogS3EventListener listener;

    @BeforeEach
    void setUp() {
        lenient().when(loads.bricklinkItems()).thenReturn(tracker);
        listener = new BricklinkCatalogS3EventListener(s3Client, new XmlMapper(), kafkaTemplate, loads,
                Clock.fixed(LOAD_START, ZoneOffset.UTC));
        ReflectionTestUtils.setField(listener, "topic", "catalog-entries");
    }

    @Test
    void everyEntryCarriesTheLoadItsFileItsPositionAndTheSizeOfTheFile() throws Exception {
        int published = listener.load(catalog(item("G", "330", "Wooden Ferry"), item("G", "crane", "Crane"),
                item("B", "b01", "Idea Book")), FILE);

        assertThat(published).isEqualTo(3);
        ArgumentCaptor<CatalogEntry> entries = ArgumentCaptor.forClass(CatalogEntry.class);
        verify(kafkaTemplate, times(3)).send(eq("catalog-entries"), entries.capture());
        // Whole seconds: the load record and the rows of the load must hold the same value.
        assertThat(entries.getAllValues())
                .extracting(CatalogEntry::getItemId, CatalogEntry::getCatalogLoadEpochSecond,
                        CatalogEntry::getCatalogLoadFileKey, CatalogEntry::getCatalogLoadPosition,
                        CatalogEntry::getCatalogLoadEntries)
                .containsExactly(Tuple.tuple("330", LOAD_TIME.toEpochSecond(), FILE, 0, 3),
                        Tuple.tuple("crane", LOAD_TIME.toEpochSecond(), FILE, 1, 3),
                        Tuple.tuple("b01", LOAD_TIME.toEpochSecond(), FILE, 2, 3));
        // The load is recorded by the tracker when the last entry is stored, never here.
        verifyNoInteractions(tracker);
    }

    @Test
    void aFileThatCannotBeReadToItsEndPublishesNothing() {
        String cutOff = "<CATALOG>" + item("G", "330", "Wooden Ferry") + "<ITEM><ITEMTYPE>G</ITEMTYPE><ITEMID>cra";

        assertThatThrownBy(() -> listener.load(stream(cutOff), FILE)).isInstanceOf(Exception.class);

        verify(kafkaTemplate, never()).send(anyString(), any(CatalogEntry.class));
    }

    @Test
    void aFileWithoutEntriesIsReportedAsRejected() throws Exception {
        assertThat(listener.load(catalog(), FILE)).isZero();

        verify(tracker).fileRejected(FILE, "the file lists no entry");
        verify(kafkaTemplate, never()).send(anyString(), any(CatalogEntry.class));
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
