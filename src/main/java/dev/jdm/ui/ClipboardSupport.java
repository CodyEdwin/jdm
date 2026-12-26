package dev.jdm.ui;

import java.awt.Toolkit;
import java.awt.datatransfer.Clipboard;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.StringSelection;

/** Safe clipboard access that tolerates unavailable or locked clipboards (common on Linux/X11). */
final class ClipboardSupport {
    private ClipboardSupport() {}

    static String readText() {
        try {
            Clipboard clipboard = Toolkit.getDefaultToolkit().getSystemClipboard();
            if (clipboard.isDataFlavorAvailable(DataFlavor.stringFlavor)) {
                Object data = clipboard.getData(DataFlavor.stringFlavor);
                return data == null ? null : data.toString();
            }
        } catch (Exception ignored) {
            // Clipboard may be temporarily owned by another application or unavailable.
        }
        return null;
    }

    /** Returns the clipboard text only when it is exactly one http(s) URL without whitespace. */
    static String readSingleUrl() {
        String text = readText();
        if (text == null) {
            return null;
        }
        String trimmed = text.trim();
        if (trimmed.isEmpty() || trimmed.length() > 8192 || trimmed.chars().anyMatch(Character::isWhitespace)) {
            return null;
        }
        String lower = trimmed.toLowerCase(java.util.Locale.ROOT);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return null;
        }
        try {
            return dev.jdm.engine.HttpSupport.validateHttpUrl(trimmed).toString();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    static void writeText(String text) {
        try {
            Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(text), null);
        } catch (Exception ignored) {
            // Best effort only; caller may show a fallback dialog.
        }
    }
}
