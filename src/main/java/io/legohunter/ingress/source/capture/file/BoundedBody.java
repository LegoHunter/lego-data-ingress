package io.legohunter.ingress.source.capture.file;

import io.legohunter.ingress.source.capture.file.CatalogFileException.Reason;

import java.io.IOException;
import java.io.InputStream;

/**
 * Reads an answer's body into memory, but never more than a limit. A catalog file is held whole, because it is
 * checked to its end before it is put; the limit keeps an answer that is not the expected file (or one without
 * an end) from filling the pod's memory. Reading stops at the first byte over the limit.
 */
public final class BoundedBody {
    private BoundedBody() {
    }

    public static byte[] read(InputStream body, long maxBytes, String what) throws IOException {
        try (InputStream in = body) {
            int limit = (int) Math.min(maxBytes, Integer.MAX_VALUE - 9L);
            byte[] bytes = in.readNBytes(limit);
            if (bytes.length == limit && in.read() != -1) {
                throw new CatalogFileException(Reason.CHECK,
                        "%s answered more than the limit of %d bytes".formatted(what, maxBytes));
            }
            return bytes;
        }
    }
}
