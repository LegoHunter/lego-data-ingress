package io.legohunter.ingress.pricing;

import com.bricklink.api.ajax.model.v1.ItemForSale;
import io.legohunter.data.dao.MarketListingDao;
import io.legohunter.data.dto.MarketListing;
import io.legohunter.ingress.marketplace.bricklink.BricklinkWebGatewayClient;
import io.legohunter.ingress.marketplace.bricklink.BricklinkWebGatewayClient.Answer;
import io.legohunter.ingress.marketplace.bricklink.BricklinkWebGatewayClient.Kind;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.Objects;
import java.util.Optional;

/**
 * Gives a crawled BrickLink lot its Extended Description.
 *
 * <p>BrickLink limits a lot's short description to 255 characters, so sellers put the detail that separates
 * comparables (box, instructions, missing parts) in the Extended Description. The crawl's for-sale list only
 * flags that a lot has one. The text is in the seller's store, and only a browser gets it, so it is read one lot
 * at a time through the BrickLink web gateway: two BrickLink page requests per read.
 *
 * <p>A lot is crawled again every week and its text rarely changes, so a read is the exception:
 * <ul>
 *   <li>A lot without the flag is never read.</li>
 *   <li>A lot whose text was read before, whose short description is unchanged since, and whose text is
 *       younger than {@code refresh-after}, gets the text of its previous row. The copy keeps the time the
 *       text was really read.</li>
 *   <li>Every other flagged lot is read: a new lot, a lot whose short description changed (the seller
 *       edited the lot), and a lot whose text is older than {@code refresh-after} (a seller can edit the
 *       Extended Description alone, which nothing else shows).</li>
 * </ul>
 *
 * <p>The text is an extra. Nothing here may fail the snapshot: a lot whose text cannot be read is stored
 * without it, or with its previous text when its short description is unchanged, and is tried again at its
 * next crawl. After a gateway that cannot work, too many failures, or {@code max-reads-per-run} reads, the
 * rest of the run reads nothing more.
 */
@Slf4j
final class CrawledLotExtendedDescriptions {
    /** The gateway's answer for a lot the seller's store no longer has: sold or removed since the list was fetched. */
    static final String STORE_LOT_NOT_FOUND = "STORE_LOT_NOT_FOUND";

    private final BricklinkPricingCrawlProperties.ExtendedDescription settings;
    private final MarketListingDao marketListingDao;
    /** Null when this deployment has no gateway client. */
    private final BricklinkWebGatewayClient gateway;
    private final boolean gatewayConfigured;

    CrawledLotExtendedDescriptions(BricklinkPricingCrawlProperties.ExtendedDescription settings,
                                   MarketListingDao marketListingDao,
                                   BricklinkWebGatewayClient gateway,
                                   boolean gatewayConfigured) {
        this.settings = settings;
        this.marketListingDao = marketListingDao;
        this.gateway = gateway;
        this.gatewayConfigured = gatewayConfigured;
    }

    /** Sets the Extended Description of the listing and when it was read, or leaves both unset. Never throws. */
    void capture(MarketListing listing, ItemForSale lot, ZonedDateTime now, Run run) {
        if (!settings.isEnabled() || !flagged(lot) || lot.getIdInv() == null
                || lot.getStrSellerUsername() == null || lot.getStrSellerUsername().isBlank()) {
            return;
        }
        try {
            Optional<MarketListing> previous = marketListingDao.findLatestWithExtendedDescription(
                    BricklinkPricingCrawlService.MARKETPLACE_CODE, String.valueOf(lot.getIdInv()));
            boolean lotUnchanged = previous.isPresent()
                    && Objects.equals(text(previous.get().getDescription()), text(lot.getStrDesc()));
            if (lotUnchanged && !old(previous.get(), now)) {
                copy(previous.get(), listing);
                run.reused++;
                return;
            }
            Optional<String> read = read(lot, run);
            if (read.isPresent()) {
                listing.setExtendedDescription(read.get());
                listing.setExtendedDescriptionFetchedAt(now);
                run.read++;
            } else if (lotUnchanged) {
                // Only its age asked for a new read. The old text is still the best known, and its date says how old it is.
                copy(previous.get(), listing);
                run.keptOld++;
            } else {
                run.notRead++;
            }
        } catch (RuntimeException e) {
            run.notRead++;
            log.warn("bricklink.pricing.crawl.extended_description.error externalListingId={} error={}",
                    lot.getIdInv(), e.getClass().getSimpleName());
        }
    }

