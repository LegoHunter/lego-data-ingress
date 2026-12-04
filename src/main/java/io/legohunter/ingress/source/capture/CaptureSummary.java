package io.legohunter.ingress.source.capture;

import java.time.Instant;
import java.util.Map;

/**
 * What the shared runner needs to know of a capture's result, whatever the source.
 *
 * @param outcomeTag the outcome as a metric label, lower case
 * @param failed     the run stopped or failed: the failed gauge is raised
 * @param countOnly  the run is counted and changes no gauge: a dry run, or a run put off because the source
 *                   could not be reached for a reason that has its own alert
 * @param entries    entries or rows the run read
 * @param attention  things for a person to look at, by kind
 */
public record CaptureSummary(String outcomeTag, boolean failed, boolean countOnly, Instant finishedAt, long entries,
                             Map<String, Long> attention) {
}
