package io.legohunter.ingress.source.capture.file;

import java.time.Instant;
import java.util.List;

/**
 * What one run of a file capture did.
 *
 * @param apply       false for a dry run, which fetches and checks the files and writes nothing
 * @param message     why the run stopped, failed or was put off; empty otherwise
 * @param files       the files fetched, in order, each with what was checked and, when put, its key
 * @param removedKeys older files of this capture removed from the bucket
 */
public record CatalogFileCaptureResult(
        Outcome outcome,
        boolean apply,
        Instant startedAt,
        Instant finishedAt,
        String message,
        List<FileResult> files,
        List<String> removedKeys
) {
    /** Rows of every fetched file together. */
    public long totalRows() {
        return files.stream().mapToLong(FileResult::rows).sum();
    }

    /**
     * @param rows      rows the file carries
     * @param knownRows rows the database held of that catalog before the run
     * @param objectKey key the file was put at, or null when it was not put
     */
    public record FileResult(String kind, long bytes, int rows, int knownRows, String objectKey) {
    }

    public enum Outcome {
        /** Every file was fetched, checked and put in the bucket. */
        COMPLETED,
        /** A dry run: every file was fetched and checked; nothing was written. */
        DRY_RUN,
        /** A file did not pass a check. Nothing was written. */
        STOPPED,
        /** A request or a write failed, or the categories were not loaded in time. */
        FAILED,
        /** The source cannot be asked now, for a reason that has its own alert. Nothing was written. */
        DEFERRED;

        public boolean failure() {
            return this == STOPPED || this == FAILED;
        }

        public String tag() {
            return name().toLowerCase();
        }
    }
}
