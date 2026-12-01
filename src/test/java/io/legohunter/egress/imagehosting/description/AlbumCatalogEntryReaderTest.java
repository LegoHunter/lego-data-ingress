package io.legohunter.egress.imagehosting.description;

import io.legohunter.data.dao.ExternalCatalogItemDao;
import io.legohunter.data.dao.ItemInventoryExternalCatalogItemDao;
import io.legohunter.data.dao.LegoWoodenToyCatalogDao;
import io.legohunter.data.dto.ExternalCatalogItem;
import io.legohunter.data.dto.ItemInventoryExternalCatalogItem;
import io.legohunter.data.dto.LegoWoodenToyCatalogItem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AlbumCatalogEntryReaderTest {
    private static final int LEGO = 1;
    private static final int BRICKLINK = 2;

    @Mock private ItemInventoryExternalCatalogItemDao itemInventoryExternalCatalogItemDao;
    @Mock private ExternalCatalogItemDao externalCatalogItemDao;
    @Mock private LegoWoodenToyCatalogDao legoWoodenToyCatalogDao;

    @InjectMocks
    private AlbumCatalogEntryReader reader;

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "A/76  | Goods Train, Locomotive and 2 Wagons in a box",
            "410   | Train",
            "112/b | Wagons for a Train Set"
    })
    void aWoodenToyIsTitledByItsProductNumberWithItsEnglishTitleAsSubtitle(String productNumber, String englishTitle) {
        ExternalCatalogItem toy = catalogItem(7001, LEGO, "W", "the-entry-key", englishTitle);
        links(link(7001, true));
        when(externalCatalogItemDao.findByExternalCatalogItemId(7001)).thenReturn(Optional.of(toy));
        when(legoWoodenToyCatalogDao.findItem(7001)).thenReturn(Optional.of(detail(productNumber, englishTitle, "Tog")));

        AlbumCatalogEntry entry = reader.read(100).orElseThrow();

        assertThat(entry.catalogItem()).isSameAs(toy);
        assertThat(entry.title()).isEqualTo("Lego Wooden Toy - " + productNumber);
        assertThat(entry.subtitle()).isEqualTo(englishTitle);
        assertThat(entry.factsLeftOut()).containsExactlyInAnyOrder(
                AlbumCatalogEntry.ItemFact.INSTRUCTIONS_CONDITION,
                AlbumCatalogEntry.ItemFact.BUILT_ONCE
        );
    }

    @Test
    void thePrimaryLinkNamesTheAlbumEvenWhenTheItemAlsoHasABricklinkLink() {
        links(link(501, false), link(7001, true));
        when(externalCatalogItemDao.findByExternalCatalogItemId(7001))
                .thenReturn(Optional.of(catalogItem(7001, LEGO, "W", "330-ferry-1957", "Ferry")));
        when(legoWoodenToyCatalogDao.findItem(7001)).thenReturn(Optional.of(detail("330", "Ferry", "Færge")));

        assertThat(reader.read(100).orElseThrow().title()).isEqualTo("Lego Wooden Toy - 330");
    }

    @Test
    void aBricklinkItemKeepsItsNumberAndNameAndEveryFactApplies() {
        links(link(501, true), link(7001, false));
        when(externalCatalogItemDao.findByExternalCatalogItemId(501))
                .thenReturn(Optional.of(catalogItem(501, BRICKLINK, "S", "4558-1", "Metroliner")));

        AlbumCatalogEntry entry = reader.read(100).orElseThrow();

        assertThat(entry.title()).isEqualTo("4558-1 - Metroliner");
        assertThat(entry.subtitle()).isNull();
        assertThat(entry.factsLeftOut()).isEmpty();
        verifyNoInteractions(legoWoodenToyCatalogDao);
    }

    @Test
    void aWoodenToyWithoutAnEnglishTitleTakesItsOriginalTitleAsSubtitle() {
        links(link(7001, true));
        when(externalCatalogItemDao.findByExternalCatalogItemId(7001))
                .thenReturn(Optional.of(catalogItem(7001, LEGO, "W", "410-tog", "Tog")));
        when(legoWoodenToyCatalogDao.findItem(7001)).thenReturn(Optional.of(detail(" 410 ", " ", "Tog")));

        AlbumCatalogEntry entry = reader.read(100).orElseThrow();

        assertThat(entry.title()).isEqualTo("Lego Wooden Toy - 410");
        assertThat(entry.subtitle()).isEqualTo("Tog");
    }

    @Test
    void aWoodenToyWithoutAProductNumberFallsBackToKeyAndName() {
        links(link(7001, true));
        when(externalCatalogItemDao.findByExternalCatalogItemId(7001))
                .thenReturn(Optional.of(catalogItem(7001, LEGO, "W", "410-tog", "Tog")));
        when(legoWoodenToyCatalogDao.findItem(7001)).thenReturn(Optional.empty());

        AlbumCatalogEntry entry = reader.read(100).orElseThrow();

        assertThat(entry.title()).isEqualTo("410-tog - Tog");
        assertThat(entry.factsLeftOut()).isEmpty();
    }

    @Test
    void anItemWithoutAPrimaryLinkOrWithANamelessCatalogItemHasNoEntry() {
        links();
        assertThat(reader.read(100)).isEmpty();

        links(link(501, true));
        when(externalCatalogItemDao.findByExternalCatalogItemId(501))
                .thenReturn(Optional.of(catalogItem(501, BRICKLINK, "S", "4558-1", " ")));
        assertThat(reader.read(100)).isEmpty();
    }

    private void links(ItemInventoryExternalCatalogItem... links) {
        when(itemInventoryExternalCatalogItemDao.findByItemInventoryId(100)).thenReturn(Set.of(links));
    }

    private static ItemInventoryExternalCatalogItem link(int externalCatalogItemId, boolean primary) {
        return ItemInventoryExternalCatalogItem.builder()
                .itemInventoryId(100)
                .externalCatalogItemId(externalCatalogItemId)
                .primary(primary)
                .build();
    }

    private static ExternalCatalogItem catalogItem(int id, int serviceId, String typeCode, String key, String name) {
        return ExternalCatalogItem.builder()
                .externalCatalogItemId(id)
                .externalServiceId(serviceId)
                .itemTypeCode(typeCode)
                .externalItemKey(key)
                .itemName(name)
                .build();
    }

    private static LegoWoodenToyCatalogItem detail(String productNumber, String englishTitle, String originalTitle) {
        return LegoWoodenToyCatalogItem.builder()
                .productNumber(productNumber)
                .englishTitle(englishTitle)
                .originalTitle(originalTitle)
                .build();
    }
}
