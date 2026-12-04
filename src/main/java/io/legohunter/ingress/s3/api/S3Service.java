package io.legohunter.ingress.s3.api;

import java.io.InputStream;
import java.util.List;

public interface S3Service {

    InputStream getObject(String bucket, String key);

    boolean objectExists(String bucket, String key);

    void putObject(String bucket, String key, InputStream stream, long size, String contentType);

    void copyObject(String sourceBucket, String sourceKey, String destBucket, String destKey);

    void deleteObject(String bucket, String key);

    /** Keys of the objects directly under a prefix, not those under a deeper folder. */
    default List<String> listObjectKeys(String bucket, String prefix) {
        throw new UnsupportedOperationException("listing is not supported by " + getClass().getSimpleName());
    }
}
