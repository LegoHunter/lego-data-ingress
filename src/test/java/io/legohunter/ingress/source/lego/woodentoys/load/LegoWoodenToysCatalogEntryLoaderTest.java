package io.legohunter.ingress.source.lego.woodentoys.load;

import io.legohunter.data.dto.ExternalCatalogItem;
import io.legohunter.data.dto.LegoWoodenToyCatalogItem;
import io.legohunter.data.dto.LegoWoodenToyCatalogItemImage;
import io.legohunter.ingress.source.lego.woodentoys.capture.LegoWoodenToysCaptureProperties;
import io.legohunter.ingress.source.lego.woodentoys.capture.WoodenToysCaptureFile.Entry;
import io.legohunter.ingress.source.lego.woodentoys.capture.WoodenToysCaptureFile.Picture;
import io.legohunter.ingress.source.lego.woodentoys.load.LegoWoodenToysCatalogEntryLoader.EntryOutcome;
import io.legohunter.ingress.source.lego.woodentoys.load.LegoWoodenToysCatalogEntryLoader.EntryResult;
import io.legohunter.ingress.source.lego.woodentoys.load.LoadFakes.FakeBucket;
import io.legohunter.ingress.source.lego.woodentoys.load.LoadFakes.FakeCatalogItems;
import io.legohunter.ingress.source.lego.woodentoys.load.LoadFakes.FakeWoodenToys;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionOperations;

import java.time.Instant;
import java.util.List;

import static io.legohunter.ingress.source.lego.woodentoys.load.LoadFakes.BUCKET;
import static io.legohunter.ingress.source.lego.woodentoys.load.LoadFakes.bytes;
import static io.legohunter.ingress.source.lego.woodentoys.load.LoadFakes.entry;
import static io.legohunter.ingress.source.lego.woodentoys.load.LoadFakes.picture;
import static io.legohunter.ingress.source.lego.woodentoys.load.LoadFakes.sha256;
import static org.assertj.core.api.Assertions.assertThat;

class LegoWoodenToysCatalogEntryLoaderTest {
    private static final Instant CAPTURED = Instant.parse("2026-12-02T04:15:00.123456Z");
    private static final Instant NEXT_CAPTURE = Instant.parse("2027-01-02T04:15:00Z");
    private static final int LEGO = 1;

    private final LegoWoodenToysCaptureProperties properties = new LegoWoodenToysCaptureProperties();
    private final FakeBucket bucket = new FakeBucket();
    private final FakeCatalogItems catalogItems = new FakeCatalogItems();
    private final FakeWoodenToys woodenToys = new FakeWoodenToys(catalogItems);
    private final LegoWoodenToysCatalogEntryLoader loader = new LegoWoodenToysCatalogEntryLoader(
            catalogItems, woodenToys, bucket, TransactionOperations.withoutTransaction(), properties);

    private final Picture ferryPicture = picture(0, "bltFerry", "bltA", "ferry.jpg", "ferry");
    private final Picture groupPicture = picture(1, "bltFerry", "bltB", "group.png", "group");

    private Entry ferry(Picture... pictures) {
        return entry("bltFerry", "330-ferry-1957", "330", 8, pictures);
    }

    private EntryResult load(Entry entry) {
        return loader.load(BUCKET, CAPTURED, entry);
    }

    private List<LegoWoodenToyCatalogItemImage> storedPictures() {
        return woodenToys.findImages(100);
    }

