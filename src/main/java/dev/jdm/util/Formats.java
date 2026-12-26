package dev.jdm.util;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/** Human-friendly formatting helpers shared by the UI and CLI output. */
public final class Formats {
    private static final String[] UNITS = {"B", "KB", "MB", "GB", "TB", "PB"};
    private static final DateTimeFormatter DATE_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT).withZone(ZoneId.systemDefault());

    private Formats() {}

    public static String bytes(long bytes) {
        if (bytes < 0) {
            return "—";
        }
        if (bytes < 1024) {
            return bytes + " B";
        }
        double value = bytes;
        int unit = 0;
        while (value >= 1024 && unit < UNITS.length - 1) {
            value /= 1024.0;
            unit++;
        }
        return String.format(Locale.ROOT, "%.1f %s", value, UNITS[unit]);
    }

    public static String speed(long bytesPerSecond) {
        if (bytesPerSecond <= 0) {
            return "—";
        }
        return bytes(bytesPerSecond) + "/s";
    }

    public static String eta(long seconds) {
        if (seconds < 0) {
            return "—";
        }
        if (seconds < 60) {
            return seconds + "s";
        }
        if (seconds < 3600) {
            return String.format(Locale.ROOT, "%dm %02ds", seconds / 60, seconds % 60);
        }
        return String.format(Locale.ROOT, "%dh %02dm", seconds / 3600, (seconds % 3600) / 60);
    }

    public static String dateTime(long epochMillis) {
        if (epochMillis <= 0) {
            return "—";
        }
        return DATE_TIME.format(Instant.ofEpochMilli(epochMillis));
    }

    public static String percent(double fraction) {
        if (fraction < 0) {
            return "…";
        }
        return Math.round(Math.max(0, Math.min(1, fraction)) * 100.0) + "%";
    }
}
