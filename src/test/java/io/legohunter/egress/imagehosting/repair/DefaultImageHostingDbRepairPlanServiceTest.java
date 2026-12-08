package io.legohunter.egress.imagehosting.repair;

import io.legohunter.data.dto.ItemInventoryPhoto;
import io.legohunter.data.dto.ItemInventory;
import io.legohunter.egress.imagehosting.ImageHostingRetryTemplate;
import io.legohunter.egress.imagehosting.ImageHostingSyncMetricsService;
import io.legohunter.egress.imagehosting.ImageHostingSyncProperties;
import io.legohunter.egress.imagehosting.publishing.ImageHostingPublishingPolicy;
import io.legohunter.egress.imagehosting.snapshot.DesiredImageHostingAlbum;
import io.legohunter.egress.imagehosting.snapshot.DesiredImageHostingPhoto;
import io.legohunter.egress.imagehosting.snapshot.ImageHostingDesiredStateReader;
import io.legohunter.egress.imagehosting.snapshot.ImageHostingDesiredStateRequest;
import io.legohunter.egress.imagehosting.snapshot.ImageHostingDesiredStateSnapshot;
import io.legohunter.imaging.metadata.impl.MetadataExtractorService;
import io.legohunter.imaging.model.HostedAlbum;
import io.legohunter.imaging.model.HostedAlbumPage;
import io.legohunter.imaging.model.HostedPhoto;
import io.legohunter.imaging.model.HostedPhotoPage;
import io.legohunter.imaging.model.PhotoServiceErrorType;
import io.legohunter.imaging.model.PhotoServiceRequest;
import io.legohunter.imaging.model.PhotoServiceResponse;
import io.legohunter.imaging.service.hosting.api.ImageHostingService;
import io.legohunter.imaging.service.sync.model.SyncActionSafety;
import io.legohunter.imaging.service.sync.model.SyncActionType;
import io.legohunter.imaging.service.sync.model.SyncPlan;
import io.legohunter.ingress.s3.api.S3Service;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static io.legohunter.egress.imagehosting.repair.ImageHostingDbRepairAttributes.MATCHED_BY;
import static io.legohunter.egress.imagehosting.repair.ImageHostingDbRepairAttributes.REMOTE_ADOPTION_AMBIGUOUS;
import static io.legohunter.egress.imagehosting.repair.ImageHostingDbRepairAttributes.REMOTE_ADOPTION_FAILED;
import static io.legohunter.egress.imagehosting.repair.ImageHostingDbRepairAttributes.REMOTE_ADOPTION_NOT_FOUND;
import static io.legohunter.egress.imagehosting.repair.ImageHostingDbRepairAttributes.REMOTE_ADOPTION_STATUS;
import static io.legohunter.egress.imagehosting.repair.ImageHostingDbRepairAttributes.REMOTE_MD5;
import static io.legohunter.egress.imagehosting.repair.ImageHostingDbRepairAttributes.UNMATCHED_REMOTE_PHOTOS;

class DefaultImageHostingDbRepairPlanServiceTest {
    private static final int FLICKR_SERVICE_ID = 10;

    private ImageHostingDesiredStateReader desiredStateReader;
    private ImageHostingService imageHostingService;
    private SimpleMeterRegistry meterRegistry;
    private S3Service s3Service;
    private DefaultImageHostingDbRepairPlanService service;

    @BeforeEach
    void setUp() {
        desiredStateReader = mock(ImageHostingDesiredStateReader.class);
        imageHostingService = mock(ImageHostingService.class);
        meterRegistry = new SimpleMeterRegistry();
        ImageHostingSyncProperties properties = new ImageHostingSyncProperties();
        properties.getSync().getRetry().setInitialBackoffMs(0L);
        s3Service = mock(S3Service.class);
        ImageHostingRetryTemplate retryTemplate = new ImageHostingRetryTemplate(properties);
        service = new DefaultImageHostingDbRepairPlanService(
                desiredStateReader,
                Optional.of(imageHostingService),
                retryTemplate,
                new ImageHostingPublishingPolicy(properties),
                new ImageHostingSyncMetricsService(meterRegistry),
                new HostedPhotoContentMatcher(
                        Optional.of(imageHostingService),
                        s3Service,
                        new MetadataExtractorService(),
                        retryTemplate
                )
        );
    }

