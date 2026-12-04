package io.legohunter.ingress.source.bricklink.capture;

import com.sun.net.httpserver.HttpServer;
import io.legohunter.ingress.marketplace.bricklink.BricklinkWebGatewayProperties;
import io.legohunter.ingress.source.capture.file.CatalogFile;
import io.legohunter.ingress.source.capture.file.CatalogFileException;
import io.legohunter.ingress.source.capture.file.CatalogFileException.Reason;
import io.legohunter.ingress.source.capture.file.CatalogFileSource.Content;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Against a local HTTP server standing in for the BrickLink web gateway. */
class BricklinkCatalogFileSourceTest {
    private static final String CATEGORIES = """
            <?xml version="1.0" encoding="UTF-8"?>
            <CATALOG>
               <ITEM>
                  <CATEGORY>143</CATEGORY>
                  <CATEGORYNAME>(Other)</CATEGORYNAME>
               </ITEM>
               <ITEM>
                  <CATEGORY>124</CATEGORY>
                  <CATEGORYNAME>Train</CATEGORYNAME>
               </ITEM>
            </CATALOG>
            """;

    private final List<String> requests = new ArrayList<>();
    private int status = 200;
    private String body;
    private HttpServer server;
    private long maxBytes = 1_000_000;
    private final BricklinkWebGatewayProperties gateway = new BricklinkWebGatewayProperties();
    private final BricklinkCatalogCaptureProperties properties = new BricklinkCatalogCaptureProperties();

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String query = exchange.getRequestURI().getQuery();
            requests.add(exchange.getRequestURI().getPath() + "?" + query
                    + " auth=" + exchange.getRequestHeaders().getFirst("Authorization"));
            String answer = body != null ? body
                    : query.contains("CATEGORIES") ? CATEGORIES : items(query.substring(query.length() - 1), "7750-1", "7740-1");
            byte[] bytes = answer.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        gateway.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/");
        gateway.setCallerToken("test-caller-token");
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private BricklinkCatalogFileSource source() {
        return new BricklinkCatalogFileSource(properties,
                new GatewayCatalogDownloader(gateway, Duration.ofSeconds(2), Duration.ofSeconds(5), maxBytes));
    }

