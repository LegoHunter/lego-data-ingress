package io.legohunter.ingress.source.capture.file;

import io.legohunter.ingress.s3.api.S3Service;
import io.legohunter.ingress.source.capture.CaptureSummary;
import io.legohunter.ingress.source.capture.file.CatalogFileCaptureResult.Outcome;
import io.legohunter.ingress.source.capture.file.CatalogFileException.Reason;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;

class CatalogFileCaptureServiceTest {
    private static final String BUCKET = "lego-uploads-sandbox";
    private static final CatalogFile CATEGORIES =
            new CatalogFile("themes", "src/category/", "themes.csv.gz", "application/gzip", true, 9, null);
    private static final CatalogFile ITEMS =
            new CatalogFile("sets", "src/catalog/", "sets.csv.gz", "application/gzip", false, 9, "S");
    private static final String STAMP = "20261206T101500Z";

    private final FakeSource source = new FakeSource();
    private final FakeState state = new FakeState();
    private final FakeBucket bucket = new FakeBucket();
    private final CatalogFileCaptureSettings settings = new CatalogFileCaptureSettings();
    private final List<Duration> pauses = new ArrayList<>();
    private CatalogFileCaptureService service;

    @BeforeEach
    void setUp() {
        settings.setRequestPause(Duration.ofSeconds(2));
        settings.setCategoryLoadTimeout(Duration.ofSeconds(20));
        settings.setCategoryLoadPoll(Duration.ofSeconds(5));
        source.content.put("themes", new CatalogFileSource.Content(3, Set.of("1", "2", "3")));
        source.content.put("sets", new CatalogFileSource.Content(100, Set.of()));
        state.knownRows.put("themes", 3);
        state.knownRows.put("sets", 100);
        state.categoryKeys.addAll(Set.of("1", "2", "3"));
        service = new CatalogFileCaptureService(source, settings, state, bucket, BUCKET,
                duration -> {
                    pauses.add(duration);
                    state.afterPause();
                },
                Clock.fixed(Instant.parse("2026-12-06T10:15:00Z"), ZoneOffset.UTC));
    }

    @Test
    void aRunPutsTheCategoryFileThenTheItemFile() {
        CatalogFileCaptureResult result = service.capture(true, false);

        assertThat(result.outcome()).isEqualTo(Outcome.COMPLETED);
        assertThat(bucket.puts).containsExactly(
                "src/category/" + STAMP + "-themes.csv.gz",
                "src/catalog/" + STAMP + "-sets.csv.gz");
        assertThat(result.files()).extracting(CatalogFileCaptureResult.FileResult::objectKey)
                .containsExactlyElementsOf(bucket.puts);
        assertThat(result.totalRows()).isEqualTo(103);
        assertThat(pauses).containsExactly(settings.getRequestPause());
    }

    @Test
    void aDryRunFetchesAndChecksAndWritesNothing() {
        CatalogFileCaptureResult result = service.capture(false, false);

        assertThat(result.outcome()).isEqualTo(Outcome.DRY_RUN);
        assertThat(source.fetched).containsExactly("themes", "sets");
        assertThat(bucket.puts).isEmpty();
        assertThat(result.files()).allMatch(file -> file.objectKey() == null);
    }

    @Test
    void aFileWithTooFewRowsStopsTheRunBeforeAnythingIsPut() {
        source.content.put("sets", new CatalogFileSource.Content(89, Set.of()));

        CatalogFileCaptureResult result = service.capture(true, false);

        assertThat(result.outcome()).isEqualTo(Outcome.STOPPED);
        assertThat(result.message()).contains("sets", "89", "100");
        assertThat(bucket.puts).isEmpty();
    }

    @Test
    void aFileAtTheRatioPasses() {
        source.content.put("sets", new CatalogFileSource.Content(90, Set.of()));

        assertThat(service.capture(true, false).outcome()).isEqualTo(Outcome.COMPLETED);
    }

