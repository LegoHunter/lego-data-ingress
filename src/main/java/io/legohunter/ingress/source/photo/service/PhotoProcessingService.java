package io.legohunter.ingress.source.photo.service;

import io.legohunter.imaging.exception.PhotoProcessingException;
import io.legohunter.imaging.metadata.MetadataFingerprintService;
import io.legohunter.imaging.metadata.impl.MetadataExtractorService;
import io.legohunter.imaging.metadata.model.ConditionEnum;
import io.legohunter.imaging.metadata.model.ImageMetadata;
import io.legohunter.ingress.common.logging.LoggingContext;
import io.legohunter.ingress.config.storage.S3BucketProperties;
import io.legohunter.ingress.s3.api.S3Service;
import io.legohunter.ingress.s3.exception.S3ObjectNotFoundException;
import io.legohunter.ingress.source.photo.metrics.PhotoMetricsService;
import io.legohunter.ingress.source.photo.model.PhotoUploadEvent;
import io.legohunter.ingress.util.exception.Unchecked;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import io.legohunter.data.dao.ExternalCatalogItemDao;
import io.legohunter.data.dao.ItemInventoryDao;
import io.legohunter.data.dao.ItemInventoryExternalCatalogItemDao;
import io.legohunter.data.dao.ItemInventoryPhotoDao;
import io.legohunter.data.dto.ExternalCatalogItem;
import io.legohunter.data.dto.ItemInventory;
import io.legohunter.data.dto.ItemInventoryExternalCatalogItem;
import io.legohunter.data.dto.ItemInventoryPhoto;
import org.slf4j.MDC;
import org.springframework.beans.BeanUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

import static io.legohunter.data.enums.PhotoStatus.PROCESSED;

@Slf4j
@Service
@RequiredArgsConstructor
public class PhotoProcessingService {

    private static final String PHOTO_UPLOAD_PREFIX = "photos/";
    private static final String REJECTED_PHOTO_PREFIX = "photos/rejected/";
    private static final String DUPLICATE_PHOTO_PREFIX = "photos/duplicate/";
    private static final int BRICKLINK_SERVICE_ID = 2;

    private final S3Service s3Service;
    private final io.legohunter.data.dao.PhotoUploadBatchDao photoUploadBatchDao;
    private final MetadataExtractorService metadataExtractorService;
    private final MetadataFingerprintService metadataFingerprintService;
    private final PhotoFingerprintService photoFingerprintService;
    private final PhotoMetricsService photoMetricsService;
    private final S3BucketProperties s3BucketProperties;
    private final PhotoIngestProperties photoIngestProperties;

    private final ItemInventoryDao itemInventoryDao;
    private final ItemInventoryPhotoDao itemInventoryPhotoDao;
    private final ExternalCatalogItemDao externalCatalogItemDao;
    private final ItemInventoryExternalCatalogItemDao itemInventoryExternalCatalogItemDao;
    private final TransactionOperations transactions;

    // =========================================================
    // EVENT INGESTION
    // =========================================================

    public void process(PhotoUploadEvent event) {

        execute(
                event.getObjectKey(),
                "event",
                true,
                () -> s3Service.getObject(
                        event.getBucket(),
                        event.getObjectKey()
                ),
                event
        );
    }

    // =========================================================
    // BATCH INGESTION
    // =========================================================

    public void process(MultipartFile file) {

        execute(
                file.getOriginalFilename(),
                "batch",
                false,
                Unchecked.wrap(file::getInputStream, e -> new PhotoProcessingException("Failed to open multipart file stream", e)),
                null
        );
    }

    // =========================================================
    // EXECUTION WRAPPER
    // =========================================================

