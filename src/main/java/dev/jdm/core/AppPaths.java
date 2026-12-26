package dev.jdm.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/** Filesystem layout for JDM's configuration, database and temporary part files. */
public final class AppPaths {
    private final Path home;

    public AppPaths(Path home) {
        if (home == null) {
            throw new IllegalArgumentException("home must not be null");
        }
        this.home = home.toAbsolutePath().normalize();
    }

    /** Uses the {@code jdm.home} system property when set (useful for tests/portable setups). */
    public static AppPaths defaultPaths() {
        String override = System.getProperty("jdm.home");
        if (override != null && !override.isBlank()) {
            return new AppPaths(Paths.get(override));
        }
        return new AppPaths(Paths.get(System.getProperty("user.home"), ".jdm"));
    }

    public Path home() {
        return home;
    }

    public Path configFile() {
        return home.resolve("config.json");
    }

    public Path dbFile() {
        return home.resolve("jdm.db");
    }

    public Path partsDir() {
        return home.resolve("parts");
    }

    public Path partsDir(String downloadId) {
        return partsDir().resolve(downloadId.replaceAll("[^A-Za-z0-9_-]", "_"));
    }

    /** Default save folder: ~/Downloads. Created lazily by the engine/UI when writing files. */
    public static Path defaultDownloadDir() {
        return Paths.get(System.getProperty("user.home"), "Downloads");
    }

    public void ensureDirectories() throws IOException {
        Files.createDirectories(home);
        dev.jdm.util.FilePermissions.ownerOnlyDirectory(home);
        Files.createDirectories(partsDir());
        dev.jdm.util.FilePermissions.ownerOnlyDirectory(partsDir());
    }
}