    @Test
    void planPairsThePhotosOfALegacyTitledAlbumByFileContentAndFileName() {
        MetadataExtractorService metadata = new MetadataExtractorService();
        byte[] sameFile = "the file both systems hold".getBytes(StandardCharsets.UTF_8);
        byte[] legacyFile = "the file only the legacy system uploaded".getBytes(StandardCharsets.UTF_8);
        when(desiredStateReader.read(any())).thenReturn(ImageHostingDesiredStateSnapshot.builder()
                .provider("flickr")
                .externalServiceId(FLICKR_SERVICE_ID)
                .inventory(inventory())
                .album(DesiredImageHostingAlbum.builder().desiredTitle("6355-1 - Derby Trotter").build())
                .photo(DesiredImageHostingPhoto.builder()
                        .inventoryPhoto(ItemInventoryPhoto.builder()
                                .itemInventoryPhotoId(11)
                                .itemInventoryId(100)
                                .fileName("0bb8e109-85ef-4621-b9e8-151a40134ccb.jpg")
                                .md5(metadata.calculateMd5(sameFile))
                                .primary(true)
                                .build())
                        .build())
                .photo(DesiredImageHostingPhoto.builder()
                        .inventoryPhoto(ItemInventoryPhoto.builder()
                                .itemInventoryPhotoId(12)
                                .itemInventoryId(100)
                                .fileName("dsc_3582.jpg")
                                .md5("md5-of-a-re-export")
                                .primary(false)
                                .build())
                        .build())
                .build());
        when(imageHostingService.listAlbums(any())).thenReturn(response(HostedAlbumPage.builder()
                .album(remoteAlbum("album-100", "6355-1 - Derby Trotter", "inventory-uuid"))
                .page(1)
                .pages(1)
                .build()));
        when(imageHostingService.listAlbumPhotos(any())).thenReturn(response(HostedPhotoPage.builder()
                .photo(legacyPhoto("photo-11", "DSC_3581.JPG"))
                .photo(legacyPhoto("photo-12", "DSC_3582.JPG"))
                .page(1)
                .pages(1)
                .build()));
        when(imageHostingService.downloadOriginal(any())).thenAnswer(invocation -> {
            PhotoServiceRequest<HostedPhoto> request = invocation.getArgument(0);
            return response("photo-11".equals(request.get().getId()) ? sameFile : legacyFile);
        });

        SyncPlan plan = service.plan(ImageHostingDbRepairPlanRequest.builder().itemInventoryId(100).build());

        assertThat(plan.getActions())
                .extracting(action -> action.getType(), action -> action.getSafety())
                .containsExactly(
                        tuple(SyncActionType.REPAIR_ALBUM_ID, SyncActionSafety.SAFE_AUTOMATIC),
                        tuple(SyncActionType.REPAIR_PHOTO_ID, SyncActionSafety.SAFE_AUTOMATIC),
                        tuple(SyncActionType.REPAIR_PHOTO_ID, SyncActionSafety.SAFE_AUTOMATIC),
                        tuple(SyncActionType.UPDATE_ALBUM_MEMBERSHIP, SyncActionSafety.SAFE_AUTOMATIC)
                );
        assertThat(plan.getActions().get(1).getAttributes())
                .containsEntry("itemInventoryPhotoId", "11")
                .containsEntry("remotePhotoId", "photo-11")
                .containsEntry("remoteTitle", "Title [DSC_3581.JPG]")
                .containsEntry(MATCHED_BY, "fileContent")
                .containsEntry(REMOTE_MD5, metadata.calculateMd5(sameFile));
        assertThat(plan.getActions().get(2).getAttributes())
                .containsEntry("itemInventoryPhotoId", "12")
                .containsEntry("remotePhotoId", "photo-12")
                .containsEntry(MATCHED_BY, "fileName")
                .containsEntry(REMOTE_MD5, metadata.calculateMd5(legacyFile));
        assertThat(plan.getActions().getLast().getAttributes())
                .containsEntry("remotePhotoIds", "photo-11,photo-12");
    }