    private void execute(
            String filename,
            String mode,
            boolean deleteSource,
            Supplier<InputStream> streamSupplier,
            PhotoUploadEvent event
    ) {

        LoggingContext.init();

        long startTime = System.currentTimeMillis();

        try {

            log.info(
                    "photo.process.start mode={} filename={}",
                    mode,
                    filename
            );

            try (InputStream is = streamSupplier.get()) {

                processInternal(
                        is,
                        filename,
                        deleteSource,
                        event,
                        mode
                );
            }

            photoMetricsService.incrementProcessed(mode);

            log.info(
                    "photo.process.success mode={} filename={}",
                    mode,
                    filename
            );

        } catch (S3ObjectNotFoundException e) {

            photoMetricsService.incrementSkipped(mode, "source_missing");

            log.warn(
                    "photo.process.source_missing mode={} filename={} bucket={} key={} reason=stale_object_event",
                    mode,
                    filename,
                    e.getBucket(),
                    e.getKey()
            );

        } catch (Exception e) {

            photoMetricsService.incrementFailed(mode);

            if (event != null && e instanceof RejectedPhotoUploadException) {
                boolean moved =
                        moveSourceObject(
                        event,
                        REJECTED_PHOTO_PREFIX,
                        "rejected"
                );

                recordBatchOutcome(event, io.legohunter.data.dto.PhotoUploadBatchFile.REJECTED, e.getMessage(), null, null);

                if (moved) {
                    log.warn(
                            "photo.process.rejected mode={} filename={} reason={}",
                            mode,
                            filename,
                            e.getMessage()
                    );
                    return;
                }
            }

            log.error(
                    "photo.process.failed mode={} filename={}",
                    mode,
                    filename,
                    e
            );

            throw new PhotoProcessingException(
                    "Photo processing failed for file [%s]"
                            .formatted(filename),
                    e
            );

        } finally {

            long duration = System.currentTimeMillis() - startTime;

            photoMetricsService.recordProcessingTime(
                    duration,
                    mode
            );

            log.info(
                    "photo.process.complete mode={} durationMs={}",
                    mode,
                    duration
            );

            LoggingContext.clear();
        }
    }

    // =========================================================
    // INTERNAL PIPELINE
    // =========================================================

