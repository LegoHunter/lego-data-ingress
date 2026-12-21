package io.legohunter.ingress.marketplace.bricklink;

import io.legohunter.data.dto.BricklinkMarketplaceListing;
import io.legohunter.data.dto.ExternalCatalogItem;
import io.legohunter.data.dto.ItemInventory;
import io.legohunter.data.dto.MarketplaceListing;
import io.legohunter.data.dto.MarketplaceListingSyncRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

class BricklinkListingCreateSafetyServiceTest {
    private final BricklinkListingCreateSafetyService service = new BricklinkListingCreateSafetyService();

    @Test
    void allowsNonProdCreateOnlyAsStockroomWithSystemRemarks() {
        BricklinkMarketplaceSyncProperties properties = properties(false);

        BricklinkListingCreateSafetyResult result = service.verify(
                properties,
                listing(),
                bricklinkListing(),
                itemInventory(),
                request(false)
        );

        assertThat(result.allowed()).isTrue();
        assertThat(result.stockRoom()).isTrue();
        assertThat(result.stockRoomId()).isEqualTo("C");
        assertThat(result.publiclyAvailable()).isFalse();
        assertThat(result.desiredRemarks()).contains("Human notes");
        assertThat(result.desiredRemarks()).contains("LEGOHUNTER_ENV=sandbox");
        assertThat(result.desiredRemarksHash()).hasSize(64);
        assertThat(result.effectiveColorId()).isZero();
    }

    @Test
    void blocksNonProdPublicVisibilityEvenBeforePayloadMapping() {
        BricklinkListingCreateSafetyResult result = service.verify(
                properties(false),
                listing(),
                bricklinkListing(),
                itemInventory(),
                request(true)
        );

        assertThat(result.allowed()).isFalse();
        assertThat(result.statusCode()).isEqualTo("NON_PROD_PUBLIC_VISIBILITY_FORBIDDEN");
    }

    /**
     * The states of an item that is not there to sell (HOMELAB-213): not confirmed as held, a custom model
     * not built yet, paid for but not received, decals that are on a model. No lot is created for any of
     * them, although everything else about the item and its listing allows it.
     */
    @ParameterizedTest
    @ValueSource(strings = {"UNCONFIRMED", "NOT_BUILT", "NOT_RECEIVED", "APPLIED"})
    void blocksAnItemInAStateThatIsNotForSale(String inventoryStateCode) {
        ItemInventory notForSale = itemInventory();
        notForSale.setInventoryStateCode(inventoryStateCode);

        BricklinkListingCreateSafetyResult result = service.verify(
                properties(false),
                listing(),
                bricklinkListing(),
                notForSale,
                request(false)
        );

        assertThat(result.allowed()).isFalse();
        assertThat(result.statusCode()).isEqualTo("INVENTORY_NOT_AVAILABLE");
    }

    @Test
    void blocksExistingRemoteInventoryAndMismatchedPrice() {
        BricklinkMarketplaceListing existingRemote = bricklinkListing();
        existingRemote.setBricklinkInventoryId(12345);
        assertThat(service.verify(properties(false), listing(), existingRemote, itemInventory(), request(false)).statusCode())
                .isEqualTo("REMOTE_INVENTORY_ALREADY_EXISTS");

        MarketplaceListingSyncRequest mismatchedPrice = request(false);
        mismatchedPrice.setRequestedUnitPrice(new BigDecimal("200.00"));
        assertThat(service.verify(properties(false), listing(), bricklinkListing(), itemInventory(), mismatchedPrice).statusCode())
                .isEqualTo("REQUEST_PRICE_MISMATCH");
    }

    @Test
    void allowsProductionPublicCreateWhenRequested() {
        BricklinkMarketplaceListing publicListing = bricklinkListing();
        publicListing.setIsStockRoom(false);
        publicListing.setStockRoomId(null);

        BricklinkListingCreateSafetyResult result = service.verify(
                properties(true),
                listing(),
                publicListing,
                itemInventory(),
                request(true)
        );

        assertThat(result.allowed()).isTrue();
        assertThat(result.stockRoom()).isFalse();
        assertThat(result.publiclyAvailable()).isTrue();
        assertThat(result.stockRoomId()).isNull();
    }

    @Test
    void blocksMissingColorForColorSpecificItemBeforeHttpMapping() {
        MarketplaceListing partListing = listing();
        partListing.getExternalCatalogItem().setItemTypeCode("PART");

        BricklinkListingCreateSafetyResult result = service.verify(
                properties(true),
                partListing,
                bricklinkListing(),
                itemInventory(),
                request(true)
        );

        assertThat(result.allowed()).isFalse();
        assertThat(result.statusCode()).isEqualTo("MISSING_BRICKLINK_COLOR_ID");
    }

