package io.legohunter.ingress.source.load;

import java.time.Instant;
import java.util.List;

/**
 * How the load of one catalog file went.
 *
 * @param source            which load: the {@code source} label of its metrics
 * @param message           what went wrong, or empty
 * @param loadedAt          the load time its rows were stored with; null when the file was rejected
 * @param entriesInFile     entries the file has
 * @param entriesSeen       entries handled, stored or rejected
 * @param recorded          whether the load was recorded as the whole catalog, so that rows the file did not
 *                          carry read as no longer listed; null for a load that is never recorded (categories)
 * @param notRecordedReason why not, or empty
 * @param knownItems        rows the catalog holds after the load; 0 when not counted
 * @param noLongerListed    rows of the catalog the source no longer lists; 0 when not counted
 * @param rejectedEntries   the rejected entries with their reasons, the first {@link #MAX_LISTED_REJECTIONS}
 */
public record CatalogFileLoadReport(
        String source,
        Outcome outcome,
        String message,
        String fileKey,
        Instant loadedAt,
        Instant startedAt,
        Instant finishedAt,
        int entriesInFile,
        int entriesSeen,
        int entriesAdded,
        int entriesChanged,
        int entriesUnchanged,
        int entriesRejected,
        Boolean recorded,
        String notRecordedReason,
        int knownItems,
        int noLongerListed,
        List<String> rejectedEntries
) {
    public static final int MAX_LISTED_REJECTIONS = 200;

    public enum Outcome {
        /** Every entry was stored and, where the load is recorded, it was. */
        COMPLETED("completed", false),
        /** The file was loaded, but an entry was rejected or the load was not recorded. */
        COMPLETED_WITH_PROBLEMS("completed_with_problems", false),
        /** Entries stopped arriving before all were stored. Nothing was recorded. */
        INCOMPLETE("incomplete", true),
        /** The file could not be read or lists no entry. Nothing was loaded. */
        FILE_REJECTED("file_rejected", true);

        private final String metricValue;
        private final boolean failure;

        Outcome(String metricValue, boolean failure) {
            this.metricValue = metricValue;
            this.failure = failure;
        }

        public String metricValue() {
            return metricValue;
        }

        public boolean failure() {
            return failure;
        }
    }
}
