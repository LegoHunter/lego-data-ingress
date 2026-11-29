package io.legohunter.ingress.source.lego.woodentoys.load;

import java.time.Instant;
import java.util.List;

/**
 * How the load of one capture file went. Nothing is dropped silently: every entry of the file is in one of the
 * entry counts, and every rejected entry and picture is listed with its reason.
 *
 * @param outcome           see {@link Outcome}
 * @param message           why the file was rejected or the report is incomplete; empty otherwise
 * @param captureKey        key of the capture file
 * @param capturedAt        when the capture was taken; null when the file could not be read
 * @param entriesInFile     entries the capture file lists
 * @param entriesSeen       entries this instance handled; fewer than {@code entriesInFile} when it restarted
 *                          during the load
 * @param entriesAdded      entries the database did not hold
 * @param entriesChanged    stored entries with a changed field or picture
 * @param entriesUnchanged  stored entries the load did not write to
 * @param entriesRejected   entries not loaded
 * @param entriesMissing    stored entries from lego.com that the capture no longer lists; they are kept
 * @param picturesAdded     pictures stored
 * @param picturesRemoved   stored pictures from lego.com removed because the entry no longer lists them
 * @param picturesMoved     stored pictures given a new position
 * @param picturesRejected  pictures not stored
 * @param bytesAdded        size of the pictures stored
 * @param pictureObjectsDeleted  picture objects deleted from the bucket because their picture is in the database
 * @param rejectedEntries   each rejected entry with its reason
 * @param missingEntries    key of each missing entry
 * @param rejectedPictures  each rejected picture with its reason
 */
public record LegoWoodenToysCatalogLoadReport(
        Outcome outcome,
        String message,
        String captureKey,
        Instant capturedAt,
        Instant startedAt,
        Instant finishedAt,
        int entriesInFile,
        int entriesSeen,
        int entriesAdded,
        int entriesChanged,
        int entriesUnchanged,
        int entriesRejected,
        int entriesMissing,
        int picturesAdded,
        int picturesRemoved,
        int picturesMoved,
        int picturesRejected,
        long bytesAdded,
        int pictureObjectsDeleted,
        List<String> rejectedEntries,
        List<String> missingEntries,
        List<String> rejectedPictures
) {
    public enum Outcome {
        /** Every entry of the file was loaded or was already as the file says. */
        COMPLETED("completed", false),
        /** The file was loaded, and something is reported for a person to look at. */
        COMPLETED_WITH_PROBLEMS("completed_with_problems", false),
        /** This instance did not handle every entry of the file, so the counts are partial. */
        INCOMPLETE("incomplete", true),
        /** The capture file could not be read or is not a capture this load understands. Nothing was loaded. */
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
