package io.legohunter.ingress.source.photo.service;

import io.legohunter.imaging.exception.PhotoProcessingException;
import io.legohunter.imaging.metadata.MetadataFingerprintService;
import io.legohunter.imaging.metadata.impl.MetadataExtractorService;
import io.legohunter.imaging.metadata.model.ConditionEnum;
import io.legohunter.imaging.metadata.model.ImageMetadata;
import io.legohunter.ingress.config.storage.S3BucketProperties;
import io.legohunter.ingress.s3.api.S3Service;
import io.legohunter.ingress.source.photo.metrics.PhotoMetricsService;
import io.legohunter.ingress.source.photo.model.PhotoUploadEvent;
import io.legohunter.data.dao.ExternalCatalogItemDao;
import io.legohunter.data.dao.ItemInventoryDao;
import io.legohunter.data.dao.ItemInventoryExternalCatalogItemDao;
import io.legohunter.data.dao.ItemInventoryPhotoDao;
import io.legohunter.data.dto.ExternalCatalogItem;
import io.legohunter.data.dto.ItemInventory;
import io.legohunter.data.dto.ItemInventoryPhoto;
import io.legohunter.data.enums.PhotoStatus;
import io.legohunter.ingress.s3.exception.S3ObjectNotFoundException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.Optional;

