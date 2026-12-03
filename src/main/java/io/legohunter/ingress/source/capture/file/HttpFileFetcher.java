package io.legohunter.ingress.source.capture.file;

import io.legohunter.ingress.source.capture.Pauser;
import io.legohunter.ingress.source.capture.file.CatalogFileException.Reason;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * Fetches a file with a plain HTTP GET. A server error (5xx) or a connection failure is tried again after a
 * pause, up to {@code maxAttempts}; any other answer than 200 fails at once.
 */
@Slf4j
public class HttpFileFetcher {
    private final HttpClient httpClient;
    private final String userAgent;
    private final Duration requestTimeout;
    private final int maxAttempts;
    private final Duration retryPause;
    private final long maxBytes;
    private final Pauser pauser;

    public HttpFileFetcher(String userAgent, Duration connectTimeout, Duration requestTimeout, int maxAttempts,
                           Duration retryPause, long maxBytes, Pauser pauser) {
        this.httpClient = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(connectTimeout)
                .build();
        this.userAgent = userAgent;
        this.requestTimeout = requestTimeout;
        this.maxAttempts = Math.max(1, maxAttempts);
        this.retryPause = retryPause;
        this.maxBytes = maxBytes;
        this.pauser = pauser;
    }

    public byte[] get(String url) {
        HttpRequest request;
        try {
            request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(requestTimeout)
                    .header("User-Agent", userAgent)
                    .GET()
                    .build();
        } catch (IllegalArgumentException e) {
            throw new CatalogFileException(Reason.REQUEST, "address is not usable: " + url, e);
        }
        for (int attempt = 1; ; attempt++) {
            String failure;
            Throwable cause = null;
            try {
                HttpResponse<byte[]> response = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
                int status = response.statusCode();
                if (status == 200) {
                    byte[] body = response.body();
                    if (body.length > maxBytes) {
                        throw new CatalogFileException(Reason.CHECK,
                                "%s answered %d bytes, over the limit of %d".formatted(url, body.length, maxBytes));
                    }
                    return body;
                }
                failure = "status " + status;
                if (status < 500) {
                    throw new CatalogFileException(Reason.REQUEST, url + " answered " + failure);
                }
            } catch (IOException e) {
                failure = e.getClass().getSimpleName() + ": " + e.getMessage();
                cause = e;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CatalogFileException(Reason.REQUEST, url + " was interrupted", e);
            }
            if (attempt >= maxAttempts) {
                throw new CatalogFileException(Reason.REQUEST,
                        "%s failed after %d tries: %s".formatted(url, attempt, failure), cause);
            }
            log.warn("catalog_capture.request_retry url={} attempt={} failure={}", url, attempt, failure);
            pauser.pause(retryPause);
        }
    }
}