    private static String items(String itemType, String... itemIds) {
        StringBuilder xml = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<CATALOG>\n");
        for (String itemId : itemIds) {
            xml.append("   <ITEM>\n      <ITEMTYPE>").append(itemType).append("</ITEMTYPE>\n      <ITEMID>")
                    .append(itemId).append("</ITEMID>\n      <ITEMNAME>Færge &amp;#40;Ferry&amp;#41;</ITEMNAME>\n")
                    .append("      <CATEGORY>124</CATEGORY>\n   </ITEM>\n");
        }
        return xml.append("</CATALOG>\n").toString();
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void categoriesComeFirstThenOneFilePerItemTypeEachAskedOfTheGatewayWithTheCallerToken() {
        BricklinkCatalogFileSource source = source();
        List<CatalogFile> files = source.files();

        assertThat(files).extracting(CatalogFile::kind).containsExactly("categories", "sets", "gear", "books");
        assertThat(files).extracting(CatalogFile::objectPrefix).containsExactly(
                "bricklink/category/", "bricklink/catalog/", "bricklink/catalog/", "bricklink/catalog/");
        assertThat(files).extracting(CatalogFile::fileName)
                .containsExactly("categories.xml", "sets.xml", "gear.xml", "books.xml");
        assertThat(files).extracting(CatalogFile::itemTypeCode).containsExactly(null, "S", "G", "B");
        assertThat(files.get(0).categories()).isTrue();

        files.forEach(source::fetch);
        assertThat(requests).containsExactly(
                "/catalog/download?view=CATEGORIES auth=Bearer test-caller-token",
                "/catalog/download?view=ITEMS&itemType=S auth=Bearer test-caller-token",
                "/catalog/download?view=ITEMS&itemType=G auth=Bearer test-caller-token",
                "/catalog/download?view=ITEMS&itemType=B auth=Bearer test-caller-token");
    }

    @Test
    void aCategoriesFileIsCountedAndItsCategoryIdsAreItsKeys() {
        Content content = source().inspect(BricklinkCatalogFileSource.CATEGORIES, bytes(CATEGORIES));

        assertThat(content.rows()).isEqualTo(2);
        assertThat(content.categoryKeys()).containsExactlyInAnyOrder("143", "124");
    }

    @Test
    void anItemFileIsCountedAndCarriesNoCategoryKeys() {
        Content content = source().inspect(BricklinkCatalogFileSource.itemFile("s"), bytes(items("S", "7750-1", "7740-1", "7745-1")));

        assertThat(content.rows()).isEqualTo(3);
        assertThat(content.categoryKeys()).isEmpty();
    }

    @Test
    void anItemOfAnotherItemTypeStopsTheFile() {
        assertThatThrownBy(() -> source().inspect(BricklinkCatalogFileSource.itemFile("G"), bytes(items("S", "7750-1"))))
                .isInstanceOfSatisfying(CatalogFileException.class, e -> assertThat(e.reason()).isEqualTo(Reason.CHECK))
                .hasMessageContaining("item type S, not the G asked for");
    }

    @Test
    void aFileCutShortOrAPageIsNotACatalog() {
        String whole = items("S", "7750-1", "7740-1");
        assertThatThrownBy(() -> source().inspect(BricklinkCatalogFileSource.itemFile("S"),
                bytes(whole.substring(0, whole.length() - 40))))
                .isInstanceOfSatisfying(CatalogFileException.class, e -> assertThat(e.reason()).isEqualTo(Reason.CHECK));
        assertThatThrownBy(() -> source().inspect(BricklinkCatalogFileSource.CATEGORIES,
                bytes("<html><body>Catalog Download</body></html>")))
                .isInstanceOfSatisfying(CatalogFileException.class, e -> assertThat(e.reason()).isEqualTo(Reason.CHECK))
                .hasMessageContaining("not CATALOG");
    }

    @Test
    void anEntryWithoutItsKeyStopsTheFile() {
        assertThatThrownBy(() -> source().inspect(BricklinkCatalogFileSource.CATEGORIES,
                bytes("<CATALOG><ITEM><CATEGORYNAME>Train</CATEGORYNAME></ITEM></CATALOG>")))
                .hasMessageContaining("no CATEGORY");
        assertThatThrownBy(() -> source().inspect(BricklinkCatalogFileSource.itemFile("S"),
                bytes("<CATALOG><ITEM><ITEMTYPE>S</ITEMTYPE></ITEM></CATALOG>")))
                .hasMessageContaining("no ITEMID");
    }

    @Test
    void aGatewayThatCannotWorkNowPutsTheRunOff() {
        status = 503;
        for (String code : List.of("SESSION_SIGNED_OUT", "SESSION_RECOVERING", "SESSION_UNKNOWN", "GATEWAY_BUSY")) {
            body = "{\"code\":\"" + code + "\",\"message\":\"not now\"}";
            assertThatThrownBy(() -> source().fetch(BricklinkCatalogFileSource.CATEGORIES))
                    .isInstanceOfSatisfying(CatalogFileException.class,
                            e -> assertThat(e.reason()).isEqualTo(Reason.UNAVAILABLE))
                    .hasMessageContaining(code);
        }
    }

    @Test
    void anUnreachableGatewayPutsTheRunOff() {
        server.stop(0);

        assertThatThrownBy(() -> source().fetch(BricklinkCatalogFileSource.CATEGORIES))
                .isInstanceOfSatisfying(CatalogFileException.class, e -> assertThat(e.reason()).isEqualTo(Reason.UNAVAILABLE));
    }

    @Test
    void anUnexpectedPageStopsTheRunAndOtherAnswersFailIt() {
        status = 502;
        body = "{\"code\":\"UNEXPECTED_PAGE\",\"message\":\"Expected a complete XML catalog\"}";
        assertThatThrownBy(() -> source().fetch(BricklinkCatalogFileSource.CATEGORIES))
                .isInstanceOfSatisfying(CatalogFileException.class, e -> assertThat(e.reason()).isEqualTo(Reason.CHECK));

        status = 401;
        body = "{\"code\":\"CALLER_TOKEN_REQUIRED\",\"message\":\"The caller token is missing or wrong\"}";
        assertThatThrownBy(() -> source().fetch(BricklinkCatalogFileSource.CATEGORIES))
                .isInstanceOfSatisfying(CatalogFileException.class, e -> assertThat(e.reason()).isEqualTo(Reason.REQUEST))
                .hasMessageNotContaining("test-caller-token");

        status = 502;
        body = "<html>Bad Gateway</html>";
        assertThatThrownBy(() -> source().fetch(BricklinkCatalogFileSource.CATEGORIES))
                .isInstanceOfSatisfying(CatalogFileException.class, e -> assertThat(e.reason()).isEqualTo(Reason.REQUEST))
                .hasMessageContaining("HTTP_502");
    }

    @Test
    void aFileOverTheLimitStopsTheRun() {
        maxBytes = CATEGORIES.getBytes(StandardCharsets.UTF_8).length - 1;
        assertThatThrownBy(() -> source().fetch(BricklinkCatalogFileSource.CATEGORIES))
                .isInstanceOfSatisfying(CatalogFileException.class, e -> assertThat(e.reason()).isEqualTo(Reason.CHECK))
                .hasMessageContaining("more than the limit");

        maxBytes = CATEGORIES.getBytes(StandardCharsets.UTF_8).length;
        assertThat(source().fetch(BricklinkCatalogFileSource.CATEGORIES)).hasSize((int) maxBytes);
    }

    @Test
    void aGatewayThatIsNotConfiguredFailsWithoutARequest() {
        gateway.setCallerToken("");

        assertThatThrownBy(() -> source().fetch(BricklinkCatalogFileSource.CATEGORIES))
                .isInstanceOfSatisfying(CatalogFileException.class, e -> assertThat(e.reason()).isEqualTo(Reason.REQUEST))
                .hasMessageContaining("not configured");
        assertThat(requests).isEmpty();
    }
}
