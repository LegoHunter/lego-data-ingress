package io.legohunter.ingress.source.lego.woodentoys.load;

import io.legohunter.data.dao.ExternalCatalogItemDao;
import io.legohunter.data.dao.LegoWoodenToyCatalogDao;
import io.legohunter.data.dto.ExternalCatalogItem;
import io.legohunter.data.dto.LegoWoodenToyCatalogEntryKey;
import io.legohunter.data.dto.LegoWoodenToyCatalogItem;
import io.legohunter.data.dto.LegoWoodenToyCatalogItemImage;
import io.legohunter.ingress.s3.api.S3Service;
import io.legohunter.ingress.s3.exception.S3ObjectNotFoundException;
import io.legohunter.ingress.source.lego.woodentoys.capture.WoodenToysCaptureFile.Entry;
import io.legohunter.ingress.source.lego.woodentoys.capture.WoodenToysCaptureFile.Picture;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** In-memory stand-ins for the catalog tables and the bucket, and builders for capture entries. */
final class LoadFakes {
    static final String BUCKET = "lego-uploads-sandbox";
    static final Instant UPDATED = Instant.parse("2024-10-11T04:44:45.547Z");

    private LoadFakes() {
    }

    static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static Entry entry(String uid, String slug, String productNumber, int version, Picture... pictures) {
        return new Entry(uid, slug, "https://www.lego.com/en-us/history/wooden-toys/" + slug, productNumber,
                "0" + productNumber, null, "Titel " + uid, "Title " + uid, "1957 og 1958", "N/A", null, null, null,
                null, version, UPDATED, List.of(pictures), null);
    }

    /** A picture whose object holds {@code content}, at the key the capture would give it. */
    static Picture picture(int sortOrder, String entryUid, String assetId, String fileName, String content) {
        byte[] bytes = bytes(content);
        return new Picture(sortOrder, assetId, fileName, "image/jpeg", 40, 30, (long) bytes.length, sha256(bytes),
                "https://www.lego.com/cdn/cs/history/assets/" + assetId + "/" + fileName,
                "lego/wooden-toys/images/" + entryUid + "/" + assetId + "-" + fileName, false);
    }

    static class FakeBucket implements S3Service {
        final Map<String, byte[]> objects = new HashMap<>();
        final List<String> reads = new ArrayList<>();
        final List<String> deletes = new ArrayList<>();
        boolean deleteFails;

        void put(Picture picture, String content) {
            objects.put(picture.objectKey(), bytes(content));
        }

        @Override
        public InputStream getObject(String bucket, String key) {
            reads.add(key);
            if (!BUCKET.equals(bucket) || !objects.containsKey(key)) {
                throw new S3ObjectNotFoundException(bucket, key, null);
            }
            return new ByteArrayInputStream(objects.get(key));
        }

        @Override
        public boolean objectExists(String bucket, String key) {
            return objects.containsKey(key);
        }

        @Override
        public void putObject(String bucket, String key, InputStream stream, long size, String contentType) {
            throw new UnsupportedOperationException("the load never writes to the bucket");
        }

        @Override
        public void copyObject(String sourceBucket, String sourceKey, String destBucket, String destKey) {
            throw new UnsupportedOperationException("the load never writes to the bucket");
        }

        @Override
        public void deleteObject(String bucket, String key) {
            if (deleteFails) {
                throw new IllegalStateException("the bucket refused the delete");
            }
            if (!key.startsWith("lego/wooden-toys/images/")) {
                throw new AssertionError("the load deleted outside the picture prefix: " + key);
            }
            objects.remove(key);
            deletes.add(key);
        }
    }

    static class FakeCatalogItems extends ExternalCatalogItemDao {
        final Map<Integer, ExternalCatalogItem> rows = new LinkedHashMap<>();
        int writes;
        private int nextId = 100;

        FakeCatalogItems() {
            super(null);
        }

        @Override
        public Optional<ExternalCatalogItem> findByExternalCatalogItemId(Integer id) {
            return Optional.ofNullable(rows.get(id)).map(FakeCatalogItems::copy);
        }

        @Override
        public Optional<ExternalCatalogItem> findByExternalServiceIdAndExternalItemKey(Integer serviceId, String key) {
            return rows.values().stream()
                    .filter(row -> row.getExternalServiceId().equals(serviceId) && key.equals(row.getExternalItemKey()))
                    .findFirst().map(FakeCatalogItems::copy);
        }

        @Override
        public Optional<ExternalCatalogItem> findByExternalServiceIdAndItemTypeCodeAndExternalItemKey(
                Integer serviceId, String itemTypeCode, String key) {
            return findByExternalServiceIdAndExternalItemKey(serviceId, key)
                    .filter(row -> itemTypeCode == null || itemTypeCode.equals(row.getItemTypeCode()));
        }

        @Override
        public Optional<ExternalCatalogItem> findByExternalServiceIdAndExternalUniqueKey(Integer serviceId, String uid) {
            return rows.values().stream()
                    .filter(row -> row.getExternalServiceId().equals(serviceId) && uid.equals(row.getExternalUniqueKey()))
                    .findFirst().map(FakeCatalogItems::copy);
        }

        @Override
        public ExternalCatalogItem insert(ExternalCatalogItem item) {
            if (findByExternalServiceIdAndExternalItemKey(item.getExternalServiceId(), item.getExternalItemKey())
                    .isPresent()) {
                throw new IllegalStateException("Duplicate entry for key 'uq_external_catalog_item'");
            }
            item.setExternalCatalogItemId(nextId++);
            rows.put(item.getExternalCatalogItemId(), copy(item));
            writes++;
            return item;
        }

