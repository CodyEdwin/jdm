package dev.jdm.core;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import dev.jdm.util.Json;
import dev.jdm.util.PairingCode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Locale;

/**
 * User-editable JDM configuration stored as JSON. Public fields keep Jackson mapping and the
 * settings UI simple; {@link #normalize()} clamps values to safe ranges and fills defaults.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public final class AppConfig {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int TOKEN_BYTES = 24;

    public String downloadDirectory = AppPaths.defaultDownloadDir().toString();
    public int connectionsPerDownload = 4;
    public int maxConcurrentDownloads = 3;
    /** Global bandwidth cap in KB/s; 0 means unlimited. */
    public long speedLimitKbps = 0;
    public int apiPort = 7380;
    public String apiToken = "";
    public boolean apiEnabled = true;
    public boolean autoResume = true;
    public boolean clipboardMonitor = false;
    public boolean minimizeToTray = true;
    public boolean notifications = true;
    public String theme = "light";
    public int maxRetries = 3;
    public long minSegmentSizeBytes = 256 * 1024;
    public long retryBaseDelayMillis = 500;
    /** How often progress checkpoints are persisted while downloading (minimum 250 ms). */
    public long checkpointIntervalMillis = 500;

    public AppConfig() {}

    /** Loads an existing config (backing up corrupt files) or creates and saves a default one. */
    public static AppConfig loadOrCreate(Path file) throws IOException {
        AppConfig config;
        if (Files.exists(file)) {
            try {
                config = Json.mapper().readValue(file.toFile(), AppConfig.class);
                if (config == null) {
                    config = new AppConfig();
                }
            } catch (JsonProcessingException e) {
                Path backup = file.resolveSibling(file.getFileName() + ".corrupt-" + System.currentTimeMillis() + ".bak");
                Files.move(file, backup, StandardCopyOption.REPLACE_EXISTING);
                config = new AppConfig();
            }
        } else {
            config = new AppConfig();
        }
        config.normalize();
        config.save(file);
        return config;
    }

    /**
     * Loads and normalises an existing config without writing anything. Used by read-only CLI
     * commands so `--add`/`--list` never rewrite the desktop app's config file.
     */
    public static AppConfig loadReadOnly(Path file) throws IOException {
        if (!Files.exists(file)) {
            throw new IOException("JDM configuration not found at " + file + " (start JDM once first)");
        }
        AppConfig config;
        try {
            config = Json.mapper().readValue(file.toFile(), AppConfig.class);
        } catch (JsonProcessingException e) {
            throw new IOException("JDM configuration is not valid JSON: " + file, e);
        }
        if (config == null) {
            throw new IOException("JDM configuration is empty: " + file);
        }
        config.normalize();
        return config;
    }

    /** Creates a default in-memory config without touching disk. */
    public static AppConfig defaults() {
        AppConfig config = new AppConfig();
        config.normalize();
        return config;
    }

    public AppConfig copy() {
        AppConfig c = new AppConfig();
        c.downloadDirectory = downloadDirectory;
        c.connectionsPerDownload = connectionsPerDownload;
        c.maxConcurrentDownloads = maxConcurrentDownloads;
        c.speedLimitKbps = speedLimitKbps;
        c.apiPort = apiPort;
        c.apiToken = apiToken;
        c.apiEnabled = apiEnabled;
        c.autoResume = autoResume;
        c.clipboardMonitor = clipboardMonitor;
        c.minimizeToTray = minimizeToTray;
        c.notifications = notifications;
        c.theme = theme;
        c.maxRetries = maxRetries;
        c.minSegmentSizeBytes = minSegmentSizeBytes;
        c.retryBaseDelayMillis = retryBaseDelayMillis;
        c.checkpointIntervalMillis = checkpointIntervalMillis;
        return c;
    }

    /** Clamps values and generates a token if missing. Never leaves the config unusable. */
    public void normalize() {
        if (downloadDirectory == null || downloadDirectory.isBlank()) {
            downloadDirectory = AppPaths.defaultDownloadDir().toString();
        } else {
            downloadDirectory = downloadDirectory.trim();
        }
        connectionsPerDownload = clamp(connectionsPerDownload, 1, 16);
        maxConcurrentDownloads = clamp(maxConcurrentDownloads, 1, 10);
        speedLimitKbps = Math.max(0, speedLimitKbps);
        if (apiPort < 1 || apiPort > 65535) {
            apiPort = 7380;
        }
        if (apiToken == null || apiToken.isBlank()) {
            apiToken = generateToken();
        } else {
            apiToken = apiToken.trim();
            if (!apiToken.matches("[A-Za-z0-9_-]{16,128}")) {
                apiToken = generateToken();
            }
        }
        theme = theme == null ? "light" : theme.trim().toLowerCase(Locale.ROOT);
        if (!theme.equals("light") && !theme.equals("dark")) {
            theme = "light";
        }
        maxRetries = clamp(maxRetries, 0, 10);
        minSegmentSizeBytes = Math.max(1024, minSegmentSizeBytes);
        retryBaseDelayMillis = Math.max(10, retryBaseDelayMillis);
        checkpointIntervalMillis = Math.max(250, checkpointIntervalMillis);
    }

    public long speedLimitBytesPerSecond() {
        return speedLimitKbps <= 0 ? 0 : speedLimitKbps * 1024L;
    }

    public String pairingCode() {
        return PairingCode.encode(apiPort, apiToken);
    }

    public String pairingCode(int port) {
        return PairingCode.encode(port, apiToken);
    }

    public static String generateToken() {
        byte[] bytes = new byte[TOKEN_BYTES];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /**
     * Saves atomically with owner-only permissions where the filesystem supports POSIX modes,
     * because the file contains the API token. The temporary file is unique per save and is
     * created with {@code rw-------} from the start, so no readable window or shared temp name
     * exists even if the process crashes mid-save.
     */
    public void save(Path file) throws IOException {
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        String json = Json.pretty(this) + System.lineSeparator();
        Path temp = file.resolveSibling(file.getFileName() + ".tmp-" + java.util.UUID.randomUUID());
        try {
            dev.jdm.util.FilePermissions.createOwnerOnlyFile(temp);
            Files.writeString(temp, json, StandardCharsets.UTF_8);
            dev.jdm.util.FilePermissions.ownerOnlyFile(temp);
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            dev.jdm.util.FilePermissions.ownerOnlyFile(file);
        } catch (IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignored) {
                // Keep the original failure.
            }
            throw e;
        }
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
