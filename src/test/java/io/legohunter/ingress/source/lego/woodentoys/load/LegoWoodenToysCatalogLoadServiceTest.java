package io.legohunter.ingress.source.lego.woodentoys.load;

import io.legohunter.data.dto.ExternalCatalogItem;
import io.legohunter.data.dto.LegoWoodenToyCatalogItem;
import io.legohunter.ingress.source.lego.woodentoys.capture.LegoWoodenToysCaptureProperties;
import io.legohunter.ingress.source.lego.woodentoys.capture.WoodenToysCaptureFile.Entry;
import io.legohunter.ingress.source.lego.woodentoys.capture.WoodenToysCaptureFile.Picture;
import io.legohunter.ingress.source.lego.woodentoys.load.LegoWoodenToysCatalogLoadReport.Outcome;
import io.legohunter.ingress.source.lego.woodentoys.load.LoadFakes.FakeBucket;
import io.legohunter.ingress.source.lego.woodentoys.load.LoadFakes.FakeCatalogItems;
import io.legohunter.ingress.source.lego.woodentoys.load.LoadFakes.FakeWoodenToys;
import io.legohunter.ingress.source.load.CatalogLoadMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionOperations;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static io.legohunter.ingress.source.lego.woodentoys.load.LoadFakes.BUCKET;
import static io.legohunter.ingress.source.lego.woodentoys.load.LoadFakes.bytes;
import static io.legohunter.ingress.source.lego.woodentoys.load.LoadFakes.entry;
import static io.legohunter.ingress.source.lego.woodentoys.load.LoadFakes.picture;
import static org.assertj.core.api.Assertions.assertThat;

class LegoWoodenToysCatalogLoadServiceTest {
    private static final Instant NOW = Instant.parse("2026-12-02T04:40:00Z");
    private static final Instant CAPTURED = Instant.parse("2026-12-02T04:15:00Z");
    private static final String FILE = "lego/wooden-toys/catalog/20261202T041500Z.json";
    private static final String NEXT_FILE = "lego/wooden-toys/catalog/20270102T041500Z.json";

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final FakeBucket bucket = new FakeBucket();
    private final FakeCatalogItems catalogItems = new FakeCatalogItems();
    private final FakeWoodenToys woodenToys = new FakeWoodenToys(catalogItems);
    private final LegoWoodenToysCatalogLoadService service = new LegoWoodenToysCatalogLoadService(
            new LegoWoodenToysCatalogEntryLoader(catalogItems, woodenToys, bucket,
                    TransactionOperations.withoutTransaction(), new LegoWoodenToysCaptureProperties()),
            woodenToys, new CatalogLoadMetrics(registry), Clock.fixed(NOW, ZoneOffset.UTC));

    private final Picture ferryPicture = picture(0, "bltFerry", "bltA", "ferry.jpg", "ferry");
    private final Picture trainPicture = picture(0, "bltTrain", "bltB", "train.jpg", "train");

    private List<Entry> threeEntries() {
        bucket.put(ferryPicture, "ferry");
        bucket.put(trainPicture, "train");
        return List.of(
                entry("bltFerry", "330-ferry-1957", "330", 8, ferryPicture),
                entry("bltDuck", "17-duck-1935", "17", 2),
                entry("bltTrain", "410-train-1950", "410", 3, trainPicture));
    }

    /** The messages a capture file with these entries becomes. */
    private static List<WoodenToysCatalogEntryMessage> messages(String file, Instant capturedAt, List<Entry> entries) {
        List<WoodenToysCatalogEntryMessage> messages = new ArrayList<>();
        List<String> uids = new ArrayList<>();
        for (int i = 0; i < entries.size(); i++) {
            messages.add(WoodenToysCatalogEntryMessage.ofEntry(BUCKET, file, capturedAt, i + 1, entries.size(),
                    entries.get(i)));
            if (entries.get(i).uid() != null) {
                uids.add(entries.get(i).uid());
            }
        }
        messages.add(WoodenToysCatalogEntryMessage.ofEnd(BUCKET, file, capturedAt, entries.size(), uids));
        return messages;
    }

    private LegoWoodenToysCatalogLoadReport load(String file, Instant capturedAt, List<Entry> entries) {
        messages(file, capturedAt, entries).forEach(service::accept);
        return service.status().lastReport();
    }