    @Test
    void aNewEntryIsStoredAsALegoCatalogItemOfTypeWWithItsDetailRowAndPictures() {
        bucket.put(ferryPicture, "ferry");
        bucket.put(groupPicture, "group");

        EntryResult result = load(ferry(ferryPicture, groupPicture));

        assertThat(result.outcome()).isEqualTo(EntryOutcome.ADDED);
        assertThat(result.picturesAdded()).isEqualTo(2);
        assertThat(result.bytesAdded()).isEqualTo(10);
        assertThat(result.rejectedPictures()).isEmpty();

        ExternalCatalogItem row = catalogItems.rows.get(100);
        assertThat(row.getExternalServiceId()).isEqualTo(LEGO);
        assertThat(row.getExternalItemKey()).isEqualTo("330-ferry-1957");
        assertThat(row.getExternalUniqueKey()).isEqualTo("bltFerry");
        assertThat(row.getItemName()).isEqualTo("Title bltFerry");
        assertThat(row.getItemTypeCode()).isEqualTo("W");
        assertThat(row.getItemUrl()).isEqualTo("https://www.lego.com/en-us/history/wooden-toys/330-ferry-1957");
        assertThat(row.getYearReleased()).isEqualTo(1957);

        LegoWoodenToyCatalogItem detail = woodenToys.items.get(100);
        assertThat(detail.getEntrySource()).isEqualTo("LEGO_COM");
        assertThat(detail.getProductNumber()).isEqualTo("330");
        assertThat(detail.getOriginalTitle()).isEqualTo("Titel bltFerry");
        assertThat(detail.getLaunchYearText()).isEqualTo("1957 og 1958");
        assertThat(detail.getSourceVersion()).isEqualTo(8);
        assertThat(detail.getSourceUpdatedAt().toInstant()).isEqualTo(LoadFakes.UPDATED);
        assertThat(detail.getCapturedAt().toInstant()).isEqualTo(CAPTURED);

        assertThat(storedPictures()).extracting(LegoWoodenToyCatalogItemImage::getSourceAssetId)
                .containsExactly("bltA", "bltB");
        LegoWoodenToyCatalogItemImage stored = storedPictures().get(0);
        assertThat(stored.getImage()).isEqualTo(bytes("ferry"));
        assertThat(stored.getSha256()).isEqualTo(sha256(bytes("ferry")));
        assertThat(stored.getByteSize()).isEqualTo(5L);
        assertThat(stored.getImageSource()).isEqualTo("LEGO_COM");
        assertThat(stored.getContentType()).isEqualTo("image/jpeg");
        assertThat(stored.getFileName()).isEqualTo("ferry.jpg");
    }

    @Test
    void loadingTheSameCaptureAgainWritesNothingAndReadsNoPicture() {
        bucket.put(ferryPicture, "ferry");
        load(ferry(ferryPicture));
        int catalogWrites = catalogItems.writes;
        int woodenWrites = woodenToys.writes;
        bucket.reads.clear();

        EntryResult result = load(ferry(ferryPicture));

        assertThat(result.outcome()).isEqualTo(EntryOutcome.UNCHANGED);
        assertThat(result.picturesAdded()).isZero();
        assertThat(catalogItems.writes).isEqualTo(catalogWrites);
        assertThat(woodenToys.writes).isEqualTo(woodenWrites);
        assertThat(bucket.reads).isEmpty();
    }

    @Test
    void aLaterCaptureOfAnUnchangedEntryWritesNothingAndKeepsItsCaptureTime() {
        bucket.put(ferryPicture, "ferry");
        load(ferry(ferryPicture));
        int woodenWrites = woodenToys.writes;

        // The capture lists a picture the database held when it was taken without its bytes.
        EntryResult result = loader.load(BUCKET, NEXT_CAPTURE, ferry(ferryPicture.held()));

        assertThat(result.outcome()).isEqualTo(EntryOutcome.UNCHANGED);
        assertThat(woodenToys.writes).isEqualTo(woodenWrites);
        assertThat(woodenToys.items.get(100).getCapturedAt().toInstant()).isEqualTo(CAPTURED);
    }

    @Test
    void aChangedFieldUpdatesTheEntryAndItsCaptureTime() {
        load(ferry());
        Entry edited = new Entry("bltFerry", "330-ferry-1957", ferry().url(), "330", "0330", "Pr. August 1958: 1330",
                "Færge", "Ferry", "1957", "1958/1959", "35 cm", null, null, null, 9, LoadFakes.UPDATED.plusSeconds(60),
                List.of(), null);

        EntryResult result = loader.load(BUCKET, NEXT_CAPTURE, edited);

        assertThat(result.outcome()).isEqualTo(EntryOutcome.CHANGED);
        assertThat(catalogItems.rows).hasSize(1);
        assertThat(catalogItems.rows.get(100).getItemName()).isEqualTo("Ferry");
        LegoWoodenToyCatalogItem detail = woodenToys.items.get(100);
        assertThat(detail.getAlternateNumberText()).isEqualTo("Pr. August 1958: 1330");
        assertThat(detail.getOriginalTitle()).isEqualTo("Færge");
        assertThat(detail.getSourceVersion()).isEqualTo(9);
        assertThat(detail.getCapturedAt().toInstant()).isEqualTo(NEXT_CAPTURE);
    }

