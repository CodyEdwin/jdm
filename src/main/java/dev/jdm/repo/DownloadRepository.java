package dev.jdm.repo;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import dev.jdm.core.DownloadSnapshot;
import dev.jdm.core.DownloadStatus;
import dev.jdm.core.SegmentSnapshot;
import dev.jdm.util.Json;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * SQLite-backed persistence for downloads and their segment checkpoints. All public methods are
 * synchronized because the engine, UI and API share one repository instance.
 */
public final class DownloadRepository implements AutoCloseable {
    private static final TypeReference<LinkedHashMap<String, String>> HEADERS_TYPE = new TypeReference<>() {};

    private static final String DOWNLOAD_COLUMNS = """
            id, url, file_name, file_name_hint, directory, file_path, size, downloaded, status, error,
            created_at, completed_at, etag, last_modified, supports_ranges, headers_json, checksum_sha256,
            expected_sha256, connection_count, speed_bps
            """;

    private final Connection connection;

    public DownloadRepository(Path dbFile) throws SQLException, IOException {
        Path parent = dbFile.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        this.connection = DriverManager.getConnection("jdbc:sqlite:" + dbFile.toAbsolutePath());
        try (Statement st = connection.createStatement()) {
            st.execute("PRAGMA journal_mode=WAL");
            st.execute("PRAGMA synchronous=NORMAL");
            st.execute("PRAGMA foreign_keys=ON");
            st.execute("PRAGMA busy_timeout=5000");
        }
        createSchema();
        restrictDatabaseFiles(dbFile);
    }

    /** Best-effort owner-only permissions for the database and SQLite's WAL/SHM sidecar files. */
    public static void restrictDatabaseFiles(Path dbFile) {
        dev.jdm.util.FilePermissions.ownerOnlyFile(dbFile);
        dev.jdm.util.FilePermissions.ownerOnlyFile(dbFile.resolveSibling(dbFile.getFileName() + "-wal"));
        dev.jdm.util.FilePermissions.ownerOnlyFile(dbFile.resolveSibling(dbFile.getFileName() + "-shm"));
        dev.jdm.util.FilePermissions.ownerOnlyFile(dbFile.resolveSibling(dbFile.getFileName() + "-journal"));
    }

