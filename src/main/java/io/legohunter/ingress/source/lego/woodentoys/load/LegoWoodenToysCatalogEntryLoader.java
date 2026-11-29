package io.legohunter.ingress.source.lego.woodentoys.load;

import io.legohunter.data.dao.ExternalCatalogItemDao;
import io.legohunter.data.dao.LegoWoodenToyCatalogDao;
import io.legohunter.data.dto.ExternalCatalogItem;
import io.legohunter.data.dto.ExternalService;
import io.legohunter.data.dto.LegoWoodenToyCatalogItem;
import io.legohunter.data.dto.LegoWoodenToyCatalogItemImage;
import io.legohunter.ingress.s3.api.S3Service;
import io.legohunter.ingress.s3.exception.S3ObjectNotFoundException;
import io.legohunter.ingress.source.lego.woodentoys.capture.LegoWoodenToysCaptureProperties;
import io.legohunter.ingress.source.lego.woodentoys.capture.WoodenToysCaptureFile.Entry;
import io.legohunter.ingress.source.lego.woodentoys.capture.WoodenToysCaptureFile.Picture;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionOperations;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Loads one entry of a wooden toys catalog capture: its catalog item, its detail row and its pictures.
 *
 * <ul>
 *   <li>An entry is a catalog item of the LEGO service with item type {@code W}, keyed by its address slug, with
 *       LEGO's id as the stable id. A stored entry is found by LEGO's id first and then by slug, so a slug LEGO
 *       changed updates the row.</li>
 *   <li>A custom entry and a custom picture are never changed, moved or removed.</li>
 *   <li>A stored entry that is already as the capture says is not written to.</li>
 *   <li>A picture is read from the bucket by the key the capture names and stored only when its bytes have the
 *       size and SHA-256 the capture states. LEGO's stock picture is refused. Pictures are stored one at a time,
 *       each in its own statement. The driver sends the bytes as hex text, so that statement is twice the
 *       picture's size and must fit the server's {@code max_allowed_packet}; one that does not is rejected.</li>
 *   <li>A stored picture from lego.com that the entry no longer lists is removed, unless the capture says it could
 *       not capture every picture of the entry.</li>
 *   <li>A picture's object is deleted from the bucket once the picture is in the database: right after it is
 *       stored, and also when a load finds the object of a picture the entry already holds. The object of a
 *       rejected picture stays, so the next capture reuses it. Capture files are never deleted.</li>
 * </ul>
 *
 * <p>A problem with an entry rejects that entry, and a problem with a picture rejects that picture; neither stops
 * the rest. Every rejection is returned with its reason.
 */
@Slf4j
@Component
public class LegoWoodenToysCatalogEntryLoader {
    private static final Pattern SHA_256 = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern YEAR = Pattern.compile("(?<!\\d)(\\d{4})(?!\\d)");
    private static final String BINARY = "application/octet-stream";
    private static final int MAX_REASON_LENGTH = 300;

    private final ExternalCatalogItemDao externalCatalogItemDao;
    private final LegoWoodenToyCatalogDao woodenToyCatalogDao;
    private final S3Service s3Service;
    private final TransactionOperations transactions;
    private final LegoWoodenToysCaptureProperties properties;

    public LegoWoodenToysCatalogEntryLoader(
            ExternalCatalogItemDao externalCatalogItemDao,
            LegoWoodenToyCatalogDao woodenToyCatalogDao,
            S3Service s3Service,
            TransactionOperations transactions,
            LegoWoodenToysCaptureProperties properties
    ) {
        this.externalCatalogItemDao = externalCatalogItemDao;
        this.woodenToyCatalogDao = woodenToyCatalogDao;
        this.s3Service = s3Service;
        this.transactions = transactions;
        this.properties = properties;
    }

    public enum EntryOutcome { ADDED, CHANGED, UNCHANGED, REJECTED }

    /**
     * What loading one entry did.
     *
     * @param rejection         why the entry was rejected; null otherwise
     * @param rejectedPictures  each picture that was not stored, with its reason
     */
    public record EntryResult(
            EntryOutcome outcome,
            String rejection,
            int picturesAdded,
            int picturesRemoved,
            int picturesMoved,
            long bytesAdded,
            int pictureObjectsDeleted,
            List<String> rejectedPictures
    ) {
        static EntryResult rejected(String reason) {
            return new EntryResult(EntryOutcome.REJECTED, reason, 0, 0, 0, 0L, 0, List.of());
        }
    }

