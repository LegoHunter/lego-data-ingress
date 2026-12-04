package io.legohunter.ingress.source.rebrickable.capture;

import io.legohunter.ingress.source.capture.file.CatalogFile;
import io.legohunter.ingress.source.capture.file.CatalogFileException;
import io.legohunter.ingress.source.capture.file.CatalogFileException.Reason;
import io.legohunter.ingress.source.capture.file.CatalogFileSource.Content;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RebrickableCatalogFileSourceTest {
    private static final String THEMES = """
            id,name,parent_id
            1,Technic,
            3,Competition,1
            158,Star Wars,
            """;
    private static final String SETS = """
            set_num,name,year,theme_id,num_parts,img_url
            001-1,Gears,1965,756,43,https://cdn.rebrickable.com/media/sets/001-1.jpg
            7750-1,"Steam Engine with Tender, 12V",1980,235,0,https://cdn.rebrickable.com/media/sets/7750-1.jpg
            """;

    private final RebrickableCatalogCaptureProperties properties = new RebrickableCatalogCaptureProperties();
    private final List<String> requested = new ArrayList<>();
    private final RebrickableCatalogFileSource source = new RebrickableCatalogFileSource(properties, url -> {
        requested.add(url);
        return gzip(url.contains("themes") ? THEMES : SETS);
    });

    @Test
    void themesComeBeforeSetsAndEachIsFetchedFromItsOwnAddress() {
        List<CatalogFile> files = source.files();

        assertThat(files).extracting(CatalogFile::kind).containsExactly("themes", "sets");
        assertThat(files).extracting(CatalogFile::objectPrefix)
                .containsExactly("rebrickable/category/", "rebrickable/catalog/");
        assertThat(files.get(0).categories()).isTrue();
        assertThat(files.get(1).itemTypeCode()).isEqualTo("S");

        files.forEach(source::fetch);
        assertThat(requested).containsExactly(properties.getThemesUrl(), properties.getSetsUrl());
    }

    @Test
    void aThemesFileIsCountedAndItsThemeIdsAreItsCategoryKeys() {
        Content content = source.inspect(RebrickableCatalogFileSource.THEMES, gzip(THEMES));

        assertThat(content.rows()).isEqualTo(3);
        assertThat(content.categoryKeys()).containsExactlyInAnyOrder("1", "3", "158");
    }

    @Test
    void aSetsFileIsCountedAndAQuotedCommaIsOneRow() {
        Content content = source.inspect(RebrickableCatalogFileSource.SETS, gzip(SETS));

        assertThat(content.rows()).isEqualTo(2);
        assertThat(content.categoryKeys()).isEmpty();
    }

    @Test
    void aPageInPlaceOfTheFileIsRefused() {
        byte[] html = "<html><body>Access denied</body></html>".getBytes(StandardCharsets.UTF_8);

        assertThatThrownBy(() -> source.inspect(RebrickableCatalogFileSource.SETS, html))
                .isInstanceOfSatisfying(CatalogFileException.class,
                        e -> assertThat(e.reason()).isEqualTo(Reason.CHECK))
                .hasMessageContaining("not a readable gzip CSV file");
    }

    @Test
    void aFileWithoutAnExpectedColumnIsRefused() {
        assertThatThrownBy(() -> source.inspect(RebrickableCatalogFileSource.SETS, gzip(THEMES)))
                .isInstanceOfSatisfying(CatalogFileException.class,
                        e -> assertThat(e.reason()).isEqualTo(Reason.CHECK))
                .hasMessageContaining("no column set_num");
    }

    @Test
    void aRowWithoutItsKeyIsRefused() {
        String broken = "set_num,name,year,theme_id\n,Gears,1965,756\n";

        assertThatThrownBy(() -> source.inspect(RebrickableCatalogFileSource.SETS, gzip(broken)))
                .isInstanceOf(CatalogFileException.class)
                .hasMessageContaining("without set_num");
    }

    @Test
    void aTruncatedFileIsRefused() {
        byte[] whole = gzip(SETS.repeat(200));
        byte[] cut = java.util.Arrays.copyOf(whole, whole.length / 2);

        assertThatThrownBy(() -> source.inspect(RebrickableCatalogFileSource.SETS, cut))
                .isInstanceOfSatisfying(CatalogFileException.class,
                        e -> assertThat(e.reason()).isEqualTo(Reason.CHECK));
    }

    private static byte[] gzip(String text) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(bytes)) {
            gzip.write(text.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return bytes.toByteArray();
    }
}