    @Test
    void anAddressChangedByLegoUpdatesTheSameRow() {
        load(ferry());

        EntryResult result = loader.load(BUCKET, NEXT_CAPTURE, entry("bltFerry", "330-car-ferry-1957", "330", 9));

        assertThat(result.outcome()).isEqualTo(EntryOutcome.CHANGED);
        assertThat(catalogItems.rows).hasSize(1);
        assertThat(catalogItems.rows.get(100).getExternalItemKey()).isEqualTo("330-car-ferry-1957");
        assertThat(catalogItems.rows.get(100).getExternalUniqueKey()).isEqualTo("bltFerry");
    }

    @Test
    void anEntryStoredWithoutLegosIdIsFoundByItsAddressAndGetsTheId() {
        catalogItems.insert(ExternalCatalogItem.builder().externalServiceId(LEGO).externalItemKey("330-ferry-1957")
                .itemName("Ferry").itemTypeCode("W").build());

        EntryResult result = load(ferry());

        assertThat(result.outcome()).isEqualTo(EntryOutcome.CHANGED);
        assertThat(catalogItems.rows).hasSize(1);
        assertThat(catalogItems.rows.get(100).getExternalUniqueKey()).isEqualTo("bltFerry");
    }

    @Test
    void anAddressHeldByAnotherEntryIsRejected() {
        load(ferry());

        EntryResult result = load(entry("bltOther", "330-ferry-1957", "330", 1));

        assertThat(result.outcome()).isEqualTo(EntryOutcome.REJECTED);
        assertThat(result.rejection()).contains("330-ferry-1957").contains("held by another entry").contains("bltFerry");
        assertThat(catalogItems.rows).hasSize(1);
    }

    @Test
    void aCustomEntryIsNeverChanged() {
        ExternalCatalogItem custom = catalogItems.insert(ExternalCatalogItem.builder().externalServiceId(LEGO)
                .externalItemKey("330-ferry-1957").itemName("My ferry").itemTypeCode("W").build());
        woodenToys.upsertItem(LegoWoodenToyCatalogItem.builder().externalCatalogItemId(custom.getExternalCatalogItemId())
                .entrySource(LegoWoodenToyCatalogItem.SOURCE_CUSTOM).productNumber("330").build());
        int catalogWrites = catalogItems.writes;
        int woodenWrites = woodenToys.writes;
        bucket.put(ferryPicture, "ferry");

        EntryResult result = load(ferry(ferryPicture));

        assertThat(result.outcome()).isEqualTo(EntryOutcome.REJECTED);
        assertThat(result.rejection()).contains("custom entry");
        assertThat(catalogItems.writes).isEqualTo(catalogWrites);
        assertThat(woodenToys.writes).isEqualTo(woodenWrites);
        assertThat(catalogItems.rows.get(100).getItemName()).isEqualTo("My ferry");
        assertThat(storedPictures()).isEmpty();
    }

    @Test
    void aCatalogItemOfAnotherTypeWithTheSameKeyIsNotTakenOver() {
        catalogItems.insert(ExternalCatalogItem.builder().externalServiceId(LEGO).externalItemKey("330-ferry-1957")
                .itemName("A modern set").itemTypeCode("S").build());

        EntryResult result = load(ferry());

        assertThat(result.outcome()).isEqualTo(EntryOutcome.REJECTED);
        assertThat(result.rejection()).contains("not a wooden toys entry");
        assertThat(woodenToys.items).isEmpty();
    }

    @Test
    void anEntryFromAnEarlierCaptureDoesNotOverwriteALaterOne() {
        loader.load(BUCKET, NEXT_CAPTURE, ferry());

        EntryResult result = loader.load(BUCKET, CAPTURED, entry("bltFerry", "330-ferry-1957", "330", 7));

        assertThat(result.outcome()).isEqualTo(EntryOutcome.REJECTED);
        assertThat(result.rejection()).contains("later capture");
        assertThat(woodenToys.items.get(100).getSourceVersion()).isEqualTo(8);
    }

