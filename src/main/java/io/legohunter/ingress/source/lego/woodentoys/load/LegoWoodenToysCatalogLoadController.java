package io.legohunter.ingress.source.lego.woodentoys.load;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Shows how the load of LEGO's wooden toys catalog is going. A load is not started here: it starts when a capture
 * file arrives in the uploads bucket.
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/internal/catalog-load/lego-wooden-toys")
@Tag(name = "Catalog Load", description = "The load of a captured catalog from the uploads bucket into the database.")
public class LegoWoodenToysCatalogLoadController {
    private final LegoWoodenToysCatalogLoadService loadService;

    @GetMapping
    @Operation(summary = "The load in progress, and the report of the last load since this instance started.")
    public LegoWoodenToysCatalogLoadService.Status status() {
        return loadService.status();
    }
}
