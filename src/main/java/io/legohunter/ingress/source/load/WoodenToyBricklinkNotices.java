package io.legohunter.ingress.source.load;

import io.legohunter.data.dao.LegoWoodenToyBricklinkPairDao;
import io.legohunter.data.dto.LegoWoodenToyBricklinkCandidate;
import io.legohunter.data.dto.LegoWoodenToyBricklinkPair;
import io.legohunter.data.dto.LegoWoodenToyOwnedBricklinkLink;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * What a BrickLink gear load means for the wooden toys, as lines for the load report.
 *
 * <p>A wooden toy is sold on BrickLink through a second catalog link to BrickLink's item, and BrickLink
 * renumbers and removes those items. After a gear load this says:
 * <ul>
 *   <li>which owner-confirmed pair names a BrickLink item that is no longer listed;</li>
 *   <li>which wooden toy in hand is linked to a BrickLink item that is no longer listed;</li>
 *   <li>which wooden toy in hand has no BrickLink link although a BrickLink item is offered for its entry.</li>
 * </ul>
 * Each line names what is offered instead, when something is. Nothing is changed: the owner decides.
 */
@Component
@RequiredArgsConstructor
public class WoodenToyBricklinkNotices {
    private final LegoWoodenToyBricklinkPairDao legoWoodenToyBricklinkPairDao;

    public List<String> notices() {
        List<String> notices = new ArrayList<>();
        Map<Integer, List<LegoWoodenToyBricklinkCandidate>> candidatesByEntry = new HashMap<>();

        for (LegoWoodenToyBricklinkPair pair : legoWoodenToyBricklinkPairDao.findAllPairs()) {
            if (Boolean.TRUE.equals(pair.getBricklinkNoLongerListed())) {
                notices.add("pair %d: BrickLink no longer lists %s, confirmed for wooden toys entry %s%s".formatted(
                        pair.getLegoWoodenToyBricklinkPairId(), pair.getBricklinkItemNumber(), pair.getWoodenToyKey(),
                        offered(listed(candidatesByEntry, pair.getWoodenToyCatalogItemId()), "; offered instead: ")));
            }
        }

        List<LegoWoodenToyOwnedBricklinkLink> links = legoWoodenToyBricklinkPairDao.findOwnedWoodenToyLinks();
        // An item is linked for BrickLink when at least one of its BrickLink links is still listed.
        Set<Integer> itemsWithListedLink = new HashSet<>();
        for (LegoWoodenToyOwnedBricklinkLink link : links) {
            if (link.getBricklinkCatalogItemId() != null && !Boolean.TRUE.equals(link.getBricklinkNoLongerListed())) {
                itemsWithListedLink.add(link.getItemInventoryId());
            }
        }
        for (LegoWoodenToyOwnedBricklinkLink link : links) {
            List<LegoWoodenToyBricklinkCandidate> listed = listed(candidatesByEntry, link.getWoodenToyCatalogItemId());
            if (link.getBricklinkCatalogItemId() == null) {
                if (!listed.isEmpty()) {
                    notices.add("item %d (%s) has no BrickLink link; offered: %s".formatted(
                            link.getItemInventoryId(), link.getWoodenToyKey(), offered(listed, "")));
                }
            } else if (Boolean.TRUE.equals(link.getBricklinkNoLongerListed())
                    && !itemsWithListedLink.contains(link.getItemInventoryId())) {
                notices.add("item %d (%s): BrickLink no longer lists its item %s%s".formatted(
                        link.getItemInventoryId(), link.getWoodenToyKey(), link.getBricklinkItemNumber(),
                        offered(listed, "; offered instead: ")));
            }
        }
        return notices;
    }

    /** The candidates of an entry that BrickLink still lists, confirmed pairs first. */
    private List<LegoWoodenToyBricklinkCandidate> listed(Map<Integer, List<LegoWoodenToyBricklinkCandidate>> cache,
                                                         Integer woodenToyCatalogItemId) {
        return cache.computeIfAbsent(woodenToyCatalogItemId, id -> legoWoodenToyBricklinkPairDao.findCandidates(id)
                .stream()
                .filter(candidate -> !Boolean.TRUE.equals(candidate.getNoLongerListed()))
                .toList());
    }

    private static String offered(List<LegoWoodenToyBricklinkCandidate> candidates, String prefix) {
        if (candidates.isEmpty()) {
            return "";
        }
        return prefix + candidates.stream()
                .map(candidate -> "%s (%s)".formatted(candidate.getBricklinkItemNumber(),
                        LegoWoodenToyBricklinkCandidate.SOURCE_CONFIRMED.equals(candidate.getSource())
                                ? "confirmed" : "by number"))
                .collect(Collectors.joining(", "));
    }
}