    @Test
    void planLinksTheLegacyPhotosItCanPairAndReportsTheRestWithoutGuessing() {
        when(desiredStateReader.read(any())).thenReturn(ImageHostingDesiredStateSnapshot.builder()
                .provider("flickr")
                .externalServiceId(FLICKR_SERVICE_ID)
                .inventory(inventory())
                .album(DesiredImageHostingAlbum.builder().desiredTitle("6355-1 - Derby Trotter").build())
                .photo(DesiredImageHostingPhoto.builder()
                        .inventoryPhoto(ItemInventoryPhoto.builder()
                                .itemInventoryPhotoId(11)
                                .itemInventoryId(100)
                                .fileName("DSC_3581.jpg")
                                .md5("md5-11")
                                .build())
                        .build())
                .photo(DesiredImageHostingPhoto.builder()
                        .inventoryPhoto(ItemInventoryPhoto.builder()
                                .itemInventoryPhotoId(12)
                                .itemInventoryId(100)
                                .fileName("0bb8e109-85ef-4621-b9e8-151a40134ccb.jpg")
                                .md5("md5-12")
                                .build())
                        .build())
                .build());
        when(imageHostingService.listAlbums(any())).thenReturn(response(HostedAlbumPage.builder()
                .album(remoteAlbum("album-100", "6355-1 - Derby Trotter", "inventory-uuid"))
                .page(1)
                .pages(1)
                .build()));
        when(imageHostingService.listAlbumPhotos(any())).thenReturn(response(HostedPhotoPage.builder()
                .photo(legacyPhoto("photo-11", "DSC_3581.JPG"))
                .photo(legacyPhoto("photo-12", "DSC_3582.JPG"))
                .page(1)
                .pages(1)
                .build()));
        when(imageHostingService.downloadOriginal(any())).thenReturn(error("Flickr is unavailable"));

        SyncPlan plan = service.plan(ImageHostingDbRepairPlanRequest.builder().itemInventoryId(100).build());

        assertThat(plan.getActions())
                .extracting(action -> action.getType(), action -> action.getSafety())
                .containsExactly(
                        tuple(SyncActionType.REPAIR_ALBUM_ID, SyncActionSafety.SAFE_AUTOMATIC),
                        tuple(SyncActionType.REPAIR_PHOTO_ID, SyncActionSafety.SAFE_AUTOMATIC),
                        tuple(SyncActionType.UPDATE_ALBUM_MEMBERSHIP, SyncActionSafety.BLOCKED)
                );
        assertThat(plan.getActions().get(1).getAttributes())
                .containsEntry("itemInventoryPhotoId", "11")
                .containsEntry("remotePhotoId", "photo-11")
                .containsEntry(MATCHED_BY, "fileName")
                .doesNotContainKey(REMOTE_MD5);
        assertThat(plan.getActions().getLast().getAttributes())
                .containsEntry("unmatchedRemotePhotoIds", "photo-12")
                .containsEntry(
                        UNMATCHED_REMOTE_PHOTOS,
                        "photo-12 [Title [DSC_3582.JPG]]: The original file could not be downloaded, "
                                + "and no item photo has its file name"
                );
    }

    @Test
    void planRepairsMissingAlbumPhotoIdsAndMembershipFromUniqueRemoteMatches() {
        when(desiredStateReader.read(any())).thenReturn(desiredStateWithoutExternalIds());
        when(imageHostingService.listAlbums(any())).thenReturn(response(HostedAlbumPage.builder()
                .album(remoteAlbum("album-099", "4558-1 - Metroliner"))
                .album(remoteAlbum("album-100", "4558-1 - Metroliner", "Generated.\n\nItem reference: inventory-uuid"))
                .page(1)
                .pages(1)
                .build()));
        when(imageHostingService.listAlbumPhotos(any())).thenReturn(response(HostedPhotoPage.builder()
                .photo(remotePhoto("photo-11", "Front caption", true))
                .photo(remotePhoto("photo-12", "Detail caption", false))
                .page(1)
                .pages(1)
                .build()));

        SyncPlan plan = service.plan(ImageHostingDbRepairPlanRequest.builder()
                .itemInventoryId(100)
                .build());

        assertThat(plan.getPlanId()).startsWith("image-hosting-repair-flickr-100-");
        assertThat(plan.getActions())
                .extracting(action -> action.getType())
                .containsExactly(
                        SyncActionType.REPAIR_ALBUM_ID,
                        SyncActionType.REPAIR_PHOTO_ID,
                        SyncActionType.REPAIR_PHOTO_ID,
                        SyncActionType.UPDATE_ALBUM_MEMBERSHIP
                );
        assertThat(plan.getActions())
                .extracting(action -> action.getSafety())
                .containsExactly(
                        SyncActionSafety.SAFE_AUTOMATIC,
                        SyncActionSafety.SAFE_AUTOMATIC,
                        SyncActionSafety.SAFE_AUTOMATIC,
                        SyncActionSafety.SAFE_AUTOMATIC
                );
        assertThat(plan.getActions().getFirst().getAttributes())
                .containsEntry("remoteAlbumId", "album-100")
                .containsEntry("remoteAlbumUrl", "https://flickr.example/albums/album-100");
        assertThat(plan.getActions().get(1).getAttributes())
                .containsEntry("itemInventoryPhotoId", "11")
                .containsEntry("remotePhotoId", "photo-11");
        assertThat(plan.getActions().getLast().getAttributes())
                .containsEntry("remotePhotoIds", "photo-11,photo-12")
                .containsEntry("remotePrimaryPhotoId", "photo-11");
    }

