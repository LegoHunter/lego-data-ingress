package io.legohunter.egress.imagehosting.repair;

import io.legohunter.data.dto.ItemInventoryPhoto;
import io.legohunter.egress.imagehosting.ImageHostingRetryTemplate;
import io.legohunter.egress.imagehosting.snapshot.DesiredImageHostingPhoto;
import io.legohunter.imaging.metadata.impl.MetadataExtractorService;
import io.legohunter.imaging.model.HostedPhoto;
import io.legohunter.imaging.model.PhotoServiceResponse;
import io.legohunter.imaging.model.SimplePhotoServiceRequest;
import io.legohunter.imaging.service.hosting.api.ImageHostingService;
import io.legohunter.ingress.s3.api.S3Service;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pairs the photos of an existing hosted album with an item's photos when neither the stored photo id nor the
 * title does. That is the case for an album made by the legacy system, whose photos are titled
 * {@code Title [DSC_6956.JPG]} and described {@code Description [DSC_6956.JPG]}.
 *
 * <p>Three keys are tried in order, each on the photos the earlier keys left over:
 * <ol>
 *   <li><b>File content</b>: the checksum of the hosted original equals the checksum of the stored file.</li>
 *   <li><b>File name</b>: the name inside the legacy brackets equals the stored file name, ignoring case and
 *       the extension.</li>
 *   <li><b>Capture time</b>: the camera time inside the hosted original equals the camera time inside the stored
 *       file. This is the key that survives a re-export of the same picture.</li>
 * </ol>
 *
 * <p>A key pairs two photos only when its value belongs to exactly one hosted photo and exactly one item photo.
 * Nothing is paired by position, so a photo no key identifies stays unmatched and is reported.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class HostedPhotoContentMatcher {
    private static final Pattern LEGACY_BRACKETED_NAME = Pattern.compile("(?i)^\\s*(?:Title|Description)\\s*\\[(.*)]\\s*$");

    private final Optional<ImageHostingService> imageHostingService;
    private final S3Service s3Service;
    private final MetadataExtractorService metadataExtractorService;
    private final ImageHostingRetryTemplate retryTemplate;

    /** How two photos were recognised as the same picture. */
    public enum MatchKey {
        FILE_CONTENT("fileContent"),
        FILE_NAME("fileName"),
        CAPTURE_TIME("captureTime");

        private final String attributeValue;

        MatchKey(String attributeValue) {
            this.attributeValue = attributeValue;
        }

        public String attributeValue() {
            return attributeValue;
        }
    }

    /**
     * @param hostedMd5 checksum of the hosted original; null when it could not be downloaded
     */
    public record PhotoMatch(
            DesiredImageHostingPhoto itemPhoto,
            HostedPhoto hostedPhoto,
            MatchKey matchedBy,
            String hostedMd5
    ) {
    }

    /**
     * @param matches             the pairs found
     * @param unmatchedReasons    hosted photo id to the reason no item photo was paired with it
     */
    public record MatchResult(List<PhotoMatch> matches, Map<String, String> unmatchedReasons) {
    }

    public MatchResult match(List<DesiredImageHostingPhoto> itemPhotos, List<HostedPhoto> hostedPhotos) {
        if (itemPhotos.isEmpty() || hostedPhotos.isEmpty()) {
            Map<String, String> reasons = new LinkedHashMap<>();
            hostedPhotos.forEach(photo -> reasons.put(photo.getId(), "The item has no photo left to pair it with"));
            return new MatchResult(List.of(), reasons);
        }

        List<DesiredImageHostingPhoto> remainingItemPhotos = new ArrayList<>(itemPhotos);
        List<HostedPhoto> remainingHostedPhotos = new ArrayList<>(hostedPhotos);
        List<PhotoMatch> matches = new ArrayList<>();

        Map<String, HostedOriginal> originals = new LinkedHashMap<>();
        for (HostedPhoto hostedPhoto : hostedPhotos) {
            originals.put(hostedPhoto.getId(), readHostedOriginal(hostedPhoto));
        }

        pair(
                MatchKey.FILE_CONTENT,
                remainingItemPhotos,
                remainingHostedPhotos,
                itemPhoto -> lowerCase(inventoryPhoto(itemPhoto).map(ItemInventoryPhoto::getMd5).orElse(null)),
                hostedPhoto -> lowerCase(originals.get(hostedPhoto.getId()).md5()),
                originals,
                matches
        );
        pair(
                MatchKey.FILE_NAME,
                remainingItemPhotos,
                remainingHostedPhotos,
                itemPhoto -> baseName(inventoryPhoto(itemPhoto).map(ItemInventoryPhoto::getFileName).orElse(null)),
                hostedPhoto -> legacyFileName(hostedPhoto).map(HostedPhotoContentMatcher::baseName).orElse(null),
                originals,
                matches
        );
        if (!remainingItemPhotos.isEmpty() && !remainingHostedPhotos.isEmpty()) {
            // Reading the stored files is the costly step, so it happens only for photos still unpaired.
            Map<Integer, LocalDateTime> itemCaptureTimes = new LinkedHashMap<>();
            for (DesiredImageHostingPhoto itemPhoto : remainingItemPhotos) {
                readStoredCaptureTime(itemPhoto)
                        .ifPresent(captureTime -> itemCaptureTimes.put(itemPhoto.getItemInventoryPhotoId(), captureTime));
            }
            pair(
                    MatchKey.CAPTURE_TIME,
                    remainingItemPhotos,
                    remainingHostedPhotos,
                    itemPhoto -> text(itemCaptureTimes.get(itemPhoto.getItemInventoryPhotoId())),
                    hostedPhoto -> text(originals.get(hostedPhoto.getId()).captureTime()),
                    originals,
                    matches
            );
        }

        Map<String, String> unmatchedReasons = new LinkedHashMap<>();
        for (HostedPhoto hostedPhoto : remainingHostedPhotos) {
            unmatchedReasons.put(hostedPhoto.getId(), unmatchedReason(hostedPhoto, originals.get(hostedPhoto.getId())));
        }
        return new MatchResult(matches, unmatchedReasons);
    }

    /** Pairs every key value held by exactly one item photo and exactly one hosted photo, and removes the pair. */
    private void pair(
            MatchKey key,
            List<DesiredImageHostingPhoto> remainingItemPhotos,
            List<HostedPhoto> remainingHostedPhotos,
            Function<DesiredImageHostingPhoto, String> itemValue,
            Function<HostedPhoto, String> hostedValue,
            Map<String, HostedOriginal> originals,
            List<PhotoMatch> matches
    ) {
        Map<String, List<DesiredImageHostingPhoto>> itemPhotosByValue = groupByValue(remainingItemPhotos, itemValue);
        Map<String, List<HostedPhoto>> hostedPhotosByValue = groupByValue(remainingHostedPhotos, hostedValue);

        for (Map.Entry<String, List<HostedPhoto>> entry : hostedPhotosByValue.entrySet()) {
            List<DesiredImageHostingPhoto> itemCandidates = itemPhotosByValue.getOrDefault(entry.getKey(), List.of());
            if (entry.getValue().size() != 1 || itemCandidates.size() != 1) {
                continue;
            }
            HostedPhoto hostedPhoto = entry.getValue().getFirst();
            DesiredImageHostingPhoto itemPhoto = itemCandidates.getFirst();
            matches.add(new PhotoMatch(itemPhoto, hostedPhoto, key, originals.get(hostedPhoto.getId()).md5()));
            remainingHostedPhotos.remove(hostedPhoto);
            remainingItemPhotos.remove(itemPhoto);
        }
    }

    private <T> Map<String, List<T>> groupByValue(List<T> photos, Function<T, String> value) {
        Map<String, List<T>> photosByValue = new LinkedHashMap<>();
        for (T photo : photos) {
            String key = value.apply(photo);
            if (key != null) {
                photosByValue.computeIfAbsent(key, ignored -> new ArrayList<>()).add(photo);
            }
        }
        return photosByValue;
    }

    private HostedOriginal readHostedOriginal(HostedPhoto hostedPhoto) {
        if (imageHostingService.isEmpty() || !hasText(hostedPhoto.getOriginalUrl())) {
            return HostedOriginal.unavailable("The host gave no original file to compare");
        }
        try {
            PhotoServiceResponse<byte[]> response = retryTemplate.execute(
                    "repairDownloadOriginal",
                    () -> imageHostingService.get().downloadOriginal(new SimplePhotoServiceRequest<>(hostedPhoto))
            ).response();
            if (response.isError() || response.get() == null) {
                log.warn("imageHosting.repair.originalDownload.failed photoId={} reason={}",
                        hostedPhoto.getId(), response.responseMessage());
                return HostedOriginal.unavailable("The original file could not be downloaded");
            }
            byte[] bytes = response.get();
            return new HostedOriginal(
                    metadataExtractorService.calculateMd5(bytes),
                    metadataExtractorService.extractCaptureTime(bytes).orElse(null),
                    null
            );
        } catch (RuntimeException e) {
            log.warn("imageHosting.repair.originalDownload.failed photoId={} reason={}", hostedPhoto.getId(), e.getMessage());
            return HostedOriginal.unavailable("The original file could not be downloaded");
        }
    }

    private Optional<LocalDateTime> readStoredCaptureTime(DesiredImageHostingPhoto itemPhoto) {
        if (!itemPhoto.hasS3Object()) {
            return Optional.empty();
        }
        ItemInventoryPhoto photo = itemPhoto.getInventoryPhoto();
        try (InputStream stream = s3Service.getObject(photo.getS3Bucket(), photo.getS3Key())) {
            return metadataExtractorService.extractCaptureTime(stream.readAllBytes());
        } catch (Exception e) {
            log.warn("imageHosting.repair.storedPhoto.unreadable itemInventoryPhotoId={} reason={}",
                    photo.getItemInventoryPhotoId(), e.getMessage());
            return Optional.empty();
        }
    }

    private String unmatchedReason(HostedPhoto hostedPhoto, HostedOriginal original) {
        if (original.unavailableReason() != null && legacyFileName(hostedPhoto).isEmpty()) {
            return original.unavailableReason() + ", and its title carries no file name";
        }
        if (original.unavailableReason() != null) {
            return original.unavailableReason() + ", and no item photo has its file name";
        }
        return "No single item photo has the same file content, file name or capture time";
    }

    /** The file name inside {@code Title [..]} or {@code Description [..]}, as the legacy system wrote it. */
    static Optional<String> legacyFileName(HostedPhoto hostedPhoto) {
        return bracketedName(hostedPhoto.getTitle()).or(() -> bracketedName(hostedPhoto.getDescription()));
    }

    private static Optional<String> bracketedName(String value) {
        if (value == null) {
            return Optional.empty();
        }
        Matcher matcher = LEGACY_BRACKETED_NAME.matcher(value);
        if (!matcher.matches() || matcher.group(1).isBlank()) {
            return Optional.empty();
        }
        return Optional.of(matcher.group(1).trim());
    }

    /** A file name without its folder and extension, in lower case: {@code DSC_6956.JPG} and {@code dsc_6956.jpg} agree. */
    static String baseName(String fileName) {
        if (fileName == null || fileName.isBlank()) {
            return null;
        }
        String name = fileName.trim();
        name = name.substring(Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\')) + 1);
        int extension = name.lastIndexOf('.');
        if (extension > 0) {
            name = name.substring(0, extension);
        }
        return name.isBlank() ? null : name.toLowerCase(Locale.ROOT);
    }

    private Optional<ItemInventoryPhoto> inventoryPhoto(DesiredImageHostingPhoto itemPhoto) {
        return Optional.ofNullable(itemPhoto.getInventoryPhoto());
    }

    private static String lowerCase(String value) {
        return value == null || value.isBlank() ? null : value.trim().toLowerCase(Locale.ROOT);
    }

    private static String text(LocalDateTime value) {
        return value == null ? null : value.toString();
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private record HostedOriginal(String md5, LocalDateTime captureTime, String unavailableReason) {
        private static HostedOriginal unavailable(String reason) {
            return new HostedOriginal(null, null, reason);
        }
    }
}
