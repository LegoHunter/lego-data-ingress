package io.legohunter.ingress.source.rebrickable.catalog.model;

import io.legohunter.ingress.source.load.LoadStampedEntry;
import lombok.EqualsAndHashCode;
import lombok.Data;

@Data
@EqualsAndHashCode(callSuper = false)
public class RebrickableCatalogEntry extends LoadStampedEntry {
    private String setNum;
    private String name;
    private Integer year;
    private Integer themeId;
    private Integer numParts;
    private String imgUrl;
}