    /**
     * Loads one entry.
     *
     * @param bucket     the bucket the entry's picture objects are in
     * @param capturedAt when the capture was taken
     */
    public EntryResult load(String bucket, Instant capturedAt, Entry entry) {
        String label = label(entry);
        String invalid = invalid(entry);
        if (invalid != null) {
            return EntryResult.rejected(label + ": " + invalid);
        }
        Fields fields;
        try {
            fields = transactions.execute(status -> writeFields(entry, capturedAt));
        } catch (Rejected e) {
            return EntryResult.rejected(label + ": " + e.getMessage());
        } catch (RuntimeException e) {
            log.warn("lego_wooden_toys.load.entry_failed entry=\"{}\"", label, e);
            return EntryResult.rejected(label + ": " + reason(e));
        }

        PictureWork work = loadPictures(bucket, entry, fields.externalCatalogItemId(), label);
        if (work.changed() && !fields.written()) {
            // The pictures changed and the fields did not: the entry was still last written by this capture.
            try {
                transactions.executeWithoutResult(status -> woodenToyCatalogDao.upsertItem(fields.detail()));
            } catch (RuntimeException e) {
                log.warn("lego_wooden_toys.load.capture_time_not_written entry=\"{}\"", label, e);
            }
        }
        EntryOutcome outcome = fields.added() ? EntryOutcome.ADDED
                : fields.written() || work.changed() ? EntryOutcome.CHANGED : EntryOutcome.UNCHANGED;
        return new EntryResult(outcome, null, work.added, work.removed, work.moved, work.bytesAdded,
                work.objectsDeleted, List.copyOf(work.rejected));
    }

    private record Fields(int externalCatalogItemId, boolean added, boolean written, LegoWoodenToyCatalogItem detail) {
    }

    private Fields writeFields(Entry entry, Instant capturedAt) {
        int legoService = ExternalService.Service.LEGO.getExternalServiceId();
        ExternalCatalogItem stored = externalCatalogItemDao
                .findByExternalServiceIdAndExternalUniqueKey(legoService, entry.uid())
                .orElse(null);
        if (stored == null) {
            stored = externalCatalogItemDao.findByExternalServiceIdAndExternalItemKey(legoService, entry.slug())
                    .orElse(null);
            if (stored != null && !blank(stored.getExternalUniqueKey())
                    && !stored.getExternalUniqueKey().equals(entry.uid())) {
                throw new Rejected("its address is held by another entry, id " + stored.getExternalUniqueKey());
            }
        }
        boolean added = stored == null;
        LegoWoodenToyCatalogItem storedDetail = null;
        if (stored != null) {
            if (!LegoWoodenToyCatalogItem.ITEM_TYPE_CODE.equals(stored.getItemTypeCode())) {
                throw new Rejected("the catalog item with its key is not a wooden toys entry: item type "
                        + stored.getItemTypeCode());
            }
            storedDetail = woodenToyCatalogDao.findItem(stored.getExternalCatalogItemId()).orElse(null);
            if (storedDetail != null) {
                if (!LegoWoodenToyCatalogItem.SOURCE_LEGO_COM.equals(storedDetail.getEntrySource())) {
                    throw new Rejected("a custom entry holds its key, and a custom entry is never changed");
                }
                if (storedDetail.getCapturedAt() != null
                        && capturedAt.isBefore(millis(storedDetail.getCapturedAt().toInstant()))) {
                    throw new Rejected("the stored entry is from a later capture, taken "
                            + storedDetail.getCapturedAt().toInstant());
                }
            }
        }

        boolean written = false;
        ExternalCatalogItem wanted = ExternalCatalogItem.builder()
                .externalServiceId(legoService)
                .externalItemKey(entry.slug())
                .externalUniqueKey(entry.uid())
                .itemName(blank(entry.englishTitle()) ? entry.originalTitle() : entry.englishTitle())
                .itemTypeCode(LegoWoodenToyCatalogItem.ITEM_TYPE_CODE)
                .itemUrl(entry.url())
                .yearReleased(firstYear(entry.launchYearText()))
                .build();
        int id;
        if (stored == null) {
            id = externalCatalogItemDao.insert(wanted).getExternalCatalogItemId();
            written = true;
        } else {
            id = stored.getExternalCatalogItemId();
            if (!sameCatalogItem(stored, wanted)) {
                wanted.setExternalCatalogItemId(id);
                externalCatalogItemDao.update(wanted);
                written = true;
            }
        }

        LegoWoodenToyCatalogItem wantedDetail = LegoWoodenToyCatalogItem.builder()
                .externalCatalogItemId(id)
                .entrySource(LegoWoodenToyCatalogItem.SOURCE_LEGO_COM)
                .productNumber(entry.productNumber())
                .productNumberSortable(entry.productNumberSortable())
                .alternateNumberText(entry.alternateNumberText())
                .originalTitle(entry.originalTitle())
                .englishTitle(entry.englishTitle())
                .launchYearText(entry.launchYearText())
                .exitYearText(entry.exitYearText())
                .averageSizeText(entry.averageSizeText())
                .seriesText(entry.seriesText())
                .notesOriginal(entry.notesOriginal())
                .notesEnglish(entry.notesEnglish())
                .sourceVersion(entry.sourceVersion())
                .sourceUpdatedAt(entry.sourceUpdatedAt() == null ? null : entry.sourceUpdatedAt().atZone(ZoneOffset.UTC))
                .capturedAt(ZonedDateTime.ofInstant(capturedAt, ZoneOffset.UTC))
                .build();
        if (storedDetail == null || !sameDetail(storedDetail, wantedDetail)) {
            woodenToyCatalogDao.upsertItem(wantedDetail);
            written = true;
        }
        return new Fields(id, added, written, wantedDetail);
    }

