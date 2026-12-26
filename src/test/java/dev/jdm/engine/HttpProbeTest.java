package dev.jdm.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.jdm.testsupport.TestHttpServer;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.util.Map;
import org.junit.jupiter.api.Test;

class HttpProbeTest {
    private final HttpProbe probe = new HttpProbe();

    @Test
    void probesRangeCapableFile() throws Exception {
        byte[] data = TestHttpServer.pattern(50_000, 1);
        try (TestHttpServer server = new TestHttpServer(data, "\"etag-abc\"")) {
            ProbeResult result = probe.probe(server.url("/files/sample.bin"), Map.of());
            assertEquals(50_000, result.size());
            assertTrue(result.supportsRanges());
            assertEquals("sample.bin", result.fileName());
            assertEquals("\"etag-abc\"", result.etag());
            assertEquals(206, result.statusCode());
            assertEquals(server.url("/files/sample.bin"), result.finalUrl());
            // The probe must close the one-byte body and not download the file.
            TestHttpServer.RecordedRequest request = server.requestsFor("/files/sample.bin").get(0);
            assertEquals("bytes=0-0", request.range());
            assertTrue(server.bytesServed() < data.length);
        }
    }

    @Test
    void probesServerWithoutRangeSupport() throws Exception {
        byte[] data = TestHttpServer.pattern(40_000, 2);
        try (TestHttpServer server = new TestHttpServer(data)) {
            ProbeResult result = probe.probe(server.url("/no-range/plain.dat"), Map.of());
            assertEquals(40_000, result.size());
            assertFalse(result.supportsRanges());
            assertEquals("plain.dat", result.fileName());
            assertEquals(200, result.statusCode());
        }
    }

    @Test
    void followsRedirectAndUsesFinalUrlForFilename() throws Exception {
        try (TestHttpServer server = new TestHttpServer(TestHttpServer.pattern(5000, 3))) {
            ProbeResult result = probe.probe(server.url("/redirect/final-name.bin"), Map.of());
            assertEquals("final-name.bin", result.fileName());
            assertEquals(server.url("/files/final-name.bin"), result.finalUrl());
            assertEquals(5000, result.size());
            assertEquals(2, server.requests().size());
        }
    }

    @Test
    void usesContentDispositionFilenameAndSanitizesIt() throws Exception {
        try (TestHttpServer server = new TestHttpServer(TestHttpServer.pattern(5000, 4))) {
            String header = "attachment; filename=\"fallback.txt\"; filename*=UTF-8''caf%C3%A9%20report.pdf";
            String url = server.url("/files/fallback.bin?disposition=" + TestHttpServer.encode(header));
            assertEquals("café report.pdf", probe.probe(url, Map.of()).fileName());

            String hostile = "attachment; filename=\"../../etc/passwd\"";
            String hostileUrl = server.url("/files/fallback.bin?disposition=" + TestHttpServer.encode(hostile));
            String name = probe.probe(hostileUrl, Map.of()).fileName();
            assertFalse(name.contains("/"));
            assertFalse(name.contains("\\"));
            assertFalse(name.startsWith("."));
        }
    }

    @Test
    void fallsBackToHeadWhenRangeGetIsRejected() throws Exception {
        try (TestHttpServer server = new TestHttpServer(TestHttpServer.pattern(12_345, 5), "\"head-etag\"")) {
            ProbeResult result = probe.probe(server.url("/head-only/only.bin"), Map.of());
            assertEquals(12_345, result.size());
            assertTrue(result.supportsRanges());
            assertEquals("\"head-etag\"", result.etag());
            assertEquals("only.bin", result.fileName());
            assertEquals("GET", server.requests().get(0).method());
            assertEquals("HEAD", server.requests().get(1).method());
        }
    }

    @Test
    void fallsBackToHeadWhenA206ProbeHasMalformedContentRange() throws Exception {
        try (TestHttpServer server = new TestHttpServer(TestHttpServer.pattern(23_456, 51), "\"malformed-etag\"")) {
            ProbeResult result = probe.probe(server.url("/malformed-206/file.bin"), Map.of());
            assertEquals(23_456, result.size());
            assertTrue(result.supportsRanges(), "HEAD advertises byte ranges");
            assertEquals("\"malformed-etag\"", result.etag());
            assertEquals("file.bin", result.fileName());
            assertEquals(2, server.requests().size(), "GET 206 with bad Content-Range, then HEAD fallback");
            assertEquals("GET", server.requests().get(0).method());
            assertEquals("HEAD", server.requests().get(1).method());
        }
    }

    @Test
    void handlesEmptyFilesAndChunkedResponses() throws Exception {
        try (TestHttpServer empty = new TestHttpServer(new byte[0])) {
            ProbeResult result = probe.probe(empty.url("/files/empty.bin"), Map.of());
            assertEquals(0, result.size());
            assertFalse(result.supportsRanges());
            assertEquals("empty.bin", result.fileName());
        }
        try (TestHttpServer chunked = new TestHttpServer(TestHttpServer.pattern(9000, 6))) {
            ProbeResult result = probe.probe(chunked.url("/chunked/stream.bin"), Map.of());
            assertEquals(-1, result.size());
            assertFalse(result.supportsRanges());
            assertEquals("stream.bin", result.fileName());
        }
    }

