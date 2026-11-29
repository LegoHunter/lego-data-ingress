package io.legohunter.ingress.source.lego.woodentoys.load;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.legohunter.ingress.common.kafka.event.ObjectUploadedEvent;
import io.legohunter.ingress.config.storage.S3BucketProperties;
import io.legohunter.ingress.source.lego.woodentoys.capture.LegoWoodenToysCaptureProperties;
import io.legohunter.ingress.source.lego.woodentoys.capture.WoodenToysCaptureFile;
import io.legohunter.ingress.source.lego.woodentoys.capture.WoodenToysCaptureFile.Entry;
import io.legohunter.ingress.source.lego.woodentoys.load.LoadFakes.FakeBucket;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.JacksonUtils;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static io.legohunter.ingress.source.lego.woodentoys.load.LoadFakes.BUCKET;
import static io.legohunter.ingress.source.lego.woodentoys.load.LoadFakes.bytes;
import static io.legohunter.ingress.source.lego.woodentoys.load.LoadFakes.entry;
import static io.legohunter.ingress.source.lego.woodentoys.load.LoadFakes.picture;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LegoWoodenToysCatalogS3EventListenerTest {
    private static final String TOPIC = "sandbox-lego-wooden-toys-catalog-entry";
    private static final String FILE = "lego/wooden-toys/catalog/20261202T041500Z.json";
    private static final Instant CAPTURED = Instant.parse("2026-12-02T04:15:00.123456Z");

    private final ObjectMapper fileMapper = JsonMapper.builder().addModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS).build();
    private final FakeBucket bucket = new FakeBucket();
    private final LegoWoodenToysCatalogLoadService loadService = mock(LegoWoodenToysCatalogLoadService.class);
    @SuppressWarnings("unchecked")
    private final KafkaTemplate<String, WoodenToysCatalogEntryMessage> template = mock(KafkaTemplate.class);
    private final S3BucketProperties buckets = mock(S3BucketProperties.class);
    private LegoWoodenToysCatalogS3EventListener listener;

    @BeforeEach
    void setUp() {
        when(buckets.uploadsBucket()).thenReturn(BUCKET);
        when(template.send(anyString(), anyString(), any())).thenReturn(CompletableFuture.completedFuture(null));
        listener = new LegoWoodenToysCatalogS3EventListener(bucket, buckets, new LegoWoodenToysCaptureProperties(),
                loadService, template, TOPIC);
    }

    private void putFile(String key, WoodenToysCaptureFile file) throws Exception {
        bucket.objects.put(key, fileMapper.writeValueAsBytes(file));
    }

    private static ObjectUploadedEvent uploaded(String bucketName, String key) {
        return ObjectUploadedEvent.builder().bucket(bucketName).key(key).eventName("s3:ObjectCreated:Put").build();
    }

    @Test
    void aCaptureFileBecomesOneMessagePerEntryAndOneThatEndsItAllKeyedByTheFile() throws Exception {
        List<Entry> entries = List.of(
                entry("bltFerry", "330-ferry-1957", "330", 8, picture(0, "bltFerry", "bltA", "ferry.jpg", "ferry")),
                entry("bltDuck", "17-duck-1935", "17", 2));
        putFile(FILE, new WoodenToysCaptureFile(1, "LEGO_COM", CAPTURED, 2, entries));

        listener.listen(uploaded(BUCKET, FILE));

        ArgumentCaptor<WoodenToysCatalogEntryMessage> sent = ArgumentCaptor.forClass(WoodenToysCatalogEntryMessage.class);
        verify(template, times(3)).send(eq(TOPIC), eq(FILE), sent.capture());
        verify(template).flush();
        verify(loadService, never()).fileRejected(anyString(), anyString());
        List<WoodenToysCatalogEntryMessage> messages = sent.getAllValues();
        assertThat(messages).extracting(WoodenToysCatalogEntryMessage::position).containsExactly(1, 2, 3);
        assertThat(messages).allSatisfy(message -> {
            assertThat(message.bucket()).isEqualTo(BUCKET);
            assertThat(message.captureKey()).isEqualTo(FILE);
            assertThat(message.capturedAt()).isEqualTo(CAPTURED);
            assertThat(message.total()).isEqualTo(2);
        });
        assertThat(messages.get(0).entry()).isEqualTo(entries.get(0));
        assertThat(messages.get(0).endsCapture()).isFalse();
        assertThat(messages.get(1).entry().slug()).isEqualTo("17-duck-1935");
        assertThat(messages.get(2).endsCapture()).isTrue();
        assertThat(messages.get(2).listedUids()).containsExactly("bltFerry", "bltDuck");
    }

    @Test
    void aMessageSurvivesTheKafkaJsonRoundTripWithoutPictureBytes() throws Exception {
        Entry ferry = entry("bltFerry", "330-ferry-1957", "330", 8,
                picture(0, "bltFerry", "bltA", "ferry.jpg", "ferry")).withPicturesIncomplete();
        WoodenToysCatalogEntryMessage message = WoodenToysCatalogEntryMessage.ofEntry(BUCKET, FILE, CAPTURED, 1, 2, ferry);
        WoodenToysCatalogEntryMessage end = WoodenToysCatalogEntryMessage.ofEnd(BUCKET, FILE, CAPTURED, 2, List.of("a", "b"));
        ObjectMapper kafkaMapper = JacksonUtils.enhancedObjectMapper();

        String json = kafkaMapper.writeValueAsString(message);

        assertThat(kafkaMapper.readValue(json, WoodenToysCatalogEntryMessage.class)).isEqualTo(message);
        assertThat(json).contains("lego/wooden-toys/images/bltFerry/bltA-ferry.jpg").doesNotContain("endsCapture");
        WoodenToysCatalogEntryMessage readEnd = kafkaMapper.readValue(kafkaMapper.writeValueAsString(end),
                WoodenToysCatalogEntryMessage.class);
        assertThat(readEnd).isEqualTo(end);
        assertThat(readEnd.endsCapture()).isTrue();
    }

    @Test
    void aFileThatIsNotACaptureThisLoadReadsIsRejectedAndNothingIsQueued() throws Exception {
        List<Entry> entries = List.of(entry("bltDuck", "17-duck-1935", "17", 2));
        putFile(FILE, new WoodenToysCaptureFile(2, "LEGO_COM", CAPTURED, 1, entries));
        listener.listen(uploaded(BUCKET, FILE));
        verify(loadService).fileRejected(eq(FILE), contains("its schema version is 2; this load reads version 1"));

        putFile(FILE, new WoodenToysCaptureFile(1, "ELSEWHERE", CAPTURED, 1, entries));
        listener.listen(uploaded(BUCKET, FILE));
        verify(loadService).fileRejected(eq(FILE), contains("its source is ELSEWHERE"));

        putFile(FILE, new WoodenToysCaptureFile(1, "LEGO_COM", CAPTURED, 0, List.of()));
        listener.listen(uploaded(BUCKET, FILE));
        verify(loadService).fileRejected(eq(FILE), contains("it lists no entries"));

        bucket.objects.put(FILE, bytes("{ not json"));
        listener.listen(uploaded(BUCKET, FILE));
        verify(loadService).fileRejected(eq(FILE), contains("could not be read as a capture file"));

        listener.listen(uploaded(BUCKET, "lego/wooden-toys/catalog/missing.json"));
        verify(loadService).fileRejected(eq("lego/wooden-toys/catalog/missing.json"), contains("was not found"));

        listener.listen(uploaded("lego-uploads-dev", FILE));
        verify(loadService).fileRejected(eq(FILE), contains("not in this environment's uploads bucket"));

        listener.listen(uploaded(BUCKET, "lego/wooden-toys/images/blt1/a.json"));
        verify(loadService).fileRejected(eq("lego/wooden-toys/images/blt1/a.json"), contains("its key is not"));

        verify(template, never()).send(anyString(), anyString(), any());
    }

    @Test
    void entriesThatCannotBeQueuedRejectTheFile() throws Exception {
        putFile(FILE, new WoodenToysCaptureFile(1, "LEGO_COM", CAPTURED, 1,
                List.of(entry("bltDuck", "17-duck-1935", "17", 2))));
        when(template.send(anyString(), anyString(), any()))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("broker not available")));

        listener.listen(uploaded(BUCKET, FILE));

        verify(loadService).fileRejected(eq(FILE), contains("could not all be queued"));
    }
}
