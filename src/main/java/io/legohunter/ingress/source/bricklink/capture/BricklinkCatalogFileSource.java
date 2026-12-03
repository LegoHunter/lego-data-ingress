package io.legohunter.ingress.source.bricklink.capture;

import io.legohunter.data.dto.ExternalService;
import io.legohunter.ingress.source.capture.file.CatalogFile;
import io.legohunter.ingress.source.capture.file.CatalogFileException;
import io.legohunter.ingress.source.capture.file.CatalogFileException.Reason;
import io.legohunter.ingress.source.capture.file.CatalogFileSource;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * BrickLink's catalog files, fetched through the BrickLink web gateway: the categories, then one file of
 * catalog items per item type. Categories come first, because an item is linked to its category only when
 * the category is already in the database.
 *
 * <p>Each file is the XML BrickLink's Catalog Download page gives: a {@code CATALOG} of {@code ITEM}s. An
 * item file must carry only the item type asked for: the load records a file as the whole catalog of the item
 * types it carries, so a file of the wrong type would mark that type's rows as no longer listed.
 */
public class BricklinkCatalogFileSource implements CatalogFileSource {
    public static final String METRIC_SOURCE = "bricklink_catalog";
    public static final String ENDPOINT_NAME = "bricklink";
    private static final int BRICKLINK = ExternalService.Service.BRICKLINK.getExternalServiceId();
    private static final String XML = "application/xml";
    private static final Map<String, String> KIND_BY_ITEM_TYPE = Map.of("S", "sets", "G", "gear", "B", "books");

    static final CatalogFile CATEGORIES =
            new CatalogFile("categories", "bricklink/category/", "categories.xml", XML, true, BRICKLINK, null);

    private final List<CatalogFile> files;
    private final GatewayCatalogDownloader downloader;

    public BricklinkCatalogFileSource(BricklinkCatalogCaptureProperties properties,
                                      GatewayCatalogDownloader downloader) {
        this.downloader = downloader;
        List<CatalogFile> all = new ArrayList<>();
        all.add(CATEGORIES);
        for (String configured : properties.getItemTypes()) {
            all.add(itemFile(configured));
        }
        this.files = List.copyOf(all);
    }

    static CatalogFile itemFile(String configuredItemType) {
        String itemType = configuredItemType.trim().toUpperCase(Locale.ROOT);
        String kind = KIND_BY_ITEM_TYPE.getOrDefault(itemType, "items-" + itemType.toLowerCase(Locale.ROOT));
        return new CatalogFile(kind, "bricklink/catalog/", kind + ".xml", XML, false, BRICKLINK, itemType);
    }

    @Override
    public String metricSource() {
        return METRIC_SOURCE;
    }

    @Override
    public String endpointName() {
        return ENDPOINT_NAME;
    }

    @Override
    public List<CatalogFile> files() {
        return files;
    }

    @Override
    public byte[] fetch(CatalogFile file) {
        return file.categories() ? downloader.categories() : downloader.items(file.itemTypeCode());
    }

    @Override
    public Content inspect(CatalogFile file, byte[] content) {
        Set<String> categoryKeys = new HashSet<>();
        int rows = 0;
        XMLStreamReader reader = null;
        try {
            reader = factory().createXMLStreamReader(new ByteArrayInputStream(content));
            boolean rootSeen = false;
            boolean inItem = false;
            String field = null;
            StringBuilder text = new StringBuilder();
            String itemType = null;
            String itemId = null;
            String category = null;
            while (reader.hasNext()) {
                switch (reader.next()) {
                    case XMLStreamConstants.START_ELEMENT -> {
                        String name = reader.getLocalName();
                        if (!rootSeen) {
                            if (!"CATALOG".equals(name)) {
                                throw check(file, "its first element is %s, not CATALOG".formatted(name));
                            }
                            rootSeen = true;
                        } else if ("ITEM".equals(name)) {
                            inItem = true;
                            itemType = null;
                            itemId = null;
                            category = null;
                        } else if (inItem) {
                            field = name;
                            text.setLength(0);
                        }
                    }
                    case XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA -> {
                        if (field != null) {
                            text.append(reader.getText());
                        }
                    }
                    case XMLStreamConstants.END_ELEMENT -> {
                        String name = reader.getLocalName();
                        if ("ITEM".equals(name)) {
                            rows++;
                            if (file.categories()) {
                                if (category == null || category.isBlank()) {
                                    throw check(file, "item %d has no CATEGORY".formatted(rows));
                                }
                                categoryKeys.add(category);
                            } else {
                                if (itemId == null || itemId.isBlank()) {
                                    throw check(file, "item %d has no ITEMID".formatted(rows));
                                }
                                if (!file.itemTypeCode().equals(itemType)) {
                                    throw check(file, "item %s has item type %s, not the %s asked for"
                                            .formatted(itemId, itemType, file.itemTypeCode()));
                                }
                            }
                            inItem = false;
                        } else if (field != null && field.equals(name)) {
                            String value = text.toString().trim();
                            switch (name) {
                                case "ITEMTYPE" -> itemType = value;
                                case "ITEMID" -> itemId = value;
                                case "CATEGORY" -> category = value;
                                default -> {
                                    // The other fields are the load's concern.
                                }
                            }
                            field = null;
                        }
                    }
                    default -> {
                        // Declarations, comments and white space.
                    }
                }
            }
        } catch (XMLStreamException e) {
            throw new CatalogFileException(Reason.CHECK,
                    "the %s file is not a well-formed XML catalog: %s".formatted(file.kind(), e.getMessage()), e);
        } finally {
            if (reader != null) {
                try {
                    reader.close();
                } catch (XMLStreamException ignored) {
                    // Nothing to release that matters.
                }
            }
        }
        return new Content(rows, categoryKeys);
    }

    private static CatalogFileException check(CatalogFile file, String what) {
        return new CatalogFileException(Reason.CHECK, "the %s file is not as expected: %s".formatted(file.kind(), what));
    }

    /** A catalog file needs no document type and no external entity; neither is ever resolved. */
    private static XMLInputFactory factory() {
        XMLInputFactory factory = XMLInputFactory.newInstance();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        factory.setProperty(XMLInputFactory.IS_COALESCING, true);
        return factory;
    }
}
