package dev.jdm.util;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/** Parser for HTTP {@code Content-Disposition} filenames, including RFC 5987 {@code filename*}. */
public final class ContentDisposition {
    private ContentDisposition() {}

    /**
     * Extracts the preferred filename from a Content-Disposition header value. The extended
     * {@code filename*} parameter wins over the legacy {@code filename} parameter.
     */
    public static Optional<String> parseFilename(String header) {
        if (header == null || header.isBlank()) {
            return Optional.empty();
        }
        List<String> parts = splitParameters(header);
        String extended = null;
        String plain = null;
        for (int i = 1; i < parts.size(); i++) {
            String part = parts.get(i).trim();
            int eq = part.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = part.substring(0, eq).trim().toLowerCase(Locale.ROOT);
            String value = part.substring(eq + 1).trim();
            if ("filename*".equals(key) && extended == null) {
                extended = decodeExtended(value);
            } else if ("filename".equals(key) && plain == null) {
                plain = unquote(value);
            }
        }
        String chosen = extended != null && !extended.isBlank() ? extended : plain;
        if (chosen == null || chosen.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(chosen.trim());
    }

    private static List<String> splitParameters(String header) {
        List<String> parts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean quoted = false;
        boolean escaped = false;
        for (int i = 0; i < header.length(); i++) {
            char c = header.charAt(i);
            if (escaped) {
                current.append(c);
                escaped = false;
            } else if (c == '\\' && quoted) {
                current.append(c);
                escaped = true;
            } else if (c == '"') {
                quoted = !quoted;
                current.append(c);
            } else if (c == ';' && !quoted) {
                parts.add(current.toString());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        parts.add(current.toString());
        return parts;
    }

    private static String unquote(String value) {
        String v = value.trim();
        if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) {
            String inner = v.substring(1, v.length() - 1);
            StringBuilder sb = new StringBuilder(inner.length());
            for (int i = 0; i < inner.length(); i++) {
                char c = inner.charAt(i);
                if (c == '\\' && i + 1 < inner.length()) {
                    sb.append(inner.charAt(++i));
                } else {
                    sb.append(c);
                }
            }
            return sb.toString();
        }
        return v;
    }

    private static String decodeExtended(String value) {
        String v = unquote(value);
        int firstQuote = v.indexOf('\'');
        if (firstQuote < 0) {
            return null;
        }
        int secondQuote = v.indexOf('\'', firstQuote + 1);
        if (secondQuote < 0) {
            return null;
        }
        String charsetName = v.substring(0, firstQuote).trim();
        String encoded = v.substring(secondQuote + 1);
        Charset charset = StandardCharsets.UTF_8;
        if (!charsetName.isEmpty()) {
            try {
                charset = Charset.forName(charsetName);
            } catch (RuntimeException e) {
                charset = StandardCharsets.UTF_8;
            }
        }
        try {
            return Percent.decode(encoded, charset);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