    /** A wooden toy is listed from its BrickLink "Toy, Early" item, which is gear and has no color (HOMELAB-172). */
    @Test
    void allowsAGearLotWithoutAColorAndCreatesItAsNotApplicable() {
        MarketplaceListing gearListing = listing();
        gearListing.getExternalCatalogItem().setItemTypeCode("G");
        BricklinkMarketplaceListing withoutColor = bricklinkListing();
        withoutColor.setColorId(null);

        BricklinkListingCreateSafetyResult result = service.verify(
                properties(true),
                gearListing,
                withoutColor,
                itemInventory(),
                request(true)
        );

        assertThat(result.allowed()).isTrue();
        assertThat(result.effectiveColorId()).isZero();
    }

    @Test
    void blocksACatalogItemOfAnotherCatalogThanBricklink() {
        // A LEGO wooden toys catalog entry: valid in every other respect, and "W" would even pass as
        // an item type. Only its catalog says it is not a BrickLink item.
        MarketplaceListing woodenListing = listing();
        woodenListing.getExternalCatalogItem().setExternalServiceId(1);
        woodenListing.getExternalCatalogItem().setExternalItemKey("1735-locomotive-1958");
        woodenListing.getExternalCatalogItem().setItemTypeCode("W");

        BricklinkListingCreateSafetyResult result = service.verify(
                properties(false),
                woodenListing,
                bricklinkListing(),
                itemInventory(),
                request(false)
        );

        assertThat(result.allowed()).isFalse();
        assertThat(result.statusCode()).isEqualTo("CATALOG_ITEM_NOT_BRICKLINK");

        MarketplaceListing noCatalogService = listing();
        noCatalogService.getExternalCatalogItem().setExternalServiceId(null);
        assertThat(service.verify(properties(false), noCatalogService, bricklinkListing(), itemInventory(), request(false)).statusCode())
                .isEqualTo("CATALOG_ITEM_NOT_BRICKLINK");
    }

    private BricklinkMarketplaceSyncProperties properties(boolean production) {
        BricklinkMarketplaceSyncProperties properties = new BricklinkMarketplaceSyncProperties();
        properties.setProduction(production);
        properties.setEnvironmentCode(production ? "prod" : "sandbox");
        properties.setNonProdStockRoomId("C");
        return properties;
    }

    private MarketplaceListing listing() {
        return MarketplaceListing.builder()
                .marketplaceListingId(100)
                .itemInventoryId(200)
                .listingExternalServiceId(2)
                .externalCatalogItemId(300)
                .listingStatusCode("DRAFT")
                .unitPrice(new BigDecimal("219.00"))
                .currencyCode("USD")
                .externalCatalogItem(ExternalCatalogItem.builder()
                        .externalCatalogItemId(300)
                        .externalServiceId(2)
                        .externalItemKey("6390-1")
                        .itemTypeCode("S")
                        .build())
                .build();
    }

    private BricklinkMarketplaceListing bricklinkListing() {
        return BricklinkMarketplaceListing.builder()
                .marketplaceListingId(100)
                .isStockRoom(true)
                .stockRoomId("C")
                .remarks("Human notes")
                .build();
    }

    private ItemInventory itemInventory() {
        ItemInventory itemInventory = new ItemInventory();
        itemInventory.setItemInventoryId(200);
        itemInventory.setUuid("inventory-uuid");
        itemInventory.setActive(true);
        itemInventory.setSaleIntentCode("SELLABLE");
        itemInventory.setInventoryStateCode("AVAILABLE");
        itemInventory.setNewOrUsed("U");
        itemInventory.setCompleteness("C");
        return itemInventory;
    }

    private MarketplaceListingSyncRequest request(boolean publicVisibility) {
        return MarketplaceListingSyncRequest.builder()
                .marketplaceListingId(100)
                .listingExternalServiceId(2)
                .syncRequestTypeCode("LISTING_CREATE")
                .requestedUnitPrice(new BigDecimal("219.00"))
                .currencyCode("USD")
                .remoteVisibilityScopeCode(publicVisibility ? "PUBLIC" : "STOCKROOM")
                .remoteVisibilityContainerId(publicVisibility ? null : "C")
                .remoteIsPubliclyAvailable(publicVisibility)
                .build();
    }
}
