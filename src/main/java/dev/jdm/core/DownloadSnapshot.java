package dev.jdm.core;

import java.util.List;
import java.util.Map;

/** Immutable, thread-safe view of a {@link Download} at a point in time. */
public record DownloadSnapshot(
        String id,
        String url,
        String fileName,
        String fileNameHint,
        String directory,
        String filePath,
        long size,
        long downloaded,
        DownloadStatus status,
        String error,
        long createdAt,
        long completedAt,
        String etag,
        String lastModified,
        boolean supportsRanges,
        Map<String, String> headers,
        String checksumSha256,
        String expectedSha256,
        int connectionCount,
        long speedBps,
        List<SegmentSnapshot> segments) {

    /** Fraction in [0, 1], or -1 when the total size is not known yet. */
    public double progress() {
        if (status == DownloadStatus.COMPLETED) {
            return 1.0;
        }
        if (size <= 0) {
            return -1.0;
        }
        return Math.max(0.0, Math.min(1.0, (double) downloaded / (double) size));
    }

    public long remainingBytes() {
        if (size < 0) {
            return -1;
        }
        return Math.max(0, size - downloaded);
    }

    /** Estimated seconds remaining, or -1 when it cannot be estimated. */
    public long etaSeconds() {
        if (status == DownloadStatus.COMPLETED) {
            return 0;
        }
        if (status != DownloadStatus.DOWNLOADING || speedBps <= 0 || size < 0) {
            return -1;
        }
        return (long) Math.ceil(remainingBytes() / (double) speedBps);
    }
}
