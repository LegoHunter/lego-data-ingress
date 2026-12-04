package io.legohunter.ingress.source.capture.file;

import com.sun.net.httpserver.HttpServer;
import io.legohunter.ingress.source.capture.file.CatalogFileException.Reason;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Against a local HTTP server standing in for the download site. */
class HttpFileFetcherTest {
    private final List<String> requests = new ArrayList<>();
    private final AtomicInteger failuresLeft = new AtomicInteger();
    private final AtomicInteger pauses = new AtomicInteger();
    private HttpServer server;
    private String base;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            requests.add(path + " agent=" + exchange.getRequestHeaders().getFirst("User-Agent"));
            int status = 200;
            if (path.contains("missing")) {
                status = 404;
            } else if (failuresLeft.getAndDecrement() > 0) {
                status = 502;
            }
            byte[] body = ("body of " + path).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void aFileIsFetchedWithTheUserAgent() {
        byte[] body = fetcher(1000).get(base + "/sets.csv.gz");

        assertThat(new String(body, StandardCharsets.UTF_8)).isEqualTo("body of /sets.csv.gz");
        assertThat(requests).containsExactly("/sets.csv.gz agent=lego-data-ingress");
        assertThat(pauses).hasValue(0);
    }

    @Test
    void aServerErrorIsTriedAgainAfterAPause() {
        failuresLeft.set(2);

        assertThat(fetcher(1000).get(base + "/sets.csv.gz")).isNotEmpty();
        assertThat(requests).hasSize(3);
        assertThat(pauses).hasValue(2);
    }

    @Test
    void aServerErrorOnEveryTryFailsTheRequest() {
        failuresLeft.set(10);

        assertThatThrownBy(() -> fetcher(1000).get(base + "/sets.csv.gz"))
                .isInstanceOfSatisfying(CatalogFileException.class,
                        e -> assertThat(e.reason()).isEqualTo(Reason.REQUEST))
                .hasMessageContaining("failed after 3 tries: status 502");
        assertThat(requests).hasSize(3);
    }

    @Test
    void anyOtherAnswerFailsAtOnce() {
        assertThatThrownBy(() -> fetcher(1000).get(base + "/missing.csv.gz"))
                .isInstanceOfSatisfying(CatalogFileException.class,
                        e -> assertThat(e.reason()).isEqualTo(Reason.REQUEST))
                .hasMessageContaining("status 404");
        assertThat(requests).hasSize(1);
    }

    @Test
    void aFileOverTheLimitStopsTheRun() {
        assertThatThrownBy(() -> fetcher(5).get(base + "/sets.csv.gz"))
                .isInstanceOfSatisfying(CatalogFileException.class,
                        e -> assertThat(e.reason()).isEqualTo(Reason.CHECK))
                .hasMessageContaining("more than the limit of 5 bytes");
    }

    @Test
    void anUnusableAddressFailsTheRequest() {
        assertThatThrownBy(() -> fetcher(1000).get("not an address"))
                .isInstanceOfSatisfying(CatalogFileException.class,
                        e -> assertThat(e.reason()).isEqualTo(Reason.REQUEST));
        assertThat(requests).isEmpty();
    }

    private HttpFileFetcher fetcher(long maxBytes) {
        return new HttpFileFetcher("lego-data-ingress", Duration.ofSeconds(5), Duration.ofSeconds(5), 3,
                Duration.ofSeconds(15), maxBytes, duration -> pauses.incrementAndGet());
    }
}