    private Optional<String> read(ItemForSale lot, Run run) {
        if (run.stoppedBy != null) {
            return Optional.empty();
        }
        if (gateway == null || !gatewayConfigured) {
            stop(run, "GATEWAY_NOT_CONFIGURED");
            return Optional.empty();
        }
        if (run.asked >= settings.effectiveMaxReadsPerRun()) {
            stop(run, "MAX_READS_PER_RUN");
            return Optional.empty();
        }
        run.asked++;
        Answer answer = gateway.readStoreLotExtendedDescription(lot.getStrSellerUsername().trim(), lot.getIdInv());
        if (answer.kind() == Kind.STORED) {
            return Optional.of(text(answer.storedText()));
        }
        if (answer.kind() == Kind.CANNOT_WORK) {
            // Signed out, recovering, busy or unreachable: the next lot would get the same answer.
            stop(run, answer.code());
            return Optional.empty();
        }
        if (answer.kind() == Kind.REFUSED && STORE_LOT_NOT_FOUND.equals(answer.code())) {
            run.notFound++;
            log.info("bricklink.pricing.crawl.extended_description.lot_gone externalListingId={} seller={}",
                    lot.getIdInv(), lot.getStrSellerUsername());
            return Optional.empty();
        }
        run.failed++;
        log.warn("bricklink.pricing.crawl.extended_description.failed externalListingId={} seller={} code={} message={}",
                lot.getIdInv(), lot.getStrSellerUsername(), answer.code(), answer.message());
        if (run.failed >= settings.effectiveMaxFailuresPerRun()) {
            // BrickLink is answering something else than its stores: stop asking it through the owner's browser.
            stop(run, "MAX_FAILURES_PER_RUN");
        }
        return Optional.empty();
    }

    private static void stop(Run run, String reason) {
        run.stoppedBy = reason;
        log.warn("bricklink.pricing.crawl.extended_description.stopped reason={}", reason);
    }

    private boolean old(MarketListing previous, ZonedDateTime now) {
        Duration refreshAfter = settings.getRefreshAfter();
        if (refreshAfter == null || refreshAfter.isZero() || refreshAfter.isNegative()) {
            return false;
        }
        ZonedDateTime fetchedAt = previous.getExtendedDescriptionFetchedAt();
        return fetchedAt == null || !fetchedAt.plus(refreshAfter).isAfter(now);
    }

    private static void copy(MarketListing previous, MarketListing listing) {
        listing.setExtendedDescription(text(previous.getExtendedDescription()));
        listing.setExtendedDescriptionFetchedAt(previous.getExtendedDescriptionFetchedAt());
    }

    private static boolean flagged(ItemForSale lot) {
        return lot.getHasExtendedDescription() != null && lot.getHasExtendedDescription() == 1;
    }

    private static String text(String value) {
        return value == null ? "" : value;
    }

    /** What happened to the flagged lots of one crawl run. */
    static final class Run {
        /** Read from BrickLink in this run. */
        int read;
        /** Given the text of the lot's previous row, with no read. */
        int reused;
        /** Due for a new read that did not happen, so the previous text was kept. */
        int keptOld;
        /** The seller's store no longer had the lot. */
        int notFound;
        /** The gateway answered a failure. */
        int failed;
        /** Stored without a text: not read and nothing to keep. */
        int notRead;
        /** Reads asked of the gateway in this run, whatever their outcome. */
        int asked;
        /** Why the run stopped reading, or null while it has not. */
        String stoppedBy;

        boolean sawFlaggedLots() {
            return read + reused + keptOld + notRead > 0;
        }
    }
}
