package io.legohunter.egress.imagehosting.repair;

import io.legohunter.data.dto.ItemInventoryPhoto;
import io.legohunter.egress.imagehosting.ImageHostingRetryTemplate;
import io.legohunter.egress.imagehosting.ImageHostingSyncProperties;
import io.legohunter.egress.imagehosting.repair.HostedPhotoContentMatcher.MatchKey;
import io.legohunter.egress.imagehosting.repair.HostedPhotoContentMatcher.MatchResult;
import io.legohunter.egress.imagehosting.snapshot.DesiredImageHostingPhoto;
import io.legohunter.imaging.metadata.impl.MetadataExtractorService;
import io.legohunter.imaging.model.HostedPhoto;
import io.legohunter.imaging.model.PhotoServiceErrorType;
import io.legohunter.imaging.model.PhotoServiceRequest;
import io.legohunter.imaging.model.PhotoServiceResponse;
import io.legohunter.imaging.service.hosting.api.ImageHostingService;
import io.legohunter.ingress.s3.api.S3Service;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class HostedPhotoContentMatcherTest {
    private static final String BUCKET = "lego-photos";

    private ImageHostingService imageHostingService;
    private S3Service s3Service;
    private MetadataExtractorService metadataExtractorService;
    private HostedPhotoContentMatcher matcher;
    /** Original file per hosted photo id; a photo absent from the map fails to download. */
    private final Map<String, byte[]> hostedOriginals = new HashMap<>();

    @BeforeEach
    void setUp() {
        imageHostingService = mock(ImageHostingService.class);
        s3Service = mock(S3Service.class);
        metadataExtractorService = new FileTextMetadataExtractor();
        ImageHostingSyncProperties properties = new ImageHostingSyncProperties();
        properties.getSync().getRetry().setInitialBackoffMs(0L);
        matcher = new HostedPhotoContentMatcher(
                Optional.of(imageHostingService),
                s3Service,
                metadataExtractorService,
                new ImageHostingRetryTemplate(properties)
        );
        when(imageHostingService.downloadOriginal(any())).thenAnswer(invocation -> {
            PhotoServiceRequest<HostedPhoto> request = invocation.getArgument(0);
            byte[] bytes = hostedOriginals.get(request.get().getId());
            return bytes == null ? error("download failed") : response(bytes);
        });
    }

    @Test
    void pairsALegacyPhotoWithTheItemPhotoThatHoldsTheSameFile() {
        byte[] file = file("pixels-front", "2019-11-14T02:48:00");
        hostedOriginals.put("flickr-1", file);
        DesiredImageHostingPhoto itemPhoto = itemPhoto(11, "0bb8e109.jpg", md5(file));

        MatchResult result = matcher.match(List.of(itemPhoto), List.of(legacyPhoto("flickr-1", "DSC_3581.JPG")));

        assertThat(result.matches())
                .extracting(match -> match.itemPhoto().getItemInventoryPhotoId(), match -> match.hostedPhoto().getId(),
                        HostedPhotoContentMatcher.PhotoMatch::matchedBy, HostedPhotoContentMatcher.PhotoMatch::hostedMd5)
                .containsExactly(tuple(11, "flickr-1", MatchKey.FILE_CONTENT, md5(file)));
        assertThat(result.unmatchedReasons()).isEmpty();
        // The file content settled it, so the stored file is never read for its capture time.
        verify(s3Service, never()).getObject(anyString(), anyString());
    }

    @Test
    void pairsALegacyPhotoByTheFileNameInsideItsTitleIgnoringCaseAndExtension() {
        hostedOriginals.put("flickr-1", file("legacy-pixels-front", null));
        hostedOriginals.put("flickr-2", file("legacy-pixels-back", null));
        DesiredImageHostingPhoto front = itemPhoto(11, "dsc_3581.jpg", "md5-of-the-re-export-front");
        DesiredImageHostingPhoto back = itemPhoto(12, "DSC_3582.jpeg", "md5-of-the-re-export-back");

        MatchResult result = matcher.match(
                List.of(front, back),
                List.of(legacyPhoto("flickr-2", "DSC_3582.JPG"), legacyPhoto("flickr-1", "DSC_3581.JPG"))
        );

        assertThat(result.matches())
                .extracting(match -> match.itemPhoto().getItemInventoryPhotoId(), match -> match.hostedPhoto().getId(),
                        HostedPhotoContentMatcher.PhotoMatch::matchedBy)
                .containsExactlyInAnyOrder(
                        tuple(11, "flickr-1", MatchKey.FILE_NAME),
                        tuple(12, "flickr-2", MatchKey.FILE_NAME)
                );
        // The checksum of what the host really holds travels with the match, so the sync can replace the file.
        assertThat(result.matches())
                .extracting(HostedPhotoContentMatcher.PhotoMatch::hostedMd5)
                .containsExactlyInAnyOrder(md5(file("legacy-pixels-front", null)), md5(file("legacy-pixels-back", null)));
    }

    @Test
    void pairsAReExportedPhotoByItsCaptureTimeWhenFileAndNameBothDiffer() {
        hostedOriginals.put("flickr-1", file("legacy-pixels-front", "2019-11-14T02:48:00"));
        hostedOriginals.put("flickr-2", file("legacy-pixels-back", "2019-11-14T02:48:25"));
        DesiredImageHostingPhoto back = storedItemPhoto(12, "2bf047d1.jpg", file("re-export-back", "2019-11-14T02:48:25"));
        DesiredImageHostingPhoto front = storedItemPhoto(11, "0bb8e109.jpg", file("re-export-front", "2019-11-14T02:48:00"));

        MatchResult result = matcher.match(
                List.of(back, front),
                List.of(legacyPhoto("flickr-1", "DSC_3581.JPG"), legacyPhoto("flickr-2", "DSC_3582.JPG"))
        );

        assertThat(result.matches())
                .extracting(match -> match.itemPhoto().getItemInventoryPhotoId(), match -> match.hostedPhoto().getId(),
                        HostedPhotoContentMatcher.PhotoMatch::matchedBy)
                .containsExactlyInAnyOrder(
                        tuple(11, "flickr-1", MatchKey.CAPTURE_TIME),
                        tuple(12, "flickr-2", MatchKey.CAPTURE_TIME)
                );
        assertThat(result.unmatchedReasons()).isEmpty();
    }

    @Test
    void leavesPhotosUnmatchedWhenTwoShareACaptureTimeInsteadOfGuessing() {
        hostedOriginals.put("flickr-1", file("legacy-pixels-a", "2019-11-14T02:48:00"));
        hostedOriginals.put("flickr-2", file("legacy-pixels-b", "2019-11-14T02:48:00"));
        DesiredImageHostingPhoto first = storedItemPhoto(11, "0bb8e109.jpg", file("re-export-a", "2019-11-14T02:48:00"));
        DesiredImageHostingPhoto second = storedItemPhoto(12, "2bf047d1.jpg", file("re-export-b", "2019-11-14T02:48:00"));

        MatchResult result = matcher.match(
                List.of(first, second),
                List.of(legacyPhoto("flickr-1", "DSC_3581.JPG"), legacyPhoto("flickr-2", "DSC_3582.JPG"))
        );

        assertThat(result.matches()).isEmpty();
        assertThat(result.unmatchedReasons())
                .containsOnlyKeys("flickr-1", "flickr-2")
                .containsEntry("flickr-1", "No single item photo has the same file content, file name or capture time");
    }

    @Test
    void neverPairsByPositionWhenNoKeyIdentifiesThePhotos() {
        hostedOriginals.put("flickr-1", file("legacy-pixels-a", null));
        hostedOriginals.put("flickr-2", file("legacy-pixels-b", null));
        DesiredImageHostingPhoto first = storedItemPhoto(11, "0bb8e109.jpg", file("re-export-a", null));
        DesiredImageHostingPhoto second = storedItemPhoto(12, "2bf047d1.jpg", file("re-export-b", null));

        MatchResult result = matcher.match(
                List.of(first, second),
                List.of(legacyPhoto("flickr-1", "DSC_3581.JPG"), legacyPhoto("flickr-2", "DSC_3582.JPG"))
        );

        assertThat(result.matches()).isEmpty();
        assertThat(result.unmatchedReasons()).containsOnlyKeys("flickr-1", "flickr-2");
    }

    @Test
    void stillPairsByFileNameWhenTheOriginalCannotBeDownloaded() {
        DesiredImageHostingPhoto front = itemPhoto(11, "DSC_3581.jpg", "md5-front");
        DesiredImageHostingPhoto back = itemPhoto(12, "0bb8e109.jpg", "md5-back");

        MatchResult result = matcher.match(
                List.of(front, back),
                List.of(legacyPhoto("flickr-1", "DSC_3581.JPG"), legacyPhoto("flickr-2", "DSC_3582.JPG"))
        );

        assertThat(result.matches())
                .extracting(match -> match.itemPhoto().getItemInventoryPhotoId(), match -> match.hostedPhoto().getId(),
                        HostedPhotoContentMatcher.PhotoMatch::matchedBy, HostedPhotoContentMatcher.PhotoMatch::hostedMd5)
                .containsExactly(tuple(11, "flickr-1", MatchKey.FILE_NAME, null));
        assertThat(result.unmatchedReasons())
                .containsOnlyKeys("flickr-2")
                .containsEntry("flickr-2", "The original file could not be downloaded, and no item photo has its file name");
    }

    @Test
    void reportsAHostedPhotoThatHasNoOriginalFileAndNoFileNameInItsTitle() {
        HostedPhoto hostedPhoto = HostedPhoto.builder().id("flickr-1").title("A photo someone added by hand").build();

        MatchResult result = matcher.match(List.of(itemPhoto(11, "0bb8e109.jpg", "md5-front")), List.of(hostedPhoto));

        assertThat(result.matches()).isEmpty();
        assertThat(result.unmatchedReasons())
                .containsEntry("flickr-1", "The host gave no original file to compare, and its title carries no file name");
        verify(imageHostingService, never()).downloadOriginal(any());
    }

    @Test
    void readsNothingWhenTheItemHasNoPhotoLeftToPair() {
        MatchResult result = matcher.match(List.of(), List.of(legacyPhoto("flickr-1", "DSC_3581.JPG")));

        assertThat(result.matches()).isEmpty();
        assertThat(result.unmatchedReasons()).containsEntry("flickr-1", "The item has no photo left to pair it with");
        verify(imageHostingService, never()).downloadOriginal(any());
    }

    @Test
    void readsTheFileNameFromALegacyTitleOrDescription() {
        assertThat(HostedPhotoContentMatcher.legacyFileName(
                HostedPhoto.builder().title("Title [DSC_6956.JPG]").build())).contains("DSC_6956.JPG");
        assertThat(HostedPhotoContentMatcher.legacyFileName(
                HostedPhoto.builder().title("Front view").description("Description [DSC_6956.JPG]").build()))
                .contains("DSC_6956.JPG");
        assertThat(HostedPhotoContentMatcher.legacyFileName(
                HostedPhoto.builder().title("Front view").description("Box front").build())).isEmpty();
        assertThat(HostedPhotoContentMatcher.baseName("photos/DSC_6956.JPG")).isEqualTo("dsc_6956");
        assertThat(HostedPhotoContentMatcher.baseName(" ")).isNull();
    }

    private DesiredImageHostingPhoto itemPhoto(Integer id, String fileName, String md5) {
        return DesiredImageHostingPhoto.builder()
                .inventoryPhoto(ItemInventoryPhoto.builder()
                        .itemInventoryPhotoId(id)
                        .itemInventoryId(100)
                        .fileName(fileName)
                        .md5(md5)
                        .build())
                .build();
    }

    /** An item photo whose file is in the object store, so its capture time can be read. */
    private DesiredImageHostingPhoto storedItemPhoto(Integer id, String fileName, byte[] storedFile) {
        String key = "item/" + fileName;
        when(s3Service.getObject(BUCKET, key)).thenAnswer(invocation -> new ByteArrayInputStream(storedFile));
        return DesiredImageHostingPhoto.builder()
                .inventoryPhoto(ItemInventoryPhoto.builder()
                        .itemInventoryPhotoId(id)
                        .itemInventoryId(100)
                        .fileName(fileName)
                        .md5(md5(storedFile))
                        .s3Bucket(BUCKET)
                        .s3Key(key)
                        .build())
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

    /** A stand-in for a picture file: its pixels and, after a bar, the camera time written inside it. */
    private static byte[] file(String pixels, String captureTime) {
        return (pixels + "|" + (captureTime == null ? "" : captureTime)).getBytes(StandardCharsets.UTF_8);
    }

    private String md5(byte[] file) {
        return metadataExtractorService.calculateMd5(file);
    }

    private static class FileTextMetadataExtractor extends MetadataExtractorService {
        @Override
        public Optional<LocalDateTime> extractCaptureTime(byte[] bytes) {
            String text = new String(bytes, StandardCharsets.UTF_8);
            String captureTime = text.substring(text.indexOf('|') + 1);
            return captureTime.isEmpty() ? Optional.empty() : Optional.of(LocalDateTime.parse(captureTime));
        }
    }

    private static <T> PhotoServiceResponse<T> response(T value) {
        return new TestPhotoServiceResponse<>(value, false, null, null, PhotoServiceErrorType.UNKNOWN);
    }

    private static <T> PhotoServiceResponse<T> error(String message) {
        return new TestPhotoServiceResponse<>(null, true, 404, message, PhotoServiceErrorType.PHOTO_NOT_FOUND);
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
