package io.legohunter.ingress.source.capture.file;

/**
 * One file a capture fetches and hands to the upload pipeline.
 *
 * @param kind              a short name for results and log lines, for example {@code themes}
 * @param objectPrefix      key prefix in the uploads bucket, with its trailing slash; the prefix decides which
 *                          load takes the file
 * @param fileName          the name the object's key ends with, after the capture time
 * @param categories        the file carries categories, which must be loaded before the item files are put
 * @param externalServiceId the catalog service the rows belong to
 * @param itemTypeCode      for an item file, the item type its rows have; null for a category file
 */
public record CatalogFile(String kind, String objectPrefix, String fileName, String contentType, boolean categories,
                          int externalServiceId, String itemTypeCode) {
}