    @Test
    void anEntryThatCannotBeStoredIsRejectedWithItsReason() {
        assertThat(load(entry(null, "330-ferry-1957", "330", 1)).rejection()).contains("330-ferry-1957: it has no id");
        assertThat(load(entry("bltFerry", " ", "330", 1)).rejection()).contains("entry bltFerry: it has no address");
        assertThat(load(entry("bltFerry", "330-ferry-1957", null, 1)).rejection()).contains("no Product Number");
        assertThat(load(entry("bltFerry", "x".repeat(101), "330", 1)).rejection())
                .contains("its address has 101 characters, more than 100");
        assertThat(load(entry("bltFerry", "330-ferry-1957", "3".repeat(31), 1)).rejection())
                .contains("its Product Number has 31 characters, more than 30");
        Entry untitled = new Entry("bltFerry", "330-ferry-1957", null, "330", null, null, " ", null, null, null, null,
                null, null, null, 1, null, List.of(), null);
        assertThat(load(untitled).rejection()).contains("it has no title");

        assertThat(catalogItems.rows).isEmpty();
        assertThat(woodenToys.items).isEmpty();
    }

    @Test
    void aTitleFallsBackToTheDanishOneAndAYearIsReadFromTheLaunchYearText() {
        Entry danishOnly = new Entry("bltYoyo", "yoyo-early-1930ies", null, "0", null, null, "Yoyo", null,
                "1930'erne (primo)", null, null, null, null, null, 1, null, null, null);

        assertThat(load(danishOnly).outcome()).isEqualTo(EntryOutcome.ADDED);

        assertThat(catalogItems.rows.get(100).getItemName()).isEqualTo("Yoyo");
        assertThat(catalogItems.rows.get(100).getYearReleased()).isEqualTo(1930);
    }

    @Test
    void aPictureWhoseBytesDoNotMatchTheChecksumIsRejectedAndTheRestIsLoaded() {
        bucket.put(ferryPicture, "not the ferry");
        bucket.put(groupPicture, "group");
        Picture wrongSize = ferryPicture;
        Picture wrongBytes = picture(2, "bltFerry", "bltC", "side.jpg", "side!");
        bucket.objects.put(wrongBytes.objectKey(), bytes("other"));

        EntryResult result = load(ferry(wrongSize, groupPicture, wrongBytes));

        assertThat(result.outcome()).isEqualTo(EntryOutcome.ADDED);
        assertThat(result.picturesAdded()).isEqualTo(1);
        assertThat(result.rejectedPictures()).hasSize(2);
        assertThat(result.rejectedPictures().get(0)).contains("330-ferry-1957 ferry.jpg (bltA)")
                .contains("its object has 13 bytes, the capture states 5");
        assertThat(result.rejectedPictures().get(1)).contains("side.jpg (bltC)")
                .contains("do not match the checksum");
        assertThat(storedPictures()).extracting(LegoWoodenToyCatalogItemImage::getSourceAssetId).containsExactly("bltB");
    }

    @Test
    void aPictureThatIsNotInTheBucketOrNotUnderThePicturePrefixIsRejected() {
        Picture elsewhere = new Picture(1, "bltB", "secret.png", "image/png", 1, 1, 5L, sha256(bytes("group")), null,
                "photos/secret.png", false);
        bucket.objects.put("photos/secret.png", bytes("group"));

        EntryResult result = load(ferry(ferryPicture, elsewhere));

        assertThat(result.outcome()).isEqualTo(EntryOutcome.ADDED);
        assertThat(result.rejectedPictures()).hasSize(2);
        assertThat(result.rejectedPictures().get(0)).contains("its object is not in the bucket");
        assertThat(result.rejectedPictures().get(1)).contains("its object key is not under lego/wooden-toys/images/");
        assertThat(bucket.reads).doesNotContain("photos/secret.png");
        assertThat(storedPictures()).isEmpty();
    }

    @Test
    void theStockPictureAndAPictureOverTheLimitAreRefused() {
        properties.setStockPictureSha256(List.of(sha256(bytes("ferry")).toUpperCase()));
        properties.setMaxPictureBytes(4);
        bucket.put(ferryPicture, "ferry");
        Picture small = picture(1, "bltFerry", "bltS", "small.jpg", "tiny");
        bucket.put(small, "tiny");
        properties.setMaxPictureBytes(5);

        EntryResult result = load(ferry(ferryPicture, small));
        assertThat(result.rejectedPictures()).hasSize(1);
        assertThat(result.rejectedPictures().get(0)).contains("LEGO's stock picture");
        assertThat(result.picturesAdded()).isEqualTo(1);

        properties.setMaxPictureBytes(4);
        Picture big = picture(2, "bltFerry", "bltG", "big.png", "bigger");
        bucket.put(big, "bigger");
        EntryResult second = load(ferry(small, big));
        assertThat(second.rejectedPictures()).hasSize(1);
        assertThat(second.rejectedPictures().get(0)).contains("larger than the limit: 6 bytes");
    }

