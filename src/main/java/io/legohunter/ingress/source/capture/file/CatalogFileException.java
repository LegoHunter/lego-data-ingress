package io.legohunter.ingress.source.capture.file;

/** A capture of catalog files cannot go on. The reason decides the run's outcome. */
public class CatalogFileException extends RuntimeException {
    private final Reason reason;

    public CatalogFileException(Reason reason, String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
    }

    public CatalogFileException(Reason reason, String message) {
        this(reason, message, null);
    }

    public Reason reason() {
        return reason;
    }

    public enum Reason {
        /** What the source answered did not pass a check. */
        CHECK,
        /** A request failed after its retries. */
        REQUEST,
        /** The source cannot be asked now for a reason that has its own alert; the next run tries again. */
        UNAVAILABLE
    }
}
