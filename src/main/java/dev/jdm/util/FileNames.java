package dev.jdm.util;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.Locale;
import java.util.Set;

/** Filename derivation, sanitising and collision-free output path selection. */
public final class FileNames {
    private static final Set<String> WINDOWS_RESERVED = Set.of(
            "CON", "PRN", "AUX", "NUL",
            "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
            "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9");
    private static final int MAX_NAME_LENGTH = 180;

    private FileNames() {}

    /** Derives a safe display filename from a URL path, falling back to {@code download}. */
    public static String fromUrl(String url) {
        if (url == null || url.isBlank()) {
            return "download";
        }
        String candidate = "";
        try {
            URI uri = URI.create(url.trim());
            String path = uri.getPath();
            candidate = path == null || path.endsWith("/") ? "" : baseName(path);
        } catch (RuntimeException e) {
            String stripped = url.trim();
            int cut = indexOfAny(stripped, '?', '#');
            if (cut >= 0) {
                stripped = stripped.substring(0, cut);
            }
            candidate = baseName(stripped);
            if (candidate.indexOf('%') >= 0) {
                try {
                    candidate = Percent.decode(candidate, java.nio.charset.StandardCharsets.UTF_8);
                } catch (RuntimeException ignored) {
                    // Keep the raw text; sanitize() below will make it safe.
                }
            }
        }
        return sanitize(candidate, "download");
    }

    /** Returns the last path component for both Unix and Windows separators. */
    public static String baseName(String path) {
        if (path == null) {
            return "";
        }
        String normalized = path.replace('\\', '/');
        while (normalized.endsWith("/") && normalized.length() > 1) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        int slash = normalized.lastIndexOf('/');
        return slash >= 0 ? normalized.substring(slash + 1) : normalized;
    }

    /**
     * Makes an arbitrary untrusted name safe to use as a single filename on all major platforms.
     * Path separators, control characters and Windows-forbidden characters are replaced.
     */
    public static String sanitize(String raw, String fallback) {
        String safeFallback = fallback == null || fallback.isBlank() ? "download" : sanitizeSimple(fallback);
        if (raw == null) {
            return safeFallback;
        }
        String name = Normalizer.normalize(raw, Normalizer.Form.NFC);
        StringBuilder sb = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x20 || c == 0x7f || c == '<' || c == '>' || c == ':' || c == '"' || c == '/' || c == '\\'
                    || c == '|' || c == '?' || c == '*') {
                sb.append('_');
            } else {
                sb.append(c);
            }
        }
        name = sb.toString().trim();
        // Collapse whitespace runs but keep ordinary spaces in filenames.
        name = name.replaceAll("\\s+", " ");
        // Leading dots create hidden files or "." / ".." traversal-like names; trailing dots/spaces are
        // problematic on Windows.
        int start = 0;
        while (start < name.length() && (name.charAt(start) == '.' || name.charAt(start) == ' ')) {
            start++;
        }
        int end = name.length();
        while (end > start && (name.charAt(end - 1) == '.' || name.charAt(end - 1) == ' ')) {
            end--;
        }
        name = name.substring(start, end);
        if (name.isBlank()) {
            return safeFallback;
        }
        String base = name;
        int dot = name.indexOf('.');
        if (dot > 0) {
            base = name.substring(0, dot);
        }
        if (WINDOWS_RESERVED.contains(base.toUpperCase(Locale.ROOT))) {
            name = "_" + name;
        }
        if (name.length() > MAX_NAME_LENGTH) {
            name = truncatePreservingExtension(name, MAX_NAME_LENGTH);
        }
        return name.isBlank() ? safeFallback : name;
    }

    private static String sanitizeSimple(String fallback) {
        String name = fallback.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
        return name.isBlank() ? "download" : name;
    }

    private static String truncatePreservingExtension(String name, int maxLength) {
        String ext = extensionWithDot(name);
        if (ext.length() > 24 || ext.length() >= maxLength / 2) {
            ext = "";
        }
        int keep = Math.max(1, maxLength - ext.length());
        String base = name.substring(0, name.length() - ext.length());
        if (keep < base.length()) {
            base = base.substring(0, keep);
            if (!base.isEmpty() && Character.isHighSurrogate(base.charAt(base.length() - 1))) {
                base = base.substring(0, base.length() - 1);
            }
            base = base.stripTrailing();
        }
        return base + ext;
    }

    /** Returns the extension including the dot (e.g. {@code .tar.gz} is reported as {@code .gz}), or "". */
    public static String extensionWithDot(String name) {
        if (name == null) {
            return "";
        }
        int dot = name.lastIndexOf('.');
        if (dot <= 0 || dot == name.length() - 1) {
            return "";
        }
        return name.substring(dot);
    }

    /** Returns the lower-case extension without the dot, or "". */
    public static String extensionOf(String name) {
        String ext = extensionWithDot(name);
        return ext.isEmpty() ? "" : ext.substring(1).toLowerCase(Locale.ROOT);
    }

    public static String removeExtension(String name) {
        String ext = extensionWithDot(name);
        return ext.isEmpty() ? name : name.substring(0, name.length() - ext.length());
    }

    /**
     * Returns a path in {@code directory} for {@code fileName} that does not yet exist, appending
     * " (1)", " (2)", ... before the extension when needed. Does not create the file.
     */
    public static Path unique(Path directory, String fileName) {
        return unique(directory, fileName, candidate -> false);
    }

    /**
     * Like {@link #unique(Path, String)} but also skips candidates for which {@code alsoReserved}
     * returns true. The engine uses this to avoid handing the same not-yet-created path to two
     * concurrent downloads (the file only appears on disk at completion time).
     */
    public static Path unique(Path directory, String fileName, java.util.function.Predicate<Path> alsoReserved) {
        String safe = sanitize(fileName, "download");
        Path candidate = directory.resolve(safe);
        if (!Files.exists(candidate) && !alsoReserved.test(candidate)) {
            return candidate;
        }
        String base = removeExtension(safe);
        String ext = extensionWithDot(safe);
        for (int i = 1; i < 100_000; i++) {
            candidate = directory.resolve(base + " (" + i + ")" + ext);
            if (!Files.exists(candidate) && !alsoReserved.test(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("Could not find a free filename for " + safe);
    }

    private static int indexOfAny(String text, char a, char b) {
        int ia = text.indexOf(a);
        int ib = text.indexOf(b);
        if (ia < 0) {
            return ib;
        }
        if (ib < 0) {
            return ia;
        }
        return Math.min(ia, ib);
    }
}
