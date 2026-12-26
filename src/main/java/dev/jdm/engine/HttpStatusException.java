package dev.jdm.engine;

import java.net.URI;

/** Non-success HTTP response. 408, 425, 429 and most 5xx responses are considered retryable. */
public final class HttpStatusException extends DownloadException {
    private final int statusCode;

    public HttpStatusException(int statusCode, URI uri) {
        super(format(statusCode, uri), isRetryableStatus(statusCode));
        this.statusCode = statusCode;
    }

    public int getStatusCode() {
        return statusCode;
    }

    public static boolean isRetryableStatus(int status) {
        return status == 408 || status == 425 || status == 429 || (status >= 500 && status != 501 && status != 505);
    }

    public static String reasonFor(int status) {
        return switch (status) {
            case 400 -> "Bad Request";
            case 401 -> "Unauthorized";
            case 403 -> "Forbidden";
            case 404 -> "Not Found";
            case 405 -> "Method Not Allowed";
            case 408 -> "Request Timeout";
            case 410 -> "Gone";
            case 416 -> "Range Not Satisfiable";
            case 425 -> "Too Early";
            case 429 -> "Too Many Requests";
            case 500 -> "Internal Server Error";
            case 502 -> "Bad Gateway";
            case 503 -> "Service Unavailable";
            case 504 -> "Gateway Timeout";
            default -> "HTTP " + status;
        };
    }

    private static String format(int status, URI uri) {
        String base = "HTTP " + status + " " + reasonFor(status);
        return uri == null ? base : base + " (" + uri.getHost() + ")";
    }
}
