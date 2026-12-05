package io.legohunter.ingress.source.rebrickable.categories.model;

import io.legohunter.ingress.source.load.LoadStampedEntry;
import lombok.EqualsAndHashCode;
import lombok.Data;

@Data
@EqualsAndHashCode(callSuper = false)
public class RebrickableThemeEntry extends LoadStampedEntry {
    private Integer id;
    private String name;
    private Integer parentId;
}