        @Override
        public ExternalCatalogItem update(ExternalCatalogItem item) {
            rows.put(item.getExternalCatalogItemId(), copy(item));
            writes++;
            return item;
        }

        private static ExternalCatalogItem copy(ExternalCatalogItem item) {
            return ExternalCatalogItem.builder()
                    .externalCatalogItemId(item.getExternalCatalogItemId())
                    .externalServiceId(item.getExternalServiceId())
                    .externalItemKey(item.getExternalItemKey())
                    .externalUniqueKey(item.getExternalUniqueKey())
                    .itemName(item.getItemName())
                    .itemTypeCode(item.getItemTypeCode())
                    .itemUrl(item.getItemUrl())
                    .yearReleased(item.getYearReleased())
                    .build();
        }
    }

    static class FakeWoodenToys extends LegoWoodenToyCatalogDao {
        final FakeCatalogItems catalogItems;
        final Map<Integer, LegoWoodenToyCatalogItem> items = new LinkedHashMap<>();
        final Map<Long, LegoWoodenToyCatalogItemImage> images = new LinkedHashMap<>();
        int writes;
        private long nextImageId = 1;

        FakeWoodenToys(FakeCatalogItems catalogItems) {
            super(null);
            this.catalogItems = catalogItems;
        }

        @Override
        public LegoWoodenToyCatalogItem upsertItem(LegoWoodenToyCatalogItem item) {
            items.put(item.getExternalCatalogItemId(), copy(item));
            writes++;
            return item;
        }

        @Override
        public Optional<LegoWoodenToyCatalogItem> findItem(Integer id) {
            return Optional.ofNullable(items.get(id)).map(FakeWoodenToys::copy);
        }

        private static LegoWoodenToyCatalogItem copy(LegoWoodenToyCatalogItem item) {
            return LegoWoodenToyCatalogItem.builder()
                    .externalCatalogItemId(item.getExternalCatalogItemId())
                    .entrySource(item.getEntrySource())
                    .productNumber(item.getProductNumber())
                    .productNumberSortable(item.getProductNumberSortable())
                    .alternateNumberText(item.getAlternateNumberText())
                    .originalTitle(item.getOriginalTitle())
                    .englishTitle(item.getEnglishTitle())
                    .launchYearText(item.getLaunchYearText())
                    .exitYearText(item.getExitYearText())
                    .averageSizeText(item.getAverageSizeText())
                    .seriesText(item.getSeriesText())
                    .notesOriginal(item.getNotesOriginal())
                    .notesEnglish(item.getNotesEnglish())
                    .sourceVersion(item.getSourceVersion())
                    .sourceUpdatedAt(item.getSourceUpdatedAt())
                    .capturedAt(item.getCapturedAt())
                    .build();
        }

        @Override
        public List<LegoWoodenToyCatalogEntryKey> findEntryKeys(String entrySource) {
            return items.values().stream()
                    .filter(item -> entrySource.equals(item.getEntrySource()))
                    .map(item -> catalogItems.rows.get(item.getExternalCatalogItemId()))
                    .map(row -> new LegoWoodenToyCatalogEntryKey(row.getExternalCatalogItemId(),
                            row.getExternalItemKey(), row.getExternalUniqueKey()))
                    .sorted(Comparator.comparing(LegoWoodenToyCatalogEntryKey::getExternalItemKey))
                    .toList();
        }

        @Override
        public LegoWoodenToyCatalogItemImage insertImage(LegoWoodenToyCatalogItemImage image) {
            if (findImage(image.getExternalCatalogItemId(), image.getSha256()).isPresent()) {
                throw new IllegalStateException("Duplicate entry for key 'uq_lego_wooden_toy_catalog_item_image_sha256'");
            }
            image.setLegoWoodenToyCatalogItemImageId(nextImageId++);
            images.put(image.getLegoWoodenToyCatalogItemImageId(), image);
            writes++;
            return image;
        }

        @Override
        public List<LegoWoodenToyCatalogItemImage> findImages(Integer itemId) {
            return images.values().stream()
                    .filter(image -> image.getExternalCatalogItemId().equals(itemId))
                    .sorted(Comparator.comparing(LegoWoodenToyCatalogItemImage::getSortOrder))
                    .toList();
        }

        @Override
        public Optional<LegoWoodenToyCatalogItemImage> findImage(Integer itemId, String sha256) {
            return images.values().stream()
                    .filter(image -> image.getExternalCatalogItemId().equals(itemId) && sha256.equals(image.getSha256()))
                    .findFirst();
        }

        @Override
        public boolean updateImageSortOrder(Long imageId, String imageSource, int sortOrder) {
            LegoWoodenToyCatalogItemImage image = images.get(imageId);
            if (image == null || !imageSource.equals(image.getImageSource())) {
                return false;
            }
            image.setSortOrder(sortOrder);
            writes++;
            return true;
        }

        @Override
        public boolean deleteImage(Long imageId, String imageSource) {
            LegoWoodenToyCatalogItemImage image = images.get(imageId);
            if (image == null || !imageSource.equals(image.getImageSource())) {
                return false;
            }
            images.remove(imageId);
            writes++;
            return true;
        }
    }
}