import static io.legohunter.data.enums.PhotoStatus.PROCESSED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PhotoProcessingServiceTest {
    private static final int BRICKLINK_SERVICE_ID = 2;

    @Mock
    private S3Service s3Service;

    @Mock
    private MetadataExtractorService metadataExtractorService;

    @Mock
    private MetadataFingerprintService metadataFingerprintService;

    @Mock
    private PhotoFingerprintService photoFingerprintService;

    @Mock
    private PhotoMetricsService photoMetricsService;

    @Mock
    private S3BucketProperties s3BucketProperties;

    @org.mockito.Spy
    private PhotoIngestProperties photoIngestProperties = new PhotoIngestProperties();

    @Mock
    private ItemInventoryDao itemInventoryDao;

    @Mock
    private ItemInventoryPhotoDao itemInventoryPhotoDao;

    @Mock
    private ExternalCatalogItemDao externalCatalogItemDao;

    @Mock
    private ItemInventoryExternalCatalogItemDao itemInventoryExternalCatalogItemDao;

    @org.mockito.Spy
    private org.springframework.transaction.support.TransactionOperations transactions =
            org.springframework.transaction.support.TransactionOperations.withoutTransaction();

    @Mock io.legohunter.data.dao.PhotoUploadBatchDao photoUploadBatchDao;

    @InjectMocks
    private PhotoProcessingService service;

    private byte[] originalBytes;

    @BeforeEach
    void setUp() {
        originalBytes = jpeg("original-image");
        lenient().when(s3BucketProperties.finalPhotoBucket()).thenReturn("lego-photos-sandbox");
        lenient().when(metadataFingerprintService.calculateHash(any())).thenReturn("metadata-hash");
        lenient().doAnswer(invocation -> invocation.getArgument(0))
                .when(itemInventoryDao)
                .upsert(any(ItemInventory.class));
    }

    @Test
    void process_event_shouldProcessPhotoSuccessfully() {
        PhotoUploadEvent event = new PhotoUploadEvent("lego-uploads-sandbox", "photos/test.jpg");
        ImageMetadata metadata = metadata(
                "uuid-1",
                "3001",
                true,
                true,
                false,
                "Front view"
        );
        ExternalCatalogItem externalCatalogItem = externalCatalogItem(123);

        when(s3Service.getObject("lego-uploads-sandbox", "photos/test.jpg"))
                .thenReturn(new ByteArrayInputStream(originalBytes));
        when(metadataExtractorService.extractMetadata(originalBytes))
                .thenReturn(metadata);
        when(photoFingerprintService.fingerprint(originalBytes))
                .thenReturn("md5-1");
        when(itemInventoryDao.findByUuid("uuid-1"))
                .thenReturn(Optional.of(itemInventory(999, "uuid-1")));
        when(itemInventoryPhotoDao.findByMd5("md5-1"))
                .thenReturn(Optional.empty());
        when(externalCatalogItemDao.findByExternalServiceIdAndExternalItemKey(BRICKLINK_SERVICE_ID, "3001"))
                .thenReturn(Optional.of(externalCatalogItem));
        setGeneratedItemInventoryId(999);

        service.process(event);

        ArgumentCaptor<ItemInventory> inventoryCaptor = ArgumentCaptor.forClass(ItemInventory.class);
        verify(itemInventoryDao).upsert(inventoryCaptor.capture());

        assertThat(inventoryCaptor.getValue())
                .extracting(
                        ItemInventory::getUuid,
                        ItemInventory::getDescription,
                        ItemInventory::getSealed,
                        ItemInventory::getBuiltOnce,
                        ItemInventory::getActive,
                        ItemInventory::getBoxConditionId,
                        ItemInventory::getInstructionsConditionId,
                        ItemInventory::getItemConditionId
                )
                .containsExactly("uuid-1", null, true, false, true, 1, 2, 4);
        // Sealed on the photo: the item is New (HOMELAB-96).
        assertThat(inventoryCaptor.getValue().getNewOrUsed()).isEqualTo("N");

        verify(s3Service).putObject(
                eq("lego-photos-sandbox"),
                eq("3001/uuid-1/md5-1.jpg"),
                any(InputStream.class),
                eq((long) originalBytes.length),
                eq("image/jpeg")
        );
        verify(itemInventoryPhotoDao).insertPhoto(
                999,
                "md5-1",
                "metadata-hash",
                "test.jpg",
                "lego-photos-sandbox",
                "3001/uuid-1/md5-1.jpg",
                originalBytes.length,
                true,
                "Front view",
                PROCESSED
        );
        verify(itemInventoryPhotoDao).setPrimaryPhoto(999, "md5-1");
        verify(s3Service).deleteObject("lego-uploads-sandbox", "photos/test.jpg");
        verify(photoMetricsService).incrementProcessed("event");
    }

    @Test
    void process_event_shouldAcknowledgeStaleObjectEventsWhenSourceObjectIsMissing() {
        PhotoUploadEvent event = new PhotoUploadEvent("lego-uploads-sandbox", "photos/missing.jpg");

        when(s3Service.getObject("lego-uploads-sandbox", "photos/missing.jpg"))
                .thenThrow(new S3ObjectNotFoundException("lego-uploads-sandbox", "photos/missing.jpg", null));

        service.process(event);

        verify(photoMetricsService, never()).incrementProcessed(anyString());
        verify(photoMetricsService, never()).incrementFailed(anyString());
        verify(photoMetricsService, never()).incrementDuplicate(anyString());
        verify(photoMetricsService).incrementSkipped("event", "source_missing");
        verify(s3Service, never()).copyObject(anyString(), anyString(), anyString(), anyString());
        verify(s3Service, never()).deleteObject(anyString(), anyString());
        verify(itemInventoryDao, never()).upsert(any());
        verify(itemInventoryPhotoDao, never()).insertPhoto(
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                anyLong(),
                anyBoolean(),
                any(),
                any(PhotoStatus.class)
        );
    }

    @Test
    void process_batch_shouldNotDeleteSourceObject() {
        MockMultipartFile file = new MockMultipartFile(
                "file",
                "C:\\lightroom\\exports\\photo.jpg",
                "image/jpeg",
                originalBytes
        );

        when(metadataExtractorService.extractMetadata(originalBytes))
                .thenReturn(metadata("uuid-2", "3002", null, null, null, null));
        when(photoFingerprintService.fingerprint(originalBytes))
                .thenReturn("md5-2");
        when(itemInventoryDao.findByUuid("uuid-2"))
                .thenReturn(Optional.of(itemInventory(999, "uuid-2")));
        when(itemInventoryPhotoDao.findByMd5("md5-2"))
                .thenReturn(Optional.empty());
        when(externalCatalogItemDao.findByExternalServiceIdAndExternalItemKey(BRICKLINK_SERVICE_ID, "3002"))
                .thenReturn(Optional.of(externalCatalogItem(100)));
        setGeneratedItemInventoryId(200);

        service.process(file);

        verify(s3Service, never()).deleteObject(anyString(), anyString());
        verify(itemInventoryPhotoDao).insertPhoto(
                200,
                "md5-2",
                "metadata-hash",
                "photo.jpg",
                "lego-photos-sandbox",
                "3002/uuid-2/md5-2.jpg",
                originalBytes.length,
                false,
                null,
                PROCESSED
        );
        verify(photoMetricsService).incrementProcessed("batch");
    }

    @Test
    void process_replacesExistingPhotoWhenNormalizedFilenameMatchesAndMd5Changes() {
        PhotoUploadEvent event = new PhotoUploadEvent("lego-uploads-sandbox", "photos/nested/test.jpg");
        ItemInventory existingInventory = itemInventory(999, "uuid-1");
        ItemInventoryPhoto existingPhoto = photo(
                10,
                999,
                "old-md5",
                "test.jpg",
                "lego-photos-sandbox",
                "3001/uuid-1/old-md5.jpg"
        );

        when(s3Service.getObject("lego-uploads-sandbox", "photos/nested/test.jpg"))
                .thenReturn(new ByteArrayInputStream(originalBytes));
        when(metadataExtractorService.extractMetadata(originalBytes))
                .thenReturn(metadata("uuid-1", "3001", true, false, true, "Updated caption"));
        when(photoFingerprintService.fingerprint(originalBytes))
                .thenReturn("new-md5");
        when(itemInventoryDao.findByUuid("uuid-1"))
                .thenReturn(Optional.of(existingInventory));
        when(itemInventoryPhotoDao.findByItemInventoryIdAndFileName(999, "test.jpg"))
                .thenReturn(Optional.of(existingPhoto));
        when(itemInventoryPhotoDao.findByMd5("new-md5"))
                .thenReturn(Optional.empty());
        when(externalCatalogItemDao.findByExternalServiceIdAndExternalItemKey(BRICKLINK_SERVICE_ID, "3001"))
                .thenReturn(Optional.of(externalCatalogItem(123)));
        when(itemInventoryPhotoDao.replaceStoredObject(
                10,
                "test.jpg",
                "new-md5",
                "metadata-hash",
                "lego-photos-sandbox",
                "3001/uuid-1/new-md5.jpg",
                originalBytes.length,
                true,
                "Updated caption",
                PROCESSED
        )).thenReturn(1);

        service.process(event);

        ArgumentCaptor<ItemInventory> inventoryCaptor = ArgumentCaptor.forClass(ItemInventory.class);
        verify(itemInventoryDao).upsert(inventoryCaptor.capture());

        assertThat(inventoryCaptor.getValue())
                .extracting(
                        ItemInventory::getItemInventoryId,
                        ItemInventory::getUuid,
                        ItemInventory::getDescription,
                        ItemInventory::getSealed,
                        ItemInventory::getBuiltOnce
                )
                .containsExactly(999, "uuid-1", null, false, true);
        // bo:true and not sealed: the item is Used (HOMELAB-96).
        assertThat(inventoryCaptor.getValue().getNewOrUsed()).isEqualTo("U");

        verify(s3Service).putObject(
                eq("lego-photos-sandbox"),
                eq("3001/uuid-1/new-md5.jpg"),
                any(InputStream.class),
                eq((long) originalBytes.length),
                eq("image/jpeg")
        );
        verify(itemInventoryPhotoDao).replaceStoredObject(
                10,
                "test.jpg",
                "new-md5",
                "metadata-hash",
                "lego-photos-sandbox",
                "3001/uuid-1/new-md5.jpg",
                originalBytes.length,
                true,
                "Updated caption",
                PROCESSED
        );
        verify(itemInventoryPhotoDao).setPrimaryPhoto(999, "new-md5");
        verify(s3Service).deleteObject("lego-photos-sandbox", "3001/uuid-1/old-md5.jpg");
        verify(s3Service).deleteObject("lego-uploads-sandbox", "photos/nested/test.jpg");
        verify(itemInventoryPhotoDao, never()).insertPhoto(
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                anyLong(),
                anyBoolean(),
                any(),
                any(PhotoStatus.class)
        );
    }

    /**
     * HOMELAB-82: Lightroom writes nothing for an empty caption, so a replacement without a caption is how the owner
     * removes one. Before, the stored caption was kept and the upload was skipped as an unchanged duplicate.
     */
    @Test
    void process_replacementWithoutACaptionClearsTheStoredCaption() {
        PhotoUploadEvent event = new PhotoUploadEvent("lego-uploads-sandbox", "photos/test.jpg");
        ItemInventory existingInventory = itemInventory(999, "uuid-1");
        ItemInventoryPhoto existingPhoto = photo(
                10,
                999,
                "same-md5",
                "test.jpg",
                "lego-photos-sandbox",
                "3001/uuid-1/same-md5.jpg"
        );
        existingPhoto.setCaption("Small mark on one side panel.");

        when(s3Service.getObject("lego-uploads-sandbox", "photos/test.jpg"))
                .thenReturn(new ByteArrayInputStream(originalBytes));
        when(metadataExtractorService.extractMetadata(originalBytes))
                .thenReturn(metadata("uuid-1", "3001", false, false, true, null));
        when(photoFingerprintService.fingerprint(originalBytes))
                .thenReturn("same-md5");
        when(itemInventoryDao.findByUuid("uuid-1"))
                .thenReturn(Optional.of(existingInventory));
        when(itemInventoryPhotoDao.findByItemInventoryIdAndFileName(999, "test.jpg"))
                .thenReturn(Optional.of(existingPhoto));
        when(itemInventoryPhotoDao.findByMd5("same-md5"))
                .thenReturn(Optional.of(existingPhoto));
        when(externalCatalogItemDao.findByExternalServiceIdAndExternalItemKey(BRICKLINK_SERVICE_ID, "3001"))
                .thenReturn(Optional.of(externalCatalogItem(123)));
        when(itemInventoryPhotoDao.updateMetadata(10, "test.jpg", "metadata-hash", false, null, PROCESSED))
                .thenReturn(1);

        service.process(event);

        verify(itemInventoryPhotoDao).updateMetadata(10, "test.jpg", "metadata-hash", false, null, PROCESSED);
        verify(s3Service, never()).putObject(any(), any(), any(), anyLong(), any());
    }

    @Test
    void process_updatesExistingPhotoMetadataWithoutUploadingWhenMd5IsUnchanged() {
        PhotoUploadEvent event = new PhotoUploadEvent("lego-uploads-sandbox", "photos/test.jpg");
        ItemInventory existingInventory = itemInventory(999, "uuid-1");
        ItemInventoryPhoto existingPhoto = photo(
                10,
                999,
                "same-md5",
                "test.jpg",
                "lego-photos-sandbox",
                "3001/uuid-1/same-md5.jpg"
        );

        when(s3Service.getObject("lego-uploads-sandbox", "photos/test.jpg"))
                .thenReturn(new ByteArrayInputStream(originalBytes));
        when(metadataExtractorService.extractMetadata(originalBytes))
                .thenReturn(metadata("uuid-1", "3001", false, false, true, "Metadata-only caption"));
        when(photoFingerprintService.fingerprint(originalBytes))
                .thenReturn("same-md5");
        when(itemInventoryDao.findByUuid("uuid-1"))
                .thenReturn(Optional.of(existingInventory));
        when(itemInventoryPhotoDao.findByItemInventoryIdAndFileName(999, "test.jpg"))
                .thenReturn(Optional.of(existingPhoto));
        when(itemInventoryPhotoDao.findByMd5("same-md5"))
                .thenReturn(Optional.of(existingPhoto));
        when(externalCatalogItemDao.findByExternalServiceIdAndExternalItemKey(BRICKLINK_SERVICE_ID, "3001"))
                .thenReturn(Optional.of(externalCatalogItem(123)));
        when(itemInventoryPhotoDao.updateMetadata(10, "test.jpg", "metadata-hash", false, "Metadata-only caption", PROCESSED))
                .thenReturn(1);

        service.process(event);

        verify(s3Service, never()).putObject(any(), any(), any(), anyLong(), any());
        verify(itemInventoryPhotoDao).updateMetadata(10, "test.jpg", "metadata-hash", false, "Metadata-only caption", PROCESSED);
        verify(itemInventoryPhotoDao, never()).replaceStoredObject(
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                anyLong(),
                anyBoolean(),
                any(),
                any(PhotoStatus.class)
        );
        verify(itemInventoryPhotoDao, never()).setPrimaryPhoto(any(), any());
        verify(s3Service, never()).deleteObject("lego-photos-sandbox", "3001/uuid-1/same-md5.jpg");
        verify(s3Service).deleteObject("lego-uploads-sandbox", "photos/test.jpg");
    }

    @Test
    void process_preservesExistingInventoryValuesWhenMetadataTagsAreMissing() {
        PhotoUploadEvent event = new PhotoUploadEvent("lego-uploads-sandbox", "photos/test.jpg");
        ItemInventory existingInventory = itemInventory(999, "uuid-1");
        existingInventory.setDescription("Existing description");
        existingInventory.setSealed(true);
        existingInventory.setBuiltOnce(false);
        existingInventory.setBoxConditionId(8);
        existingInventory.setInstructionsConditionId(9);
        existingInventory.setItemConditionId(10);

        ItemInventoryPhoto existingPhoto = photo(
                10,
                999,
                "same-md5",
                "test.jpg",
                "lego-photos-sandbox",
                "3001/uuid-1/same-md5.jpg"
        );

        when(s3Service.getObject("lego-uploads-sandbox", "photos/test.jpg"))
                .thenReturn(new ByteArrayInputStream(originalBytes));
        when(metadataExtractorService.extractMetadata(originalBytes))
                .thenReturn(metadata(
                        "uuid-1",
                        "3001",
                        false,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null
                ));
        when(photoFingerprintService.fingerprint(originalBytes))
                .thenReturn("new-md5");
        when(itemInventoryDao.findByUuid("uuid-1"))
                .thenReturn(Optional.of(existingInventory));
        when(itemInventoryPhotoDao.findByItemInventoryIdAndFileName(999, "test.jpg"))
                .thenReturn(Optional.of(existingPhoto));
        when(itemInventoryPhotoDao.findByMd5("new-md5"))
                .thenReturn(Optional.empty());
        when(externalCatalogItemDao.findByExternalServiceIdAndExternalItemKey(BRICKLINK_SERVICE_ID, "3001"))
                .thenReturn(Optional.of(externalCatalogItem(123)));
        when(itemInventoryPhotoDao.replaceStoredObject(
                10,
                "test.jpg",
                "new-md5",
                "metadata-hash",
                "lego-photos-sandbox",
                "3001/uuid-1/new-md5.jpg",
                originalBytes.length,
                false,
                null,
                PROCESSED
        ))
                .thenReturn(1);

        service.process(event);

        ArgumentCaptor<ItemInventory> inventoryCaptor = ArgumentCaptor.forClass(ItemInventory.class);
        verify(itemInventoryDao).upsert(inventoryCaptor.capture());

        assertThat(inventoryCaptor.getValue())
                .extracting(
                        ItemInventory::getItemInventoryId,
                        ItemInventory::getDescription,
                        ItemInventory::getSealed,
                        ItemInventory::getBuiltOnce,
                        ItemInventory::getBoxConditionId,
                        ItemInventory::getInstructionsConditionId,
                        ItemInventory::getItemConditionId
                )
                .containsExactly(
                        999,
                        "Existing description",
                        true,
                        false,
                        8,
                        9,
                        10
                );
    }

    @Test
    void process_movesSameLogicalPhotoToDuplicateWhenContentAndMetadataAreUnchanged() {
        PhotoUploadEvent event = new PhotoUploadEvent("lego-uploads-sandbox", "photos/DSC_9908.jpg");
        ItemInventory existingInventory = itemInventory(558, "e57aad1b8724d89bab9c0d5fccbb3a99");
        existingInventory.setDescription("Stickers applied except for astronaut torso and 4 NASA stickers.");
        existingInventory.setNewOrUsed("U");
        existingInventory.setActive(true);
        existingInventory.setSealed(false);
        existingInventory.setBuiltOnce(true);
        existingInventory.setBoxConditionId(2);
        existingInventory.setInstructionsConditionId(2);

        ItemInventoryPhoto existingPhoto = photo(
                303,
                558,
                "7f7580228caebdd153e1d3fea8089833",
                "DSC_9908.jpg",
                "lego-photos-sandbox",
                "1682-1/e57aad1b8724d89bab9c0d5fccbb3a99/7f7580228caebdd153e1d3fea8089833.jpg"
        );
        existingPhoto.setCaption("Stickers applied except for astronaut torso and 4 NASA stickers.");
        existingPhoto.setPrimary(false);

        when(s3Service.getObject("lego-uploads-sandbox", "photos/DSC_9908.jpg"))
                .thenReturn(new ByteArrayInputStream(originalBytes));
        when(metadataExtractorService.extractMetadata(originalBytes))
                .thenReturn(metadata(
                        "e57aad1b8724d89bab9c0d5fccbb3a99",
                        "1682-1",
                        false,
                        false,
                        true,
                        "Stickers applied except for astronaut torso and 4 NASA stickers.",
                        ConditionEnum.E,
                        ConditionEnum.E,
                        null
                ));
        when(photoFingerprintService.fingerprint(originalBytes))
                .thenReturn("7f7580228caebdd153e1d3fea8089833");
        when(itemInventoryDao.findByUuid("e57aad1b8724d89bab9c0d5fccbb3a99"))
                .thenReturn(Optional.of(existingInventory));
        when(itemInventoryPhotoDao.findByItemInventoryIdAndFileName(558, "DSC_9908.jpg"))
                .thenReturn(Optional.of(existingPhoto));
        when(itemInventoryPhotoDao.findByMd5("7f7580228caebdd153e1d3fea8089833"))
                .thenReturn(Optional.of(existingPhoto));
        when(externalCatalogItemDao.findByExternalServiceIdAndExternalItemKey(BRICKLINK_SERVICE_ID, "1682-1"))
                .thenReturn(Optional.of(externalCatalogItem(123)));

        service.process(event);

        verify(photoMetricsService).incrementDuplicate("event");
        verify(s3Service).copyObject(
                "lego-uploads-sandbox",
                "photos/DSC_9908.jpg",
                "lego-uploads-sandbox",
                "photos/duplicate/DSC_9908.jpg"
        );
        verify(s3Service).deleteObject("lego-uploads-sandbox", "photos/DSC_9908.jpg");
        verify(itemInventoryDao, never()).upsert(any());
        verify(itemInventoryPhotoDao, never()).updateMetadata(
                any(),
                any(),
                any(),
                anyBoolean(),
                any(),
                any(PhotoStatus.class)
        );
        verify(itemInventoryPhotoDao, never()).replaceStoredObject(
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                anyLong(),
                anyBoolean(),
                any(),
                any(PhotoStatus.class)
        );
        verify(s3Service, never()).putObject(any(), any(), any(), anyLong(), any());
    }

    @Test
    void process_shouldSkipDuplicatePhoto() {
        PhotoUploadEvent event = new PhotoUploadEvent("bucket", "photos/photo.jpg");

        when(s3Service.getObject("bucket", "photos/photo.jpg"))
                .thenReturn(new ByteArrayInputStream(originalBytes));
        when(metadataExtractorService.extractMetadata(originalBytes))
                .thenReturn(metadata("uuid-1", "3001", null, null, null, null));
        when(photoFingerprintService.fingerprint(originalBytes))
                .thenReturn("duplicate-md5");
        when(itemInventoryDao.findByUuid("uuid-1"))
                .thenReturn(Optional.of(itemInventory(999, "uuid-1")));
        when(itemInventoryPhotoDao.findByMd5("duplicate-md5"))
                .thenReturn(Optional.of(ItemInventoryPhoto.builder().build()));

        service.process(event);

        verify(photoMetricsService).incrementDuplicate("event");
        verify(s3Service).copyObject(
                "bucket",
                "photos/photo.jpg",
                "bucket",
                "photos/duplicate/photo.jpg"
        );
        verify(s3Service).deleteObject("bucket", "photos/photo.jpg");
        verify(itemInventoryDao, never()).upsert(any());
        verify(externalCatalogItemDao, never()).findByExternalServiceIdAndExternalItemKey(any(), any());
        verify(s3Service, never()).putObject(any(), any(), any(), anyLong(), any());
    }

    @Test
    void process_shouldMoveUnprocessableSourceToRejectedWhenMetadataCannotBeExtracted() {
        PhotoUploadEvent event = new PhotoUploadEvent("bucket", "photos/metadata.json");

        when(s3Service.getObject("bucket", "photos/metadata.json"))
                .thenReturn(new ByteArrayInputStream("{}".getBytes()));
        when(metadataExtractorService.extractMetadata(any(byte[].class)))
                .thenThrow(new RuntimeException("not an image"));

        service.process(event);

        verify(s3Service).copyObject(
                "bucket",
                "photos/metadata.json",
                "bucket",
                "photos/rejected/metadata.json"
        );
        verify(s3Service).deleteObject("bucket", "photos/metadata.json");
        verify(photoMetricsService).incrementFailed("event");
    }

    @Test
    void process_shouldMoveSourceToRejectedWhenRequiredMetadataIsMissing() {
        PhotoUploadEvent event = new PhotoUploadEvent("bucket", "photos/photo.jpg");

        when(s3Service.getObject("bucket", "photos/photo.jpg"))
                .thenReturn(new ByteArrayInputStream(originalBytes));
        when(metadataExtractorService.extractMetadata(originalBytes))
                .thenReturn(metadata(null, "3001", null, null, null, null));

        service.process(event);

        verify(s3Service).copyObject(
                "bucket",
                "photos/photo.jpg",
                "bucket",
                "photos/rejected/photo.jpg"
        );
        verify(s3Service).deleteObject("bucket", "photos/photo.jpg");
        verify(photoMetricsService).incrementFailed("event");
    }

    @Test
    void process_rejectsAPhotoLargerThanTheUploadLimit() {
        // HOMELAB-99: the photo is stored as uploaded, so an export without the size cap is turned away.
        photoIngestProperties.setMaxUploadBytes(originalBytes.length - 1);
        PhotoUploadEvent event = new PhotoUploadEvent("bucket", "photos/huge.jpg");
        when(s3Service.getObject("bucket", "photos/huge.jpg"))
                .thenReturn(new ByteArrayInputStream(originalBytes));
        when(metadataExtractorService.extractMetadata(originalBytes))
                .thenReturn(metadata("uuid-1", "3001", true, true, false, "Front view"));

        service.process(event);

        verify(s3Service).copyObject("bucket", "photos/huge.jpg", "bucket", "photos/rejected/huge.jpg");
        verify(s3Service).deleteObject("bucket", "photos/huge.jpg");
        verify(s3Service, never()).putObject(any(), any(), any(InputStream.class), anyLong(), any());
        verify(itemInventoryDao, never()).upsert(any(ItemInventory.class));
        verify(photoMetricsService).incrementFailed("event");
    }

    @Test
    void process_acceptsAPhotoOfExactlyTheUploadLimitAndAnyPhotoWhenThereIsNoLimit() {
        for (long limit : new long[]{originalBytes.length, 0}) {
            photoIngestProperties.setMaxUploadBytes(limit);
            PhotoUploadEvent event = new PhotoUploadEvent("bucket", "photos/typo.jpg");
            when(s3Service.getObject("bucket", "photos/typo.jpg"))
                    .thenReturn(new ByteArrayInputStream(originalBytes));
            when(metadataExtractorService.extractMetadata(originalBytes))
                    .thenReturn(metadata("uuid-1", "3001", true, true, false, "Front view"));

            service.process(event);
        }

        // Both photos passed the size check: each got as far as its fingerprint.
        verify(photoFingerprintService, times(2)).fingerprint(originalBytes);
    }

    @Test
    void process_rejectsAFileThatIsNotAJpeg() {
        // HOMELAB-99: nothing converts a photo to JPEG any more, so only a JPEG can be stored and published.
        byte[] png = "\u0089PNG-image".getBytes();
        PhotoUploadEvent event = new PhotoUploadEvent("bucket", "photos/picture.png");
        when(s3Service.getObject("bucket", "photos/picture.png"))
                .thenReturn(new ByteArrayInputStream(png));
        when(metadataExtractorService.extractMetadata(png))
                .thenReturn(metadata("uuid-1", "3001", true, true, false, "Front view"));

        service.process(event);

        verify(s3Service).copyObject("bucket", "photos/picture.png", "bucket", "photos/rejected/picture.png");
        verify(s3Service, never()).putObject(any(), any(), any(InputStream.class), anyLong(), any());
        verify(photoMetricsService).incrementFailed("event");
    }

    @Test
    void process_shouldRejectAPhotoWhoseUuidMatchesNoInventoryItem() {
        // HOMELAB-97: an unknown uuid is a tagging mistake; it must not create a bare inventory item.
        PhotoUploadEvent event = new PhotoUploadEvent("lego-uploads-sandbox", "photos/typo.jpg");
        when(s3Service.getObject("lego-uploads-sandbox", "photos/typo.jpg"))
                .thenReturn(new ByteArrayInputStream(originalBytes));
        when(metadataExtractorService.extractMetadata(originalBytes))
                .thenReturn(metadata("no-such-uuid", "3001", true, true, false, "Front view"));
        when(photoFingerprintService.fingerprint(originalBytes)).thenReturn("md5-1");
        when(itemInventoryDao.findByUuid("no-such-uuid")).thenReturn(Optional.empty());

        service.process(event);

        verify(s3Service).copyObject("lego-uploads-sandbox", "photos/typo.jpg", "lego-uploads-sandbox", "photos/rejected/typo.jpg");
        verify(s3Service).deleteObject("lego-uploads-sandbox", "photos/typo.jpg");
        verify(itemInventoryDao, never()).upsert(any(ItemInventory.class));
        verify(itemInventoryExternalCatalogItemDao, never()).link(any(), any());
        verify(itemInventoryPhotoDao, never()).insertPhoto(
                any(), any(), any(), any(), any(), any(), anyLong(), anyBoolean(), any(), any(PhotoStatus.class));
        verify(photoMetricsService).incrementFailed("event");
    }

    // ---- HOMELAB-96: sealed and built-once rules, and what a photo may change on its item ----

    private ItemInventory intakeItem() {
        ItemInventory item = itemInventory(999, "uuid-1");
        item.setDescription("Main Street");
        item.setBoxNumber(14);
        item.setNewOrUsed("N");
        item.setCompleteness("C");
        item.setSealed(false);
        item.setBuiltOnce(false);
        item.setSaleIntentCode("SELLABLE");
        item.setSaleIntentNote("Selling: duplicate");
        return item;
    }

    private void arrangeNewPhoto(String key, ImageMetadata metadata, ItemInventory item) {
        when(s3Service.getObject("lego-uploads-sandbox", key)).thenReturn(new ByteArrayInputStream(originalBytes));
        when(metadataExtractorService.extractMetadata(originalBytes)).thenReturn(metadata);
        when(photoFingerprintService.fingerprint(originalBytes)).thenReturn("md5-new");
        when(itemInventoryDao.findByUuid("uuid-1")).thenReturn(Optional.of(item));
        lenient().when(externalCatalogItemDao.findByExternalServiceIdAndExternalItemKey(BRICKLINK_SERVICE_ID, "3001"))
                .thenReturn(Optional.of(externalCatalogItem(123)));
    }

    // ---- One primary catalog link per item: a photo adds a link, it never changes the primary one ----

    private static io.legohunter.data.dto.ItemInventoryExternalCatalogItem linkTo(
            int catalogItemId, int serviceId, String key, boolean primary) {
        return io.legohunter.data.dto.ItemInventoryExternalCatalogItem.builder()
                .itemInventoryId(999)
                .externalCatalogItemId(catalogItemId)
                .primary(primary)
                .externalCatalogItem(ExternalCatalogItem.builder()
                        .externalCatalogItemId(catalogItemId)
                        .externalServiceId(serviceId)
                        .externalItemKey(key)
                        .build())
                .build();
    }

    @Test
    void process_linksTheItemWithoutDecidingWhichLinkIsPrimary() {
        ItemInventory item = intakeItem();
        // The item is a wooden toy: its identity is the wooden toys catalog entry (service LEGO).
        item.setExternalCatalogItems(java.util.Set.of(linkTo(500, 1, "1735-locomotive-1958", true)));
        ImageMetadata metadata = new ImageMetadata("uuid-1", "3001", null, null, null, null, null, null,
                null, "uuid:uuid-1; bl:3001");
        arrangeNewPhoto("photos/wooden.jpg", metadata, item);

        service.process(new PhotoUploadEvent("lego-uploads-sandbox", "photos/wooden.jpg"));

        // link() leaves an existing link alone and adds a new one as secondary when the item has a primary.
        verify(itemInventoryExternalCatalogItemDao).link(999, 123);
        verify(itemInventoryExternalCatalogItemDao, never()).upsert(any());
        verify(itemInventoryExternalCatalogItemDao, never()).insert(any());
        verify(itemInventoryExternalCatalogItemDao, never()).makePrimary(any(), any());
        verify(photoMetricsService, never()).incrementFailed(any());
    }

    @Test
    void process_rejectsABlKeywordThatNamesAnotherBricklinkItemThanTheItemIsLinkedTo() {
        ItemInventory item = intakeItem();
        item.setExternalCatalogItems(java.util.Set.of(linkTo(777, BRICKLINK_SERVICE_ID, "7750-1", true)));
        ImageMetadata metadata = new ImageMetadata("uuid-1", "3001", null, null, null, null, null, null,
                null, "uuid:uuid-1; bl:3001");
        arrangeNewPhoto("photos/mistagged.jpg", metadata, item);

        service.process(new PhotoUploadEvent("lego-uploads-sandbox", "photos/mistagged.jpg"));

        verify(s3Service).copyObject("lego-uploads-sandbox", "photos/mistagged.jpg", "lego-uploads-sandbox", "photos/rejected/mistagged.jpg");
        verify(s3Service, never()).putObject(any(), any(), any(), anyLong(), any());
        verify(itemInventoryDao, never()).upsert(any(ItemInventory.class));
        verify(itemInventoryExternalCatalogItemDao, never()).link(any(), any());
        verify(photoMetricsService).incrementFailed("event");
    }

    @Test
    void process_rejectsABlKeywordThatNamesAnotherBricklinkItemThanASecondaryLink() {
        ItemInventory item = intakeItem();
        item.setExternalCatalogItems(java.util.Set.of(
                linkTo(500, 1, "1735-locomotive-1958", true),
                linkTo(777, BRICKLINK_SERVICE_ID, "1735", false)));
        ImageMetadata metadata = new ImageMetadata("uuid-1", "3001", null, null, null, null, null, null,
                null, "uuid:uuid-1; bl:3001");
        arrangeNewPhoto("photos/mistagged2.jpg", metadata, item);

        service.process(new PhotoUploadEvent("lego-uploads-sandbox", "photos/mistagged2.jpg"));

        verify(s3Service).copyObject("lego-uploads-sandbox", "photos/mistagged2.jpg", "lego-uploads-sandbox", "photos/rejected/mistagged2.jpg");
        verify(itemInventoryExternalCatalogItemDao, never()).link(any(), any());
    }

    // ---- The lwt keyword: a photo of a wooden toy names its wooden toys catalog entry ----

    private static final int LEGO_SERVICE_ID = 1;

    private static ImageMetadata woodenMetadata(String bricklinkItemNumber, String woodenToyKey) {
        return new ImageMetadata("uuid-1", bricklinkItemNumber, null, null, null, null, null, null,
                null, null, woodenToyKey);
    }

    private static ExternalCatalogItem woodenEntry(int id, String key) {
        return ExternalCatalogItem.builder()
                .externalCatalogItemId(id)
                .externalServiceId(LEGO_SERVICE_ID)
                .externalItemKey(key)
                .itemTypeCode("W")
                .build();
    }

    private void arrangeWoodenEntry(int id, String key) {
        when(externalCatalogItemDao.findByExternalServiceIdAndExternalItemKey(LEGO_SERVICE_ID, key))
                .thenReturn(Optional.of(woodenEntry(id, key)));
    }

    private static io.legohunter.data.dto.ItemInventoryExternalCatalogItem storedLink(int catalogItemId, boolean primary) {
        return io.legohunter.data.dto.ItemInventoryExternalCatalogItem.builder()
                .itemInventoryId(999).externalCatalogItemId(catalogItemId).primary(primary).build();
    }

    @Test
    void process_acceptsAPhotoThatNamesOnlyAWoodenToyAndStoresItUnderTheEntryKey() {
        ItemInventory item = intakeItem();
        item.setExternalCatalogItems(java.util.Set.of(linkTo(500, LEGO_SERVICE_ID, "330-train-1943", true)));
        arrangeNewPhoto("photos/train.jpg", woodenMetadata(null, "330-train-1943"), item);
        arrangeWoodenEntry(500, "330-train-1943");
        when(itemInventoryExternalCatalogItemDao.link(999, 500)).thenReturn(storedLink(500, true));

        service.process(new PhotoUploadEvent("lego-uploads-sandbox", "photos/train.jpg"));

        verify(s3Service).putObject(eq("lego-photos-sandbox"), eq("330-train-1943/uuid-1/md5-new.jpg"), any(), anyLong(), eq("image/jpeg"));
        verify(itemInventoryExternalCatalogItemDao).link(999, 500);
        // The wooden entry is already the item's primary link, and no BrickLink item is named.
        verify(itemInventoryExternalCatalogItemDao, never()).makePrimary(any(), any());
        verify(externalCatalogItemDao, never()).findByExternalServiceIdAndExternalItemKey(eq(BRICKLINK_SERVICE_ID), any());
        verify(photoMetricsService, never()).incrementFailed(any());
    }

    @Test
    void process_aPhotoWithBothKeywordsLinksTheWoodenEntryFirstAndTheBricklinkItemBesideIt() {
        ItemInventory item = intakeItem();
        item.setExternalCatalogItems(java.util.Set.of(linkTo(500, LEGO_SERVICE_ID, "330-ferry-1957", true)));
        arrangeNewPhoto("photos/ferry.jpg", woodenMetadata("3001", "330-ferry-1957"), item);
        arrangeWoodenEntry(500, "330-ferry-1957");
        when(itemInventoryExternalCatalogItemDao.link(999, 500)).thenReturn(storedLink(500, true));

        service.process(new PhotoUploadEvent("lego-uploads-sandbox", "photos/ferry.jpg"));

        // The wooden entry first: link() makes the first link of an item its primary one, so the BrickLink
        // item, linked second, is the secondary link.
        org.mockito.InOrder order = org.mockito.Mockito.inOrder(itemInventoryExternalCatalogItemDao);
        order.verify(itemInventoryExternalCatalogItemDao).link(999, 500);
        order.verify(itemInventoryExternalCatalogItemDao).link(999, 123);
        verify(itemInventoryExternalCatalogItemDao, never()).makePrimary(any(), any());
        verify(s3Service).putObject(eq("lego-photos-sandbox"), eq("330-ferry-1957/uuid-1/md5-new.jpg"), any(), anyLong(), eq("image/jpeg"));
    }

    @Test
    void process_aWoodenToyKeywordTakesThePrimaryRoleFromTheBricklinkItemThatIdentifiedTheItem() {
        ItemInventory item = intakeItem();
        item.setExternalCatalogItems(java.util.Set.of(linkTo(123, BRICKLINK_SERVICE_ID, "3001", true)));
        arrangeNewPhoto("photos/ferry2.jpg", woodenMetadata("3001", "330-ferry-1957"), item);
        arrangeWoodenEntry(500, "330-ferry-1957");
        // The item already has a primary link, so link() adds the wooden entry as a secondary one.
        when(itemInventoryExternalCatalogItemDao.link(999, 500)).thenReturn(storedLink(500, false));

        service.process(new PhotoUploadEvent("lego-uploads-sandbox", "photos/ferry2.jpg"));

        // makePrimary moves the role: the BrickLink link becomes secondary, so the item keeps one primary link.
        verify(itemInventoryExternalCatalogItemDao).makePrimary(999, 500);
        verify(itemInventoryExternalCatalogItemDao, never()).insert(any());
        verify(itemInventoryExternalCatalogItemDao, never()).upsert(any());
        verify(photoMetricsService, never()).incrementFailed(any());
    }

    @Test
    void process_rejectsAWoodenToyKeywordThatNamesNoWoodenToysEntry() {
        ItemInventory item = intakeItem();
        arrangeNewPhoto("photos/unknown.jpg", woodenMetadata(null, "330"), item);
        when(externalCatalogItemDao.findByExternalServiceIdAndExternalItemKey(LEGO_SERVICE_ID, "330"))
                .thenReturn(Optional.empty());

        service.process(new PhotoUploadEvent("lego-uploads-sandbox", "photos/unknown.jpg"));

        verify(s3Service).copyObject("lego-uploads-sandbox", "photos/unknown.jpg", "lego-uploads-sandbox", "photos/rejected/unknown.jpg");
        verify(s3Service, never()).putObject(any(), any(), any(), anyLong(), any());
        verify(itemInventoryExternalCatalogItemDao, never()).link(any(), any());
        verify(photoMetricsService).incrementFailed("event");
    }

    // ---- The type keyword: the item type of the bl number, for a number that several item types share ----

    private static ImageMetadata typedMetadata(String bricklinkItemNumber, String itemTypeCode) {
        return new ImageMetadata("uuid-1", bricklinkItemNumber, null, null, null, null, null, null,
                null, null, null, itemTypeCode);
    }

    private static ExternalCatalogItem bricklinkItem(int id, String number, String itemTypeCode, String name) {
        return ExternalCatalogItem.builder()
                .externalCatalogItemId(id)
                .externalServiceId(BRICKLINK_SERVICE_ID)
                .externalItemKey(number)
                .itemTypeCode(itemTypeCode)
                .itemName(name)
                .build();
    }

    @Test
    void process_rejectsABricklinkNumberThatTwoItemTypesShareWhenThePhotoNamesNoType() {
        ItemInventory item = intakeItem();
        arrangeNewPhoto("photos/shared.jpg", typedMetadata("918-1", null), item);
        when(externalCatalogItemDao.findByExternalServiceIdAndExternalItemKey(BRICKLINK_SERVICE_ID, "918-1"))
                .thenThrow(new io.legohunter.data.dao.AmbiguousCatalogItemException("918-1", java.util.List.of(
                        bricklinkItem(701, "918-1", "G", "Chevrolet - Tanker BP"),
                        bricklinkItem(700, "918-1", "S", "Space Transport"))));

        service.process(new PhotoUploadEvent("lego-uploads-sandbox", "photos/shared.jpg"));

        // Neither item is preferred: the photo is set aside until its keywords say which one it shows.
        verify(s3Service).copyObject("lego-uploads-sandbox", "photos/shared.jpg", "lego-uploads-sandbox", "photos/rejected/shared.jpg");
        verify(s3Service, never()).putObject(any(), any(), any(), anyLong(), any());
        verify(itemInventoryExternalCatalogItemDao, never()).link(any(), any());
        verify(photoMetricsService).incrementFailed("event");
    }

    @Test
    void process_theTypeKeywordSaysWhichItemASharedBricklinkNumberNames() {
        ItemInventory item = intakeItem();
        arrangeNewPhoto("photos/typed.jpg", typedMetadata("918-1", "S"), item);
        when(externalCatalogItemDao.findByExternalServiceIdAndItemTypeCodeAndExternalItemKey(BRICKLINK_SERVICE_ID, "S", "918-1"))
                .thenReturn(Optional.of(bricklinkItem(700, "918-1", "S", "Space Transport")));

        service.process(new PhotoUploadEvent("lego-uploads-sandbox", "photos/typed.jpg"));

        verify(itemInventoryExternalCatalogItemDao).link(999, 700);
        verify(externalCatalogItemDao, never()).findByExternalServiceIdAndExternalItemKey(eq(BRICKLINK_SERVICE_ID), any());
        verify(photoMetricsService, never()).incrementFailed(any());
    }

    @Test
    void process_rejectsATypeKeywordWhoseItemTypeDoesNotUseTheNumber() {
        ItemInventory item = intakeItem();
        arrangeNewPhoto("photos/wrongtype.jpg", typedMetadata("918-1", "B"), item);
        when(externalCatalogItemDao.findByExternalServiceIdAndItemTypeCodeAndExternalItemKey(BRICKLINK_SERVICE_ID, "B", "918-1"))
                .thenReturn(Optional.empty());

        service.process(new PhotoUploadEvent("lego-uploads-sandbox", "photos/wrongtype.jpg"));

        verify(s3Service).copyObject("lego-uploads-sandbox", "photos/wrongtype.jpg", "lego-uploads-sandbox", "photos/rejected/wrongtype.jpg");
        verify(itemInventoryExternalCatalogItemDao, never()).link(any(), any());
        verify(photoMetricsService).incrementFailed("event");
    }

    @Test
    void process_rejectsAWoodenToyKeywordThatNamesALegoEntryOfAnotherItemType() {
        ItemInventory item = intakeItem();
        arrangeNewPhoto("photos/notwooden.jpg", woodenMetadata(null, "10194"), item);
        when(externalCatalogItemDao.findByExternalServiceIdAndExternalItemKey(LEGO_SERVICE_ID, "10194"))
                .thenReturn(Optional.of(ExternalCatalogItem.builder()
                        .externalCatalogItemId(600).externalServiceId(LEGO_SERVICE_ID).externalItemKey("10194").itemTypeCode("S").build()));

        service.process(new PhotoUploadEvent("lego-uploads-sandbox", "photos/notwooden.jpg"));

        verify(s3Service).copyObject("lego-uploads-sandbox", "photos/notwooden.jpg", "lego-uploads-sandbox", "photos/rejected/notwooden.jpg");
        verify(itemInventoryExternalCatalogItemDao, never()).link(any(), any());
    }

    @Test
    void process_rejectsAWoodenToyKeywordThatNamesAnotherEntryThanTheItemIsLinkedTo() {
        ItemInventory item = intakeItem();
        item.setExternalCatalogItems(java.util.Set.of(linkTo(500, LEGO_SERVICE_ID, "330-train-1943", true)));
        arrangeNewPhoto("photos/wrongtoy.jpg", woodenMetadata(null, "330-ferry-1957"), item);
        arrangeWoodenEntry(501, "330-ferry-1957");

        service.process(new PhotoUploadEvent("lego-uploads-sandbox", "photos/wrongtoy.jpg"));

        verify(s3Service).copyObject("lego-uploads-sandbox", "photos/wrongtoy.jpg", "lego-uploads-sandbox", "photos/rejected/wrongtoy.jpg");
        verify(s3Service, never()).putObject(any(), any(), any(), anyLong(), any());
        verify(itemInventoryExternalCatalogItemDao, never()).link(any(), any());
        verify(itemInventoryExternalCatalogItemDao, never()).makePrimary(any(), any());
    }

    @Test
    void process_rejectsAPhotoThatNamesNoCatalogEntryAtAll() {
        when(s3Service.getObject("lego-uploads-sandbox", "photos/bare.jpg")).thenReturn(new ByteArrayInputStream(originalBytes));
        when(metadataExtractorService.extractMetadata(originalBytes)).thenReturn(woodenMetadata(null, null));

        service.process(new PhotoUploadEvent("lego-uploads-sandbox", "photos/bare.jpg"));

        verify(s3Service).copyObject("lego-uploads-sandbox", "photos/bare.jpg", "lego-uploads-sandbox", "photos/rejected/bare.jpg");
        verify(itemInventoryDao, never()).findByUuid(any());
        verify(photoMetricsService).incrementFailed("event");
    }

    private ItemInventoryPhoto storedPhoto(int id, String fileName, Boolean sealedKeyword, Boolean builtOnceKeyword) {
        ItemInventoryPhoto photo = photo(id, 999, "md5-" + id, fileName, "lego-photos-sandbox", "3001/uuid-1/md5-" + id + ".jpg");
        photo.setSealedKeyword(sealedKeyword);
        photo.setBuiltOnceKeyword(builtOnceKeyword);
        return photo;
    }

    @Test
    void process_builtOnceMakesTheItemUsedAndKeepsEverythingElseTheOwnerEntered() {
        ItemInventory item = intakeItem();
        ImageMetadata metadata = new ImageMetadata("uuid-1", "3001", null, null, true, null, null, null,
                "Small crease on the lid.", "uuid:uuid-1; bl:3001; bo:true");
        arrangeNewPhoto("photos/built.jpg", metadata, item);

        service.process(new PhotoUploadEvent("lego-uploads-sandbox", "photos/built.jpg"));

        ArgumentCaptor<ItemInventory> saved = ArgumentCaptor.forClass(ItemInventory.class);
        verify(itemInventoryDao).upsert(saved.capture());
        // The photo wins on New/Used and built once.
        assertThat(saved.getValue().getNewOrUsed()).isEqualTo("U");
        assertThat(saved.getValue().getBuiltOnce()).isTrue();
        assertThat(saved.getValue().getSealed()).isFalse();
        // The caption stays on the photo; the item keeps what was entered at intake.
        assertThat(saved.getValue().getDescription()).isEqualTo("Main Street");
        assertThat(saved.getValue().getBoxNumber()).isEqualTo(14);
        assertThat(saved.getValue().getCompleteness()).isEqualTo("C");
        assertThat(saved.getValue().getSaleIntentCode()).isEqualTo("SELLABLE");
        assertThat(saved.getValue().getSaleIntentNote()).isEqualTo("Selling: duplicate");
        // What this photo said is stored with it, under the item's row lock.
        verify(itemInventoryDao).lockForUpdate(999);
        verify(itemInventoryPhotoDao).updateKeywordsByMd5("md5-new", null, true, "uuid:uuid-1; bl:3001; bo:true");
    }

    @Test
    void process_sealedMakesTheItemSealedAndNewEvenWhenIntakeSaidUsed() {
        ItemInventory item = intakeItem();
        item.setNewOrUsed("U");
        item.setBuiltOnce(true);
        arrangeNewPhoto("photos/sealed.jpg", metadata("uuid-1", "3001", null, true, null, null, null, null, null), item);

        service.process(new PhotoUploadEvent("lego-uploads-sandbox", "photos/sealed.jpg"));

        ArgumentCaptor<ItemInventory> saved = ArgumentCaptor.forClass(ItemInventory.class);
        verify(itemInventoryDao).upsert(saved.capture());
        assertThat(saved.getValue().getSealed()).isTrue();
        assertThat(saved.getValue().getBuiltOnce()).isFalse();
        assertThat(saved.getValue().getNewOrUsed()).isEqualTo("N");
        verify(itemInventoryPhotoDao).updateKeywordsByMd5("md5-new", true, null, null);
    }

    @Test
    void process_aPhotoWithoutSealedOrBuiltOnceLeavesNewOrUsedAsEntered() {
        ItemInventory item = intakeItem();
        item.setNewOrUsed("U");
        arrangeNewPhoto("photos/plain.jpg", metadata("uuid-1", "3001", null, null, null, null, null, null, null), item);

        service.process(new PhotoUploadEvent("lego-uploads-sandbox", "photos/plain.jpg"));

        ArgumentCaptor<ItemInventory> saved = ArgumentCaptor.forClass(ItemInventory.class);
        verify(itemInventoryDao).upsert(saved.capture());
        assertThat(saved.getValue().getNewOrUsed()).isEqualTo("U");
        assertThat(saved.getValue().getSealed()).isFalse();
    }

    @Test
    void process_rejectsASealedPhotoWhenAnotherPhotoOfTheItemIsBuiltOnce() {
        ItemInventory item = intakeItem();
        arrangeNewPhoto("photos/sealed.jpg", metadata("uuid-1", "3001", null, true, null, null, null, null, null), item);
        when(itemInventoryPhotoDao.findByItemInventoryId(999))
                .thenReturn(java.util.Set.of(storedPhoto(10, "front.jpg", null, true)));

        service.process(new PhotoUploadEvent("lego-uploads-sandbox", "photos/sealed.jpg"));

        verify(s3Service).copyObject("lego-uploads-sandbox", "photos/sealed.jpg", "lego-uploads-sandbox", "photos/rejected/sealed.jpg");
        verify(itemInventoryDao, never()).upsert(any(ItemInventory.class));
        verify(s3Service, never()).putObject(any(), any(), any(), anyLong(), any());
        verify(itemInventoryPhotoDao, never()).updateKeywordsByMd5(any(), any(), any(), any());
    }

    @Test
    void process_rejectsASinglePhotoTaggedSealedAndBuiltOnce() {
        ItemInventory item = intakeItem();
        arrangeNewPhoto("photos/both.jpg", metadata("uuid-1", "3001", null, true, true, null, null, null, null), item);

        service.process(new PhotoUploadEvent("lego-uploads-sandbox", "photos/both.jpg"));

        verify(s3Service).copyObject("lego-uploads-sandbox", "photos/both.jpg", "lego-uploads-sandbox", "photos/rejected/both.jpg");
        verify(itemInventoryDao, never()).upsert(any(ItemInventory.class));
    }

    @Test
    void process_aReuploadedPhotoIsJudgedAgainstTheOtherPhotosNotItsOwnEarlierKeywords() {
        // front.jpg was bo:true; it is uploaded again as sealed. Its own old bo:true must not reject it.
        ItemInventory item = intakeItem();
        item.setNewOrUsed("U");
        item.setBuiltOnce(true);
        ItemInventoryPhoto earlier = storedPhoto(10, "front.jpg", null, true);
        arrangeNewPhoto("photos/front.jpg", metadata("uuid-1", "3001", null, true, null, null, null, null, null), item);
        when(itemInventoryPhotoDao.findByItemInventoryIdAndFileName(999, "front.jpg")).thenReturn(Optional.of(earlier));
        when(itemInventoryPhotoDao.findByItemInventoryId(999))
                .thenReturn(java.util.Set.of(earlier, storedPhoto(11, "back.jpg", null, null)));
        when(itemInventoryPhotoDao.replaceStoredObject(eq(10), any(), any(), any(), any(), any(), anyLong(), anyBoolean(), any(), any()))
                .thenReturn(1);

        service.process(new PhotoUploadEvent("lego-uploads-sandbox", "photos/front.jpg"));

        ArgumentCaptor<ItemInventory> saved = ArgumentCaptor.forClass(ItemInventory.class);
        verify(itemInventoryDao).upsert(saved.capture());
        assertThat(saved.getValue().getSealed()).isTrue();
        assertThat(saved.getValue().getBuiltOnce()).isFalse();
        assertThat(saved.getValue().getNewOrUsed()).isEqualTo("N");
        // The photo's stored keywords are replaced.
        verify(itemInventoryPhotoDao).updateKeywordsByMd5("md5-new", true, null, null);
    }

    @Test
    void process_shouldMoveSourceToRejectedWhenExternalCatalogItemIsNotFound() {
        PhotoUploadEvent event = new PhotoUploadEvent("bucket", "photos/photo.jpg");

        when(s3Service.getObject("bucket", "photos/photo.jpg"))
                .thenReturn(new ByteArrayInputStream(originalBytes));
        when(metadataExtractorService.extractMetadata(originalBytes))
                .thenReturn(metadata("uuid-1", "9999", null, null, null, null));
        when(photoFingerprintService.fingerprint(originalBytes))
                .thenReturn("md5");
        when(itemInventoryDao.findByUuid("uuid-1"))
                .thenReturn(Optional.of(itemInventory(999, "uuid-1")));
        when(itemInventoryPhotoDao.findByMd5("md5"))
                .thenReturn(Optional.empty());
        when(externalCatalogItemDao.findByExternalServiceIdAndExternalItemKey(BRICKLINK_SERVICE_ID, "9999"))
                .thenReturn(Optional.empty());

        service.process(event);

        verify(s3Service).copyObject(
                "bucket",
                "photos/photo.jpg",
                "bucket",
                "photos/rejected/photo.jpg"
        );
        verify(s3Service).deleteObject("bucket", "photos/photo.jpg");
        verify(s3Service, never()).putObject(any(), any(), any(), anyLong(), any());
        verify(photoMetricsService).incrementFailed("event");
    }

    @Test
    void process_deletesNestedSourceFolderMarkersAfterSuccessfulEventProcessing() {
        PhotoUploadEvent event = new PhotoUploadEvent("lego-uploads-sandbox", "photos/nested/album/test.jpg");
        ImageMetadata metadata = metadata(
                "uuid-1",
                "3001",
                true,
                true,
                false,
                "Front view"
        );

        when(s3Service.getObject("lego-uploads-sandbox", "photos/nested/album/test.jpg"))
                .thenReturn(new ByteArrayInputStream(originalBytes));
        when(metadataExtractorService.extractMetadata(originalBytes))
                .thenReturn(metadata);
        when(photoFingerprintService.fingerprint(originalBytes))
                .thenReturn("md5-1");
        when(itemInventoryDao.findByUuid("uuid-1"))
                .thenReturn(Optional.of(itemInventory(999, "uuid-1")));
        when(itemInventoryPhotoDao.findByMd5("md5-1"))
                .thenReturn(Optional.empty());
        when(externalCatalogItemDao.findByExternalServiceIdAndExternalItemKey(BRICKLINK_SERVICE_ID, "3001"))
                .thenReturn(Optional.of(externalCatalogItem(123)));
        setGeneratedItemInventoryId(999);

        service.process(event);

        verify(s3Service).deleteObject("lego-uploads-sandbox", "photos/nested/album/test.jpg");
        verify(s3Service).deleteObject("lego-uploads-sandbox", "photos/nested/album/");
        verify(s3Service).deleteObject("lego-uploads-sandbox", "photos/nested/");
        verify(s3Service, never()).deleteObject("lego-uploads-sandbox", "photos/");
    }

    @Test
    void process_shouldFailBeforeDatabaseWriteWhenUploadFails() {
        PhotoUploadEvent event = new PhotoUploadEvent("bucket", "photos/photo.jpg");

        when(s3Service.getObject("bucket", "photos/photo.jpg"))
                .thenReturn(new ByteArrayInputStream(originalBytes));
        when(metadataExtractorService.extractMetadata(originalBytes))
                .thenReturn(metadata("uuid-1", "3001", null, null, null, null));
        when(photoFingerprintService.fingerprint(originalBytes))
                .thenReturn("md5-fail");
        when(itemInventoryDao.findByUuid("uuid-1"))
                .thenReturn(Optional.of(itemInventory(999, "uuid-1")));
        when(itemInventoryPhotoDao.findByMd5("md5-fail"))
                .thenReturn(Optional.empty());
        when(externalCatalogItemDao.findByExternalServiceIdAndExternalItemKey(BRICKLINK_SERVICE_ID, "3001"))
                .thenReturn(Optional.of(externalCatalogItem(123)));
        doThrow(new RuntimeException("upload failed"))
                .when(s3Service)
                .putObject(any(), any(), any(), anyLong(), any());

        assertThatThrownBy(() -> service.process(event))
                .isInstanceOf(PhotoProcessingException.class);

        verify(itemInventoryDao, never()).upsert(any());
        verify(s3Service, never()).copyObject(anyString(), anyString(), anyString(), anyString());
        verify(itemInventoryPhotoDao, never()).insertPhoto(
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                anyLong(),
                anyBoolean(),
                any(),
                any(PhotoStatus.class)
        );
        verify(photoMetricsService).incrementFailed("event");
    }

    @Test
    void process_shouldRollbackUploadedObjectWhenPhotoInsertFails() {
        PhotoUploadEvent event = new PhotoUploadEvent("bucket", "photos/photo.jpg");

        when(s3Service.getObject("bucket", "photos/photo.jpg"))
                .thenReturn(new ByteArrayInputStream(originalBytes));
        when(metadataExtractorService.extractMetadata(originalBytes))
                .thenReturn(metadata("uuid-1", "3001", null, null, null, null));
        when(photoFingerprintService.fingerprint(originalBytes))
                .thenReturn("md5-rollback");
        when(itemInventoryDao.findByUuid("uuid-1"))
                .thenReturn(Optional.of(itemInventory(999, "uuid-1")));
        when(itemInventoryPhotoDao.findByMd5("md5-rollback"))
                .thenReturn(Optional.empty());
        when(externalCatalogItemDao.findByExternalServiceIdAndExternalItemKey(BRICKLINK_SERVICE_ID, "3001"))
                .thenReturn(Optional.of(externalCatalogItem(123)));
        setGeneratedItemInventoryId(500);
        doThrow(new RuntimeException("db insert failed"))
                .when(itemInventoryPhotoDao)
                .insertPhoto(
                500,
                "md5-rollback",
                "metadata-hash",
                "photo.jpg",
                        "lego-photos-sandbox",
                        "3001/uuid-1/md5-rollback.jpg",
                        originalBytes.length,
                        false,
                        null,
                        PROCESSED
                );

        assertThatThrownBy(() -> service.process(event))
                .isInstanceOf(PhotoProcessingException.class);

        verify(s3Service).deleteObject("lego-photos-sandbox", "3001/uuid-1/md5-rollback.jpg");
        verify(s3Service, never()).copyObject(anyString(), anyString(), anyString(), anyString());
        verify(s3Service, never()).deleteObject("bucket", "photos/photo.jpg");
        verify(photoMetricsService).incrementFailed("event");
    }

    @Test
    void process_shouldNotSetPrimaryWhenPrimaryMetadataIsFalseOrAbsent() {
        PhotoUploadEvent event = new PhotoUploadEvent("bucket", "photos/photo.jpg");

        when(s3Service.getObject("bucket", "photos/photo.jpg"))
                .thenReturn(new ByteArrayInputStream(originalBytes));
        when(metadataExtractorService.extractMetadata(originalBytes))
                .thenReturn(metadata("uuid-1", "3001", false, null, null, null));
        when(photoFingerprintService.fingerprint(originalBytes))
                .thenReturn("md5");
        when(itemInventoryDao.findByUuid("uuid-1"))
                .thenReturn(Optional.of(itemInventory(999, "uuid-1")));
        when(itemInventoryPhotoDao.findByMd5("md5"))
                .thenReturn(Optional.empty());
        when(externalCatalogItemDao.findByExternalServiceIdAndExternalItemKey(BRICKLINK_SERVICE_ID, "3001"))
                .thenReturn(Optional.of(externalCatalogItem(123)));
        setGeneratedItemInventoryId(600);

        service.process(event);

        verify(itemInventoryPhotoDao, never()).setPrimaryPhoto(any(), any());
    }

    private void setGeneratedItemInventoryId(Integer itemInventoryId) {
        doAnswer(invocation -> {
            ItemInventory itemInventory = invocation.getArgument(0);
            itemInventory.setItemInventoryId(itemInventoryId);
            return itemInventory;
        }).when(itemInventoryDao).upsert(any(ItemInventory.class));
    }

    private ExternalCatalogItem externalCatalogItem(Integer externalCatalogItemId) {
        ExternalCatalogItem externalCatalogItem = new ExternalCatalogItem();
        externalCatalogItem.setExternalCatalogItemId(externalCatalogItemId);
        // As the catalog returns it: a BrickLink item carries the BrickLink service id.
        externalCatalogItem.setExternalServiceId(BRICKLINK_SERVICE_ID);
        externalCatalogItem.setExternalItemKey("3001");
        return externalCatalogItem;
    }

    private ItemInventory itemInventory(Integer itemInventoryId, String uuid) {
        ItemInventory itemInventory = new ItemInventory();
        itemInventory.setItemInventoryId(itemInventoryId);
        itemInventory.setUuid(uuid);
        return itemInventory;
    }

    private ItemInventoryPhoto photo(
            Integer itemInventoryPhotoId,
            Integer itemInventoryId,
            String md5,
            String fileName,
            String s3Bucket,
            String s3Key
    ) {
        return ItemInventoryPhoto.builder()
                .itemInventoryPhotoId(itemInventoryPhotoId)
                .itemInventoryId(itemInventoryId)
                .md5(md5)
                .metadataHash("metadata-hash")
                .fileName(fileName)
                .s3Bucket(s3Bucket)
                .s3Key(s3Key)
                .fileSize(1000L)
                .primary(false)
                .status(PROCESSED)
                .build();
    }

    private ImageMetadata metadata(
            String uuid,
            String externalCatalogItemNumber,
            Boolean primary,
            Boolean sealed,
            Boolean builtOnce,
            String caption
    ) {
        return metadata(
                uuid,
                externalCatalogItemNumber,
                primary,
                sealed,
                builtOnce,
                caption,
                ConditionEnum.M,
                ConditionEnum.E,
                ConditionEnum.G
        );
    }

    private ImageMetadata metadata(
            String uuid,
            String externalCatalogItemNumber,
            Boolean primary,
            Boolean sealed,
            Boolean builtOnce,
            String caption,
            ConditionEnum boxCondition,
            ConditionEnum instructionsCondition,
            ConditionEnum itemCondition
    ) {
        return new ImageMetadata(
                uuid,
                externalCatalogItemNumber,
                primary,
                sealed,
                builtOnce,
                boxCondition,
                instructionsCondition,
                itemCondition,
                caption
        );
    }

    /** Bytes that start like a JPEG file, followed by the given text. */
    private static byte[] jpeg(String content) {
        byte[] text = content.getBytes();
        byte[] bytes = new byte[text.length + 3];
        bytes[0] = (byte) 0xFF;
        bytes[1] = (byte) 0xD8;
        bytes[2] = (byte) 0xFF;
        System.arraycopy(text, 0, bytes, 3, text.length);
        return bytes;
    }
}