    @Test
    void aCaptureLoadsTheCatalogAndTheRowCountMatchesTheFile() {
        LegoWoodenToysCatalogLoadReport report = load(FILE, CAPTURED, threeEntries());

        assertThat(report.outcome()).isEqualTo(Outcome.COMPLETED);
        assertThat(report.captureKey()).isEqualTo(FILE);
        assertThat(report.entriesInFile()).isEqualTo(3);
        assertThat(report.entriesSeen()).isEqualTo(3);
        assertThat(report.entriesAdded()).isEqualTo(3);
        assertThat(report.entriesChanged()).isZero();
        assertThat(report.entriesUnchanged()).isZero();
        assertThat(report.entriesRejected()).isZero();
        assertThat(report.entriesMissing()).isZero();
        assertThat(report.picturesAdded()).isEqualTo(2);
        assertThat(report.bytesAdded()).isEqualTo(10);
        assertThat(report.pictureObjectsDeleted()).isEqualTo(2);
        assertThat(bucket.objects).isEmpty();
        assertThat(report.finishedAt()).isEqualTo(NOW);
        assertThat(catalogItems.rows).hasSize(3);
        assertThat(woodenToys.items).hasSize(3);
        assertThat(woodenToys.images).hasSize(2);

        assertThat(service.status().loading()).isNull();
        assertThat(counter("completed")).isEqualTo(1.0d);
        assertThat(gauge("catalog_load_last_run_failed")).isZero();
        assertThat(gauge("catalog_load_last_success_timestamp_seconds")).isEqualTo(NOW.getEpochSecond());
        assertThat(entries("added")).isEqualTo(3.0d);
        assertThat(pictures("added")).isEqualTo(2.0d);
    }

    @Test
    void loadingTheSameCaptureAgainChangesNothing() {
        List<Entry> entries = threeEntries();
        load(FILE, CAPTURED, entries);
        int catalogWrites = catalogItems.writes;
        int woodenWrites = woodenToys.writes;

        LegoWoodenToysCatalogLoadReport report = load(FILE, CAPTURED, entries);

        assertThat(report.outcome()).isEqualTo(Outcome.COMPLETED);
        assertThat(report.entriesUnchanged()).isEqualTo(3);
        assertThat(report.entriesAdded()).isZero();
        assertThat(report.entriesChanged()).isZero();
        assertThat(report.picturesAdded()).isZero();
        assertThat(catalogItems.writes).isEqualTo(catalogWrites);
        assertThat(woodenToys.writes).isEqualTo(woodenWrites);
        assertThat(entries("unchanged")).isEqualTo(3.0d);
        assertThat(entries("added")).isZero();
    }

    @Test
    void aBadEntryAndAPictureWithAWrongChecksumAreReportedAndDoNotStopTheRest() {
        List<Entry> entries = new ArrayList<>(threeEntries());
        entries.set(1, entry("bltDuck", "17-duck-1935", null, 2));
        bucket.objects.put(trainPicture.objectKey(), bytes("wrong"));

        LegoWoodenToysCatalogLoadReport report = load(FILE, CAPTURED, entries);

        assertThat(report.outcome()).isEqualTo(Outcome.COMPLETED_WITH_PROBLEMS);
        assertThat(report.entriesAdded()).isEqualTo(2);
        assertThat(report.entriesRejected()).isEqualTo(1);
        assertThat(report.rejectedEntries()).containsExactly("17-duck-1935: it has no Product Number");
        assertThat(report.picturesAdded()).isEqualTo(1);
        assertThat(report.picturesRejected()).isEqualTo(1);
        assertThat(report.rejectedPictures().get(0)).contains("410-train-1950 train.jpg (bltB)")
                .contains("do not match the checksum");
        assertThat(catalogItems.rows).hasSize(2);
        assertThat(woodenToys.images).hasSize(1);

        assertThat(counter("completed_with_problems")).isEqualTo(1.0d);
        assertThat(gauge("catalog_load_last_run_failed")).isZero();
        assertThat(entries("rejected")).isEqualTo(1.0d);
        assertThat(pictures("rejected")).isEqualTo(1.0d);
    }

