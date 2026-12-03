package io.legohunter.ingress.source.bricklink.catalog.load;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Shows how the load of BrickLink's catalog files is going. A load is not started here: it starts when a catalog
 * file arrives in the uploads bucket.
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/internal/catalog-load/bricklink")
@Tag(name = "Catalog Load", description = "The load of a captured catalog from the uploads bucket into the database.")
public class BricklinkCatalogLoadController {
    private final BricklinkCatalogLoadService loadService;

    @GetMapping
    @Operation(summary = "The loads in progress, and the reports of the last loads since this instance started.")
    public BricklinkCatalogLoadService.Status status() {
        return loadService.status();
    }
}
