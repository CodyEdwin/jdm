package dev.jdm.repo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.jdm.core.DownloadSnapshot;
import dev.jdm.core.DownloadStatus;
import dev.jdm.core.SegmentSnapshot;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DownloadRepositoryTest {

    private static DownloadSnapshot snapshot(String id, long createdAt, DownloadStatus status) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Cookie", "session=abc");
        headers.put("Referer", "https://example.com/page");
        return new DownloadSnapshot(id, "https://example.com/" + id + ".bin", id + ".bin", null,
                "/tmp/downloads", "/tmp/downloads/" + id + ".bin", 1000, 250, status, null, createdAt, 0,
                "\"etag-1\"", "Wed, 21 Oct 2015 07:28:00 GMT", true, headers, null, null, 4, 0,
                List.of(new SegmentSnapshot(0, 0, 499, 250), new SegmentSnapshot(1, 500, 999, 0)));
    }

    @Test
    void savesAndRestoresAllFieldsIncludingSegmentsAndHeaders(@TempDir Path dir) throws Exception {
        Path db = dir.resolve("data/jdm.db");
        try (DownloadRepository repo = new DownloadRepository(db)) {
            DownloadSnapshot original = snapshot("a1", 1000, DownloadStatus.PAUSED);
            repo.save(original);
            assertEquals(1, repo.count());
            DownloadSnapshot loaded = repo.findById("a1").orElseThrow();
            assertEquals(original, loaded);
            assertEquals("session=abc", loaded.headers().get("Cookie"));
            assertEquals(2, loaded.segments().size());
        }
        // Reopen to prove durability.
        try (DownloadRepository repo = new DownloadRepository(db)) {
            assertEquals(1, repo.findAll().size());
            assertEquals(1000, repo.findById("a1").orElseThrow().createdAt());
        }
    }

    @Test
    void upsertsProgressAndReplacesSegments(@TempDir Path dir) throws Exception {
        try (DownloadRepository repo = new DownloadRepository(dir.resolve("jdm.db"))) {
            repo.save(snapshot("a1", 1000, DownloadStatus.QUEUED));
            DownloadSnapshot updated = new DownloadSnapshot("a1", "https://example.com/a1.bin", "a1.bin", null,
                    "/tmp/downloads", "/tmp/downloads/a1.bin", 1000, 750, DownloadStatus.DOWNLOADING, null, 1000, 0,
                    "\"etag-1\"", null, true, Map.of("Cookie", "session=abc"), null, null, 3, 1234,
                    List.of(new SegmentSnapshot(0, 0, 499, 500), new SegmentSnapshot(1, 500, 999, 250)));
            repo.save(updated);
            assertEquals(1, repo.count());
            assertEquals(updated, repo.findById("a1").orElseThrow());

            // Segments can shrink to none (e.g. after completion cleanup).
            DownloadSnapshot completed = new DownloadSnapshot("a1", updated.url(), "a1.bin", null, "/tmp/downloads",
                    "/tmp/downloads/a1.bin", 1000, 1000, DownloadStatus.COMPLETED, null, 1000, 5000, "\"etag-1\"",
                    null, true, Map.of(), "a".repeat(64), null, 3, 0, List.of());
            repo.save(completed);
            assertEquals(List.of(), repo.findById("a1").orElseThrow().segments());
            assertEquals(DownloadStatus.COMPLETED, repo.findById("a1").orElseThrow().status());
        }
    }

    @Test
    void ordersByCreationAndDeletes(@TempDir Path dir) throws Exception {
        try (DownloadRepository repo = new DownloadRepository(dir.resolve("jdm.db"))) {
            repo.save(snapshot("b", 2000, DownloadStatus.PAUSED));
            repo.save(snapshot("a", 1000, DownloadStatus.PAUSED));
            repo.save(snapshot("c", 2000, DownloadStatus.PAUSED));
            assertEquals(List.of("a", "b", "c"), repo.findAll().stream().map(DownloadSnapshot::id).toList());
            repo.delete("b");
            assertEquals(List.of("a", "c"), repo.findAll().stream().map(DownloadSnapshot::id).toList());
            assertTrue(repo.findById("b").isEmpty());
            repo.delete("missing"); // idempotent
            assertEquals(2, repo.count());
        }
    }

    @Test
    void databaseAndSidecarFilesAreOwnerOnlyWhenPosixIsSupported(@TempDir Path dir) throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
        Path db = dir.resolve("jdm.db");
        try (DownloadRepository repo = new DownloadRepository(db)) {
            repo.save(snapshot("secure", 1000, DownloadStatus.PAUSED));
            for (String name : List.of("jdm.db", "jdm.db-wal", "jdm.db-shm")) {
                Path file = dir.resolve(name);
                if (!java.nio.file.Files.exists(file)) {
                    continue;
                }
                var perms = java.nio.file.Files.getPosixFilePermissions(file);
                for (var permission : perms) {
                    assertTrue(permission.name().startsWith("OWNER_"),
                            name + " must not be accessible to group/others: " + perms);
                }
            }
        }
    }

    @Test
    void rejectsCorruptRowsInsteadOfSilentlyGuessing(@TempDir Path dir) throws Exception {
        Path db = dir.resolve("jdm.db");
        try (DownloadRepository repo = new DownloadRepository(db)) {
            repo.save(snapshot("good", 1000, DownloadStatus.PAUSED));
        }
        try (java.sql.Connection c = java.sql.DriverManager.getConnection("jdbc:sqlite:" + db);
             java.sql.Statement st = c.createStatement()) {
            st.executeUpdate("UPDATE downloads SET status = 'BOGUS' WHERE id = 'good'");
        }
        try (DownloadRepository repo = new DownloadRepository(db)) {
            assertThrows(java.sql.SQLException.class, repo::findAll);
            assertThrows(java.sql.SQLException.class, () -> repo.findById("good"));
            assertFalse(repo.findById("missing").isPresent());
        }
    }
}