    private static boolean sameCatalogItem(ExternalCatalogItem a, ExternalCatalogItem b) {
        return Objects.equals(a.getExternalServiceId(), b.getExternalServiceId())
                && same(a.getExternalItemKey(), b.getExternalItemKey())
                && same(a.getExternalUniqueKey(), b.getExternalUniqueKey())
                && same(a.getItemName(), b.getItemName())
                && same(a.getItemTypeCode(), b.getItemTypeCode())
                && same(a.getItemUrl(), b.getItemUrl())
                && Objects.equals(a.getYearReleased(), b.getYearReleased());
    }

    /** Every field a capture sets, except the capture time: a new capture of an unchanged entry writes nothing. */
    private static boolean sameDetail(LegoWoodenToyCatalogItem a, LegoWoodenToyCatalogItem b) {
        return same(a.getEntrySource(), b.getEntrySource())
                && same(a.getProductNumber(), b.getProductNumber())
                && same(a.getProductNumberSortable(), b.getProductNumberSortable())
                && same(a.getAlternateNumberText(), b.getAlternateNumberText())
                && same(a.getOriginalTitle(), b.getOriginalTitle())
                && same(a.getEnglishTitle(), b.getEnglishTitle())
                && same(a.getLaunchYearText(), b.getLaunchYearText())
                && same(a.getExitYearText(), b.getExitYearText())
                && same(a.getAverageSizeText(), b.getAverageSizeText())
                && same(a.getSeriesText(), b.getSeriesText())
                && same(a.getNotesOriginal(), b.getNotesOriginal())
                && same(a.getNotesEnglish(), b.getNotesEnglish())
                && Objects.equals(a.getSourceVersion(), b.getSourceVersion())
                && Objects.equals(instant(a.getSourceUpdatedAt()), instant(b.getSourceUpdatedAt()));
    }

    private static class PictureWork {
        int added;
        int removed;
        int moved;
        long bytesAdded;
        int objectsDeleted;
        final List<String> rejected = new ArrayList<>();

        /** Whether the database changed. Deleting an object from the bucket does not count. */
        boolean changed() {
            return added > 0 || removed > 0 || moved > 0;
        }
    }

