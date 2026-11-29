package io.legohunter.ingress.source.lego.woodentoys.load;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.legohunter.ingress.source.lego.woodentoys.capture.WoodenToysCaptureFile;

import java.time.Instant;
import java.util.List;

/**
 * One message of the load of a wooden toys catalog capture. The listener that reads a capture file sends one per
 * entry, in the file's order, and then one more that ends the capture. Every message of a capture has the capture
 * file's key as its Kafka key, so they stay in order.
 *
 * <p>A message never carries picture bytes: an entry's pictures name their objects in the bucket.
 *
 * @param bucket      the bucket the capture file and its picture objects are in
 * @param captureKey  key of the capture file
 * @param capturedAt  when the capture was taken
 * @param position    position of the entry in the file, from 1; for the last message, {@code total + 1}
 * @param total       number of entries in the file
 * @param entry       the entry; null in the last message
 * @param listedUids  LEGO's id of every entry in the file; only in the last message, where the load uses it to
 *                    report the stored entries the capture no longer lists
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record WoodenToysCatalogEntryMessage(
        String bucket,
        String captureKey,
        Instant capturedAt,
        int position,
        int total,
        WoodenToysCaptureFile.Entry entry,
        List<String> listedUids
) {
    public static WoodenToysCatalogEntryMessage ofEntry(String bucket, String captureKey, Instant capturedAt,
                                                        int position, int total, WoodenToysCaptureFile.Entry entry) {
        return new WoodenToysCatalogEntryMessage(bucket, captureKey, capturedAt, position, total, entry, null);
    }

    public static WoodenToysCatalogEntryMessage ofEnd(String bucket, String captureKey, Instant capturedAt, int total,
                                                      List<String> listedUids) {
        return new WoodenToysCatalogEntryMessage(bucket, captureKey, capturedAt, total + 1, total, null,
                List.copyOf(listedUids));
    }

    /** True for the message that ends a capture. */
    public boolean endsCapture() {
        return entry == null;
    }
}