    private void createSchema() throws SQLException {
        try (Statement st = connection.createStatement()) {
            st.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS downloads (
                        id TEXT PRIMARY KEY,
                        url TEXT NOT NULL,
                        file_name TEXT,
                        file_name_hint TEXT,
                        directory TEXT NOT NULL,
                        file_path TEXT,
                        size INTEGER NOT NULL DEFAULT -1,
                        downloaded INTEGER NOT NULL DEFAULT 0,
                        status TEXT NOT NULL,
                        error TEXT,
                        created_at INTEGER NOT NULL,
                        completed_at INTEGER NOT NULL DEFAULT 0,
                        etag TEXT,
                        last_modified TEXT,
                        supports_ranges INTEGER NOT NULL DEFAULT 0,
                        headers_json TEXT,
                        checksum_sha256 TEXT,
                        expected_sha256 TEXT,
                        connection_count INTEGER NOT NULL DEFAULT 0,
                        speed_bps INTEGER NOT NULL DEFAULT 0
                    )
                    """);
            st.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS segments (
                        download_id TEXT NOT NULL,
                        idx INTEGER NOT NULL,
                        start_offset INTEGER NOT NULL,
                        end_offset INTEGER NOT NULL,
                        downloaded INTEGER NOT NULL,
                        PRIMARY KEY (download_id, idx),
                        FOREIGN KEY (download_id) REFERENCES downloads(id) ON DELETE CASCADE
                    )
                    """);
        }
    }

    /** Inserts or updates a download and replaces its segment checkpoint rows atomically. */
    public synchronized void save(DownloadSnapshot d) throws SQLException {
        String headersJson;
        try {
            headersJson = Json.mapper().writeValueAsString(d.headers() == null ? Map.of() : d.headers());
        } catch (JsonProcessingException e) {
            throw new SQLException("Could not serialise request headers", e);
        }
        boolean previousAutoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        try {
            try (PreparedStatement ps = connection.prepareStatement("""
                    INSERT INTO downloads (
                        id, url, file_name, file_name_hint, directory, file_path, size, downloaded, status, error,
                        created_at, completed_at, etag, last_modified, supports_ranges, headers_json, checksum_sha256,
                        expected_sha256, connection_count, speed_bps
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(id) DO UPDATE SET
                        url = excluded.url,
                        file_name = excluded.file_name,
                        file_name_hint = excluded.file_name_hint,
                        directory = excluded.directory,
                        file_path = excluded.file_path,
                        size = excluded.size,
                        downloaded = excluded.downloaded,
                        status = excluded.status,
                        error = excluded.error,
                        created_at = excluded.created_at,
                        completed_at = excluded.completed_at,
                        etag = excluded.etag,
                        last_modified = excluded.last_modified,
                        supports_ranges = excluded.supports_ranges,
                        headers_json = excluded.headers_json,
                        checksum_sha256 = excluded.checksum_sha256,
                        expected_sha256 = excluded.expected_sha256,
                        connection_count = excluded.connection_count,
                        speed_bps = excluded.speed_bps
                    """)) {
                ps.setString(1, d.id());
                ps.setString(2, d.url());
                ps.setString(3, d.fileName());
                ps.setString(4, d.fileNameHint());
                ps.setString(5, d.directory());
                ps.setString(6, d.filePath());
                ps.setLong(7, d.size());
                ps.setLong(8, d.downloaded());
                ps.setString(9, d.status().name());
                ps.setString(10, d.error());
                ps.setLong(11, d.createdAt());
                ps.setLong(12, d.completedAt());
                ps.setString(13, d.etag());
                ps.setString(14, d.lastModified());
                ps.setInt(15, d.supportsRanges() ? 1 : 0);
                ps.setString(16, headersJson);
                ps.setString(17, d.checksumSha256());
                ps.setString(18, d.expectedSha256());
                ps.setInt(19, d.connectionCount());
                ps.setLong(20, d.speedBps());
                ps.executeUpdate();
            }
            try (PreparedStatement del = connection.prepareStatement("DELETE FROM segments WHERE download_id = ?")) {
                del.setString(1, d.id());
                del.executeUpdate();
            }
            if (d.segments() != null && !d.segments().isEmpty()) {
                try (PreparedStatement ins = connection.prepareStatement(
                        "INSERT INTO segments (download_id, idx, start_offset, end_offset, downloaded) VALUES (?, ?, ?, ?, ?)")) {
                    for (SegmentSnapshot s : d.segments()) {
                        ins.setString(1, d.id());
                        ins.setInt(2, s.index());
                        ins.setLong(3, s.start());
                        ins.setLong(4, s.end());
                        ins.setLong(5, s.downloaded());
                        ins.addBatch();
                    }
                    ins.executeBatch();
                }
            }
            connection.commit();
        } catch (SQLException e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(previousAutoCommit);
        }
    }

    public synchronized List<DownloadSnapshot> findAll() throws SQLException {
        List<DownloadSnapshot> result = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT " + DOWNLOAD_COLUMNS + " FROM downloads ORDER BY created_at ASC, rowid ASC");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                result.add(readDownload(rs));
            }
        }
        return result;
    }

    public synchronized Optional<DownloadSnapshot> findById(String id) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT " + DOWNLOAD_COLUMNS + " FROM downloads WHERE id = ?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(readDownload(rs));
            }
        }
    }

    public synchronized void delete(String id) throws SQLException {
        boolean previousAutoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        try {
            try (PreparedStatement ps = connection.prepareStatement("DELETE FROM segments WHERE download_id = ?")) {
                ps.setString(1, id);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = connection.prepareStatement("DELETE FROM downloads WHERE id = ?")) {
                ps.setString(1, id);
                ps.executeUpdate();
            }
            connection.commit();
        } catch (SQLException e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(previousAutoCommit);
        }
    }

    public synchronized int count() throws SQLException {
        try (Statement st = connection.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM downloads")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private DownloadSnapshot readDownload(ResultSet rs) throws SQLException {
        String id = rs.getString("id");
        Map<String, String> headers = new LinkedHashMap<>();
        String headersJson = rs.getString("headers_json");
        if (headersJson != null && !headersJson.isBlank()) {
            try {
                Map<String, String> parsed = Json.mapper().readValue(headersJson, HEADERS_TYPE);
                if (parsed != null) {
                    headers.putAll(parsed);
                }
            } catch (JsonProcessingException e) {
                throw new SQLException("Corrupt headers JSON for download " + id, e);
            }
        }
        List<SegmentSnapshot> segments = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT idx, start_offset, end_offset, downloaded FROM segments WHERE download_id = ? ORDER BY idx ASC")) {
            ps.setString(1, id);
            try (ResultSet segRs = ps.executeQuery()) {
                while (segRs.next()) {
                    segments.add(new SegmentSnapshot(
                            segRs.getInt("idx"), segRs.getLong("start_offset"),
                            segRs.getLong("end_offset"), segRs.getLong("downloaded")));
                }
            }
        }
        DownloadStatus status;
        try {
            status = DownloadStatus.valueOf(rs.getString("status"));
        } catch (RuntimeException e) {
            throw new SQLException("Unknown download status for " + id, e);
        }
        return new DownloadSnapshot(
                id,
                rs.getString("url"),
                rs.getString("file_name"),
                rs.getString("file_name_hint"),
                rs.getString("directory"),
                rs.getString("file_path"),
                rs.getLong("size"),
                rs.getLong("downloaded"),
                status,
                rs.getString("error"),
                rs.getLong("created_at"),
                rs.getLong("completed_at"),
                rs.getString("etag"),
                rs.getString("last_modified"),
                rs.getInt("supports_ranges") != 0,
                Map.copyOf(headers),
                rs.getString("checksum_sha256"),
                rs.getString("expected_sha256"),
                rs.getInt("connection_count"),
                rs.getLong("speed_bps"),
                List.copyOf(segments));
    }

    @Override
    public synchronized void close() throws SQLException {
        if (!connection.isClosed()) {
            connection.close();
        }
    }
}