    private PictureWork loadPictures(String bucket, Entry entry, int itemId, String entryLabel) {
        PictureWork work = new PictureWork();
        List<Picture> listed = entry.pictures() == null ? List.of() : entry.pictures();
        Map<String, LegoWoodenToyCatalogItemImage> held = new HashMap<>();
        Set<String> listedAssetIds = new HashSet<>();
        try {
            for (LegoWoodenToyCatalogItemImage image : woodenToyCatalogDao.findImages(itemId)) {
                if (LegoWoodenToyCatalogItemImage.SOURCE_LEGO_COM.equals(image.getImageSource())
                        && image.getSourceAssetId() != null) {
                    held.put(image.getSourceAssetId(), image);
                }
            }
        } catch (RuntimeException e) {
            log.warn("lego_wooden_toys.load.pictures_not_read entry=\"{}\"", entryLabel, e);
            work.rejected.add(entryLabel + ": its stored pictures could not be read: " + reason(e));
            return work;
        }

        for (Picture picture : listed) {
            String label = "%s %s (%s)".formatted(entryLabel, picture.fileName(), picture.sourceAssetId());
            if (!blank(picture.sourceAssetId())) {
                listedAssetIds.add(picture.sourceAssetId());
            }
            try {
                loadPicture(bucket, entry.uid(), itemId, picture, held, work);
            } catch (Rejected e) {
                work.rejected.add(label + ": " + e.getMessage());
            } catch (RuntimeException e) {
                if (packetTooBig(e)) {
                    // The driver sends the bytes as hex text, so the statement is twice the picture's size.
                    work.rejected.add(label + (": too large for the database: its statement is twice its %s bytes, "
                            + "more than the server's max_allowed_packet").formatted(picture.byteSize()));
                } else {
                    log.warn("lego_wooden_toys.load.picture_failed picture=\"{}\"", label, e);
                    work.rejected.add(label + ": " + reason(e));
                }
            }
        }

        if (Boolean.TRUE.equals(entry.picturesIncomplete())) {
            // The capture could not capture every picture LEGO lists, so a stored one it does not name is kept.
            return work;
        }
        for (LegoWoodenToyCatalogItemImage image : held.values()) {
            if (listedAssetIds.contains(image.getSourceAssetId())) {
                continue;
            }
            try {
                Boolean removed = transactions.execute(status -> woodenToyCatalogDao.deleteImage(
                        image.getLegoWoodenToyCatalogItemImageId(), LegoWoodenToyCatalogItemImage.SOURCE_LEGO_COM));
                if (Boolean.TRUE.equals(removed)) {
                    work.removed++;
                }
            } catch (RuntimeException e) {
                log.warn("lego_wooden_toys.load.picture_not_removed entry=\"{}\" assetId={}", entryLabel,
                        image.getSourceAssetId(), e);
                work.rejected.add("%s %s (%s): could not be removed: %s".formatted(entryLabel, image.getFileName(),
                        image.getSourceAssetId(), reason(e)));
            }
        }
        return work;
    }