    @Test
    void anEntryTheNextCaptureNoLongerListsIsReportedAndKeptAndACustomEntryIsNeverMissing() {
        List<Entry> entries = threeEntries();
        load(FILE, CAPTURED, entries);
        ExternalCatalogItem custom = catalogItems.insert(ExternalCatalogItem.builder().externalServiceId(1)
                .externalItemKey("owner-crane").itemName("Crane").itemTypeCode("W").build());
        woodenToys.upsertItem(LegoWoodenToyCatalogItem.builder().externalCatalogItemId(custom.getExternalCatalogItemId())
                .entrySource(LegoWoodenToyCatalogItem.SOURCE_CUSTOM).productNumber("0").build());

        LegoWoodenToysCatalogLoadReport report = load(NEXT_FILE, CAPTURED.plusSeconds(3600), entries.subList(0, 2));

        assertThat(report.outcome()).isEqualTo(Outcome.COMPLETED_WITH_PROBLEMS);
        assertThat(report.entriesUnchanged()).isEqualTo(2);
        assertThat(report.entriesMissing()).isEqualTo(1);
        assertThat(report.missingEntries()).containsExactly("410-train-1950");
        assertThat(catalogItems.rows).hasSize(4);
        assertThat(woodenToys.images).hasSize(2);
        assertThat(entries("missing")).isEqualTo(1.0d);
    }

    @Test
    void anInstanceThatMissedEntriesReportsAnIncompleteLoad() {
        List<WoodenToysCatalogEntryMessage> messages = messages(FILE, CAPTURED, threeEntries());

        // A restart: this instance sees only the last entry and the end of the capture.
        service.accept(messages.get(2));
        assertThat(service.status().loading()).isEqualTo(FILE);
        assertThat(service.status().entriesSeen()).isEqualTo(1);
        service.accept(messages.get(3));

        LegoWoodenToysCatalogLoadReport report = service.status().lastReport();
        assertThat(report.outcome()).isEqualTo(Outcome.INCOMPLETE);
        assertThat(report.message()).contains("handled 1 of the 3 entries");
        assertThat(report.entriesAdded()).isEqualTo(1);
        assertThat(counter("incomplete")).isEqualTo(1.0d);
        assertThat(gauge("catalog_load_last_run_failed")).isEqualTo(1.0d);
    }

    @Test
    void anEntryDeliveredTwiceIsCountedOnce() {
        List<WoodenToysCatalogEntryMessage> messages = messages(FILE, CAPTURED, threeEntries());

        service.accept(messages.get(0));
        service.accept(messages.get(0));
        messages.subList(1, 4).forEach(service::accept);

        LegoWoodenToysCatalogLoadReport report = service.status().lastReport();
        assertThat(report.outcome()).isEqualTo(Outcome.COMPLETED);
        assertThat(report.entriesAdded()).isEqualTo(3);
        assertThat(report.entriesUnchanged()).isZero();
    }

    @Test
    void aRejectedCaptureFileIsReportedAsAFailedLoad() {
        service.fileRejected(FILE, "its schema version is 2; this load reads version 1");

        LegoWoodenToysCatalogLoadReport report = service.status().lastReport();
        assertThat(report.outcome()).isEqualTo(Outcome.FILE_REJECTED);
        assertThat(report.message()).contains("schema version is 2");
        assertThat(counter("file_rejected")).isEqualTo(1.0d);
        assertThat(gauge("catalog_load_last_run_failed")).isEqualTo(1.0d);
        assertThat(gauge("catalog_load_last_success_timestamp_seconds")).isZero();
    }

    @Test
    void aLoadThatEndsWellClearsTheFailedGauge() {
        service.fileRejected(FILE, "it lists no entries");

        load(NEXT_FILE, CAPTURED, threeEntries());

        assertThat(gauge("catalog_load_last_run_failed")).isZero();
    }

    private double counter(String outcome) {
        return registry.get("catalog_load_job").tag("source", "lego_wooden_toys").tag("outcome", outcome)
                .counter().count();
    }

    private double gauge(String name) {
        return registry.get(name).tag("source", "lego_wooden_toys").gauge().value();
    }

    private double entries(String result) {
        return registry.get("catalog_load_entries_current").tag("source", "lego_wooden_toys").tag("result", result)
                .gauge().value();
    }

    private double pictures(String result) {
        return registry.get("catalog_load_pictures_current").tag("source", "lego_wooden_toys").tag("result", result)
                .gauge().value();
    }
}
