package io.legohunter.ingress.source.capture.file;

import io.legohunter.ingress.s3.api.S3Service;
import io.legohunter.ingress.source.capture.CaptureSummary;
import io.legohunter.ingress.source.capture.CatalogCapture;
import io.legohunter.ingress.source.capture.Pauser;
import io.legohunter.ingress.source.capture.file.CatalogFileCaptureResult.FileResult;
import io.legohunter.ingress.source.capture.file.CatalogFileCaptureResult.Outcome;
import io.legohunter.ingress.source.capture.file.CatalogFileException.Reason;
import lombok.extern.slf4j.Slf4j;

import java.io.ByteArrayInputStream;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Captures the files of one catalog source into the uploads bucket, where the upload pipeline loads them. The
 * source decides which files there are and how each is fetched and read; everything else is here.
 *
 * <ol>
 *   <li>Every file is fetched and checked before the first is put, so a run puts all of its files or none: a
 *       file must be the expected kind, and must carry at least {@code minimum-row-ratio} of the rows the
 *       database holds. A changed download must not look like an emptied catalog.</li>
 *   <li>The files are put in the source's order. After a category file the run waits until its categories are
 *       in the database: the load links an item to its category only when the category is already there.</li>
 *   <li>Older files this capture wrote are removed, keeping the newest {@code keep-files} per kind. A file
 *       uploaded by hand has another name and is never removed.</li>
 * </ol>
 *
 * <p>It reads the source and the database and writes only to the bucket.
 */
@Slf4j
public class CatalogFileCaptureService implements CatalogCapture<CatalogFileCaptureResult> {
    private static final DateTimeFormatter CAPTURE_TIME =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final String CAPTURE_TIME_PATTERN = "\\d{8}T\\d{6}Z";

    private final CatalogFileSource source;
    private final CatalogFileCaptureSettings settings;
    private final CatalogFileState state;
    private final S3Service s3Service;
    private final String uploadsBucket;
    private final Pauser pauser;
    private final Clock clock;

    public CatalogFileCaptureService(CatalogFileSource source, CatalogFileCaptureSettings settings,
                                     CatalogFileState state, S3Service s3Service, String uploadsBucket,
                                     Pauser pauser, Clock clock) {
        this.source = source;
        this.settings = settings;
        this.state = state;
        this.s3Service = s3Service;
        this.uploadsBucket = uploadsBucket;
        this.pauser = pauser;
        this.clock = clock;
    }

    @Override
    public String metricSource() {
        return source.metricSource();
    }

    @Override
    public String endpointName() {
        return source.endpointName();
    }

    @Override
    public CaptureSummary summarize(CatalogFileCaptureResult result) {
        return new CaptureSummary(result.outcome().tag(), result.outcome().failure(),
                result.outcome() == Outcome.DEFERRED, result.finishedAt(), result.totalRows(), Map.of());
    }

    /** @param force not used: every fetched file is loaded, so there is no "unchanged" to override */
    @Override
    public CatalogFileCaptureResult capture(boolean apply, boolean force) {
        Instant startedAt = clock.instant();
        List<Fetched> fetched = new ArrayList<>();
        CatalogFileCaptureResult result;
        try {
            fetchAndCheck(fetched);
            if (!apply) {
                result = result(Outcome.DRY_RUN, false, startedAt, "", fetched, List.of());
            } else {
                String failure = put(fetched, CAPTURE_TIME.format(startedAt));
                result = failure == null
                        ? result(Outcome.COMPLETED, true, startedAt, "", fetched, removeOlderFiles())
                        : result(Outcome.FAILED, true, startedAt, failure, fetched, List.of());
            }
        } catch (CatalogFileException e) {
            Outcome outcome = switch (e.reason()) {
                case CHECK -> Outcome.STOPPED;
                case REQUEST -> Outcome.FAILED;
                case UNAVAILABLE -> Outcome.DEFERRED;
            };
            result = result(outcome, apply, startedAt, e.getMessage(), fetched, List.of());
        } catch (RuntimeException e) {
            log.error("catalog_capture.unexpected_failure source={}", source.metricSource(), e);
            result = result(Outcome.FAILED, apply, startedAt, e.getClass().getSimpleName() + ": " + e.getMessage(),
                    fetched, List.of());
        }
        if (result.outcome().failure()) {
            log.warn("catalog_capture.result source={} result={}", source.metricSource(), result);
        } else {
            log.info("catalog_capture.result source={} result={}", source.metricSource(), result);
        }
        return result;
    }

