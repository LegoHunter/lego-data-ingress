package io.legohunter.ingress.source.load;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Shows how the load of a kind of catalog file is going: {@code bricklink} (its item catalog),
 * {@code bricklink-categories}, {@code rebrickable-themes} or {@code rebrickable-sets}. A load is not started here: it starts when a file arrives in the uploads bucket.
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/internal/catalog-load")
@Tag(name = "Catalog Load", description = "The load of a captured catalog from the uploads bucket into the database.")
public class CatalogFileLoadController {
    private final CatalogFileLoads loads;

    @GetMapping("/{load}")
    @Operation(summary = "The loads in progress, and the reports of the last loads since this instance started.")
    public CatalogFileLoadTracker.Status status(@PathVariable("load") String load) {
        return loads.byEndpointName(load)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No catalog load named " + load))
                .status();
    }
}
