package io.legohunter.egress.imagehosting.repair;

public final class ImageHostingDbRepairAttributes {
    public static final String REMOTE_ADOPTION_STATUS = "remoteAdoptionStatus";
    public static final String REMOTE_ADOPTION_NOT_FOUND = "NOT_FOUND";
    public static final String REMOTE_ADOPTION_AMBIGUOUS = "AMBIGUOUS";
    public static final String REMOTE_ADOPTION_FAILED = "FAILED";
    public static final String REMOTE_ADOPTION_BLOCKED = "BLOCKED";

    /**
     * On a photo id repair found by the content matcher: the key that paired the photos ({@code fileContent},
     * {@code fileName} or {@code captureTime}). Absent when the title paired them.
     */
    public static final String MATCHED_BY = "matchedBy";
    /** On a photo id repair found by the content matcher: checksum of the file the host holds, when it was read. */
    public static final String REMOTE_MD5 = "remoteMd5";
    /** On a blocked membership repair: each unmatched remote photo with its title and the reason. */
    public static final String UNMATCHED_REMOTE_PHOTOS = "unmatchedRemotePhotos";

    private ImageHostingDbRepairAttributes() {
    }
}