    private void loadPicture(String bucket, String entryUid, int itemId, Picture picture,
                             Map<String, LegoWoodenToyCatalogItemImage> held, PictureWork work) {
        if (blank(picture.sourceAssetId())) {
            throw new Rejected("it has no picture id");
        }
        LegoWoodenToyCatalogItemImage stored = held.get(picture.sourceAssetId());
        if (picture.alreadyHeld() || blank(picture.objectKey())) {
            if (stored == null) {
                throw new Rejected("the capture lists it as already stored, but the entry does not hold it");
            }
            move(stored, picture.sortOrder(), work);
            // The capture names no object for a picture the database held. One left by an earlier load is
            // at the key the capture gives every picture.
            deleteObject(bucket, properties.pictureObjectKey(entryUid, picture.sourceAssetId(), picture.fileName()),
                    true, work);
            return;
        }
        String checksum = picture.sha256() == null ? "" : picture.sha256().toLowerCase(Locale.ROOT);
        if (!SHA_256.matcher(checksum).matches()) {
            throw new Rejected("the capture states no usable checksum for it");
        }
        if (stored != null && checksum.equals(stored.getSha256())) {
            move(stored, picture.sortOrder(), work);
            deleteObject(bucket, picture.objectKey(), true, work);
            return;
        }
        LegoWoodenToyCatalogItemImage replaced = stored;
        if (replaced == null) {
            // The same bytes under another picture id: LEGO stored the picture again, so its id is followed.
            Optional<LegoWoodenToyCatalogItemImage> sameBytes = woodenToyCatalogDao.findImage(itemId, checksum);
            if (sameBytes.isPresent()) {
                if (!LegoWoodenToyCatalogItemImage.SOURCE_LEGO_COM.equals(sameBytes.get().getImageSource())) {
                    throw new Rejected("the entry already holds these bytes as a custom picture");
                }
                replaced = sameBytes.get();
                held.remove(replaced.getSourceAssetId());
            }
        }

        byte[] bytes = readPicture(bucket, picture, checksum);
        LegoWoodenToyCatalogItemImage image = LegoWoodenToyCatalogItemImage.builder()
                .externalCatalogItemId(itemId)
                .sortOrder(picture.sortOrder())
                .imageSource(LegoWoodenToyCatalogItemImage.SOURCE_LEGO_COM)
                .image(bytes)
                .contentType(blank(picture.contentType()) ? BINARY : picture.contentType())
                .fileName(picture.fileName())
                .width(picture.width())
                .height(picture.height())
                .byteSize((long) bytes.length)
                .sha256(checksum)
                .sourceAssetId(picture.sourceAssetId())
                .sourceUrl(picture.sourceUrl())
                .build();
        LegoWoodenToyCatalogItemImage toReplace = replaced;
        Boolean removedOld = transactions.execute(status -> {
            boolean removed = toReplace != null && woodenToyCatalogDao.deleteImage(
                    toReplace.getLegoWoodenToyCatalogItemImageId(), LegoWoodenToyCatalogItemImage.SOURCE_LEGO_COM);
            woodenToyCatalogDao.insertImage(image);
            return removed;
        });
        work.added++;
        work.bytesAdded += bytes.length;
        if (Boolean.TRUE.equals(removedOld)) {
            work.removed++;
        }
        held.put(picture.sourceAssetId(), image);
        deleteObject(bucket, picture.objectKey(), false, work);
    }

    /**
     * Deletes the object of a picture that is in the database. Never a key outside the picture prefix. A failure is
     * logged and does not reject the picture: the next load finds the object and deletes it.
     *
     * @param checkFirst look whether the object exists, where it usually does not
     */
    private void deleteObject(String bucket, String key, boolean checkFirst, PictureWork work) {
        if (!properties.isDeleteLoadedPictureObjects() || blank(key)
                || !key.startsWith(properties.getObjectPrefix() + "/images/")) {
            return;
        }
        try {
            if (checkFirst && !s3Service.objectExists(bucket, key)) {
                return;
            }
            s3Service.deleteObject(bucket, key);
            work.objectsDeleted++;
        } catch (RuntimeException e) {
            log.warn("lego_wooden_toys.load.picture_object_not_deleted key={}", key, e);
        }
    }

    private void move(LegoWoodenToyCatalogItemImage stored, int sortOrder, PictureWork work) {
        if (Objects.equals(stored.getSortOrder(), sortOrder)) {
            return;
        }
        Boolean moved = transactions.execute(status -> woodenToyCatalogDao.updateImageSortOrder(
                stored.getLegoWoodenToyCatalogItemImageId(), LegoWoodenToyCatalogItemImage.SOURCE_LEGO_COM, sortOrder));
        if (Boolean.TRUE.equals(moved)) {
            work.moved++;
        }
    }

