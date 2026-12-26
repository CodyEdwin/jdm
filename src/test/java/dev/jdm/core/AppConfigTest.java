package dev.jdm.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.jdm.util.PairingCode;
import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AppConfigTest {

    @Test
    void createsPersistedConfigWithRandomToken(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("nested/config.json");
        AppConfig config = AppConfig.loadOrCreate(file);
        assertTrue(Files.exists(file));
        assertTrue(config.apiToken.length() >= 16);
        assertEquals("light", config.theme);
        assertEquals(7380, config.apiPort);

        AppConfig reloaded = AppConfig.loadOrCreate(file);
        assertEquals(config.apiToken, reloaded.apiToken);
        assertNotEquals(config.apiToken, AppConfig.generateToken());
        assertEquals(2, Files.getPosixFilePermissions(file).size(), "config should be owner-only (rw-------)");
        assertTrue(Files.getPosixFilePermissions(file).contains(java.nio.file.attribute.PosixFilePermission.OWNER_READ));
        assertTrue(Files.getPosixFilePermissions(file).contains(java.nio.file.attribute.PosixFilePermission.OWNER_WRITE));
    }

    @Test
    void normalizesOutOfRangeValues() {
        AppConfig config = new AppConfig();
        config.connectionsPerDownload = 99;
        config.maxConcurrentDownloads = 0;
        config.speedLimitKbps = -5;
        config.apiPort = 70000;
        config.apiToken = "bad token!";
        config.theme = "neon";
        config.maxRetries = 50;
        config.minSegmentSizeBytes = 1;
        config.retryBaseDelayMillis = 1;
        config.checkpointIntervalMillis = 1;
        config.downloadDirectory = "  ";
        config.normalize();
        assertEquals(16, config.connectionsPerDownload);
        assertEquals(1, config.maxConcurrentDownloads);
        assertEquals(0, config.speedLimitKbps);
        assertEquals(7380, config.apiPort);
        assertTrue(config.apiToken.matches("[A-Za-z0-9_-]{16,128}"));
        assertEquals("light", config.theme);
        assertEquals(10, config.maxRetries);
        assertEquals(1024, config.minSegmentSizeBytes);
        assertEquals(10, config.retryBaseDelayMillis);
        assertEquals(250, config.checkpointIntervalMillis, "checkpoints have an effective 250 ms minimum");
        assertEquals(AppPaths.defaultDownloadDir().toString(), config.downloadDirectory);
    }

    @Test
    void backsUpCorruptConfigAndCreatesFreshOne(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("config.json");
        Files.writeString(file, "{ this is not json");
        AppConfig config = AppConfig.loadOrCreate(file);
        assertTrue(config.apiToken.length() >= 16);
        try (var stream = Files.list(dir)) {
            assertTrue(stream.anyMatch(p -> p.getFileName().toString().startsWith("config.json.corrupt-")));
        }
    }

    @Test
    void savesUseUniqueOwnerOnlyTempFilesAndCleanThemUp(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("config.json");
        AppConfig config = AppConfig.loadOrCreate(file);
        for (int i = 1; i <= 5; i++) {
            config.speedLimitKbps = i * 64L;
            config.save(file);
        }
        assertEquals(320L, AppConfig.loadReadOnly(file).speedLimitKbps);
        try (var stream = Files.list(dir)) {
            assertFalse(stream.anyMatch(p -> p.getFileName().toString().contains(".tmp-")),
                    "no temporary config files should remain after saving");
        }
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            assertEquals(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                    Files.getPosixFilePermissions(file));
        }
    }

    @Test
    void loadReadOnlyNeverCreatesOrRewritesTheConfigFile(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("config.json");
        IOException missing = assertThrows(IOException.class, () -> AppConfig.loadReadOnly(file));
        assertTrue(missing.getMessage().contains("not found"));
        assertFalse(Files.exists(file), "a read-only load must not create a config file");

        AppConfig original = AppConfig.loadOrCreate(file);
        original.speedLimitKbps = 17;
        original.save(file);
        String before = Files.readString(file);
        long modifiedBefore = Files.getLastModifiedTime(file).toMillis();

        AppConfig loaded = AppConfig.loadReadOnly(file);
        assertEquals(original.apiToken, loaded.apiToken);
        assertEquals(17, loaded.speedLimitKbps);
        assertEquals(before, Files.readString(file), "read-only load must leave the file untouched");
        assertEquals(modifiedBefore, Files.getLastModifiedTime(file).toMillis());

        Files.writeString(file, "{ broken json");
        assertThrows(IOException.class, () -> AppConfig.loadReadOnly(file));
        assertEquals("{ broken json", Files.readString(file), "corrupt config must not be rewritten by a read-only load");
    }

    @Test
    void directoriesAreCreatedOwnerOnlyWhenPosixIsSupported(@TempDir Path dir) throws Exception {
        Assumptions.assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
        AppPaths paths = new AppPaths(dir.resolve("home"));
        paths.ensureDirectories();
        Set<PosixFilePermission> expected = Set.of(PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE);
        assertEquals(expected, Files.getPosixFilePermissions(paths.home()));
        assertEquals(expected, Files.getPosixFilePermissions(paths.partsDir()));
    }

    @Test
    void exposesSpeedLimitBytesAndPairingCode(@TempDir Path dir) throws Exception {
        AppConfig config = AppConfig.loadOrCreate(dir.resolve("config.json"));
        config.speedLimitKbps = 128;
        assertEquals(128 * 1024, config.speedLimitBytesPerSecond());
        config.speedLimitKbps = 0;
        assertEquals(0, config.speedLimitBytesPerSecond());
        PairingCode.PairingInfo info = PairingCode.decode(config.pairingCode());
        assertEquals(config.apiPort, info.port());
        assertEquals(config.apiToken, info.token());
        assertFalse(config.apiToken.isBlank());
    }
}