    private void processInternal(
            InputStream originalStream,
            String originalFilename,
            boolean deleteSource,
            PhotoUploadEvent event,
            String mode
    ) throws Exception {

        MDC.put("filename", originalFilename);

        String normalizedFileName;

        try {
            normalizedFileName =
                    normalizeFileName(originalFilename);
        } catch (Exception e) {
            throw new RejectedPhotoUploadException(
                    "Photo source key [%s] does not contain a processable file name"
                            .formatted(originalFilename),
                    e
            );
        }

        MDC.put("normalizedFileName", normalizedFileName);

        // =========================================================
        // READ ORIGINAL
        // =========================================================

        byte[] originalBytes = originalStream.readAllBytes();

        log.info(
                "photo.read.complete sizeBytes={}",
                originalBytes.length
        );

        // =========================================================
        // EXTRACT METADATA
        // =========================================================

        ImageMetadata metadata;

        try {
            metadata =
                    metadataExtractorService.extractMetadata(originalBytes);
        } catch (Exception e) {
            throw new RejectedPhotoUploadException(
                    "Photo metadata could not be extracted from [%s]"
                            .formatted(originalFilename),
                    e
            );
        }


        String metadataHash =
                metadataFingerprintService.calculateHash(metadata);

        String uuid;

        try {
            uuid = metadata.requireUuid();
        } catch (Exception e) {
            throw new RejectedPhotoUploadException(
                    "Photo metadata is missing required uuid for [%s]"
                            .formatted(originalFilename),
                    e
            );
        }

        MDC.put("uuid", uuid);

        String bricklinkItemNumber;

        try {
            bricklinkItemNumber =
                    metadata.requireExternalItemNumber();
        } catch (Exception e) {
            throw new RejectedPhotoUploadException(
                    "Photo metadata is missing required external item number for [%s]"
                            .formatted(originalFilename),
                    e
            );
        }

        MDC.put("bricklink", bricklinkItemNumber);

        log.info(
                "photo.metadata.extracted uuid={} bricklink={} filename={}",
                uuid,
                bricklinkItemNumber,
                normalizedFileName
        );

        // =========================================================
        // CHECK THE FILE THAT WILL BE STORED
        // =========================================================

        // The photo is stored and published exactly as uploaded: no scaling, no re-encoding. So it must already
        // be a JPEG, and its size was decided by the export; an export without the agreed size cap is rejected
        // here rather than filling the photo store.
        if (!isJpeg(originalBytes)) {
            throw new RejectedPhotoUploadException(
                    "Photo [%s] is not a JPEG; export it as JPEG"
                            .formatted(originalFilename)
            );
        }

        long maxUploadBytes = photoIngestProperties.getMaxUploadBytes();
        if (maxUploadBytes > 0 && originalBytes.length > maxUploadBytes) {
            throw new RejectedPhotoUploadException(
                    "Photo [%s] is %s bytes, over the limit of %s bytes; export it with the size cap"
                            .formatted(originalFilename, originalBytes.length, maxUploadBytes)
            );
        }

        // =========================================================
        // MD5
        // =========================================================

        String md5;

        try {
            md5 =
                    photoFingerprintService.fingerprint(originalBytes);
        } catch (Exception e) {
            throw new RejectedPhotoUploadException(
                    "Photo hash could not be calculated for [%s]"
                            .formatted(originalFilename),
                    e
            );
        }

        MDC.put("md5", md5);
        MDC.put("metadataHash", metadataHash);

        log.info(
                "photo.hash.computed md5={} metadataHash={}",
                md5,
                metadataHash
        );

        Optional<ItemInventory> existingItemInventory =
                itemInventoryDao.findByUuid(uuid);

        // A photo is filed by its uuid keyword, and the item is always added to inventory first. An unknown uuid
        // is a tagging mistake: reject the photo instead of creating a bare inventory item for it.
        if (existingItemInventory.isEmpty()) {
            throw new RejectedPhotoUploadException(
                    "No inventory item has the uuid [%s] tagged on photo [%s]; add the item first or correct the uuid keyword"
                            .formatted(uuid, originalFilename)
            );
        }

        Optional<ItemInventoryPhoto> existingLogicalPhoto =
                existingItemInventory
                        .map(ItemInventory::getItemInventoryId)
                        .flatMap(itemInventoryId ->
                                itemInventoryPhotoDao.findByItemInventoryIdAndFileName(
                                        itemInventoryId,
                                        normalizedFileName
                                )
                        );

        Optional<ItemInventoryPhoto> existingMd5Owner =
                itemInventoryPhotoDao.findByMd5(md5);

        if (isDuplicateOfDifferentLogicalPhoto(
                existingMd5Owner,
                existingLogicalPhoto
        )) {

            log.info(
                    "photo.duplicate.detected md5={} filename={}",
                    md5,
                    normalizedFileName
            );

            photoMetricsService.incrementDuplicate(mode);

            if (event != null) {
                moveSourceObject(
                        event,
                        DUPLICATE_PHOTO_PREFIX,
                        "duplicate"
                );
                recordBatchOutcome(event, io.legohunter.data.dto.PhotoUploadBatchFile.DUPLICATE, null, null, md5);
            }

            return;
        }

        // =========================================================
        // FIND EXTERNAL ITEM
        // =========================================================

        ExternalCatalogItem externalCatalogItem =
                externalCatalogItemDao.findByExternalServiceIdAndExternalItemKey(
                                BRICKLINK_SERVICE_ID,
                                bricklinkItemNumber
                        )
                        .orElseThrow(() ->
                                new RejectedPhotoUploadException(
                                        "Bricklink item number [%s] extracted from photo [%s] was not found"
                                                .formatted(
                                                        bricklinkItemNumber,
                                                        originalFilename
                                                )
                                )
                        );

        boolean replaceExistingPhoto =
                existingLogicalPhoto.isPresent();

        boolean contentChanged =
                existingLogicalPhoto
                        .map(photo -> !md5.equals(photo.getMd5()))
                        .orElse(true);

        boolean metadataChanged =
                existingLogicalPhoto
                        .map(photo -> !metadataHash.equals(photo.getMetadataHash()))
                        .orElse(true);

        // =========================================================
        // BUILD DB STATE
        // =========================================================

        ItemInventory existingItem = existingItemInventory.orElseThrow();

        // An item is linked to one BrickLink item at most. A bl keyword naming another one contradicts
        // what the item is: reject the photo, as a tagging mistake, before anything is uploaded.
        rejectIfLinkedToAnotherBricklinkItem(
                existingItem.getExternalCatalogItems(), externalCatalogItem, bricklinkItemNumber, originalFilename);

        // The sealed and built-once rules across all of the item's photos. A conflict rejects this photo
        // before anything is uploaded; the rules are checked again under the item's row lock when it is written.
        PhotoKeywordRules.Outcome keywordOutcome =
                keywordOutcome(existingItem, existingLogicalPhoto, metadata, originalFilename);

        ItemInventory desiredItem =
                buildItemInventory(
                        existingItem,
                        metadata,
                        keywordOutcome
                );

        boolean primaryPhoto =
                effectivePrimaryPhoto(metadata, existingLogicalPhoto);

        String photoCaption =
                effectivePhotoCaption(metadata);

        if (replaceExistingPhoto
                && !contentChanged
                && !metadataChanged
                && hasNoEffectiveMetadataChanges(
                existingItem,
                desiredItem,
                existingLogicalPhoto.orElseThrow(),
                primaryPhoto,
                photoCaption
        )) {

            log.info(
                    "photo.duplicate.detected unchanged logical photo md5={} filename={}",
                    md5,
                    normalizedFileName
            );

            photoMetricsService.incrementDuplicate(mode);

            if (event != null) {
                moveSourceObject(
                        event,
                        DUPLICATE_PHOTO_PREFIX,
                        "duplicate"
                );
                recordBatchOutcome(event, io.legohunter.data.dto.PhotoUploadBatchFile.DUPLICATE, null, null, md5);
            }

            return;
        }

        // =========================================================
        // BUILD STORAGE KEY
        // =========================================================

        String destinationKey =
                buildKey(
                        bricklinkItemNumber,
                        uuid,
                        md5
                );

        // =========================================================
        // UPLOAD TO FINAL BUCKET WHEN CONTENT IS NEW
        // =========================================================

        String finalBucket =
                s3BucketProperties.finalPhotoBucket();

        boolean uploadFinalObject =
                !replaceExistingPhoto || contentChanged;

        try {

            if (uploadFinalObject) {

                s3Service.putObject(
                        finalBucket,
                        destinationKey,
                        new ByteArrayInputStream(originalBytes),
                        originalBytes.length,
                        "image/jpeg"
                );

                log.info(
                        "photo.upload.success bucket={} key={}",
                        finalBucket,
                        destinationKey
                );

            } else {

                log.info(
                        "photo.upload.skipped unchangedContent md5={} filename={}",
                        md5,
                        normalizedFileName
                );
            }

        } catch (Exception e) {

            log.error(
                    "photo.upload.failed md5={}",
                    md5,
                    e
            );

            throw e;
        }

        // =========================================================
        // INSERT OR UPDATE PROCESSED PHOTO ROW
        // =========================================================

        ItemInventory itemInventory;

        try {

          itemInventory = transactions.execute(transactionStatus -> {

            // One writer per item: lock its row, then judge this photo against the photos stored right now.
            // Two photos of one item can be processed at the same time by different consumers.
            itemInventoryDao.lockForUpdate(existingItem.getItemInventoryId());
            PhotoKeywordRules.Outcome lockedOutcome =
                    keywordOutcome(existingItem, existingLogicalPhoto, metadata, originalFilename);
            ItemInventory lockedItem =
                    buildItemInventory(
                            itemInventoryDao.findByItemInventoryId(existingItem.getItemInventoryId()).orElse(existingItem),
                            metadata,
                            lockedOutcome
                    );

            ItemInventory persistedItem = itemInventoryDao.upsert(lockedItem);
            // An item has exactly one primary catalog link, and a photo never changes which one it is.
            // An existing link stays as it is; a new one is primary only when the item has none yet.
            rejectIfLinkedToAnotherBricklinkItem(
                    itemInventoryExternalCatalogItemDao.findByItemInventoryId(persistedItem.getItemInventoryId()),
                    externalCatalogItem, bricklinkItemNumber, originalFilename);
            itemInventoryExternalCatalogItemDao.link(
                    persistedItem.getItemInventoryId(),
                    externalCatalogItem.getExternalCatalogItemId());

            log.info(
                    "photo.db.inventory.upsert uuid={} id={} newOrUsed={} sealed={} builtOnce={}",
                    uuid,
                    persistedItem.getItemInventoryId(),
                    persistedItem.getNewOrUsed(),
                    persistedItem.getSealed(),
                    persistedItem.getBuiltOnce()
            );

            if (replaceExistingPhoto) {

                updateExistingPhoto(
                        existingLogicalPhoto.orElseThrow(),
                        md5,
                        metadataHash,
                        normalizedFileName,
                        finalBucket,
                        destinationKey,
                        originalBytes.length,
                        primaryPhoto,
                        photoCaption,
                        contentChanged
                );

            } else {

                itemInventoryPhotoDao.insertPhoto(
                        persistedItem.getItemInventoryId(),
                        md5,
                        metadataHash,
                        normalizedFileName,
                        finalBucket,
                        destinationKey,
                        originalBytes.length,
                        primaryPhoto,
                        photoCaption,
                        PROCESSED
                );

                log.info(
                        "photo.db.photo.inserted md5={} itemInventoryId={} filename={}",
                        md5,
                        persistedItem.getItemInventoryId(),
                        normalizedFileName
                );
            }

            // What this photo itself said, so later photos of the item can be judged against it.
            itemInventoryPhotoDao.updateKeywordsByMd5(
                    md5,
                    metadata.sealedOptional().orElse(null),
                    metadata.builtOnceOptional().orElse(null),
                    metadata.keywords()
            );

            recordAcceptedOutcome(event, md5);

            return persistedItem;
          });

        } catch (Exception e) {

            // =====================================================
            // CLEANUP S3 OBJECT IF DB WRITE FAILS
            // =====================================================

            if (uploadFinalObject) {

                try {

                    s3Service.deleteObject(
                            finalBucket,
                            destinationKey
                    );

                    log.warn(
                            "photo.upload.rollback.deleted bucket={} key={}",
                            finalBucket,
                            destinationKey
                    );

                } catch (Exception cleanupException) {

                    log.error(
                            "photo.upload.rollback.failed key={}",
                            destinationKey,
                            cleanupException
                    );
                }
            }

            throw e;
        }

        // =========================================================
        // PRIMARY PHOTO
        // =========================================================

        if (primaryPhoto) {

            itemInventoryPhotoDao.setPrimaryPhoto(
                    itemInventory.getItemInventoryId(),
                    md5
            );

            log.info(
                    "photo.primary.set itemInventoryId={} md5={}",
                    itemInventory.getItemInventoryId(),
                    md5
            );
        }

        // =========================================================
        // DELETE REPLACED FINAL OBJECT AFTER DB UPDATE
        // =========================================================

        if (replaceExistingPhoto && contentChanged) {

            ItemInventoryPhoto replacedPhoto =
                    existingLogicalPhoto.orElseThrow();

            try {

                s3Service.deleteObject(
                        replacedPhoto.getS3Bucket(),
                        replacedPhoto.getS3Key()
                );

                log.info(
                        "photo.replaced.source.deleted bucket={} key={}",
                        replacedPhoto.getS3Bucket(),
                        replacedPhoto.getS3Key()
                );

            } catch (Exception e) {

                log.warn(
                        "photo.replaced.source.delete.failed bucket={} key={}",
                        replacedPhoto.getS3Bucket(),
                        replacedPhoto.getS3Key(),
                        e
                );
            }
        }

        // =========================================================
        // DELETE SOURCE OBJECT
        // =========================================================

        if (deleteSource && event != null) {

            try {

                s3Service.deleteObject(
                        event.getBucket(),
                        event.getObjectKey()
                );
                deleteSourceFolderMarkers(event.getBucket(), event.getObjectKey());

                log.info(
                        "photo.source.deleted bucket={} key={}",
                        event.getBucket(),
                        event.getObjectKey()
                );

            } catch (Exception e) {

                log.warn(
                        "photo.source.delete.failed bucket={} key={}",
                        event.getBucket(),
                        event.getObjectKey(),
                        e
                );
            }
        }
    }

