package dev.jdm.testsupport;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * In-process HTTP server used by engine/API tests. Supports byte ranges, ETags/If-Range,
 * redirects, throttling, injected 503 failures, chunked responses and request/concurrency
 * observation. Not part of the production artifact.
 *
 * <p>Endpoints:
 * <ul>
 *   <li>{@code /files/<name>} – range-capable file (query: rate, disposition, failFirst, failAfter, failCount)</li>
 *   <li>{@code /no-range/<name>} – always a full 200 response without Accept-Ranges</li>
 *   <li>{@code /changing/<name>} – mutable data+ETag, honours If-Range</li>
 *   <li>{@code /chunked/<name>} – 200 with chunked transfer encoding and no Content-Length</li>
 *   <li>{@code /redirect/<name>} – 302 to /files/&lt;name&gt; (query preserved)</li>
 *   <li>{@code /redirect-to?to=<url>} – 302 to an absolute URL (used for cross-origin tests)</li>
 *   <li>{@code /head-only/<name>} – GET returns 405, HEAD returns metadata</li>
 *   <li>{@code /status/<code>} – returns that HTTP status</li>
 * </ul>
 */
public final class TestHttpServer implements AutoCloseable {
    public record RecordedRequest(String method, String path, String query, String range, String ifRange,
                                  String cookie, String authorization, String userAgent) {}

    private static final class EndpointState {
        int count;
        int failures;
    }

    private final HttpServer server;
    private final ExecutorService executor;
    private volatile byte[] data;
    private volatile String etag;
    private final AtomicInteger active = new AtomicInteger();
    private final AtomicInteger maxActive = new AtomicInteger();
    private final AtomicLong bytesServed = new AtomicLong();
    private final AtomicInteger toggleFailuresRemaining = new AtomicInteger();
    private final List<RecordedRequest> requests = new CopyOnWriteArrayList<>();
    private final Map<String, EndpointState> states = new ConcurrentHashMap<>();

    // Automatic entity flips used by regression tests (guarded by flipLock).
    private final Object flipLock = new Object();
    private int changingFlipAfter = -1;
    private int changingCount = 0;
    private byte[] changingFlipData;
    private String changingFlipEtag;
    private int swapCount = 0;
    private int swapAfter = -1;
    private byte[] swapData;
    private String swapEtag;
    private boolean swapChunkedOnFlip = true;

    public TestHttpServer(byte[] data) throws IOException {
        this(data, "\"test-etag-v1\"");
    }

