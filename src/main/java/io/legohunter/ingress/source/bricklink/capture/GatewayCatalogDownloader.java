package io.legohunter.ingress.source.bricklink.capture;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.legohunter.ingress.marketplace.bricklink.BricklinkWebGatewayProperties;
import io.legohunter.ingress.source.capture.file.BoundedBody;
import io.legohunter.ingress.source.capture.file.CatalogFileException;
import io.legohunter.ingress.source.capture.file.CatalogFileException.Reason;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;

/**
 * Asks this environment's BrickLink web gateway for a catalog file. The gateway holds the signed-in BrickLink
 * session; BrickLink offers the catalog download to a signed-in member only.
 *
 * <p>What an answer means for the run:
 * <ul>
 *   <li>the gateway cannot work now (signed out, recovering, busy, unreachable): the run is put off. The
 *       gateway's session has its own alert, and nothing is wrong with the request;</li>
 *   <li>BrickLink answered something that is not a catalog: the run stops on a check;</li>
 *   <li>anything else: the request failed.</li>
 * </ul>
 */
@Slf4j
public class GatewayCatalogDownloader {
    /** The gateway's codes for "cannot work now". */
    private static final Set<String> CANNOT_WORK_NOW =
            Set.of("SESSION_SIGNED_OUT", "SESSION_RECOVERING", "SESSION_UNKNOWN", "GATEWAY_BUSY");
    private static final String UNEXPECTED_PAGE = "UNEXPECTED_PAGE";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final BricklinkWebGatewayProperties gateway;
    private final Duration requestTimeout;
    private final long maxBytes;
    private final HttpClient httpClient;

    public GatewayCatalogDownloader(BricklinkWebGatewayProperties gateway, Duration connectTimeout,
                                    Duration requestTimeout, long maxBytes) {
        this.gateway = gateway;
        this.requestTimeout = requestTimeout;
        this.maxBytes = maxBytes;
        this.httpClient = HttpClient.newBuilder().connectTimeout(connectTimeout).build();
    }

    /** The catalog items of one BrickLink item type, as XML. */
    public byte[] items(String itemType) {
        return get("view=ITEMS&itemType=" + itemType, "the catalog items of type " + itemType);
    }

    /** BrickLink's catalog categories, as XML. */
    public byte[] categories() {
        return get("view=CATEGORIES", "the catalog categories");
    }

    private byte[] get(String query, String what) {
        if (!gateway.configured()) {
            throw new CatalogFileException(Reason.REQUEST,
                    "the BrickLink web gateway is not configured in this environment (address or caller token)");
        }
        String base = gateway.getBaseUrl().trim();
        HttpRequest request = HttpRequest.newBuilder(URI.create(
                        (base.endsWith("/") ? base.substring(0, base.length() - 1) : base) + "/catalog/download?" + query))
                .timeout(requestTimeout)
                .header("Authorization", "Bearer " + gateway.getCallerToken())
                .GET()
                .build();
        int status;
        byte[] body;
        try {
            HttpResponse<InputStream> response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            status = response.statusCode();
            // Held whole (it is checked before it is put), but never more than the limit.
            body = BoundedBody.read(response.body(), maxBytes, "the BrickLink web gateway, for " + what);
        } catch (IOException e) {
            // Connection refused, timeout, no route: the gateway pod is down or restarting.
            log.warn("bricklink.web_gateway.unreachable what=\"{}\" error={}", what, e.getClass().getSimpleName());
            throw new CatalogFileException(Reason.UNAVAILABLE,
                    "the BrickLink web gateway could not be reached for %s: %s".formatted(what, e.getClass().getSimpleName()), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CatalogFileException(Reason.REQUEST, "the request for %s was interrupted".formatted(what), e);
        }
        if (status == 200) {
            return body;
        }
        String code = "HTTP_" + status;
        String message = "";
        try {
            JsonNode json = MAPPER.readTree(new String(body, StandardCharsets.UTF_8));
            if (json != null && json.hasNonNull("code")) {
                code = json.get("code").asText();
                message = json.path("message").asText("");
            }
        } catch (Exception ignored) {
            // Not JSON (a proxy error page, for example): the status alone decides.
        }
        String text = "the BrickLink web gateway answered %s for %s%s"
                .formatted(code, what, message.isBlank() ? "" : ": " + message);
        if (CANNOT_WORK_NOW.contains(code)) {
            throw new CatalogFileException(Reason.UNAVAILABLE, text);
        }
        throw new CatalogFileException(UNEXPECTED_PAGE.equals(code) ? Reason.CHECK : Reason.REQUEST, text);
    }
}