    // =========================================================
    // HELPERS
    // =========================================================

    /**
     * The item as it should be after this photo: a copy of the stored item, changed only where the photo says
     * so. Everything else (box number, completeness, costs, state, sale intent, the description typed at intake)
     * stays as it is. A photo's caption belongs to the photo, not to the item's description.
     */
    private ItemInventory buildItemInventory(
            ItemInventory existingItem,
            ImageMetadata metadata,
            PhotoKeywordRules.Outcome keywordOutcome
    ) {

        ItemInventory itemInventory = new ItemInventory();
        BeanUtils.copyProperties(existingItem, itemInventory);

        itemInventory.setActive(true);

        if (keywordOutcome.sealed() != null) {
            itemInventory.setSealed(keywordOutcome.sealed());
        }
        if (keywordOutcome.builtOnce() != null) {
            itemInventory.setBuiltOnce(keywordOutcome.builtOnce());
        }
        if (keywordOutcome.newOrUsed() != null) {
            itemInventory.setNewOrUsed(keywordOutcome.newOrUsed());
        }

        metadata.itemConditionOptional()
                .map(this::conditionId)
                .ifPresent(itemInventory::setItemConditionId);

        metadata.boxConditionOptional()
                .map(this::conditionId)
                .ifPresent(itemInventory::setBoxConditionId);

        metadata.instructionsConditionOptional()
                .map(this::conditionId)
                .ifPresent(itemInventory::setInstructionsConditionId);

        return itemInventory;
    }

