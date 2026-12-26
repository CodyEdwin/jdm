package dev.jdm.engine;

import dev.jdm.util.ContentDisposition;
import dev.jdm.util.FileNames;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/**
 * Probes a URL with a one-byte range GET to discover size, range support, filename validators and
 * the final post-redirect URL. Falls back to HEAD when a server rejects range probes.
 */
public final class HttpProbe {
    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(30);
    private static final String RANGE_PROBE = "bytes=0-0";

    private final HttpClient client;
    private final Duration timeout;

    public HttpProbe() {
        this(HttpSupport.newClient(), PROBE_TIMEOUT);
    }

    public HttpProbe(HttpClient client) {
        this(client, PROBE_TIMEOUT);
    }

    public HttpProbe(HttpClient client, Duration timeout) {
        this.client = client;
        this.timeout = timeout;
    }

    public ProbeResult probe(String url, Map<String, String> headers) throws DownloadException, InterruptedException {
        URI uri;
        try {
            uri = HttpSupport.validateHttpUrl(url);
        } catch (IllegalArgumentException e) {
            throw new DownloadException(e.getMessage(), false);
        }
        try {
            HttpResponse<InputStream> response = HttpSupport.send(client, "GET", uri, headers, RANGE_PROBE, null, timeout);
            int status = response.statusCode();
            try (InputStream body = response.body()) {
                boolean malformedPartial = false;
                if (status == 206) {
                    HttpSupport.ContentRange range = HttpSupport.parseContentRange(
                            HttpSupport.firstHeader(response, "Content-Range"));
                    if (range != null && range.total() >= 0) {
                        return fromResponse(response, range.total(), range.total() > 0);
                    }
                    // Malformed 206: fall through to HEAD for trustworthy metadata.
                    malformedPartial = true;
                } else if (status == 200) {
                    // The server ignored the range probe and started a full response; close it.
                    return fromResponse(response, HttpSupport.parseContentLength(response), false);
                } else if (status == 416) {
                    long total = HttpSupport.parseUnsatisfiedTotal(
                            HttpSupport.firstHeader(response, "Content-Range"));
                    if (total == 0) {
                        return fromResponse(response, 0, false);
                    }
                } else if (status >= 200 && status < 300) {
                    long length = HttpSupport.parseContentLength(response);
                    return fromResponse(response, length >= 0 ? length : -1, false);
                }

                if (malformedPartial || shouldTryHead(status)) {
                    ProbeResult head = tryHead(uri, headers);
                    if (head != null) {
                        return head;
                    }
                }
                throw new HttpStatusException(status, response.uri());
            }
        } catch (IOException e) {
            throw new DownloadException("Network error: " + describe(e), e, true);
        }
    }

    private ProbeResult tryHead(URI uri, Map<String, String> headers) throws IOException, InterruptedException {
        HttpResponse<InputStream> response = HttpSupport.send(client, "HEAD", uri, headers, null, null, timeout);
        try (InputStream ignored = response.body()) {
            int status = response.statusCode();
            if (status < 200 || status >= 300) {
                return null;
            }
            long length = HttpSupport.parseContentLength(response);
            String acceptRanges = HttpSupport.firstHeader(response, "Accept-Ranges");
            boolean ranges = acceptRanges != null && acceptRanges.toLowerCase().contains("bytes") && length > 0;
            return fromResponse(response, length >= 0 ? length : -1, ranges);
        }
    }

    private static boolean shouldTryHead(int status) {
        return status == 400 || status == 403 || status == 405 || status == 406 || status == 416 || status == 501;
    }

    private static ProbeResult fromResponse(HttpResponse<InputStream> response, long size, boolean supportsRanges) {
        String fileName = ContentDisposition.parseFilename(HttpSupport.firstHeader(response, "Content-Disposition"))
                .orElse("");
        if (fileName.isBlank()) {
            fileName = FileNames.fromUrl(response.uri().toString());
        } else {
            fileName = FileNames.sanitize(fileName, FileNames.fromUrl(response.uri().toString()));
        }
        return new ProbeResult(
                size,
                supportsRanges && size > 0,
                fileName,
                HttpSupport.firstHeader(response, "ETag"),
                HttpSupport.firstHeader(response, "Last-Modified"),
                response.uri().toString(),
                response.statusCode());
    }

    private static String describe(IOException e) {
        String message = e.getMessage();
        return message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
    }
}
