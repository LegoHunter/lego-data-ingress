package io.legohunter.ingress.source.rebrickable.capture;

import io.legohunter.data.dto.ExternalService;
import io.legohunter.ingress.source.capture.file.CatalogFile;
import io.legohunter.ingress.source.capture.file.CatalogFileException;
import io.legohunter.ingress.source.capture.file.CatalogFileException.Reason;
import io.legohunter.ingress.source.capture.file.CatalogFileSource;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.zip.GZIPInputStream;

/**
 * Rebrickable's themes and sets files: gzip CSV, fetched with a plain GET. Themes come first, because a set is
 * linked to its theme only when the theme is already in the database.
 */
public class RebrickableCatalogFileSource implements CatalogFileSource {
    public static final String METRIC_SOURCE = "rebrickable_catalog";
    public static final String ENDPOINT_NAME = "rebrickable";
    private static final int REBRICKABLE = ExternalService.Service.REBRICKABLE.getExternalServiceId();
    private static final String GZIP = "application/gzip";

    static final CatalogFile THEMES =
            new CatalogFile("themes", "rebrickable/category/", "themes.csv.gz", GZIP, true, REBRICKABLE, null);
    static final CatalogFile SETS =
            new CatalogFile("sets", "rebrickable/catalog/", "sets.csv.gz", GZIP, false, REBRICKABLE, "S");
    /** The columns the loads read, the key first. A file without them is not the file it should be. */
    private static final List<String> THEME_COLUMNS = List.of("id", "name", "parent_id");
    private static final List<String> SET_COLUMNS = List.of("set_num", "name", "year", "theme_id");

    private final RebrickableCatalogCaptureProperties properties;
    private final Function<String, byte[]> fetcher;

    /** @param fetcher fetches the file at an address, or throws {@link CatalogFileException} */
    public RebrickableCatalogFileSource(RebrickableCatalogCaptureProperties properties,
                                        Function<String, byte[]> fetcher) {
        this.properties = properties;
        this.fetcher = fetcher;
    }

    @Override
    public String metricSource() {
        return METRIC_SOURCE;
    }

    @Override
    public String endpointName() {
        return ENDPOINT_NAME;
    }

    @Override
    public List<CatalogFile> files() {
        return List.of(THEMES, SETS);
    }

    @Override
    public byte[] fetch(CatalogFile file) {
        return fetcher.apply(file.categories() ? properties.getThemesUrl() : properties.getSetsUrl());
    }

    @Override
    public Content inspect(CatalogFile file, byte[] content) {
        List<String> columns = file.categories() ? THEME_COLUMNS : SET_COLUMNS;
        String keyColumn = columns.get(0);
        Set<String> keys = new HashSet<>();
        int rows = 0;
        try (Reader reader = new InputStreamReader(
                new GZIPInputStream(new ByteArrayInputStream(content)), StandardCharsets.UTF_8);
             CSVParser parser = CSVFormat.DEFAULT.builder()
                     .setHeader().setSkipHeaderRecord(true).setIgnoreHeaderCase(true).setTrim(true)
                     .build().parse(reader)) {
            for (String column : columns) {
                if (parser.getHeaderNames().stream().noneMatch(column::equalsIgnoreCase)) {
                    throw new CatalogFileException(Reason.CHECK, "the %s file has no column %s; its columns are %s"
                            .formatted(file.kind(), column, parser.getHeaderNames()));
                }
            }
            for (CSVRecord row : parser) {
                String key = row.get(keyColumn);
                if (key == null || key.isBlank()) {
                    throw new CatalogFileException(Reason.CHECK, "the %s file has a row without %s at line %d"
                            .formatted(file.kind(), keyColumn, parser.getCurrentLineNumber()));
                }
                rows++;
                if (file.categories()) {
                    keys.add(key);
                }
            }
        } catch (IOException | UncheckedIOException | IllegalStateException | IllegalArgumentException e) {
            throw new CatalogFileException(Reason.CHECK,
                    "the %s file is not a readable gzip CSV file: %s".formatted(file.kind(), e.getMessage()), e);
        }
        return new Content(rows, keys);
    }
}