    /**
     * Applies the sealed and built-once rules to this photo against the item's other stored photos. A re-uploaded
     * photo is not judged against its own earlier values. Throws a rejection when the photo conflicts.
     */
    /**
     * Rejects a photo whose bl keyword names a BrickLink item other than the one the item is already
     * linked to, as its primary or as a secondary link. Links to other catalogs are not looked at: an
     * item identified by another catalog may carry one BrickLink item beside it.
     */
    private static void rejectIfLinkedToAnotherBricklinkItem(
            java.util.Collection<ItemInventoryExternalCatalogItem> links,
            ExternalCatalogItem keywordItem,
            String bricklinkItemNumber,
            String originalFilename
    ) {
        if (links == null) {
            return;
        }
        links.stream()
                .map(ItemInventoryExternalCatalogItem::getExternalCatalogItem)
                .filter(Objects::nonNull)
                .filter(linked -> Objects.equals(linked.getExternalServiceId(), BRICKLINK_SERVICE_ID))
                .filter(linked -> !Objects.equals(linked.getExternalCatalogItemId(), keywordItem.getExternalCatalogItemId()))
                .findFirst()
                .ifPresent(linked -> {
                    throw new RejectedPhotoUploadException(
                            "Bricklink item number [%s] on photo [%s] is not the item's BrickLink item [%s]; correct the bl keyword, or change the item's catalog link first"
                                    .formatted(bricklinkItemNumber, originalFilename, linked.getExternalItemKey())
                    );
                });
    }

