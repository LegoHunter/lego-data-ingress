package io.legohunter.ingress.source.lego.woodentoys.capture;

import io.legohunter.ingress.source.capture.CaptureSummary;
import io.legohunter.ingress.source.capture.CatalogCapture;
import lombok.RequiredArgsConstructor;

import java.util.List;
import java.util.Map;

/** The capture of LEGO's wooden toys catalog, as the shared runner and endpoint see it. */
@RequiredArgsConstructor
public class LegoWoodenToysCapture implements CatalogCapture<LegoWoodenToysCaptureResult> {
    public static final String METRIC_SOURCE = "lego_wooden_toys";
    public static final String ENDPOINT_NAME = "lego-wooden-toys";
    static final String PICTURE_PROBLEMS = "picture_problems";
    static final String SUSPECT_SHARED_PICTURES = "suspect_shared_pictures";

    private final LegoWoodenToysCaptureService captureService;

    @Override
    public String metricSource() {
        return METRIC_SOURCE;
    }

    @Override
    public String endpointName() {
        return ENDPOINT_NAME;
    }

    @Override
    public List<String> attentionKinds() {
        return List.of(PICTURE_PROBLEMS, SUSPECT_SHARED_PICTURES);
    }

    @Override
    public LegoWoodenToysCaptureResult capture(boolean apply, boolean force) {
        return captureService.capture(apply, force);
    }

    @Override
    public CaptureSummary summarize(LegoWoodenToysCaptureResult result) {
        return new CaptureSummary(result.outcome().tag(), result.outcome().failure(), false, result.finishedAt(),
                result.entriesCaptured(), Map.of(
                        PICTURE_PROBLEMS, (long) result.pictureProblems().size(),
                        SUSPECT_SHARED_PICTURES, (long) result.suspectSharedPictures().size()));
    }
}