    private void fetchAndCheck(List<Fetched> fetched) {
        boolean first = true;
        for (CatalogFile file : source.files()) {
            if (!first) {
                pauser.pause(settings.getRequestPause());
            }
            first = false;
            byte[] content = source.fetch(file);
            CatalogFileSource.Content read = source.inspect(file, content);
            int known = state.knownRows(file);
            fetched.add(new Fetched(file, content, read, known));
            if (read.rows() == 0) {
                throw new CatalogFileException(Reason.CHECK, "the %s file carries no rows".formatted(file.kind()));
            }
            if (read.rows() < known * settings.getMinimumRowRatio()) {
                throw new CatalogFileException(Reason.CHECK,
                        "the %s file carries %d rows, under %s of the %d the database holds"
                                .formatted(file.kind(), read.rows(), settings.getMinimumRowRatio(), known));
            }
        }
    }

    /** Puts the files in order. Returns why it could not go on, or null when every file is in the bucket. */
    private String put(List<Fetched> fetched, String captureTime) {
        for (Fetched one : fetched) {
            CatalogFile file = one.file;
            String key = file.objectPrefix() + captureTime + "-" + file.fileName();
            try {
                s3Service.putObject(uploadsBucket, key, new ByteArrayInputStream(one.content), one.content.length,
                        file.contentType());
            } catch (RuntimeException e) {
                log.error("catalog_capture.put_failed source={} key={}", source.metricSource(), key, e);
                return "the %s file could not be put in the bucket: %s".formatted(file.kind(), e.getMessage());
            }
            one.objectKey = key;
            if (file.categories() && !categoriesLoaded(file, one.read.categoryKeys())) {
                return ("the categories of the %s file were not all in the database after %s; "
                        + "the files after it were not put").formatted(file.kind(), settings.getCategoryLoadTimeout());
            }
        }
        return null;
    }

    private boolean categoriesLoaded(CatalogFile file, Set<String> keys) {
        Duration poll = settings.getCategoryLoadPoll();
        long tries = settings.getCategoryLoadTimeout().toMillis() / Math.max(1, poll.toMillis());
        for (long attempt = 0; ; attempt++) {
            if (state.categoryKeys(file.externalServiceId()).containsAll(keys)) {
                return true;
            }
            if (attempt >= tries) {
                return false;
            }
            pauser.pause(poll);
        }
    }

    /** Never fails the run: its files are in the bucket, and the next run removes what this one could not. */
    private List<String> removeOlderFiles() {
        List<String> removed = new ArrayList<>();
        if (settings.getKeepFiles() <= 0) {
            return removed;
        }
        for (CatalogFile file : source.files()) {
            try {
                Pattern own = Pattern.compile(Pattern.quote(file.objectPrefix()) + CAPTURE_TIME_PATTERN + "-"
                        + Pattern.quote(file.fileName()));
                List<String> keys = s3Service.listObjectKeys(uploadsBucket, file.objectPrefix()).stream()
                        .filter(key -> own.matcher(key).matches())
                        .sorted(Comparator.reverseOrder())
                        .toList();
                for (String key : keys.subList(Math.min(settings.getKeepFiles(), keys.size()), keys.size())) {
                    s3Service.deleteObject(uploadsBucket, key);
                    removed.add(key);
                }
            } catch (RuntimeException e) {
                log.warn("catalog_capture.older_files_not_removed source={} kind={} reason={}",
                        source.metricSource(), file.kind(), e.getMessage());
            }
        }
        return removed;
    }

    private CatalogFileCaptureResult result(Outcome outcome, boolean apply, Instant startedAt, String message,
                                            List<Fetched> fetched, List<String> removed) {
        List<FileResult> files = fetched.stream()
                .map(one -> new FileResult(one.file.kind(), one.content.length, one.read.rows(), one.knownRows,
                        one.objectKey))
                .toList();
        return new CatalogFileCaptureResult(outcome, apply, startedAt, clock.instant(), message, files, removed);
    }

    private static final class Fetched {
        private final CatalogFile file;
        private final byte[] content;
        private final CatalogFileSource.Content read;
        private final int knownRows;
        private String objectKey;

        private Fetched(CatalogFile file, byte[] content, CatalogFileSource.Content read, int knownRows) {
            this.file = file;
            this.content = content;
            this.read = read;
            this.knownRows = knownRows;
        }
    }
}
