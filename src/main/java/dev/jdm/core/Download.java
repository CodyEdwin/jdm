package dev.jdm.core;

import dev.jdm.util.FileNames;
import dev.jdm.util.Hashing;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Mutable, thread-safe download record owned by the engine. All public accessors are synchronized
 * so snapshots and state transitions are consistent across engine, UI and API threads.
 */
public final class Download {
    private final String id;
    private final String url;
    private final long createdAt;
    private final String fileNameHint;
    private final Map<String, String> headers;
    private final String expectedSha256;

    private String fileName;
    private String directory;
    private String filePath;
    private long size = -1;
    private long downloaded = 0;
    private DownloadStatus status = DownloadStatus.QUEUED;
    private String error;
    private long completedAt = 0;
    private String etag;
    private String lastModified;
    private boolean supportsRanges;
    private String checksumSha256;
    private int connectionCount;
    private long speedBps;
    private final List<Segment> segments = new ArrayList<>();

    public Download(String id, String url, String directory, String fileNameHint, Map<String, String> headers,
                    String expectedSha256, long createdAt) {
        this.id = requireText(id, "id");
        this.url = requireText(url, "url");
        this.directory = requireText(directory, "directory");
        this.fileNameHint = blankToNull(fileNameHint);
        this.headers = Collections.unmodifiableMap(new LinkedHashMap<>(headers == null ? Map.of() : headers));
        this.expectedSha256 = Hashing.normalizeOptional(expectedSha256);
        this.createdAt = createdAt;
        this.fileName = this.fileNameHint != null
                ? FileNames.sanitize(this.fileNameHint, "download")
                : FileNames.fromUrl(url);
    }

    private static String requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    public static Download restore(DownloadSnapshot s) {
        Download d = new Download(s.id(), s.url(), s.directory(), s.fileNameHint(), s.headers(), s.expectedSha256(),
                s.createdAt());
        synchronized (d) {
            d.fileName = s.fileName() == null || s.fileName().isBlank()
                    ? FileNames.fromUrl(s.url()) : FileNames.sanitize(s.fileName(), "download");
            d.filePath = s.filePath();
            d.size = s.size();
            d.downloaded = s.downloaded();
            d.status = s.status() == null ? DownloadStatus.QUEUED : s.status();
            d.error = s.error();
            d.completedAt = s.completedAt();
            d.etag = s.etag();
            d.lastModified = s.lastModified();
            d.supportsRanges = s.supportsRanges();
            d.checksumSha256 = s.checksumSha256();
            d.connectionCount = s.connectionCount();
            d.speedBps = s.speedBps();
            d.segments.clear();
            if (s.segments() != null) {
                for (SegmentSnapshot seg : s.segments()) {
                    d.segments.add(new Segment(seg.index(), seg.start(), seg.end(), seg.downloaded()));
                }
            }
        }
        return d;
    }

    public String getId() {
        return id;
    }

    public String getUrl() {
        return url;
    }

    public long getCreatedAt() {
        return createdAt;
    }

    public String getFileNameHint() {
        return fileNameHint;
    }

    public Map<String, String> getHeaders() {
        return headers;
    }

    public String getExpectedSha256() {
        return expectedSha256;
    }

    public synchronized String getFileName() {
        return fileName;
    }

    public synchronized String getDirectory() {
        return directory;
    }

    public synchronized String getFilePath() {
        return filePath;
    }

    public synchronized long getSize() {
        return size;
    }

    public synchronized long getDownloaded() {
        return downloaded;
    }

    public synchronized DownloadStatus getStatus() {
        return status;
    }

    public synchronized String getError() {
        return error;
    }

    public synchronized long getCompletedAt() {
        return completedAt;
    }

    public synchronized String getEtag() {
        return etag;
    }

    public synchronized String getLastModified() {
        return lastModified;
    }

    public synchronized boolean isSupportsRanges() {
        return supportsRanges;
    }

    public synchronized String getChecksumSha256() {
        return checksumSha256;
    }

    public synchronized int getConnectionCount() {
        return connectionCount;
    }

    public synchronized long getSpeedBps() {
        return speedBps;
    }

    /** Returns a defensive copy of the segment list. */
    public synchronized List<Segment> getSegments() {
        List<Segment> copy = new ArrayList<>(segments.size());
        for (Segment segment : segments) {
            copy.add(segment.copy());
        }
        return copy;
    }

