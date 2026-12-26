package dev.jdm.engine;

/** Metadata discovered by a probe request before a download starts or resumes. */
public record ProbeResult(
        long size,
        boolean supportsRanges,
        String fileName,
        String etag,
        String lastModified,
        String finalUrl,
        int statusCode) {}