    @Test
    void aPictureLegoNoLongerListsIsRemovedButACustomPictureNeverIs() {
        bucket.put(ferryPicture, "ferry");
        bucket.put(groupPicture, "group");
        load(ferry(ferryPicture, groupPicture));
        woodenToys.insertImage(LegoWoodenToyCatalogItemImage.builder().externalCatalogItemId(100).sortOrder(5)
                .imageSource(LegoWoodenToyCatalogItemImage.SOURCE_CUSTOM).image(bytes("mine")).contentType("image/jpeg")
                .fileName("mine.jpg").byteSize(4L).sha256(sha256(bytes("mine"))).build());

        EntryResult result = loader.load(BUCKET, NEXT_CAPTURE, ferry(groupPicture.held()));

        assertThat(result.outcome()).isEqualTo(EntryOutcome.CHANGED);
        assertThat(result.picturesRemoved()).isEqualTo(1);
        assertThat(storedPictures()).extracting(LegoWoodenToyCatalogItemImage::getFileName)
                .containsExactly("group.png", "mine.jpg");
        assertThat(woodenToys.items.get(100).getCapturedAt().toInstant()).isEqualTo(NEXT_CAPTURE);
    }

    @Test
    void aStoredPictureIsKeptWhenTheCaptureCouldNotCaptureEveryPicture() {
        bucket.put(ferryPicture, "ferry");
        bucket.put(groupPicture, "group");
        load(ferry(ferryPicture, groupPicture));

        EntryResult result = loader.load(BUCKET, NEXT_CAPTURE, ferry(ferryPicture.held()).withPicturesIncomplete());

        assertThat(result.outcome()).isEqualTo(EntryOutcome.UNCHANGED);
        assertThat(result.picturesRemoved()).isZero();
        assertThat(storedPictures()).hasSize(2);
    }

    @Test
    void aPictureLegoReplacedUnderTheSameIdIsReplaced() {
        bucket.put(ferryPicture, "ferry");
        load(ferry(ferryPicture));
        Picture retaken = picture(0, "bltFerry", "bltA", "ferry.jpg", "ferry retaken");
        bucket.put(retaken, "ferry retaken");

        EntryResult result = loader.load(BUCKET, NEXT_CAPTURE, ferry(retaken));

        assertThat(result.outcome()).isEqualTo(EntryOutcome.CHANGED);
        assertThat(result.picturesAdded()).isEqualTo(1);
        assertThat(result.picturesRemoved()).isEqualTo(1);
        assertThat(storedPictures()).hasSize(1);
        assertThat(storedPictures().get(0).getImage()).isEqualTo(bytes("ferry retaken"));
    }

    @Test
    void theSameBytesUnderANewPictureIdFollowTheNewId() {
        bucket.put(ferryPicture, "ferry");
        load(ferry(ferryPicture));
        Picture again = picture(0, "bltFerry", "bltNew", "ferry.jpg", "ferry");
        bucket.put(again, "ferry");

        EntryResult result = loader.load(BUCKET, NEXT_CAPTURE, ferry(again));

        assertThat(result.rejectedPictures()).isEmpty();
        assertThat(storedPictures()).extracting(LegoWoodenToyCatalogItemImage::getSourceAssetId).containsExactly("bltNew");
    }

    @Test
    void picturesLegoReorderedAreMovedWithoutReadingTheirBytes() {
        bucket.put(ferryPicture, "ferry");
        bucket.put(groupPicture, "group");
        load(ferry(ferryPicture, groupPicture));
        bucket.reads.clear();
        Picture groupFirst = new Picture(0, "bltB", "group.png", "image/jpeg", 40, 30, 5L, null, null, null, true);
        Picture ferrySecond = new Picture(1, "bltA", "ferry.jpg", "image/jpeg", 40, 30, 5L, null, null, null, true);

        EntryResult result = loader.load(BUCKET, NEXT_CAPTURE, ferry(groupFirst, ferrySecond));

        assertThat(result.outcome()).isEqualTo(EntryOutcome.CHANGED);
        assertThat(result.picturesMoved()).isEqualTo(2);
        assertThat(storedPictures()).extracting(LegoWoodenToyCatalogItemImage::getFileName)
                .containsExactly("group.png", "ferry.jpg");
        assertThat(bucket.reads).isEmpty();
    }