    @Test
    void planAdoptsALegacyAlbumWhoseDescriptionIsTheItemUuid() {
        when(desiredStateReader.read(any())).thenReturn(desiredStateWithoutExternalIds());
        when(imageHostingService.listAlbums(any())).thenReturn(response(HostedAlbumPage.builder()
                .album(remoteAlbum("album-100", "A title the legacy system chose", "inventory-uuid"))
                .page(1)
                .pages(1)
                .build()));
        when(imageHostingService.listAlbumPhotos(any())).thenReturn(response(HostedPhotoPage.builder()
                .page(1)
                .pages(1)
                .build()));

        SyncPlan plan = service.plan(ImageHostingDbRepairPlanRequest.builder()
                .itemInventoryId(100)
                .build());

        assertThat(plan.getActions().getFirst())
                .extracting(action -> action.getType(), action -> action.getSafety())
                .containsExactly(SyncActionType.REPAIR_ALBUM_ID, SyncActionSafety.SAFE_AUTOMATIC);
        assertThat(plan.getActions().getFirst().getAttributes()).containsEntry("remoteAlbumId", "album-100");
    }

    @Test
    void planDoesNotAdoptAnAlbumThatOnlySharesTheTitle() {
        // Another copy of the same set already has an album: same title, another item's UUID.
        when(desiredStateReader.read(any())).thenReturn(desiredStateWithoutExternalIds());
        when(imageHostingService.listAlbums(any())).thenReturn(response(HostedAlbumPage.builder()
                .album(remoteAlbum("album-100", "4558-1 - Metroliner", "Generated.\n\nItem reference: other-copy-uuid"))
                .album(remoteAlbum("album-101", "4558-1 - Metroliner", "inventory-uuid-of-a-third-copy"))
                .page(1)
                .pages(1)
                .build()));

        SyncPlan plan = service.plan(ImageHostingDbRepairPlanRequest.builder()
                .itemInventoryId(100)
                .build());

        assertThat(plan.getActions()).hasSize(1);
        assertThat(plan.getActions().getFirst().getAttributes())
                .containsEntry(REMOTE_ADOPTION_STATUS, REMOTE_ADOPTION_NOT_FOUND);
    }

    @Test
    void planBlocksWhenSeveralRemoteAlbumsCarryTheItemUuid() {
        when(desiredStateReader.read(any())).thenReturn(desiredStateWithoutExternalIds());
        when(imageHostingService.listAlbums(any())).thenReturn(response(HostedAlbumPage.builder()
                .album(remoteAlbum("album-100", "4558-1 - Metroliner", "inventory-uuid"))
                .album(remoteAlbum("album-101", "Renamed album", "Generated.\n\nItem reference: inventory-uuid"))
                .page(1)
                .pages(1)
                .build()));

        SyncPlan plan = service.plan(ImageHostingDbRepairPlanRequest.builder()
                .itemInventoryId(100)
                .build());

        assertThat(plan.getActions()).hasSize(1);
        assertThat(plan.getActions().getFirst())
                .extracting(
                        action -> action.getType(),
                        action -> action.getSafety(),
                        action -> action.getDescription()
                )
                .containsExactly(
                        SyncActionType.REPAIR_ALBUM_ID,
                        SyncActionSafety.BLOCKED,
                        "Multiple remote Flickr albums carry this item's UUID; repair is ambiguous"
                );
        assertThat(plan.getActions().getFirst().getAttributes())
                .containsEntry("matchingRemoteAlbumIds", "album-100,album-101")
                .containsEntry(REMOTE_ADOPTION_STATUS, REMOTE_ADOPTION_AMBIGUOUS);
        assertThat(meterRegistry.counter(
                "image_hosting_album_adoption",
                "provider", "flickr",
                "result", "ambiguous"
        ).count()).isEqualTo(1.0);
    }

    @Test
    void planBuildsBlockedActionWhenProviderReadFails() {
        when(desiredStateReader.read(any())).thenReturn(desiredStateWithoutExternalIds());
        when(imageHostingService.listAlbums(any())).thenReturn(error("Flickr unavailable"));

        SyncPlan plan = service.plan(ImageHostingDbRepairPlanRequest.builder()
                .itemInventoryId(100)
                .build());

        assertThat(plan.getActions()).hasSize(1);
        assertThat(plan.getActions().getFirst())
                .extracting(action -> action.getType(), action -> action.getSafety())
                .containsExactly(SyncActionType.REPAIR_ALBUM_ID, SyncActionSafety.BLOCKED);
        assertThat(plan.getActions().getFirst().getAttributes().get("failureMessages"))
                .startsWith("Flickr unavailable");
        assertThat(plan.getActions().getFirst().getAttributes())
                .containsEntry(REMOTE_ADOPTION_STATUS, REMOTE_ADOPTION_FAILED);
        assertThat(meterRegistry.counter(
                "image_hosting_album_adoption",
                "provider", "flickr",
                "result", "failed"
        ).count()).isEqualTo(1.0);
    }