    private PhotoKeywordRules.Outcome keywordOutcome(
            ItemInventory existingItem,
            Optional<ItemInventoryPhoto> existingLogicalPhoto,
            ImageMetadata metadata,
            String originalFilename
    ) {

        Integer thisPhotoId =
                existingLogicalPhoto.map(ItemInventoryPhoto::getItemInventoryPhotoId).orElse(null);

        List<PhotoKeywordRules.OtherPhoto> otherPhotos =
                Optional.ofNullable(itemInventoryPhotoDao.findByItemInventoryId(existingItem.getItemInventoryId()))
                        .orElse(java.util.Set.of())
                        .stream()
                        .filter(photo -> !Objects.equals(photo.getItemInventoryPhotoId(), thisPhotoId))
                        .sorted(java.util.Comparator.comparing(
                                ItemInventoryPhoto::getFileName,
                                java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder())))
                        .map(photo -> new PhotoKeywordRules.OtherPhoto(
                                photo.getFileName(),
                                photo.getSealedKeyword(),
                                photo.getBuiltOnceKeyword()))
                        .toList();

        PhotoKeywordRules.Outcome outcome =
                PhotoKeywordRules.evaluate(
                        metadata.sealedOptional().orElse(null),
                        metadata.builtOnceOptional().orElse(null),
                        otherPhotos
                );

        if (outcome.rejected()) {
            throw new RejectedPhotoUploadException(
                    "Photo [%s] conflicts with the item's other photos: %s"
                            .formatted(originalFilename, outcome.rejection())
            );
        }