    @Test
    void classifiesHttpErrorsAndValidatesUrls() throws Exception {
        try (TestHttpServer server = new TestHttpServer(TestHttpServer.pattern(100, 7))) {
            HttpStatusException notFound = assertThrows(HttpStatusException.class,
                    () -> probe.probe(server.url("/status/404"), Map.of()));
            assertEquals(404, notFound.getStatusCode());
            assertFalse(notFound.isRetryable());

            HttpStatusException unavailable = assertThrows(HttpStatusException.class,
                    () -> probe.probe(server.url("/status/503"), Map.of()));
            assertEquals(503, unavailable.getStatusCode());
            assertTrue(unavailable.isRetryable());

            DownloadException ftp = assertThrows(DownloadException.class,
                    () -> probe.probe("ftp://example.com/file.bin", Map.of()));
            assertFalse(ftp.isRetryable());
            assertFalse(ftp instanceof HttpStatusException);

            DownloadException malformed = assertThrows(DownloadException.class,
                    () -> probe.probe("http://", Map.of()));
            assertFalse(malformed.isRetryable());
        }
    }

    @Test
    void redirectsPreserveCookiesSameOriginButDropThemCrossOrigin() throws Exception {
        HttpClient client = HttpSupport.newClient();
        Map<String, String> headers = Map.of("Cookie", "sid=secret", "Authorization", "Bearer tok");
        try (TestHttpServer serverA = new TestHttpServer(TestHttpServer.pattern(1000, 8));
             TestHttpServer serverB = new TestHttpServer(TestHttpServer.pattern(1000, 9))) {
            // Same-origin redirect keeps headers.
            HttpResponse<InputStream> same = HttpSupport.send(client, "GET", URI.create(serverA.url("/redirect/landing.bin")),
                    headers, null, null, java.time.Duration.ofSeconds(10));
            try (InputStream body = same.body()) {
                assertEquals(200, same.statusCode());
            }
            Map<String, String> redirectRequest = headerMap(serverA.requests().get(0));
            assertEquals("sid=secret", redirectRequest.get("cookie"));
            assertEquals("Bearer tok", redirectRequest.get("authorization"));
            assertEquals(2, serverA.requests().size());
            assertEquals("sid=secret", serverA.requests().get(1).cookie());

            // Cross-origin redirect drops Cookie and Authorization.
            String target = serverB.url("/files/landing.bin");
            URI cross = URI.create(serverA.url("/redirect-to?to=" + TestHttpServer.encode(target)));
            HttpResponse<InputStream> crossed = HttpSupport.send(client, "GET", cross, headers, null, null,
                    java.time.Duration.ofSeconds(10));
            try (InputStream body = crossed.body()) {
                assertEquals(200, crossed.statusCode());
            }
            assertEquals("sid=secret", serverA.requests().get(2).cookie());
            TestHttpServer.RecordedRequest landing = serverB.requestsFor("/files/landing.bin").get(0);
            assertNull(landing.cookie());
            assertNull(landing.authorization());
            assertTrue(landing.userAgent() != null && landing.userAgent().startsWith("JDM/"));
        }
    }

    private static Map<String, String> headerMap(TestHttpServer.RecordedRequest request) {
        Map<String, String> map = new java.util.HashMap<>();
        if (request.cookie() != null) {
            map.put("cookie", request.cookie());
        }
        if (request.authorization() != null) {
            map.put("authorization", request.authorization());
        }
        return map;
    }

    @Test
    void sanitizesUntrustedHeaders() {
        Map<String, String> sanitized = HttpSupport.sanitizeRequestHeaders(new java.util.LinkedHashMap<>(Map.of(
                "X-Test", " value\r\nInjected: yes ",
                "Host", "evil.example",
                "Content-Length", "999",
                "Accept-Encoding", "gzip",
                "Range", "bytes=5-10",
                "If-Range", "\"spoofed\"",
                "Bad Name", "ignored",
                "Empty", "  ")));
        assertEquals(Map.of("X-Test", "valueInjected: yes"), sanitized);
    }

    @Test
    void parsesContentRangeHeaders() {
        HttpSupport.ContentRange parsed = HttpSupport.parseContentRange("bytes 0-499/1000");
        assertEquals(0, parsed.start());
        assertEquals(499, parsed.end());
        assertEquals(1000, parsed.total());
        assertEquals(-1, HttpSupport.parseContentRange("bytes 0-9/*").total());
        assertNull(HttpSupport.parseContentRange("bytes 10-5/100"));
        assertNull(HttpSupport.parseContentRange("bytes 0-100/100"));
        assertNull(HttpSupport.parseContentRange("items 0-1/2"));
        assertEquals(123, HttpSupport.parseUnsatisfiedTotal("bytes */123"));
        assertEquals(-1, HttpSupport.parseUnsatisfiedTotal("bytes 0-1/123"));
    }
}