    @Test
    void planRecordsNoMatchMetricWhenRemoteAlbumAdoptionFindsNoMatch() {
        when(desiredStateReader.read(any())).thenReturn(desiredStateWithoutExternalIds());
        when(imageHostingService.listAlbums(any())).thenReturn(response(HostedAlbumPage.builder()
                .album(remoteAlbum("album-200", "Other album"))
                .page(1)
                .pages(1)
                .build()));

        SyncPlan plan = service.plan(ImageHostingDbRepairPlanRequest.builder()
                .itemInventoryId(100)
                .build());

        assertThat(plan.getActions()).hasSize(1);
        assertThat(plan.getActions().getFirst().getAttributes())
                .containsEntry(REMOTE_ADOPTION_STATUS, REMOTE_ADOPTION_NOT_FOUND);
        assertThat(meterRegistry.counter(
                "image_hosting_album_adoption",
                "provider", "flickr",
                "result", "no_match"
        ).count()).isEqualTo(1.0);
    }

    private static ImageHostingDesiredStateSnapshot desiredStateWithoutExternalIds() {
        return ImageHostingDesiredStateSnapshot.builder()
                .provider("flickr")
                .externalServiceId(FLICKR_SERVICE_ID)
                .inventory(inventory())
                .album(DesiredImageHostingAlbum.builder()
                        .desiredTitle("4558-1 - Metroliner")
                        .desiredDescription("Generated description")
                        .build())
                .photo(DesiredImageHostingPhoto.builder()
                        .inventoryPhoto(photo(11, "Front caption", true))
                        .build())
                .photo(DesiredImageHostingPhoto.builder()
                        .inventoryPhoto(photo(12, "Detail caption", false))
                        .build())
                .build();
    }

    private static ItemInventoryPhoto photo(Integer itemInventoryPhotoId, String caption, boolean primary) {
        return ItemInventoryPhoto.builder()
                .itemInventoryPhotoId(itemInventoryPhotoId)
                .itemInventoryId(100)
                .fileName("photo-%s.jpg".formatted(itemInventoryPhotoId))
                .caption(caption)
                .primary(primary)
                .build();
    }

    private static ItemInventory inventory() {
        ItemInventory inventory = new ItemInventory();
        inventory.setItemInventoryId(100);
        inventory.setUuid("inventory-uuid");
        return inventory;
    }

    private static HostedAlbum remoteAlbum(String id, String title) {
        return remoteAlbum(id, title, "Remote description");
    }

    private static HostedAlbum remoteAlbum(String id, String title, String description) {
        return HostedAlbum.builder()
                .id(id)
                .url("https://flickr.example/albums/" + id)
                .title(title)
                .description(description)
                .primaryPhotoId("photo-11")
                .build();
    }

    private static HostedPhoto legacyPhoto(String id, String fileName) {
        return HostedPhoto.builder()
                .id(id)
                .title("Title [%s]".formatted(fileName))
                .description("Description [%s]".formatted(fileName))
                .url("https://flickr.example/photos/" + id)
                .originalUrl("https://live.staticflickr.com/65535/%s_secret_o.jpg".formatted(id))
                .build();
    }

    private static HostedPhoto remotePhoto(String id, String title, boolean primary) {
        return HostedPhoto.builder()
                .id(id)
                .title(title)
                .description(title)
                .url("https://flickr.example/photos/" + id)
                .primary(primary)
                .build();
    }

    private static <T> PhotoServiceResponse<T> response(T value) {
        return new TestPhotoServiceResponse<>(value, false, null, null, PhotoServiceErrorType.UNKNOWN);
    }

    private static <T> PhotoServiceResponse<T> error(String message) {
        return new TestPhotoServiceResponse<>(null, true, 503, message, PhotoServiceErrorType.SERVICE_UNAVAILABLE);
    }

    private record TestPhotoServiceResponse<T>(
            T value,
            boolean error,
            Integer responseCode,
            String responseMessage,
            PhotoServiceErrorType errorType
    ) implements PhotoServiceResponse<T> {
        @Override
        public boolean isError() {
            return error;
        }

        @Override
        public T get() {
            return value;
        }

        @Override
        public void accept(T value) {
        }
    }
}