        return outcome;
    }

    private String buildKey(
            String bricklinkItemNumber,
            String uuid,
            String md5
    ) {

        return "%s/%s/%s.jpg".formatted(
                bricklinkItemNumber,
                uuid,
                md5
        );
    }

    private boolean isDuplicateOfDifferentLogicalPhoto(
            Optional<ItemInventoryPhoto> existingMd5Owner,
            Optional<ItemInventoryPhoto> existingLogicalPhoto
    ) {

        if (existingMd5Owner.isEmpty()) {
            return false;
        }

        if (existingLogicalPhoto.isEmpty()) {
            return true;
        }

        Integer md5OwnerId =
                existingMd5Owner.get().getItemInventoryPhotoId();

        Integer logicalPhotoId =
                existingLogicalPhoto.get().getItemInventoryPhotoId();

        return !md5OwnerId.equals(logicalPhotoId);
    }

    private void updateExistingPhoto(
            ItemInventoryPhoto existingPhoto,
            String md5,
            String metadataHash,
            String normalizedFileName,
            String finalBucket,
            String destinationKey,
            long fileSize,
            boolean primaryPhoto,
            String caption,
            boolean contentChanged
    ) {

        int updated;

        if (contentChanged) {

            updated =
                    itemInventoryPhotoDao.replaceStoredObject(
                            existingPhoto.getItemInventoryPhotoId(),
                            normalizedFileName,
                            md5,
                            metadataHash,
                            finalBucket,
                            destinationKey,
                            fileSize,
                            primaryPhoto,
                            caption,
                            PROCESSED
                    );

        } else {

            updated =
                    itemInventoryPhotoDao.updateMetadata(
                            existingPhoto.getItemInventoryPhotoId(),
                            normalizedFileName,
                            metadataHash,
                            primaryPhoto,
                            caption,
                            PROCESSED
                    );
        }

        if (updated == 0) {
            throw new IllegalStateException(
                    "Failed to update item inventory photo [%s]"
                            .formatted(existingPhoto.getItemInventoryPhotoId())
            );
        }

        log.info(
                "photo.db.photo.updated id={} md5={} contentChanged={}",
                existingPhoto.getItemInventoryPhotoId(),
                md5,
                contentChanged
        );
    }

    private String normalizeFileName(String filename) {
        if (filename == null || filename.isBlank()) {
            throw new IllegalArgumentException("Photo filename is missing");
        }

        String normalizedPath =
                filename.replace('\\', '/').trim();

        int lastSlash =
                normalizedPath.lastIndexOf('/');

        String normalizedFileName =
                lastSlash >= 0
                        ? normalizedPath.substring(lastSlash + 1)
                        : normalizedPath;

        if (normalizedFileName.isBlank()) {
            throw new IllegalArgumentException(
                    "Photo filename [%s] does not contain a file name"
                            .formatted(filename)
            );
        }

        return normalizedFileName;
    }

    /** Records an accepted photo's outcome for its upload batch. Never fails the ingest. */
    private void recordAcceptedOutcome(PhotoUploadEvent event, String md5) {
        Integer photoId = itemInventoryPhotoDao.findByMd5(md5)
                .map(io.legohunter.data.dto.ItemInventoryPhoto::getItemInventoryPhotoId)
                .orElse(null);
        recordBatchOutcome(event, io.legohunter.data.dto.PhotoUploadBatchFile.ACCEPTED, null, photoId, md5);
    }

    /** Records a file's outcome when the upload came from a publisher batch (photos/<batchId>/<name>). */
    private void recordBatchOutcome(PhotoUploadEvent event, String state, String reason, Integer photoId, String md5) {
        if (event == null) {
            return;
        }
        try {
            io.legohunter.ingress.photoupload.PhotoUploadBatchKey.parse(event.getObjectKey()).ifPresent(key ->
                    photoUploadBatchDao.recordOutcome(key.batchId(), key.fileName(), state, reason, photoId, md5));
        } catch (RuntimeException ex) {
            log.warn("photo.batch.outcome.failed state={} reason={}", state, ex.getClass().getSimpleName());
        }
    }

    private boolean moveSourceObject(
            PhotoUploadEvent event,
            String destinationPrefix,
            String reason
    ) {

        String bucket =
                event.getBucket();

        String sourceKey =
                event.getObjectKey();

        if (!isMovablePhotoUploadKey(sourceKey)) {
            log.info(
                    "photo.source.move.skipped reason={} bucket={} key={}",
                    reason,
                    bucket,
                    sourceKey
            );
            return false;
        }

        String destinationKey =
                destinationPrefix + sourceKey.substring(PHOTO_UPLOAD_PREFIX.length());

        try {

            s3Service.copyObject(
                    bucket,
                    sourceKey,
                    bucket,
                    destinationKey
            );

            s3Service.deleteObject(
                    bucket,
                    sourceKey
            );
            deleteSourceFolderMarkers(bucket, sourceKey);

            log.info(
                    "photo.source.moved reason={} bucket={} sourceKey={} destinationKey={}",
                    reason,
                    bucket,
                    sourceKey,
                    destinationKey
            );
            return true;

        } catch (Exception e) {

            log.warn(
                    "photo.source.move.failed reason={} bucket={} sourceKey={} destinationKey={}",
                    reason,
                    bucket,
                    sourceKey,
                    destinationKey,
                    e
            );
            return false;
        }
    }

    private void deleteSourceFolderMarkers(String bucket, String sourceKey) {
        for (String folderMarkerKey : folderMarkerKeys(sourceKey)) {
            try {
                s3Service.deleteObject(bucket, folderMarkerKey);

                log.info(
                        "photo.source.folder_marker.deleted bucket={} key={}",
                        bucket,
                        folderMarkerKey
                );
            } catch (Exception e) {
                log.debug(
                        "photo.source.folder_marker.delete.skipped bucket={} key={}",
                        bucket,
                        folderMarkerKey,
                        e
                );
            }
        }
    }

    private List<String> folderMarkerKeys(String sourceKey) {
        List<String> folderMarkerKeys = new ArrayList<>();

        if (sourceKey == null || sourceKey.isBlank()) {
            return folderMarkerKeys;
        }

        String normalizedKey =
                sourceKey.replace('\\', '/');

        int slashIndex =
                normalizedKey.lastIndexOf('/');

        while (slashIndex > PHOTO_UPLOAD_PREFIX.length() - 1) {
            String folderMarkerKey =
                    normalizedKey.substring(0, slashIndex + 1);

            if (!PHOTO_UPLOAD_PREFIX.equals(folderMarkerKey)) {
                folderMarkerKeys.add(folderMarkerKey);
            }

            slashIndex =
                    normalizedKey.lastIndexOf('/', slashIndex - 1);
        }

        return folderMarkerKeys;
    }

    private boolean isMovablePhotoUploadKey(String key) {
        return key != null
                && key.startsWith(PHOTO_UPLOAD_PREFIX)
                && !key.startsWith(REJECTED_PHOTO_PREFIX)
                && !key.startsWith(DUPLICATE_PHOTO_PREFIX);
    }

    private Integer conditionId(ConditionEnum condition) {
        if (condition == null) {
            return null;
        }

        return condition.conditionId();
    }

    /**
     * Unlike the caption, a replacement without a {@code primary} keyword keeps the photo's cover status: the cover
     * stays until another photo claims it with {@code primary}, or this one is uploaded with {@code primary:false}
     * (owner decision, HOMELAB-131). Re-exporting the cover without its keyword never leaves an album without one.
     */
    private boolean effectivePrimaryPhoto(
            ImageMetadata metadata,
            Optional<ItemInventoryPhoto> existingLogicalPhoto
    ) {

        if (metadata.hasPrimary()) {
            return metadata.isPrimary();
        }

        return existingLogicalPhoto
                .map(ItemInventoryPhoto::getPrimary)
                .map(Boolean::booleanValue)
                .orElse(false);
    }

    /**
     * The caption in the uploaded file is the photo's caption, also when it has none (HOMELAB-82). Lightroom writes
     * nothing for an empty caption, so "no caption in the file" is the only way the owner can remove one: a
     * replacement without a caption clears the stored caption. It then leaves the Flickr photo description, the
     * album description and the lot's Extended Description, and the lot Description loses its "See Extended
     * Description" sentence when no caption is left.
     */
    private String effectivePhotoCaption(ImageMetadata metadata) {
        return metadata.hasCaption() ? metadata.caption() : null;
    }

    private boolean hasNoEffectiveMetadataChanges(
            ItemInventory existingItemInventory,
            ItemInventory itemInventory,
            ItemInventoryPhoto existingPhoto,
            boolean primaryPhoto,
            String photoCaption
    ) {

        return Objects.equals(existingItemInventory.getNewOrUsed(), itemInventory.getNewOrUsed())
                && Objects.equals(existingItemInventory.getSealed(), itemInventory.getSealed())
                && Objects.equals(existingItemInventory.getBuiltOnce(), itemInventory.getBuiltOnce())
                && Objects.equals(existingItemInventory.getItemConditionId(), itemInventory.getItemConditionId())
                && Objects.equals(existingItemInventory.getBoxConditionId(), itemInventory.getBoxConditionId())
                && Objects.equals(existingItemInventory.getInstructionsConditionId(), itemInventory.getInstructionsConditionId())
                && Objects.equals(existingPhoto.getPrimary(), primaryPhoto)
                && Objects.equals(existingPhoto.getCaption(), photoCaption);
    }


    /** A JPEG file starts with the bytes FF D8 FF. */
    private static boolean isJpeg(byte[] bytes) {
        return bytes.length >= 3
                && (bytes[0] & 0xFF) == 0xFF
                && (bytes[1] & 0xFF) == 0xD8
                && (bytes[2] & 0xFF) == 0xFF;
    }

    private static class RejectedPhotoUploadException extends RuntimeException {

        private RejectedPhotoUploadException(String message) {
            super(message);
        }

        private RejectedPhotoUploadException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