    public TestHttpServer(byte[] data, String etag) throws IOException {
        this.data = data;
        this.etag = etag;
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 64);
        this.executor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "jdm-test-http");
            t.setDaemon(true);
            return t;
        });
        server.setExecutor(executor);
        server.createContext("/", this::handle);
        server.start();
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    public String url(String pathAndQuery) {
        return baseUrl() + pathAndQuery;
    }

    public byte[] data() {
        return data;
    }

    public String etag() {
        return etag;
    }

    public void setVersion(byte[] newData, String newEtag) {
        this.data = newData;
        this.etag = newEtag;
    }

    /** Causes the next N requests to /toggle/... to fail with 503; afterwards they serve normally. */
    public void setToggleFailures(int count) {
        toggleFailuresRemaining.set(Math.max(0, count));
    }

    /**
     * Arms an automatic entity replacement for /changing/...: after {@code flipAfterRequests}
     * requests, the next request switches data/etag to the new version before being served.
     */
    public void armChangingFlip(int flipAfterRequests, byte[] newData, String newEtag) {
        synchronized (flipLock) {
            changingCount = 0;
            changingFlipAfter = flipAfterRequests;
            changingFlipData = newData;
            changingFlipEtag = newEtag;
        }
    }

    /**
     * Arms the /chunked-swap/ endpoint: the first {@code flipAfterRequests} requests serve the
     * initial data with Content-Length; the next request switches to newData and serves it with
     * chunked transfer encoding; later requests serve newData with Content-Length. Range headers are
     * always ignored (no Accept-Ranges), so probes treat it as a plain single-stream file.
     */
    public void armSwap(int flipAfterRequests, byte[] newData, String newEtag, boolean chunkedOnFlip) {
        synchronized (flipLock) {
            swapCount = 0;
            swapAfter = flipAfterRequests;
            swapData = newData;
            swapEtag = newEtag;
            swapChunkedOnFlip = chunkedOnFlip;
        }
    }

    public int maxActive() {
        return maxActive.get();
    }

    public int active() {
        return active.get();
    }

    public long bytesServed() {
        return bytesServed.get();
    }

    public List<RecordedRequest> requests() {
        return List.copyOf(requests);
    }

    public List<RecordedRequest> requestsFor(String path) {
        List<RecordedRequest> matches = new ArrayList<>();
        for (RecordedRequest r : requests) {
            if (r.path().equals(path)) {
                matches.add(r);
            }
        }
        return matches;
    }

    public static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    public static byte[] pattern(int size, int seed) {
        byte[] data = new byte[size];
        new java.util.Random(seed).nextBytes(data);
        // Add a recognisable, position-dependent pattern so off-by-one/order bugs are always caught.
        for (int i = 0; i < size; i += 251) {
            data[i] = (byte) ((i / 251) % 2 == 0 ? 0x5A : 0xA5);
        }
        return data;
    }

    private void handle(HttpExchange exchange) throws IOException {
        int nowActive = active.incrementAndGet();
        maxActive.accumulateAndGet(nowActive, Math::max);
        try {
            String method = exchange.getRequestMethod().toUpperCase(Locale.ROOT);
            String path = exchange.getRequestURI().getRawPath();
            String query = exchange.getRequestURI().getRawQuery();
            Map<String, String> params = parseQuery(query);
            String range = header(exchange, "Range");
            String ifRange = header(exchange, "If-Range");
            requests.add(new RecordedRequest(method, path, query, range, ifRange,
                    header(exchange, "Cookie"), header(exchange, "Authorization"), header(exchange, "User-Agent")));

            if (path.startsWith("/malformed-206/")) {
                if (method.equals("HEAD")) {
                    byte[] snapshot = data;
                    exchange.getResponseHeaders().set("Accept-Ranges", "bytes");
                    exchange.getResponseHeaders().set("ETag", etag);
                    exchange.getResponseHeaders().set("Content-Length", String.valueOf(snapshot.length));
                    exchange.sendResponseHeaders(200, -1);
                    return;
                }
                exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
                exchange.getResponseHeaders().set("ETag", etag);
                // Malformed Content-Range (unknown total): probe must fall back to HEAD.
                exchange.getResponseHeaders().set("Content-Range", "bytes 0-0/*");
                exchange.sendResponseHeaders(206, 1);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(data.length > 0 ? data[0] : 0);
                }
                return;
            }
            if (path.startsWith("/chunked-swap/")) {
                serveChunkedSwap(exchange, method);
                return;
            }
            if (path.startsWith("/redirect-to")) {
                String target = params.get("to");
                if (target == null) {
                    sendText(exchange, 400, "missing to");
                    return;
                }
                exchange.getResponseHeaders().set("Location", target);
                exchange.sendResponseHeaders(302, -1);
                return;
            }
            if (path.startsWith("/redirect/")) {
                String name = path.substring("/redirect/".length());
                String target = "/files/" + name + (query == null ? "" : "?" + query);
                exchange.getResponseHeaders().set("Location", target);
                exchange.sendResponseHeaders(302, -1);
                return;
            }
            if (path.startsWith("/status/")) {
                int code = Integer.parseInt(path.substring("/status/".length()));
                sendText(exchange, code, "status " + code);
                return;
            }
            if (path.startsWith("/head-only/")) {
                if (!method.equals("HEAD")) {
                    exchange.getResponseHeaders().set("Allow", "HEAD");
                    sendText(exchange, 405, "use HEAD");
                    return;
                }
                byte[] snapshot = data;
                exchange.getResponseHeaders().set("Accept-Ranges", "bytes");
                exchange.getResponseHeaders().set("ETag", etag);
                exchange.getResponseHeaders().set("Content-Length", String.valueOf(snapshot.length));
                exchange.sendResponseHeaders(200, -1);
                return;
            }
            if (path.startsWith("/chunked/")) {
                if (method.equals("HEAD")) {
                    exchange.sendResponseHeaders(200, -1);
                    return;
                }
                byte[] snapshot = data;
                exchange.sendResponseHeaders(200, 0);
                try {
                    OutputStream out = exchange.getResponseBody();
                    out.write(snapshot);
                    bytesServed.addAndGet(snapshot.length);
                    out.close();
                } catch (IOException ignored) {
                    // Probe closes the body after reading headers; the server may see a broken pipe.
                }
                return;
            }

            if (path.startsWith("/toggle/")) {
                int remaining = toggleFailuresRemaining.get();
                if (remaining > 0 && toggleFailuresRemaining.compareAndSet(remaining, remaining - 1)) {
                    sendText(exchange, 503, "toggle failure");
                    return;
                }
            }

            boolean noRange = false;
            boolean changing = false;
            if (path.startsWith("/files/") || path.startsWith("/toggle/")) {
                // default behaviour
            } else if (path.startsWith("/no-range/")) {
                noRange = true;
            } else if (path.startsWith("/changing/")) {
                changing = true;
            } else {
                sendText(exchange, 404, "not found");
                return;
            }

            if (changing) {
                synchronized (flipLock) {
                    changingCount++;
                    if (changingFlipData != null && changingCount > changingFlipAfter) {
                        data = changingFlipData;
                        etag = changingFlipEtag;
                        changingFlipData = null;
                    }
                }
            }

            // Failure injection (per path+query).
            String stateKey = path + "?" + (query == null ? "" : query);
            EndpointState state = states.computeIfAbsent(stateKey, k -> new EndpointState());
            long failFirst = parseLong(params.get("failFirst"), 0);
            long failAfter = parseLong(params.get("failAfter"), -1);
            long failCount = parseLong(params.get("failCount"), 0);
            boolean injectFailure = false;
            synchronized (state) {
                state.count++;
                if (failFirst > 0 && state.count <= failFirst) {
                    injectFailure = true;
                } else if (failAfter >= 0 && state.count > failAfter && state.failures < failCount) {
                    state.failures++;
                    injectFailure = true;
                }
            }
            if (injectFailure) {
                sendText(exchange, 503, "injected failure");
                return;
            }

            byte[] snapshot = data;
            String currentEtag = etag;
            long rate = parseLong(params.get("rate"), 0);
            String disposition = params.get("disposition");

            if (method.equals("HEAD")) {
                exchange.getResponseHeaders().set("ETag", currentEtag);
                if (!noRange) {
                    exchange.getResponseHeaders().set("Accept-Ranges", "bytes");
                }
                exchange.getResponseHeaders().set("Content-Length", String.valueOf(snapshot.length));
                exchange.sendResponseHeaders(200, -1);
                return;
            }

            long start = 0;
            long end = snapshot.length - 1;
            boolean partial = false;
            boolean lieRange = "1".equals(params.get("lieRange"));
            if (!noRange && range != null) {
                boolean useRange = true;
                if (changing && ifRange != null && !ifRangeMatches(ifRange, currentEtag)) {
                    useRange = false; // entity changed: fall back to a full 200 response
                }
                if (lieRange && !"bytes=0-0".equals(range.trim())) {
                    useRange = false; // advertises ranges during the probe but ignores real range requests
                }
                if (useRange) {
                    long[] parsed = parseRange(range, snapshot.length);
                    if (parsed == null) {
                        exchange.getResponseHeaders().set("Content-Range", "bytes */" + snapshot.length);
                        exchange.getResponseHeaders().set("ETag", currentEtag);
                        exchange.sendResponseHeaders(416, -1);
                        return;
                    }
                    start = parsed[0];
                    end = parsed[1];
                    partial = true;
                }
            }
            long length = snapshot.length == 0 ? 0 : end - start + 1;
            var headers = exchange.getResponseHeaders();
            headers.set("Content-Type", "application/octet-stream");
            headers.set("ETag", currentEtag);
            if (!noRange) {
                headers.set("Accept-Ranges", "bytes");
            }
            if (disposition != null) {
                headers.set("Content-Disposition", disposition);
            }
            if (partial) {
                headers.set("Content-Range", "bytes " + start + "-" + end + "/" + snapshot.length);
                exchange.sendResponseHeaders(206, length);
            } else {
                exchange.sendResponseHeaders(200, snapshot.length == 0 ? -1 : snapshot.length);
            }
            if (length > 0) {
                stream(exchange, snapshot, start, (int) length, rate);
            } else {
                exchange.close();
            }
        } catch (RuntimeException e) {
            try {
                sendText(exchange, 500, "test server error: " + e);
            } catch (IOException ignored) {
                // Client already gone.
            }
        } finally {
            active.decrementAndGet();
        }
    }

    private void serveChunkedSwap(HttpExchange exchange, String method) throws IOException {
        byte[] snapshot;
        String currentEtag;
        boolean chunked = false;
        synchronized (flipLock) {
            swapCount++;
            if (swapData != null && swapCount > swapAfter) {
                data = swapData;
                etag = swapEtag;
                swapData = null;
                chunked = swapChunkedOnFlip;
            }
            snapshot = data;
            currentEtag = etag;
        }
        if (method.equals("HEAD")) {
            exchange.getResponseHeaders().set("ETag", currentEtag);
            exchange.getResponseHeaders().set("Content-Length", String.valueOf(snapshot.length));
            exchange.sendResponseHeaders(200, -1);
            return;
        }
        exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
        exchange.getResponseHeaders().set("ETag", currentEtag);
        if (chunked) {
            // No Content-Length and no Accept-Ranges: a replacement entity with unknown length.
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(snapshot);
                bytesServed.addAndGet(snapshot.length);
            } catch (IOException ignored) {
                // The client may close early; that is fine for this test double.
            } finally {
                exchange.close();
            }
        } else {
            exchange.sendResponseHeaders(200, snapshot.length);
            stream(exchange, snapshot, 0, snapshot.length, 0);
        }
    }

    private void stream(HttpExchange exchange, byte[] snapshot, long start, int length, long rate) {
        int chunkSize = 8192;
        long position = start;
        long endExclusive = start + length;
        try (OutputStream out = exchange.getResponseBody()) {
            while (position < endExclusive) {
                int n = (int) Math.min(chunkSize, endExclusive - position);
                out.write(snapshot, (int) position, n);
                out.flush();
                bytesServed.addAndGet(n);
                position += n;
                if (rate > 0 && position < endExclusive) {
                    long sleepMillis = Math.max(1, (long) Math.round(n * 1000.0 / rate));
                    try {
                        Thread.sleep(sleepMillis);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
        } catch (IOException ignored) {
            // Client cancelled or paused mid-transfer; closing the exchange is enough.
        } finally {
            exchange.close();
        }
    }

    private static boolean ifRangeMatches(String ifRange, String etag) {
        String candidate = ifRange.trim();
        if (candidate.startsWith("W/")) {
            candidate = candidate.substring(2);
        }
        String current = etag == null ? "" : etag.trim();
        if (current.startsWith("W/")) {
            current = current.substring(2);
        }
        // Weak comparison is sufficient for this test double.
        return candidate.equals(current);
    }

    private static long[] parseRange(String header, long size) {
        String value = header.trim();
        if (!value.toLowerCase(Locale.ROOT).startsWith("bytes=") || size <= 0) {
            return null;
        }
        String spec = value.substring("bytes=".length()).trim();
        if (spec.contains(",")) {
            return null;
        }
        int dash = spec.indexOf('-');
        if (dash < 0) {
            return null;
        }
        try {
            String from = spec.substring(0, dash).trim();
            String to = spec.substring(dash + 1).trim();
            long start;
            long end;
            if (from.isEmpty()) {
                long suffix = Long.parseLong(to);
                if (suffix <= 0) {
                    return null;
                }
                start = Math.max(0, size - suffix);
                end = size - 1;
            } else {
                start = Long.parseLong(from);
                end = to.isEmpty() ? size - 1 : Math.min(Long.parseLong(to), size - 1);
            }
            if (start < 0 || start >= size || end < start) {
                return null;
            }
            return new long[] {start, end};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static void sendText(HttpExchange exchange, int status, String text) throws IOException {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        } catch (IOException ignored) {
            // Client disconnected.
        } finally {
            exchange.close();
        }
    }

    private static String header(HttpExchange exchange, String name) {
        return exchange.getRequestHeaders().getFirst(name);
    }

    private static Map<String, String> parseQuery(String query) {
        Map<String, String> map = new LinkedHashMap<>();
        if (query == null || query.isEmpty()) {
            return map;
        }
        for (String pair : query.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String key = eq >= 0 ? pair.substring(0, eq) : pair;
            String value = eq >= 0 ? pair.substring(eq + 1) : "";
            map.put(URLDecoder.decode(key, StandardCharsets.UTF_8), URLDecoder.decode(value, StandardCharsets.UTF_8));
        }
        return map;
    }

    private static long parseLong(String value, long fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }
}
