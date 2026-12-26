package dev.jdm.util;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.regex.Pattern;

/**
 * Self-contained setup code that transfers the API port and token from JDM to the Firefox
 * extension: {@code JDM1.<base64url(JSON {"v":1,"port":7380,"token":"..."})>}.
 */
public final class PairingCode {
    public static final String PREFIX = "JDM1.";
    private static final Pattern TOKEN_PATTERN = Pattern.compile("[A-Za-z0-9_-]{16,128}");

    private PairingCode() {}

    public record PairingInfo(int port, String token) {}

    public static String encode(int port, String token) {
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Port must be between 1 and 65535");
        }
        if (token == null || !TOKEN_PATTERN.matcher(token).matches()) {
            throw new IllegalArgumentException("Token must be 16-128 URL-safe characters");
        }
        ObjectNode node = Json.mapper().createObjectNode();
        node.put("v", 1);
        node.put("port", port);
        node.put("token", token);
        String json = node.toString();
        return PREFIX + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }

    public static PairingInfo decode(String code) {
        if (code == null) {
            throw new IllegalArgumentException("Pairing code is empty");
        }
        String trimmed = code.trim();
        if (!trimmed.startsWith(PREFIX)) {
            throw new IllegalArgumentException("Pairing code must start with " + PREFIX);
        }
        String payload = trimmed.substring(PREFIX.length());
        byte[] decoded;
        try {
            decoded = Base64.getUrlDecoder().decode(payload);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Pairing code is not valid base64url", e);
        }
        try {
            JsonNode node = Json.mapper().readTree(decoded);
            if (node == null || !node.isObject()) {
                throw new IllegalArgumentException("Pairing code payload is invalid");
            }
            int version = node.path("v").asInt(-1);
            int port = node.path("port").asInt(-1);
            String token = node.path("token").asText("");
            if (version != 1) {
                throw new IllegalArgumentException("Unsupported pairing code version");
            }
            if (port < 1 || port > 65535) {
                throw new IllegalArgumentException("Pairing code port is invalid");
            }
            if (!TOKEN_PATTERN.matcher(token).matches()) {
                throw new IllegalArgumentException("Pairing code token is invalid");
            }
            return new PairingInfo(port, token);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("Pairing code payload is invalid", e);
        }
    }
}
