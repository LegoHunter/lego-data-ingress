package io.legohunter.ingress.source.load;

import io.legohunter.data.dao.ExternalCatalogItemDao;
import io.legohunter.data.dao.LegoWoodenToyBricklinkPairDao;
import io.legohunter.data.dto.LegoWoodenToyBricklinkCandidate;
import io.legohunter.data.dto.LegoWoodenToyBricklinkPair;
import io.legohunter.data.dto.LegoWoodenToyOwnedBricklinkLink;
import io.legohunter.ingress.source.load.CatalogFileLoadTracker.EntryOutcome;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WoodenToyBricklinkNoticesTest {
    private static final int FERRY = 111383;
    private static final int TRAIN = 111384;
    private static final int TRAM = 111454;
    private static final long LOAD = Instant.parse("2026-12-02T14:30:55Z").getEpochSecond();

    private static class Entry extends LoadStampedEntry {
    }

    @Mock LegoWoodenToyBricklinkPairDao pairDao;
    @Mock ExternalCatalogItemDao externalCatalogItemDao;

    @InjectMocks WoodenToyBricklinkNotices notices;

    @Test
    void aPairWhoseBricklinkItemIsNoLongerListedIsNamedWithWhatIsOfferedInstead() {
        when(pairDao.findAllPairs()).thenReturn(List.of(
                pair(7, FERRY, "330-ferry-1957", "ferry", true),
                pair(8, TRAIN, "330-train-1943", "pulltrain6", false),
                pair(9, TRAM, "412-tram-with-trailer-1948", "pulltram", true)));
        when(pairDao.findCandidates(FERRY)).thenReturn(List.of(
                candidate("CONFIRMED", "ferry", true), candidate("NUMBER_RULE", "330", false)));
        when(pairDao.findCandidates(TRAM)).thenReturn(List.of(candidate("CONFIRMED", "pulltram", true)));
        when(pairDao.findOwnedWoodenToyLinks()).thenReturn(List.of());

        assertThat(notices.notices()).containsExactly(
                "pair 7: BrickLink no longer lists ferry, confirmed for wooden toys entry 330-ferry-1957; "
                        + "offered instead: 330 (by number)",
                "pair 9: BrickLink no longer lists pulltram, confirmed for wooden toys entry 412-tram-with-trailer-1948");
    }

    @Test
    void anOwnedToyIsNamedWhenItsBricklinkItemIsGoneOrWhenItHasNoLinkAndOneIsOffered() {
        when(pairDao.findAllPairs()).thenReturn(List.of());
        when(pairDao.findOwnedWoodenToyLinks()).thenReturn(List.of(
                link(981, FERRY, "330-ferry-1957", "ferry", true),
                link(982, TRAIN, "330-train-1943", null, null),
                link(983, FERRY, "330-ferry-1957", "330", false),
                // Two BrickLink links, one of them still listed: nothing to do.
                link(985, FERRY, "330-ferry-1957", "330", false),
                link(985, FERRY, "330-ferry-1957", "ferry", true),
                // No link and nothing offered: not sold on BrickLink, which is not a fault.
                link(986, TRAM, "412-tram-with-trailer-1948", null, null)));
        when(pairDao.findCandidates(FERRY)).thenReturn(List.of(candidate("NUMBER_RULE", "330", false)));
        when(pairDao.findCandidates(TRAIN)).thenReturn(List.of(
                candidate("CONFIRMED", "pulltrain6", false), candidate("CONFIRMED", "gone", true)));
        when(pairDao.findCandidates(TRAM)).thenReturn(List.of());

        assertThat(notices.notices()).containsExactly(
                "item 981 (330-ferry-1957): BrickLink no longer lists its item ferry; offered instead: 330 (by number)",
                "item 982 (330-train-1943) has no BrickLink link; offered: pulltrain6 (confirmed)");
    }

    @Test
    void onlyAGearLoadCarriesTheNotices() {
        CatalogFileLoads loads = new CatalogFileLoads(new CatalogLoadMetrics(new SimpleMeterRegistry()),
                externalCatalogItemDao, Duration.ofMinutes(15),
                Clock.fixed(Instant.parse("2026-12-02T14:31:00Z"), ZoneOffset.UTC), notices);
        when(externalCatalogItemDao.countByExternalServiceIdAndItemTypeCode(2, "S")).thenReturn(1);
        when(externalCatalogItemDao.countByExternalServiceIdAndItemTypeCode(2, "G")).thenReturn(1);

        loads.bricklinkItems().record(entry("bricklink/catalog/Sets.xml"), "S", EntryOutcome.UNCHANGED, null);
        assertThat(loads.bricklinkItems().status().lastReport().notices()).isEmpty();
        verify(pairDao, never()).findAllPairs();

        when(pairDao.findAllPairs()).thenReturn(List.of(pair(7, FERRY, "330-ferry-1957", "ferry", true)));
        when(pairDao.findCandidates(FERRY)).thenReturn(List.of());
        when(pairDao.findOwnedWoodenToyLinks()).thenReturn(List.of());
        loads.bricklinkItems().record(entry("bricklink/catalog/Gear.xml"), "G", EntryOutcome.UNCHANGED, null);

        CatalogFileLoadReport report = loads.bricklinkItems().status().lastReport();
        assertThat(report.notices()).containsExactly(
                "pair 7: BrickLink no longer lists ferry, confirmed for wooden toys entry 330-ferry-1957");
        // A notice is about the wooden toys, not about the load: the load itself completed.
        assertThat(report.outcome()).isEqualTo(CatalogFileLoadReport.Outcome.COMPLETED);
    }

    private static Entry entry(String file) {
        Entry entry = new Entry();
        entry.setCatalogLoadEpochSecond(LOAD);
        entry.setCatalogLoadFileKey(file);
        entry.setCatalogLoadPosition(0);
        entry.setCatalogLoadEntries(1);
        return entry;
    }

    private static LegoWoodenToyBricklinkPair pair(int id, int woodenToy, String key, String bricklink, boolean gone) {
        return LegoWoodenToyBricklinkPair.builder().legoWoodenToyBricklinkPairId(id).woodenToyCatalogItemId(woodenToy)
                .woodenToyKey(key).bricklinkItemNumber(bricklink).bricklinkNoLongerListed(gone).build();
    }

    private static LegoWoodenToyBricklinkCandidate candidate(String source, String bricklink, boolean gone) {
        return LegoWoodenToyBricklinkCandidate.builder().source(source).bricklinkItemNumber(bricklink)
                .noLongerListed(gone).build();
    }

    private static LegoWoodenToyOwnedBricklinkLink link(int item, int woodenToy, String key, String bricklink, Boolean gone) {
        return LegoWoodenToyOwnedBricklinkLink.builder().itemInventoryId(item).woodenToyCatalogItemId(woodenToy)
                .woodenToyKey(key).bricklinkCatalogItemId(bricklink == null ? null : 1).bricklinkItemNumber(bricklink)
                .bricklinkNoLongerListed(gone).build();
    }
}
