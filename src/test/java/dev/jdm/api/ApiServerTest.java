package dev.jdm.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import dev.jdm.core.AppConfig;
import dev.jdm.core.AppPaths;
import dev.jdm.core.DownloadSnapshot;
import dev.jdm.core.DownloadStatus;
import dev.jdm.engine.DownloadManager;
import dev.jdm.testsupport.TestHttpServer;
import dev.jdm.util.Hashing;
import dev.jdm.util.Json;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ApiServerTest {
    private static final String TOKEN = "test-api-token-0123456789abcdef";

    @TempDir
    Path temp;

    private AppPaths paths;
    private AppConfig config;
    private DownloadManager manager;
    private ApiServer api;
    private HttpClient client;

    @BeforeEach
    void setUp() throws Exception {
        paths = new AppPaths(temp.resolve("home"));
        config = AppConfig.defaults();
        config.downloadDirectory = temp.resolve("downloads").toString();
        config.apiToken = TOKEN;
        config.connectionsPerDownload = 4;
        config.maxConcurrentDownloads = 2;
        config.maxRetries = 2;
        config.minSegmentSizeBytes = 256 * 1024;
        config.retryBaseDelayMillis = 15;
        config.checkpointIntervalMillis = 40;
        manager = new DownloadManager(paths, config);
        api = new ApiServer(manager, TOKEN, 0);
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    @AfterEach
    void tearDown() {
        if (api != null) {
            api.close();
        }
        if (manager != null) {
            manager.shutdown();
        }
    }

    private HttpResponse<String> call(String method, String path, String body, Map<String, String> headers)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(api.baseUrl() + path))
                .timeout(Duration.ofSeconds(15));
        headers.forEach(builder::header);
        HttpRequest.BodyPublisher publisher = body == null
                ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body);
        builder.method(method, publisher);
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> call(String method, String path, String body) throws Exception {
        return call(method, path, body, Map.of("X-JDM-Token", TOKEN));
    }

    private JsonNode json(HttpResponse<String> response) throws Exception {
        return Json.mapper().readTree(response.body());
    }

    private static void waitUntil(String description, long timeoutMillis, BooleanSupplier condition) {
        long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail("interrupted while waiting for " + description);
            }
        }
        fail("timed out waiting for " + description);
    }

    private String createBody(Map<String, Object> fields) throws Exception {
        Map<String, Object> copy = new LinkedHashMap<>(fields);
        return Json.mapper().writeValueAsString(copy);
    }

    @Test
    void requiresTokenForEveryEndpointExceptPreflight() throws Exception {
        HttpResponse<String> missing = call("GET", "/api/v1/ping", null, Map.of());
        assertEquals(401, missing.statusCode());
        assertEquals("Unauthorized: missing or invalid JDM API token", json(missing).path("error").asText());

        HttpResponse<String> wrong = call("GET", "/api/v1/downloads", null, Map.of("X-JDM-Token", "wrong-token"));
        assertEquals(401, wrong.statusCode());

        HttpResponse<String> bearer = call("GET", "/api/v1/ping", null, Map.of("Authorization", "Bearer " + TOKEN));
        assertEquals(200, bearer.statusCode());
        JsonNode ping = json(bearer);
        assertTrue(ping.path("ok").asBoolean());
        assertEquals("JDM", ping.path("app").asText());
        assertEquals("1.0.0", ping.path("version").asText());
        assertEquals(api.port(), ping.path("port").asInt());
        assertTrue(bearer.headers().firstValue("Content-Type").orElse("").startsWith("application/json"));
        assertEquals("*", bearer.headers().firstValue("Access-Control-Allow-Origin").orElse(""));
        assertEquals("no-store", bearer.headers().firstValue("Cache-Control").orElse(""));

        HttpResponse<String> viaHeader = call("GET", "/api/v1/ping", null, Map.of("X-JDM-Token", TOKEN));
        assertEquals(200, viaHeader.statusCode());

        HttpResponse<String> preflight = call("OPTIONS", "/api/v1/downloads", null, Map.of());
        assertEquals(204, preflight.statusCode());
        assertEquals("*", preflight.headers().firstValue("Access-Control-Allow-Origin").orElse(""));
        String allowHeaders = preflight.headers().firstValue("Access-Control-Allow-Headers").orElse("");
        assertTrue(allowHeaders.contains("X-JDM-Token"));
        assertTrue(allowHeaders.contains("Authorization"));
        String allowMethods = preflight.headers().firstValue("Access-Control-Allow-Methods").orElse("");
        assertTrue(allowMethods.contains("POST"));
        assertTrue(allowMethods.contains("DELETE"));
    }

    @Test
    void rotatesTokenInPlaceWithoutRebindingThePort() throws Exception {
        int originalPort = api.port();
        String rotated = "rotated-api-token-0123456789abcdef";
        api.updateToken(rotated);
        assertEquals(originalPort, api.port(), "token rotation must not rebind a different socket");
        HttpResponse<String> oldToken = call("GET", "/api/v1/ping", null, Map.of("X-JDM-Token", TOKEN));
        assertEquals(401, oldToken.statusCode(), "the previous token must be rejected immediately");
        HttpResponse<String> newToken = call("GET", "/api/v1/ping", null, Map.of("X-JDM-Token", rotated));
        assertEquals(200, newToken.statusCode());
        assertTrue(json(newToken).path("ok").asBoolean());
        // Bearer auth and downloads must use the new token too.
        HttpResponse<String> bearer = call("GET", "/api/v1/downloads", null, Map.of("Authorization", "Bearer " + rotated));
        assertEquals(200, bearer.statusCode());
        HttpResponse<String> oldBearer = call("GET", "/api/v1/downloads", null, Map.of("Authorization", "Bearer " + TOKEN));
        assertEquals(401, oldBearer.statusCode());
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> api.updateToken("  "));
        assertEquals(200, call("GET", "/api/v1/ping", null, Map.of("X-JDM-Token", rotated)).statusCode(),
                "a rejected blank token must not change the active token");
    }

    @Test
    void createsCompletesListsAndDeletesDownloads() throws Exception {
        byte[] data = TestHttpServer.pattern(400_000, 31);
        String sha = Hashing.sha256(data);
        try (TestHttpServer server = new TestHttpServer(data)) {
            String body = createBody(new LinkedHashMap<>(Map.of(
                    "url", server.url("/files/api-file.bin"),
                    "filename", "api file.bin",
                    "sha256", sha,
                    "extraUnknownField", "ignored")));
            HttpResponse<String> created = call("POST", "/api/v1/downloads", body);
            assertEquals(201, created.statusCode(), created.body());
            JsonNode createdJson = json(created);
            String id = createdJson.path("id").asText();
            assertFalse(id.isBlank());
            assertEquals("/api/v1/downloads/" + id, created.headers().firstValue("Location").orElse(""));
            assertTrue(List.of("QUEUED", "DOWNLOADING").contains(createdJson.path("status").asText()));

            assertTrue(manager.awaitIdle(Duration.ofSeconds(20)));
            HttpResponse<String> fetched = call("GET", "/api/v1/downloads/" + id, null);
            assertEquals(200, fetched.statusCode());
            JsonNode done = json(fetched);
            assertEquals("COMPLETED", done.path("status").asText(), done.path("error").asText());
            assertEquals(sha, done.path("checksumSha256").asText());
            assertEquals("api file.bin", done.path("fileName").asText());
            assertEquals(data.length, done.path("size").asLong());
            assertTrue(Files.exists(Path.of(done.path("filePath").asText())));

            HttpResponse<String> list = call("GET", "/api/v1/downloads", null);
            assertEquals(200, list.statusCode());
            JsonNode array = json(list);
            assertTrue(array.isArray());
            boolean found = false;
            for (JsonNode n : array) {
                if (n.path("id").asText().equals(id)) {
                    found = true;
                }
            }
            assertTrue(found, "list should include the created download");

            Path output = Path.of(done.path("filePath").asText());
            HttpResponse<String> deleted = call("DELETE", "/api/v1/downloads/" + id, null);
            assertEquals(204, deleted.statusCode());
            assertEquals(404, call("GET", "/api/v1/downloads/" + id, null).statusCode());
            assertTrue(Files.exists(output), "deleteFile defaults to false, so the completed file stays");
        }
    }

    @Test
    void forwardsHeadersAndDeletesOutputWhenRequested() throws Exception {
        byte[] data = TestHttpServer.pattern(300_000, 32);
        try (TestHttpServer server = new TestHttpServer(data)) {
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("url", server.url("/files/with-cookie.bin"));
            fields.put("headers", Map.of("Cookie", "sid=api-cookie", "Referer", "https://example.com/page"));
            HttpResponse<String> created = call("POST", "/api/v1/downloads", createBody(fields));
            assertEquals(201, created.statusCode(), created.body());
            String id = json(created).path("id").asText();
            assertTrue(manager.awaitIdle(Duration.ofSeconds(20)));
            DownloadSnapshot done = manager.find(id).orElseThrow();
            assertEquals(DownloadStatus.COMPLETED, done.status(), done.error());
            assertEquals("sid=api-cookie", done.headers().get("Cookie"));
            assertEquals("https://example.com/page", done.headers().get("Referer"));
            for (TestHttpServer.RecordedRequest request : server.requestsFor("/files/with-cookie.bin")) {
                assertEquals("sid=api-cookie", request.cookie());
            }
            Path output = Path.of(done.filePath());
            assertTrue(Files.exists(output));

            HttpResponse<String> deleted = call("DELETE", "/api/v1/downloads/" + id + "?deleteFile=true", null);
            assertEquals(204, deleted.statusCode());
            assertFalse(Files.exists(output));
            assertEquals(404, call("DELETE", "/api/v1/downloads/" + id, null).statusCode());
        }
    }

    @Test
    void pauseResumeActionsEnforceStateTransitions() throws Exception {
        byte[] data = TestHttpServer.pattern(1_200_000, 33);
        try (TestHttpServer server = new TestHttpServer(data)) {
            HttpResponse<String> created = call("POST", "/api/v1/downloads",
                    createBody(Map.of("url", server.url("/files/api-slow.bin?rate=200000"))));
            assertEquals(201, created.statusCode());
            String id = json(created).path("id").asText();
            waitUntil("partial download progress", 8000, () -> {
                DownloadSnapshot s = manager.find(id).orElse(null);
                return s != null && s.status() == DownloadStatus.DOWNLOADING && s.downloaded() >= 30_000;
            });

            HttpResponse<String> paused = call("POST", "/api/v1/downloads/" + id + "/pause", null);
            assertEquals(200, paused.statusCode(), paused.body());
            assertEquals("PAUSED", json(paused).path("status").asText());

            HttpResponse<String> pausedAgain = call("POST", "/api/v1/downloads/" + id + "/pause", null);
            assertEquals(409, pausedAgain.statusCode());
            assertTrue(json(pausedAgain).path("error").asText().contains("cannot be paused"));

            HttpResponse<String> resumed = call("POST", "/api/v1/downloads/" + id + "/resume", null);
            assertEquals(200, resumed.statusCode(), resumed.body());
            assertTrue(List.of("QUEUED", "DOWNLOADING").contains(json(resumed).path("status").asText()));

            assertTrue(manager.awaitIdle(Duration.ofSeconds(25)));
            HttpResponse<String> finished = call("GET", "/api/v1/downloads/" + id, null);
            assertEquals("COMPLETED", json(finished).path("status").asText(), json(finished).path("error").asText());
            assertEquals(Hashing.sha256(data), json(finished).path("checksumSha256").asText());

            assertEquals(409, call("POST", "/api/v1/downloads/" + id + "/resume", null).statusCode());
            assertEquals(409, call("POST", "/api/v1/downloads/" + id + "/retry", null).statusCode());
            assertEquals(409, call("POST", "/api/v1/downloads/" + id + "/pause", null).statusCode());
        }
    }

    @Test
    void validatesInputsAndRoutes() throws Exception {
        assertEquals(400, call("POST", "/api/v1/downloads", "").statusCode());
        HttpResponse<String> invalidJson = call("POST", "/api/v1/downloads", "{not json");
        assertEquals(400, invalidJson.statusCode());
        assertEquals("Invalid JSON body", json(invalidJson).path("error").asText());

        HttpResponse<String> missingUrl = call("POST", "/api/v1/downloads", "{\"filename\":\"x.bin\"}");
        assertEquals(400, missingUrl.statusCode());
        assertEquals("Field 'url' is required", json(missingUrl).path("error").asText());

        HttpResponse<String> badScheme = call("POST", "/api/v1/downloads",
                createBody(Map.of("url", "ftp://example.com/file.bin")));
        assertEquals(400, badScheme.statusCode());
        assertTrue(json(badScheme).path("error").asText().contains("http"));

        HttpResponse<String> badHash = call("POST", "/api/v1/downloads",
                createBody(Map.of("url", "http://example.com/file.bin", "sha256", "xyz")));
        assertEquals(400, badHash.statusCode());
        assertTrue(json(badHash).path("error").asText().contains("SHA-256"));

        HttpResponse<String> tooLarge = call("POST", "/api/v1/downloads",
                "{\"url\":\"http://example.com/f.bin\",\"pad\":\"" + "a".repeat(140_000) + "\"}");
        assertEquals(413, tooLarge.statusCode());

        HttpResponse<String> methodNotAllowed = call("PUT", "/api/v1/downloads", "{}");
        assertEquals(405, methodNotAllowed.statusCode());
        assertEquals("GET, POST, OPTIONS", methodNotAllowed.headers().firstValue("Allow").orElse(""));

        HttpResponse<String> pingDelete = call("DELETE", "/api/v1/ping", null);
        assertEquals(405, pingDelete.statusCode());
        assertEquals("GET, OPTIONS", pingDelete.headers().firstValue("Allow").orElse(""));

        HttpResponse<String> actionGet = call("GET", "/api/v1/downloads/some-id/pause", null);
        assertEquals(405, actionGet.statusCode());
        assertEquals("POST, OPTIONS", actionGet.headers().firstValue("Allow").orElse(""));

        for (String path : List.of("/api/v1/unknown", "/api/v2/downloads", "/api/v1/downloads/a/b/c")) {
            assertEquals(404, call("GET", path, null).statusCode(), path);
        }
        for (String path : List.of("/api/v1/downloads/missing-id", "/api/v1/downloads/missing-id/pause")) {
            HttpResponse<String> response = call(path.endsWith("pause") ? "POST" : "GET", path, null);
            assertEquals(404, response.statusCode(), path);
            assertNotNull(json(response).path("error").asText());
        }
        assertEquals(404, call("DELETE", "/api/v1/downloads/missing-id", null).statusCode());
        assertEquals(404, call("POST", "/api/v1/downloads/missing-id/retry", null).statusCode());
        assertEquals(404, call("POST", "/api/v1/downloads/missing-id/resume", null).statusCode());
    }
}
