package dev.jdm.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.jdm.core.DownloadSnapshot;
import dev.jdm.core.JdmInfo;
import dev.jdm.engine.DownloadManager;
import dev.jdm.util.Json;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Loopback-only JSON API used by the Firefox extension and scripts. Every endpoint except CORS
 * preflight requires the per-install token via {@code X-JDM-Token} or {@code Authorization: Bearer}.
 */
public final class ApiServer implements AutoCloseable {
    private static final System.Logger LOG = System.getLogger(ApiServer.class.getName());
    private static final int MAX_BODY_BYTES = 128 * 1024;
    private static final String CORS_ALLOW_HEADERS = "X-JDM-Token, Authorization, Content-Type";

    private final DownloadManager manager;
    private volatile byte[] tokenBytes;
    private final HttpServer server;
    private final ExecutorService executor;
    private final int port;

    public ApiServer(DownloadManager manager, String token, int requestedPort) throws IOException {
        if (manager == null) {
            throw new IllegalArgumentException("manager must not be null");
        }
        this.manager = manager;
        this.tokenBytes = encodeToken(token);
        this.server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), requestedPort), 64);
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
        this.server.setExecutor(executor);
        this.server.createContext("/", this::handle);
        this.server.start();
        this.port = server.getAddress().getPort();
    }

    /** Actual bound port (useful when the server was started with port 0 in tests). */
    public int port() {
        return port;
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + port;
    }

    /**
     * Rotates the token in place without unbinding the listening socket, so it works on the same
     * port and takes effect immediately for subsequent requests.
     */
    public void updateToken(String token) {
        this.tokenBytes = encodeToken(token);
    }

    private static byte[] encodeToken(String token) {
        if (token == null || token.isBlank()) {
            throw new IllegalArgumentException("API token must not be blank");
        }
        return token.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }

    // ------------------------------------------------------------------ routing

    private void handle(HttpExchange exchange) throws IOException {
        try {
            applyCommonHeaders(exchange);
            String method = exchange.getRequestMethod().toUpperCase(Locale.ROOT);
            if ("OPTIONS".equals(method)) {
                exchange.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS");
                exchange.getResponseHeaders().set("Access-Control-Allow-Headers", CORS_ALLOW_HEADERS);
                exchange.getResponseHeaders().set("Access-Control-Max-Age", "600");
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            }
            if (!isAuthorized(exchange)) {
                respondError(exchange, 401, "Unauthorized: missing or invalid JDM API token");
                return;
            }

            String path = exchange.getRequestURI().getPath();
            if (path == null || !path.startsWith(JdmInfo.API_PREFIX)) {
                respondError(exchange, 404, "Not found");
                return;
            }
            String route = path.substring(JdmInfo.API_PREFIX.length());

            if ("/ping".equals(route) || "/ping/".equals(route)) {
                if (!"GET".equals(method)) {
                    methodNotAllowed(exchange, "GET, OPTIONS");
                    return;
                }
                handlePing(exchange);
                return;
            }
            if ("/downloads".equals(route) || "/downloads/".equals(route)) {
                if ("GET".equals(method)) {
                    handleList(exchange);
                } else if ("POST".equals(method)) {
                    handleCreate(exchange);
                } else {
                    methodNotAllowed(exchange, "GET, POST, OPTIONS");
                }
                return;
            }
            if (route.startsWith("/downloads/")) {
                String tail = route.substring("/downloads/".length());
                String[] parts = tail.split("/", -1);
                if (parts.length == 1) {
                    String id = decode(parts[0]);
                    if (id.isBlank()) {
                        respondError(exchange, 404, "Not found");
                    } else if ("GET".equals(method)) {
                        handleGet(exchange, id);
                    } else if ("DELETE".equals(method)) {
                        handleDelete(exchange, id);
                    } else {
                        methodNotAllowed(exchange, "GET, DELETE, OPTIONS");
                    }
                    return;
                }
                if (parts.length == 2 && !parts[0].isBlank()) {
                    String id = decode(parts[0]);
                    String action = parts[1];
                    if (action.equals("pause") || action.equals("resume") || action.equals("retry")) {
                        if (!"POST".equals(method)) {
                            methodNotAllowed(exchange, "POST, OPTIONS");
                        } else {
                            handleAction(exchange, id, action);
                        }
                        return;
                    }
                }
            }
            respondError(exchange, 404, "Not found");
        } catch (PayloadTooLargeException e) {
            respondError(exchange, 413, e.getMessage());
        } catch (Exception e) {
            LOG.log(System.Logger.Level.ERROR, "API request failed: " + exchange.getRequestMethod() + " "
                    + exchange.getRequestURI(), e);
            try {
                respondError(exchange, 500, "Internal server error");
            } catch (IOException ignored) {
                // The client may already have disconnected.
            }
        }
    }

    private void handlePing(HttpExchange exchange) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("app", JdmInfo.NAME);
        body.put("name", JdmInfo.LONG_NAME);
        body.put("version", JdmInfo.VERSION);
        body.put("port", port);
        respondJson(exchange, 200, body);
    }

    private void handleList(HttpExchange exchange) throws IOException {
        List<DownloadSnapshot> downloads = manager.list();
        respondJson(exchange, 200, downloads);
    }

    private void handleGet(HttpExchange exchange, String id) throws IOException {
        Optional<DownloadSnapshot> snapshot = manager.find(id);
        if (snapshot.isEmpty()) {
            respondError(exchange, 404, "Download not found");
            return;
        }
        respondJson(exchange, 200, snapshot.get());
    }

    /** Request body for {@code POST /api/v1/downloads}. Unknown fields are ignored. */
    public record CreateDownloadRequest(String url, String filename, String directory, Map<String, String> headers,
                                        String sha256, String expectedSha256) {}

    private void handleCreate(HttpExchange exchange) throws IOException {
        String raw = readBody(exchange);
        if (raw.isBlank()) {
            respondError(exchange, 400, "Request body is required");
            return;
        }
        CreateDownloadRequest request;
        try {
            request = Json.mapper().readValue(raw, CreateDownloadRequest.class);
        } catch (JsonProcessingException e) {
            respondError(exchange, 400, "Invalid JSON body");
            return;
        }
        if (request == null || request.url() == null || request.url().isBlank()) {
            respondError(exchange, 400, "Field 'url' is required");
            return;
        }
        String sha256 = request.sha256() != null ? request.sha256() : request.expectedSha256();
        DownloadSnapshot created;
        try {
            created = manager.enqueue(request.url(), request.filename(), request.directory(), request.headers(), sha256);
        } catch (IllegalArgumentException e) {
            respondError(exchange, 400, e.getMessage());
            return;
        } catch (IOException e) {
            LOG.log(System.Logger.Level.ERROR, "Could not enqueue API download", e);
            respondError(exchange, 500, "Could not save download");
            return;
        }
        exchange.getResponseHeaders().set("Location", JdmInfo.API_PREFIX + "/downloads/" + created.id());
        respondJson(exchange, 201, created);
    }

    private void handleDelete(HttpExchange exchange, String id) throws IOException {
        if (manager.find(id).isEmpty()) {
            respondError(exchange, 404, "Download not found");
            return;
        }
        boolean deleteFile = parseBooleanQuery(exchange.getRequestURI().getRawQuery(), "deleteFile");
        boolean removed;
        try {
            removed = manager.remove(id, deleteFile);
        } catch (IOException e) {
            LOG.log(System.Logger.Level.ERROR, "Could not remove download " + id, e);
            respondError(exchange, 500, "Could not remove download");
            return;
        }
        if (!removed) {
            respondError(exchange, 404, "Download not found");
            return;
        }
        exchange.sendResponseHeaders(204, -1);
        exchange.close();
    }

    private void handleAction(HttpExchange exchange, String id, String action) throws IOException {
        if (manager.find(id).isEmpty()) {
            respondError(exchange, 404, "Download not found");
            return;
        }
        boolean changed;
        try {
            changed = switch (action) {
                case "pause" -> manager.pause(id);
                case "resume" -> manager.resume(id);
                case "retry" -> manager.retry(id);
                default -> false;
            };
        } catch (IOException e) {
            LOG.log(System.Logger.Level.ERROR, "Could not " + action + " download " + id, e);
            respondError(exchange, 500, "Could not " + action + " download");
            return;
        }
        if (!changed) {
            respondError(exchange, 409, "Download cannot be " + switch (action) {
                case "pause" -> "paused";
                case "resume" -> "resumed";
                case "retry" -> "retried";
                default -> "updated";
            } + " in its current state");
            return;
        }
        Optional<DownloadSnapshot> snapshot = manager.find(id);
        if (snapshot.isEmpty()) {
            respondError(exchange, 404, "Download not found");
            return;
        }
        respondJson(exchange, 200, snapshot.get());
    }

    // ------------------------------------------------------------------ auth and helpers

    private boolean isAuthorized(HttpExchange exchange) {
        String candidate = exchange.getRequestHeaders().getFirst("X-JDM-Token");
        if (candidate == null) {
            String authorization = exchange.getRequestHeaders().getFirst("Authorization");
            if (authorization != null && authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
                candidate = authorization.substring(7).trim();
            }
        }
        if (candidate == null) {
            return false;
        }
        return MessageDigest.isEqual(candidate.trim().getBytes(StandardCharsets.UTF_8), tokenBytes);
    }


    private static void applyCommonHeaders(HttpExchange exchange) {
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
    }

    private static void methodNotAllowed(HttpExchange exchange, String allow) throws IOException {
        exchange.getResponseHeaders().set("Allow", allow);
        respondError(exchange, 405, "Method not allowed");
    }

    private static void respondJson(HttpExchange exchange, int status, Object value) throws IOException {
        byte[] body = Json.mapper().writeValueAsBytes(value);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        } finally {
            exchange.close();
        }
    }

    private static void respondError(HttpExchange exchange, int status, String message) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", message == null ? "Error" : message);
        respondJson(exchange, status, body);
    }

    private static String readBody(HttpExchange exchange) throws IOException {
        try (InputStream in = exchange.getRequestBody()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int total = 0;
            int read;
            while ((read = in.read(buffer)) >= 0) {
                total += read;
                if (total > MAX_BODY_BYTES) {
                    throw new PayloadTooLargeException("Request body exceeds " + MAX_BODY_BYTES + " bytes");
                }
                out.write(buffer, 0, read);
            }
            return out.toString(StandardCharsets.UTF_8);
        }
    }

    private static boolean parseBooleanQuery(String query, String name) {
        if (query == null || query.isEmpty()) {
            return false;
        }
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
            if (!key.equals(name)) {
                continue;
            }
            String value = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8).trim();
            return value.equalsIgnoreCase("true") || value.equals("1") || value.equalsIgnoreCase("yes");
        }
        return false;
    }

    private static String decode(String segment) {
        try {
            return URLDecoder.decode(segment, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return segment;
        }
    }

    private static final class PayloadTooLargeException extends IOException {
        PayloadTooLargeException(String message) {
            super(message);
        }
    }
}
