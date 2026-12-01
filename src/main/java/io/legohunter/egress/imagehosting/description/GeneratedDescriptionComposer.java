package io.legohunter.egress.imagehosting.description;

import io.legohunter.data.dao.ExternalImageAlbumDao;
import io.legohunter.data.dao.ItemInventoryDao;
import io.legohunter.data.dao.ItemInventoryPhotoDao;
import io.legohunter.data.dto.ExternalImageAlbum;
import io.legohunter.data.dto.ItemInventory;
import io.legohunter.data.dto.ItemInventoryPhoto;
import io.legohunter.egress.imagehosting.ImageHostingSyncProperties;
import io.legohunter.imaging.metadata.model.ConditionEnum;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class GeneratedDescriptionComposer {
    private final ItemInventoryDao itemInventoryDao;
    private final ItemInventoryPhotoDao itemInventoryPhotoDao;
    private final AlbumCatalogEntryReader albumCatalogEntryReader;
    private final ExternalImageAlbumDao externalImageAlbumDao;
    private final ImageHostingSyncProperties properties;

    public GeneratedItemDescription compose(GeneratedDescriptionRequest request) {
        if (request == null || request.getItemInventoryId() == null) {
            throw new IllegalArgumentException("itemInventoryId is required");
        }

        ImageHostingSyncProperties.ResolvedProvider provider = properties.resolveProvider(
                request.getProvider(),
                request.getExternalServiceId()
        );
        ItemInventory inventory = itemInventoryDao.findByItemInventoryId(request.getItemInventoryId())
                .orElseThrow(() -> new IllegalArgumentException(
                        "No item inventory found for id [%s]".formatted(request.getItemInventoryId())
                ));
        AlbumCatalogEntry catalogEntry = albumCatalogEntryReader.read(inventory.getItemInventoryId()).orElse(null);
        ExternalImageAlbum album = externalImageAlbumDao.findByExternalServiceIdAndItemInventoryId(
                provider.externalServiceId(),
                inventory.getItemInventoryId()
        ).orElse(null);
        List<ItemInventoryPhoto> photos = sortedPhotos(itemInventoryPhotoDao.findByItemInventoryId(
                inventory.getItemInventoryId()
        ));

        return compose(provider, inventory, catalogEntry, album, photos);
    }

    /**
     * The title and description of an item's album. The description is composed from the title, the item's facts,
     * the photo captions and the photo link. The item's catalog entry may add a subtitle to the first line and
     * name facts that do not apply; a wooden toy does both.
     */
    public GeneratedItemDescription compose(
            ImageHostingSyncProperties.ResolvedProvider provider,
            ItemInventory inventory,
            AlbumCatalogEntry catalogEntry,
            ExternalImageAlbum album,
            List<ItemInventoryPhoto> photos
    ) {
        if (provider == null) {
            throw new IllegalArgumentException("provider is required");
        }
        if (inventory == null) {
            throw new IllegalArgumentException("inventory is required");
        }

        String title = title(inventory, catalogEntry);
        List<String> facts = facts(inventory, catalogEntry);
        List<String> captions = captions(photos);
        String photoUrl = photoUrl(album);
        String subtitle = catalogEntry == null ? null : catalogEntry.subtitle();
        String description = description(inventory, title, subtitle, facts, captions, photoUrl);

        GeneratedItemDescription.GeneratedItemDescriptionBuilder builder = GeneratedItemDescription.builder()
                .itemInventoryId(inventory.getItemInventoryId())
                .provider(provider.provider())
                .externalServiceId(provider.externalServiceId())
                .title(title)
                .description(description)
                .photoUrl(photoUrl);
        facts.forEach(builder::fact);
        captions.forEach(builder::caption);
        return builder.build();
    }

    private String title(ItemInventory inventory, AlbumCatalogEntry catalogEntry) {
        if (catalogEntry != null) {
            return catalogEntry.title();
        }

        if (hasText(inventory.getDescription())) {
            return inventory.getDescription().trim();
        }

        return "Inventory %s".formatted(inventory.getUuid());
    }

    private List<String> facts(ItemInventory inventory, AlbumCatalogEntry catalogEntry) {
        List<String> facts = new ArrayList<>();
        addTextFact(facts, "New or used", inventory.getNewOrUsed());
        addTextFact(facts, "Completeness", inventory.getCompleteness());
        addConditionFact(facts, "Item condition", inventory.getItemConditionId());
        addConditionFact(facts, "Box condition", inventory.getBoxConditionId());
        if (applies(catalogEntry, AlbumCatalogEntry.ItemFact.INSTRUCTIONS_CONDITION)) {
            addConditionFact(facts, "Instructions condition", inventory.getInstructionsConditionId());
        }
        addBooleanFact(facts, "Sealed", inventory.getSealed());
        if (applies(catalogEntry, AlbumCatalogEntry.ItemFact.BUILT_ONCE)) {
            addBooleanFact(facts, "Built once", inventory.getBuiltOnce());
        }
        return facts;
    }

    private boolean applies(AlbumCatalogEntry catalogEntry, AlbumCatalogEntry.ItemFact fact) {
        return catalogEntry == null || !catalogEntry.leavesOut(fact);
    }

    private void addTextFact(List<String> facts, String label, String value) {
        if (hasText(value)) {
            facts.add("%s: %s".formatted(label, value.trim()));
        }
    }

    private void addConditionFact(List<String> facts, String label, Integer conditionId) {
        conditionLabel(conditionId).ifPresent(value -> facts.add("%s: %s".formatted(label, value)));
    }

    private void addBooleanFact(List<String> facts, String label, Boolean value) {
        if (value != null) {
            facts.add("%s: %s".formatted(label, value ? "yes" : "no"));
        }
    }

    private Optional<String> conditionLabel(Integer conditionId) {
        return ConditionEnum.fromId(conditionId)
                .map(this::conditionLabel);
    }

    private String conditionLabel(ConditionEnum condition) {
        return switch (condition) {
            case M -> "Mint";
            case E -> "Excellent";
            case VG -> "Very good";
            case G -> "Good";
            case F -> "Fair";
            case P -> "Poor";
            case NA -> "Not applicable";
            case MS -> "Missing";
            case CC -> "Color copy";
            case BW -> "Black and white copy";
            case SL -> "Sealed";
        };
    }

    private List<String> captions(List<ItemInventoryPhoto> photos) {
        return Optional.ofNullable(photos).orElse(List.of()).stream()
                .map(ItemInventoryPhoto::getCaption)
                .filter(this::hasText)
                .map(String::trim)
                .toList();
    }

    private String photoUrl(ExternalImageAlbum album) {
        if (album == null) {
            return null;
        }
        if (hasText(album.getShortUrl())) {
            return album.getShortUrl().trim();
        }
        if (hasText(album.getAlbumUrl())) {
            return album.getAlbumUrl().trim();
        }
        return null;
    }

    private String description(
            ItemInventory inventory,
            String title,
            String subtitle,
            List<String> facts,
            List<String> captions,
            String photoUrl
    ) {
        List<String> paragraphs = new ArrayList<>();
        if (hasText(title)) {
            String firstLine = "%s.".formatted(stripTrailingPeriod(title.trim()));
            if (hasText(subtitle)) {
                firstLine += " %s.".formatted(stripTrailingPeriod(subtitle.trim()));
            }
            paragraphs.add(firstLine);
        }
        if (!facts.isEmpty()) {
            paragraphs.add(String.join(". ", facts) + ".");
        }
        if (!captions.isEmpty()) {
            paragraphs.add(String.join(" ", captions));
        }
        if (hasText(photoUrl)) {
            paragraphs.add("Photos: %s".formatted(photoUrl));
        }

        if (paragraphs.isEmpty()) {
            return "Inventory item [%s]".formatted(inventory.getUuid());
        }

        return String.join("\n\n", paragraphs);
    }

    private String stripTrailingPeriod(String value) {
        return value.endsWith(".") ? value.substring(0, value.length() - 1) : value;
    }

    private List<ItemInventoryPhoto> sortedPhotos(Set<ItemInventoryPhoto> photos) {
        return Optional.ofNullable(photos).orElse(Set.of()).stream()
                .sorted(Comparator.comparing(
                        ItemInventoryPhoto::getItemInventoryPhotoId,
                        Comparator.nullsLast(Integer::compareTo)
                ))
                .toList();
    }

    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
