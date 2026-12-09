package io.legohunter.ingress.source.load;

import java.time.Instant;
import java.util.List;

/**
 * How the load of one catalog file went. Every entry of the file is in one of the entry counts, and a rejected
 * entry is listed with its reason.
 *
 * @param source           which load: the {@code source} label of its metrics
 * @param outcome          see {@link Outcome}
 * @param message          why the file was rejected or the report is incomplete; empty otherwise
 * @param fileKey          key of the catalog file in the uploads bucket
 * @param loadTime         the time that identifies the load: every row it stored carries it as last seen, where
 *                         rows are stamped; null when the file was rejected
 * @param entriesInFile    entries the file lists
 * @param entriesSeen      entries this instance handled; fewer than {@code entriesInFile} when the load did not
 *                         finish here
 * @param entriesAdded     entries the database did not hold
 * @param entriesChanged   stored entries that changed
 * @param entriesUnchanged stored entries that were the same
 * @param entriesRejected  entries not stored
 * @param itemTypes        for a load that is recorded (BrickLink items, Rebrickable sets): the same counts for
 *                         each item type the file carried, and whether its load was recorded. Empty for
 *                         categories and themes, which are never recorded
 * @param rejectedEntries  rejected entries with their reasons; at most {@link #MAX_LISTED_REJECTIONS} are listed
 * @param notices          what the finished load means for something outside it, one line each, for a person
 *                         to act on: for BrickLink gear, a wooden toy whose BrickLink item is no longer listed,
 *                         or that has no BrickLink link although an item is offered for it. Empty for most
 *                         loads. A notice does not change the outcome: the load itself went as reported
 */
public record CatalogFileLoadReport(
        String source,
        Outcome outcome,
        String message,
        String fileKey,
        Instant loadTime,
        Instant startedAt,
        Instant finishedAt,
        int entriesInFile,
        int entriesSeen,
        int entriesAdded,
        int entriesChanged,
        int entriesUnchanged,
        int entriesRejected,
        List<ItemTypeResult> itemTypes,
        List<String> rejectedEntries,
        List<String> notices
) {
    /** A load that rejects more entries than this lists the first ones and counts the rest. */
    public static final int MAX_LISTED_REJECTIONS = 200;

    /**
     * One item type of the file.
     *
     * @param loadRecorded      whether the load was recorded for this item type. Only then are rows of the type
     *                          that the file did not carry no longer listed
     * @param notRecordedReason why not; empty when it was recorded
     * @param knownItems        catalog items of this type in the database after the load, listed or not
     * @param noLongerListed    how many of them the newest recorded load of the type did not carry
     */
    public record ItemTypeResult(
            String itemType,
            int entries,
            int added,
            int changed,
            int unchanged,
            int rejected,
            boolean loadRecorded,
            String notRecordedReason,
            int knownItems,
            int noLongerListed
    ) {
    }

    public enum Outcome {
        /** Every entry of the file was stored and, where the load is recorded, it was for every item type. */
        COMPLETED("completed", false),
        /** The file was loaded, and something is reported for a person to look at. */
        COMPLETED_WITH_PROBLEMS("completed_with_problems", false),
        /** This instance did not handle every entry of the file. No load was recorded. */
        INCOMPLETE("incomplete", true),
        /** The file could not be read, or it lists no entry. Nothing was loaded. */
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