    /** The picture's bytes from the bucket, checked against what the capture states. */
    private byte[] readPicture(String bucket, Picture picture, String checksum) {
        String imagePrefix = properties.getObjectPrefix() + "/images/";
        if (!picture.objectKey().startsWith(imagePrefix)) {
            throw new Rejected("its object key is not under " + imagePrefix);
        }
        long limit = properties.getMaxPictureBytes();
        if (picture.byteSize() != null && picture.byteSize() > limit) {
            throw new Rejected("larger than the limit: %d bytes".formatted(picture.byteSize()));
        }
        byte[] bytes;
        try (InputStream stream = s3Service.getObject(bucket, picture.objectKey())) {
            bytes = stream.readNBytes((int) Math.min(limit + 1, Integer.MAX_VALUE - 8));
        } catch (S3ObjectNotFoundException e) {
            throw new Rejected("its object is not in the bucket: " + picture.objectKey());
        } catch (IOException e) {
            throw new Rejected("its object could not be read: " + reason(e));
        }
        if (bytes.length > limit) {
            throw new Rejected("larger than the limit of %d bytes".formatted(limit));
        }
        if (bytes.length == 0) {
            throw new Rejected("its object is empty");
        }
        if (picture.byteSize() != null && picture.byteSize() != bytes.length) {
            throw new Rejected("its object has %d bytes, the capture states %d"
                    .formatted(bytes.length, picture.byteSize()));
        }
        String actual = sha256(bytes);
        if (!actual.equals(checksum)) {
            throw new Rejected("its bytes do not match the checksum in the capture file");
        }
        for (String stock : properties.getStockPictureSha256()) {
            if (actual.equalsIgnoreCase(stock)) {
                throw new Rejected("it is LEGO's stock picture");
            }
        }
        return bytes;
    }

    /** Why the entry cannot be stored, or null. The limits are the column sizes. */
    private static String invalid(Entry entry) {
        if (blank(entry.uid())) {
            return "it has no id";
        }
        if (blank(entry.slug())) {
            return "it has no address";
        }
        if (blank(entry.productNumber())) {
            return "it has no Product Number";
        }
        if (blank(entry.englishTitle()) && blank(entry.originalTitle())) {
            return "it has no title";
        }
        String[][] limits = {
                {"id", entry.uid(), "100"},
                {"address", entry.slug(), "100"},
                {"page address", entry.url(), "300"},
                {"Product Number", entry.productNumber(), "30"},
                {"sortable Product Number", entry.productNumberSortable(), "30"},
                {"Alternate Number", entry.alternateNumberText(), "500"},
                {"Original Title", entry.originalTitle(), "250"},
                {"English Title", entry.englishTitle(), "250"},
                {"Launch Year", entry.launchYearText(), "50"},
                {"Exit Year", entry.exitYearText(), "50"},
                {"Average Size", entry.averageSizeText(), "100"},
                {"Series", entry.seriesText(), "100"},
                {"Notes (Danish)", entry.notesOriginal(), "16000"},
                {"Notes (English)", entry.notesEnglish(), "16000"},
        };
        for (String[] limit : limits) {
            int max = Integer.parseInt(limit[2]);
            if (limit[1] != null && limit[1].length() > max) {
                return "its %s has %d characters, more than %d".formatted(limit[0], limit[1].length(), max);
            }
        }
        return null;
    }

    private static Integer firstYear(String launchYearText) {
        if (launchYearText == null) {
            return null;
        }
        Matcher matcher = YEAR.matcher(launchYearText);
        return matcher.find() ? Integer.valueOf(matcher.group(1)) : null;
    }

    private static String label(Entry entry) {
        return blank(entry.slug()) ? "entry " + entry.uid() : entry.slug();
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    /** Equal, taking an empty text for no text. */
    private static boolean same(String a, String b) {
        return Objects.equals(blank(a) ? null : a, blank(b) ? null : b);
    }

    private static Instant instant(ZonedDateTime value) {
        return value == null ? null : millis(value.toInstant());
    }

    /** The database keeps milliseconds. */
    private static Instant millis(Instant value) {
        return value.truncatedTo(ChronoUnit.MILLIS);
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean packetTooBig(Throwable e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause.getClass().getSimpleName().equals("PacketTooBigException")) {
                return true;
            }
            if (cause.getCause() == cause) {
                break;
            }
        }
        return false;
    }

    static String reason(Throwable e) {
        String text = e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
        text = text.replaceAll("\\s+", " ");
        return text.length() <= MAX_REASON_LENGTH ? text : text.substring(0, MAX_REASON_LENGTH) + "...";
    }

    /** The entry or picture is not loaded, for a reason a person can act on. */
    private static class Rejected extends RuntimeException {
        Rejected(String message) {
            super(message);
        }
    }
}
