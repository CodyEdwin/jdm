package dev.jdm.util;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;

/**
 * Best-effort owner-only permissions for files that may contain secrets (API token, cookies) or
 * private download data. On filesystems without POSIX permissions these calls are no-ops.
 */
public final class FilePermissions {
    private static final Set<PosixFilePermission> FILE_PERMISSIONS = PosixFilePermissions.fromString("rw-------");
    private static final Set<PosixFilePermission> DIRECTORY_PERMISSIONS = PosixFilePermissions.fromString("rwx------");

    private FilePermissions() {}

    public static void ownerOnlyFile(Path path) {
        try {
            Files.setPosixFilePermissions(path, FILE_PERMISSIONS);
        } catch (IOException | UnsupportedOperationException ignored) {
            // Not a POSIX filesystem or the file vanished; nothing more to do here.
        }
    }

    public static void ownerOnlyDirectory(Path path) {
        try {
            Files.setPosixFilePermissions(path, DIRECTORY_PERMISSIONS);
        } catch (IOException | UnsupportedOperationException ignored) {
            // Not a POSIX filesystem; rely on the platform's default access controls.
        }
    }

    /**
     * Creates a new file with owner-only permissions from the moment it exists (no chmod window).
     * Falls back to a normal create on filesystems without POSIX file attributes.
     */
    public static void createOwnerOnlyFile(Path path) throws IOException {
        try {
            Files.createFile(path, PosixFilePermissions.asFileAttribute(FILE_PERMISSIONS));
        } catch (UnsupportedOperationException e) {
            Files.createFile(path);
        }
    }
}