    @Test
    void anEmptyFileStopsTheRunEvenWhenTheDatabaseIsEmpty() {
        state.knownRows.put("sets", 0);
        source.content.put("sets", new CatalogFileSource.Content(0, Set.of()));

        CatalogFileCaptureResult result = service.capture(true, false);

        assertThat(result.outcome()).isEqualTo(Outcome.STOPPED);
        assertThat(bucket.puts).isEmpty();
    }

    @Test
    void aFirstLoadIntoAnEmptyDatabasePasses() {
        state.knownRows.put("themes", 0);
        state.knownRows.put("sets", 0);
        state.categoryKeys.clear();
        state.categoriesArriveAfterPauses = 2;

        CatalogFileCaptureResult result = service.capture(true, false);

        assertThat(result.outcome()).isEqualTo(Outcome.COMPLETED);
        assertThat(bucket.puts).hasSize(2);
    }

    @Test
    void theItemFileWaitsForTheCategoriesToBeLoaded() {
        source.content.put("themes", new CatalogFileSource.Content(4, Set.of("1", "2", "3", "4")));
        state.arriving = Set.of("4");
        state.categoriesArriveAfterPauses = 2;

        CatalogFileCaptureResult result = service.capture(true, false);

        assertThat(result.outcome()).isEqualTo(Outcome.COMPLETED);
        // one pause between the two fetches, then two polls before category 4 is there
        assertThat(pauses).containsExactly(settings.getRequestPause(), Duration.ofSeconds(5), Duration.ofSeconds(5));
    }

