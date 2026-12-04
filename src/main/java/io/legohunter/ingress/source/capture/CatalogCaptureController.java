package io.legohunter.ingress.source.capture;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Starts a catalog capture by hand and shows how its last run went. A run is a dry run unless
 * {@code apply=true}. Answers 404 for a capture that does not exist or is not enabled in this environment.
 */
@RestController
@RequestMapping("/internal/catalog-capture")
@Tag(name = "Catalog Capture", description = "Capture a catalog from its source into the uploads bucket.")
public class CatalogCaptureController {
    private final Map<String, CatalogCaptureRunner<?>> runners;

    public CatalogCaptureController(List<CatalogCaptureRunner<?>> runners) {
        this.runners = runners.stream()
                .collect(Collectors.toUnmodifiableMap(CatalogCaptureRunner::endpointName, Function.identity()));
    }

    @PostMapping("/{capture}")
    @Operation(summary = "Start a capture in the background (dry run unless apply=true). 409 when one is running.")
    public ResponseEntity<CatalogCaptureRunner.Status<?>> start(
            @PathVariable("capture") String capture,
            @RequestParam(name = "apply", defaultValue = "false") boolean apply,
            @RequestParam(name = "force", defaultValue = "false") boolean force
    ) {
        CatalogCaptureRunner<?> runner = runners.get(capture);
        if (runner == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        }
        if (!runner.start(apply, force)) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(runner.status());
        }
        return ResponseEntity.accepted().body(runner.status());
    }

    @GetMapping("/{capture}")
    @Operation(summary = "Whether a capture is running, and the result of the last one since this instance started.")
    public ResponseEntity<CatalogCaptureRunner.Status<?>> status(@PathVariable("capture") String capture) {
        CatalogCaptureRunner<?> runner = runners.get(capture);
        if (runner == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        }
        return ResponseEntity.ok(runner.status());
    }
}
