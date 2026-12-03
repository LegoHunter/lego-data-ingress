package io.legohunter.ingress.source.capture.file;

import java.util.List;
import java.util.Set;

/** Where a capture's files come from: the one part of a file capture that differs per source. */
public interface CatalogFileSource {

    /** The {@code source} label of the capture's metrics. */
    String metricSource();

    /** The last part of the capture's endpoint address. */
    String endpointName();

    /** The files of one run, in the order they are put in the bucket: category files first. */
    List<CatalogFile> files();

    /** Fetches one file. Throws {@link CatalogFileException} when it cannot. */
    byte[] fetch(CatalogFile file);

    /**
     * Reads a fetched file to its end, as the load will. Throws {@link CatalogFileException} with reason
     * {@code CHECK} when the content is not the expected kind of file.
     */
    Content inspect(CatalogFile file, byte[] content);

    /**
     * @param rows         rows the file carries
     * @param categoryKeys for a category file, the key of every category in it; empty otherwise
     */
    record Content(int rows, Set<String> categoryKeys) {
    }
}
