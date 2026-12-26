package dev.jdm.engine;

import dev.jdm.core.JdmInfo;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Shared HTTP plumbing: URL/header validation, manual redirect following, range/If-Range headers
 * and Content-Range parsing. Redirects are followed manually so sensitive headers (Cookie,
 * Authorization) are dropped when a redirect crosses origins.
 */
public final class HttpSupport {
    private static final int MAX_REDIRECTS = 10;
    private static final int MAX_HEADERS = 64;
    private static final int MAX_HEADER_VALUE_LENGTH = 8192;
    private static final Pattern HEADER_NAME = Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]+");
    private static final Pattern CONTENT_RANGE =
            Pattern.compile("^bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern UNSATISFIED_RANGE =
            Pattern.compile("^bytes\\s+\\*/(\\d+)$", Pattern.CASE_INSENSITIVE);
    private static final Set<String> RESTRICTED_HEADERS = Set.of(
            "host", "content-length", "connection", "upgrade", "expect", "transfer-encoding", "te",
            "keep-alive", "proxy-connection", "accept-encoding", "http2-settings", "range", "if-range");
    private static final Set<String> SENSITIVE_CROSS_ORIGIN = Set.of("cookie", "authorization", "proxy-authorization");
    private static final Set<Integer> REDIRECT_STATUSES = Set.of(301, 302, 303, 307, 308);

    private HttpSupport() {}

    /** Parsed {@code Content-Range: bytes start-end/total}; total is -1 for "*". */
    public record ContentRange(long start, long end, long total) {}

    public static HttpClient newClient() {
        return HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(20))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    /** Validates an absolute http(s) URL and returns its URI. */
    public static URI validateHttpUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("URL must not be empty");
        }
        URI uri;
        try {
            uri = URI.create(raw.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("URL is not valid: " + raw, e);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new IllegalArgumentException("Only http:// and https:// URLs are supported");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("URL must include a host");
        }
        return uri;
    }

    /**
     * Sends a GET or HEAD request, following up to 10 redirects. The returned response body is an
     * open stream that the caller must close. Redirect responses are consumed here.
     */
    public static HttpResponse<InputStream> send(HttpClient client, String method, URI uri,
                                                 Map<String, String> headers, String range, String ifRange,
                                                 Duration timeout) throws IOException, InterruptedException {
        Map<String, String> hopHeaders = new LinkedHashMap<>();
        if (headers != null) {
            hopHeaders.putAll(headers);
        }
        URI current = uri;
        for (int redirects = 0; ; redirects++) {
            HttpRequest.Builder builder = HttpRequest.newBuilder(current).timeout(timeout);
            Map<String, String> sanitized = sanitizeRequestHeaders(hopHeaders);
            // Always request the identity encoding so ranges map 1:1 to stored bytes.
            putIgnoreCase(sanitized, "Accept-Encoding", "identity");
            if (!containsIgnoreCase(sanitized, "User-Agent")) {
                putIgnoreCase(sanitized, "User-Agent", JdmInfo.USER_AGENT);
            }
            if (!containsIgnoreCase(sanitized, "Accept")) {
                putIgnoreCase(sanitized, "Accept", "*/*");
            }
            for (Map.Entry<String, String> entry : sanitized.entrySet()) {
                builder.header(entry.getKey(), entry.getValue());
            }
            if (range != null && !range.isBlank()) {
                builder.header("Range", range);
            }
            if (ifRange != null && !ifRange.isBlank()) {
                builder.header("If-Range", ifRange);
            }
            if ("HEAD".equalsIgnoreCase(method)) {
                builder.method("HEAD", HttpRequest.BodyPublishers.noBody());
            } else {
                builder.GET();
            }
            HttpResponse<InputStream> response = client.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
            int status = response.statusCode();
            String location = firstHeader(response, "Location");
            if (REDIRECT_STATUSES.contains(status) && location != null && !location.isBlank()) {
                closeQuietly(response.body());
                if (redirects >= MAX_REDIRECTS) {
                    throw new IOException("Too many redirects (limit " + MAX_REDIRECTS + ")");
                }
                URI next = resolveRedirect(current, location.trim());
                String scheme = next.getScheme() == null ? "" : next.getScheme().toLowerCase(Locale.ROOT);
                if ((!scheme.equals("http") && !scheme.equals("https")) || next.getHost() == null) {
                    throw new IOException("Redirect target is not a valid http(s) URL");
                }
                if (!sameOrigin(current, next)) {
                    for (String sensitive : SENSITIVE_CROSS_ORIGIN) {
                        removeIgnoreCase(hopHeaders, sensitive);
                    }
                }
                current = next;
                continue;
            }
            return response;
        }
    }

    /** Returns a sanitised copy of user-supplied headers (no CRLF, restricted headers, or oversized sets). */
    public static Map<String, String> sanitizeRequestHeaders(Map<String, String> headers) {
        Map<String, String> result = new LinkedHashMap<>();
        if (headers == null) {
            return result;
        }
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (result.size() >= MAX_HEADERS) {
                break;
            }
            String name = entry.getKey() == null ? "" : entry.getKey().trim();
            String value = entry.getValue();
            if (!HEADER_NAME.matcher(name).matches()) {
                continue;
            }
            String lower = name.toLowerCase(Locale.ROOT);
            if (RESTRICTED_HEADERS.contains(lower) || lower.startsWith("sec-websocket-")) {
                continue;
            }
            if (value == null) {
                continue;
            }
            String cleaned = value.replace("\r", "").replace("\n", "").trim();
            if (cleaned.isEmpty()) {
                continue;
            }
            if (cleaned.length() > MAX_HEADER_VALUE_LENGTH) {
                cleaned = cleaned.substring(0, MAX_HEADER_VALUE_LENGTH);
            }
            // Drop case-insensitive duplicates, last value wins.
            removeIgnoreCase(result, lower);
            result.put(name, cleaned);
        }
        return result;
    }

    public static String firstHeader(HttpResponse<?> response, String name) {
        return response.headers().firstValue(name).orElse(null);
    }

    public static String headerIgnoreCase(Map<String, String> headers, String name) {
        if (headers == null) {
            return null;
        }
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(name)) {
                return entry.getValue();
            }
        }
        return null;
    }

    public static long parseContentLength(HttpResponse<?> response) {
        String value = firstHeader(response, "Content-Length");
        if (value == null) {
            return -1;
        }
        try {
            long parsed = Long.parseLong(value.trim());
            return parsed >= 0 ? parsed : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    public static ContentRange parseContentRange(String header) {
        if (header == null) {
            return null;
        }
        Matcher m = CONTENT_RANGE.matcher(header.trim());
        if (!m.matches()) {
            return null;
        }
        try {
            long start = Long.parseLong(m.group(1));
            long end = Long.parseLong(m.group(2));
            long total = m.group(3).equals("*") ? -1 : Long.parseLong(m.group(3));
            if (end < start || (total >= 0 && end >= total)) {
                return null;
            }
            return new ContentRange(start, end, total);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Parses the total from {@code Content-Range: bytes *}{@code /N} (416 responses). */
    public static long parseUnsatisfiedTotal(String header) {
        if (header == null) {
            return -1;
        }
        Matcher m = UNSATISFIED_RANGE.matcher(header.trim());
        if (!m.matches()) {
            return -1;
        }
        try {
            return Long.parseLong(m.group(1));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    public static String formatRange(long start, long endInclusive) {
        return "bytes=" + start + "-" + (endInclusive < 0 ? "" : endInclusive);
    }

    public static boolean sameOrigin(URI a, URI b) {
        return a.getScheme().equalsIgnoreCase(b.getScheme())
                && a.getHost().equalsIgnoreCase(b.getHost())
                && effectivePort(a) == effectivePort(b);
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() >= 0) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private static URI resolveRedirect(URI base, String location) {
        try {
            return base.resolve(location);
        } catch (IllegalArgumentException first) {
            // Tolerate servers that emit unescaped spaces in Location.
            try {
                return base.resolve(location.replace(" ", "%20"));
            } catch (IllegalArgumentException second) {
                throw second;
            }
        }
    }

    private static boolean containsIgnoreCase(Map<String, String> headers, String name) {
        return headerIgnoreCase(headers, name) != null;
    }

    private static void putIgnoreCase(Map<String, String> headers, String name, String value) {
        removeIgnoreCase(headers, name);
        headers.put(name, value);
    }

    private static void removeIgnoreCase(Map<String, String> headers, String name) {
        headers.keySet().removeIf(key -> key.equalsIgnoreCase(name));
    }

    private static void closeQuietly(InputStream in) {
        try {
            in.close();
        } catch (IOException ignored) {
            // Nothing useful to do while discarding a redirect body.
        }
    }
}