    @Test
    void categoriesThatNeverLoadFailTheRunAndTheItemFileIsNotPut() {
        source.content.put("themes", new CatalogFileSource.Content(4, Set.of("1", "2", "3", "4")));

        CatalogFileCaptureResult result = service.capture(true, false);

        assertThat(result.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(result.message()).contains("themes", "not all in the database");
        assertThat(bucket.puts).containsExactly("src/category/" + STAMP + "-themes.csv.gz");
        // 20 s at 5 s a poll
        assertThat(pauses.stream().filter(Duration.ofSeconds(5)::equals)).hasSize(4);
    }

    @Test
    void aFailedRequestFailsTheRunAndAnUnavailableSourceDefersIt() {
        source.failure = new CatalogFileException(Reason.REQUEST, "status 503");
        assertThat(service.capture(true, false).outcome()).isEqualTo(Outcome.FAILED);

        source.failure = new CatalogFileException(Reason.UNAVAILABLE, "signed out");
        CatalogFileCaptureResult deferred = service.capture(true, false);
        assertThat(deferred.outcome()).isEqualTo(Outcome.DEFERRED);
        assertThat(deferred.message()).isEqualTo("signed out");
        assertThat(bucket.puts).isEmpty();

        CaptureSummary summary = service.summarize(deferred);
        assertThat(summary.failed()).isFalse();
        assertThat(summary.countOnly()).isTrue();
    }

    @Test
    void aWriteThatFailsFailsTheRun() {
        bucket.failPuts = true;

        CatalogFileCaptureResult result = service.capture(true, false);

        assertThat(result.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(result.message()).contains("could not be put");
    }

    @Test
    void olderFilesOfTheCaptureAreRemovedAndUploadedFilesAreKept() {
        bucket.keys.addAll(List.of(
                "src/catalog/20261115T101500Z-sets.csv.gz",
                "src/catalog/20261122T101500Z-sets.csv.gz",
                "src/catalog/20261129T101500Z-sets.csv.gz",
                "src/catalog/sets (3).csv.gz",
                "src/catalog/20261101T101500Z-other.csv.gz",
                "src/category/20261129T101500Z-themes.csv.gz"));

        CatalogFileCaptureResult result = service.capture(true, false);

        assertThat(result.removedKeys()).containsExactlyInAnyOrder(
                "src/catalog/20261115T101500Z-sets.csv.gz",
                "src/catalog/20261122T101500Z-sets.csv.gz");
        assertThat(bucket.keys).contains(
                "src/catalog/" + STAMP + "-sets.csv.gz",
                "src/catalog/20261129T101500Z-sets.csv.gz",
                "src/catalog/sets (3).csv.gz",
                "src/catalog/20261101T101500Z-other.csv.gz",
                "src/category/20261129T101500Z-themes.csv.gz",
                "src/category/" + STAMP + "-themes.csv.gz");
    }

    @Test
    void keepFilesZeroRemovesNothingAndAFailedListingDoesNotFailTheRun() {
        bucket.keys.add("src/catalog/20261115T101500Z-sets.csv.gz");
        bucket.keys.add("src/catalog/20261122T101500Z-sets.csv.gz");
        settings.setKeepFiles(0);
        assertThat(service.capture(true, false).removedKeys()).isEmpty();

        settings.setKeepFiles(2);
        bucket.failListing = true;
        CatalogFileCaptureResult result = service.capture(true, false);
        assertThat(result.outcome()).isEqualTo(Outcome.COMPLETED);
        assertThat(result.removedKeys()).isEmpty();
    }

    private static final class FakeSource implements CatalogFileSource {
        private final Map<String, Content> content = new HashMap<>();
        private final List<String> fetched = new ArrayList<>();
        private CatalogFileException failure;

        @Override
        public String metricSource() {
            return "test_catalog";
        }

        @Override
        public String endpointName() {
            return "test";
        }

        @Override
        public List<CatalogFile> files() {
            return List.of(CATEGORIES, ITEMS);
        }

        @Override
        public byte[] fetch(CatalogFile file) {
            if (failure != null) {
                throw failure;
            }
            fetched.add(file.kind());
            return file.kind().getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public Content inspect(CatalogFile file, byte[] bytes) {
            return content.get(file.kind());
        }
    }

    private static final class FakeState implements CatalogFileState {
        private final Map<String, Integer> knownRows = new HashMap<>();
        private final Set<String> categoryKeys = new HashSet<>();
        private Set<String> arriving = Set.of("1", "2", "3");
        private int categoriesArriveAfterPauses = -1;
        private int pausesSeen;

        void afterPause() {
            pausesSeen++;
            // the first pause of a run is the one between the two fetches
            if (categoriesArriveAfterPauses >= 0 && pausesSeen > categoriesArriveAfterPauses) {
                categoryKeys.addAll(arriving);
            }
        }

        @Override
        public int knownRows(CatalogFile file) {
            return knownRows.get(file.kind());
        }

        @Override
        public Set<String> categoryKeys(int externalServiceId) {
            return Set.copyOf(categoryKeys);
        }
    }

    private static final class FakeBucket implements S3Service {
        private final List<String> puts = new ArrayList<>();
        private final Set<String> keys = new HashSet<>();
        private final Map<String, byte[]> objects = new TreeMap<>();
        private boolean failPuts;
        private boolean failListing;

        @Override
        public InputStream getObject(String bucket, String key) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean objectExists(String bucket, String key) {
            return keys.contains(key);
        }

        @Override
        public void putObject(String bucket, String key, InputStream stream, long size, String contentType) {
            if (failPuts) {
                throw new IllegalStateException("bucket is down");
            }
            assertThat(bucket).isEqualTo(BUCKET);
            try {
                byte[] bytes = stream.readAllBytes();
                assertThat((long) bytes.length).isEqualTo(size);
                objects.put(key, bytes);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            puts.add(key);
            keys.add(key);
        }

        @Override
        public void copyObject(String sourceBucket, String sourceKey, String destBucket, String destKey) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void deleteObject(String bucket, String key) {
            keys.remove(key);
        }

        @Override
        public List<String> listObjectKeys(String bucket, String prefix) {
            if (failListing) {
                throw new IllegalStateException("listing is down");
            }
            return keys.stream().filter(key -> key.startsWith(prefix)).toList();
        }
    }
}