    /** Applies probed metadata. Caller must hold the engine's slot for this download. */
    public synchronized void applyProbe(long probedSize, boolean ranges, String probedEtag, String probedLastModified,
                                        String probedFileName) {
        this.size = probedSize;
        this.supportsRanges = ranges;
        this.etag = blankToNull(probedEtag);
        this.lastModified = blankToNull(probedLastModified);
        if (this.fileNameHint == null) {
            this.fileName = FileNames.sanitize(probedFileName, FileNames.fromUrl(url));
        } else {
            this.fileName = FileNames.sanitize(this.fileNameHint, "download");
        }
    }

    public synchronized void setFilePath(String filePath) {
        this.filePath = filePath;
    }

    public synchronized void setFileName(String fileName) {
        this.fileName = FileNames.sanitize(fileName, "download");
    }

    public synchronized void updateValidators(String etag, String lastModified) {
        this.etag = blankToNull(etag);
        this.lastModified = blankToNull(lastModified);
    }

    public synchronized void setDirectory(String directory) {
        this.directory = requireText(directory, "directory");
    }

    public synchronized void replaceSegments(List<Segment> newSegments) {
        segments.clear();
        if (newSegments != null) {
            for (Segment segment : newSegments) {
                segments.add(segment.copy());
            }
        }
        if (segments.isEmpty()) {
            downloaded = 0;
        }
    }

    /** Records bytes written for a segment and recomputes the aggregate progress. */
    public synchronized void updateSegmentProgress(int index, long segmentDownloaded) {
        for (Segment segment : segments) {
            if (segment.getIndex() == index) {
                long length = segment.getLength();
                long clamped = Math.max(0, length >= 0 ? Math.min(length, segmentDownloaded) : segmentDownloaded);
                segment.setDownloaded(clamped);
                break;
            }
        }
        long sum = 0;
        for (Segment segment : segments) {
            sum += segment.getDownloaded();
        }
        downloaded = sum;
    }

    public synchronized void setConnectionCount(int connectionCount) {
        this.connectionCount = Math.max(0, connectionCount);
    }

    public synchronized void setDownloaded(long downloaded) {
        this.downloaded = Math.max(0, downloaded);
    }

    public synchronized void setSpeedBps(long speedBps) {
        this.speedBps = Math.max(0, speedBps);
    }

    public synchronized void markQueued() {
        this.status = DownloadStatus.QUEUED;
        this.error = null;
        this.completedAt = 0;
        this.speedBps = 0;
    }

    public synchronized void markDownloading() {
        this.status = DownloadStatus.DOWNLOADING;
        this.error = null;
        this.completedAt = 0;
        this.speedBps = 0;
    }

    public synchronized void markPaused() {
        this.status = DownloadStatus.PAUSED;
        this.speedBps = 0;
    }

    public synchronized void markFailed(String message) {
        this.status = DownloadStatus.FAILED;
        this.error = message == null || message.isBlank() ? "Download failed" : message;
        this.speedBps = 0;
    }

    public synchronized void markCompleted(String finalPath, long finalSize, String sha256) {
        this.filePath = finalPath;
        this.size = finalSize;
        this.downloaded = finalSize;
        this.checksumSha256 = sha256;
        this.status = DownloadStatus.COMPLETED;
        this.error = null;
        this.speedBps = 0;
        this.completedAt = System.currentTimeMillis();
        segments.clear();
    }

    /** Clears all downloaded data and probed metadata so the next task starts from scratch. */
    public synchronized void resetForRestart() {
        segments.clear();
        downloaded = 0;
        size = -1;
        etag = null;
        lastModified = null;
        supportsRanges = false;
        connectionCount = 0;
        checksumSha256 = null;
        filePath = null;
        error = null;
        speedBps = 0;
        completedAt = 0;
        fileName = fileNameHint != null ? FileNames.sanitize(fileNameHint, "download") : FileNames.fromUrl(url);
    }

    /** Clears progress for an explicit user retry, keeping the chosen directory and source URL. */
    public synchronized void resetForRetry() {
        resetForRestart();
        status = DownloadStatus.QUEUED;
    }

    public synchronized DownloadSnapshot snapshot() {
        List<SegmentSnapshot> segs = new ArrayList<>(segments.size());
        for (Segment segment : segments) {
            segs.add(SegmentSnapshot.from(segment));
        }
        return new DownloadSnapshot(
                id, url, fileName, fileNameHint, directory, filePath, size, downloaded, status, error, createdAt,
                completedAt, etag, lastModified, supportsRanges, headers, checksumSha256, expectedSha256,
                connectionCount, speedBps, List.copyOf(segs));
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Download other && id.equals(other.id);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id);
    }

    @Override
    public String toString() {
        return "Download[" + id + ", " + fileName + ", " + status + "]";
    }
}