    @Test
    void aStoredPicturesObjectIsDeletedFromTheBucketAndARejectedOnesIsKept() {
        bucket.put(ferryPicture, "ferry");
        bucket.put(groupPicture, "not the group");
        bucket.objects.put("lego/wooden-toys/catalog/20261202T041500Z.json", bytes("{}"));

        EntryResult result = load(ferry(ferryPicture, groupPicture));

        assertThat(result.picturesAdded()).isEqualTo(1);
        assertThat(result.rejectedPictures()).hasSize(1);
        assertThat(result.pictureObjectsDeleted()).isEqualTo(1);
        assertThat(bucket.deletes).containsExactly(ferryPicture.objectKey());
        assertThat(bucket.objects).containsOnlyKeys(groupPicture.objectKey(),
                "lego/wooden-toys/catalog/20261202T041500Z.json");
        assertThat(storedPictures().get(0).getImage()).isEqualTo(bytes("ferry"));
    }

    @Test
    void anObjectLeftByAnEarlierLoadIsDeletedWhenItsPictureIsAlreadyStored() {
        properties.setDeleteLoadedPictureObjects(false);
        bucket.put(ferryPicture, "ferry");
        bucket.put(groupPicture, "group");
        load(ferry(ferryPicture, groupPicture));
        assertThat(bucket.deletes).isEmpty();
        assertThat(bucket.objects).hasSize(2);
        properties.setDeleteLoadedPictureObjects(true);

        // One picture is listed with its object again, the other as already held, without an object key.
        EntryResult result = loader.load(BUCKET, NEXT_CAPTURE, ferry(ferryPicture, groupPicture.held()));

        assertThat(result.outcome()).isEqualTo(EntryOutcome.UNCHANGED);
        assertThat(result.pictureObjectsDeleted()).isEqualTo(2);
        assertThat(bucket.objects).isEmpty();
        assertThat(storedPictures()).hasSize(2);
    }

    @Test
    void aDeleteTheBucketRefusesDoesNotRejectThePicture() {
        bucket.put(ferryPicture, "ferry");
        bucket.deleteFails = true;

        EntryResult result = load(ferry(ferryPicture));

        assertThat(result.outcome()).isEqualTo(EntryOutcome.ADDED);
        assertThat(result.picturesAdded()).isEqualTo(1);
        assertThat(result.rejectedPictures()).isEmpty();
        assertThat(result.pictureObjectsDeleted()).isZero();
        assertThat(bucket.objects).containsKey(ferryPicture.objectKey());
    }

    @Test
    void aPictureTooLargeForTheDatabasePacketIsRejectedWithAPlainReasonAndTheNextOneIsStored() {
        FakeWoodenToys smallPackets = new FakeWoodenToys(catalogItems) {
            @Override
            public LegoWoodenToyCatalogItemImage insertImage(LegoWoodenToyCatalogItemImage image) {
                if (image.getByteSize() > 5) {
                    throw new IllegalStateException("### Error updating database.", new PacketTooBigException());
                }
                return super.insertImage(image);
            }
        };
        LegoWoodenToysCatalogEntryLoader limited = new LegoWoodenToysCatalogEntryLoader(catalogItems, smallPackets,
                bucket, TransactionOperations.withoutTransaction(), properties);
        Picture big = picture(0, "bltFerry", "bltG", "big.png", "bigger");
        Picture small = picture(1, "bltFerry", "bltA", "ferry.jpg", "ferry");
        bucket.put(big, "bigger");
        bucket.put(small, "ferry");

        EntryResult result = limited.load(BUCKET, CAPTURED, ferry(big, small));

        assertThat(result.outcome()).isEqualTo(EntryOutcome.ADDED);
        assertThat(result.picturesAdded()).isEqualTo(1);
        assertThat(result.rejectedPictures()).containsExactly("330-ferry-1957 big.png (bltG): too large for the "
                + "database: its statement is twice its 6 bytes, more than the server's max_allowed_packet");
    }

    /** Named like the MySQL driver's exception, which the loader recognises by name. */
    private static class PacketTooBigException extends RuntimeException {
    }

    @Test
    void aPictureListedAsAlreadyStoredThatIsNotStoredIsReported() {
        EntryResult result = load(ferry(ferryPicture.held()));

        assertThat(result.outcome()).isEqualTo(EntryOutcome.ADDED);
        assertThat(result.rejectedPictures()).hasSize(1);
        assertThat(result.rejectedPictures().get(0)).contains("already stored, but the entry does not hold it");
    }
}
