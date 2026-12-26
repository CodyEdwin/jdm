package dev.jdm.engine;

import dev.jdm.core.AppConfig;
import dev.jdm.core.Download;
import dev.jdm.core.Segment;
import dev.jdm.core.SpeedLimiter;
import dev.jdm.util.FileUtils;
import dev.jdm.util.Hashing;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.URI;
import java.net.http.HttpResponse;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Executes one queued download: probe/plan, parallel range workers, checkpointing, merge,
 * verification and atomic finalisation. One instance is created per run and never reused.
 */
final class DownloadTask {
    private static final System.Logger LOG = System.getLogger(DownloadTask.class.getName());
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
    private static final int BUFFER_SIZE = 64 * 1024;
    private static final int MAX_RESTARTS = 3;
    private static final long SPEED_SAMPLE_NANOS = 250_000_000L;
    /** Serialises final filename selection + no-clobber publication across all tasks in this JVM. */
    private static final Object PUBLICATION_LOCK = new Object();

    private final DownloadManager manager;
    private final Download download;
    private final Set<Thread> allThreads = ConcurrentHashMap.newKeySet();
    private final Set<Thread> workerThreads = ConcurrentHashMap.newKeySet();
    private final AtomicReference<Throwable> errors = new AtomicReference<>();

    private volatile boolean pauseRequested;
    private volatile boolean cancelRequested;
    private volatile boolean abortRequested;

    DownloadTask(DownloadManager manager, Download download) {
        this.manager = manager;
        this.download = download;
    }

    // ------------------------------------------------------------------ control

    void requestPause() {
        if (!cancelRequested) {
            pauseRequested = true;
            interruptAll();
        }
    }

    void requestCancel() {
        cancelRequested = true;
        interruptAll();
    }

    boolean isPauseRequested() {
        return pauseRequested;
    }

    boolean isCancelRequested() {
        return cancelRequested;
    }

    private void interruptAll() {
        for (Thread thread : allThreads) {
            thread.interrupt();
        }
    }

    // ------------------------------------------------------------------ control exceptions

    private static final class PauseException extends Exception {
        PauseException() {
            super(null, null, false, false);
        }
    }

    private static final class CancelException extends Exception {
        CancelException() {
            super(null, null, false, false);
        }
    }

    private static final class AbortException extends Exception {
        AbortException() {
            super(null, null, false, false);
        }
    }

    private static final class RetryableSegmentException extends Exception {
        RetryableSegmentException(String message) {
            super(message);
        }
    }

    private static final class PermanentSegmentException extends Exception {
        PermanentSegmentException(String message) {
            super(message);
        }
    }

    private static final class RangeUnsupportedException extends Exception {
        RangeUnsupportedException() {
            super(null, null, false, false);
        }
    }

    private static final class EntityChangedException extends Exception {
        EntityChangedException() {
            super(null, null, false, false);
        }
    }

    private void checkControl() throws PauseException, CancelException, AbortException {
        if (cancelRequested) {
            throw new CancelException();
        }
        if (pauseRequested) {
            throw new PauseException();
        }
        if (abortRequested) {
            throw new AbortException();
        }
        if (Thread.currentThread().isInterrupted()) {
            throw new PauseException();
        }
    }

    // ------------------------------------------------------------------ main flow

    DownloadManager.Outcome run() {
        allThreads.add(Thread.currentThread());
        try {
            boolean forceSingleStream = false;
            int restarts = 0;
            while (true) {
                checkControl();
                AppConfig config = manager.currentConfig();
                try {
                    if (download.getSegments().isEmpty()) {
                        prepareFresh(config, forceSingleStream);
                    }
                    runWorkersAndWait(config);
                    checkControl();
                    return finalizeDownload();
                } catch (RangeUnsupportedException e) {
                    restarts++;
                    if (restarts > MAX_RESTARTS) {
                        throw new DownloadException("Server ignored byte-range requests repeatedly", false);
                    }
                    forceSingleStream = true;
                    abortRequested = false;
                    download.resetForRestart();
                } catch (EntityChangedException e) {
                    restarts++;
                    if (restarts > MAX_RESTARTS) {
                        throw new DownloadException("Remote file changed repeatedly while downloading", false);
                    }
                    forceSingleStream = false;
                    abortRequested = false;
                    download.resetForRestart();
                }
            }
        } catch (PauseException e) {
            return pauseOutcome();
        } catch (CancelException e) {
            return DownloadManager.Outcome.CANCELLED;
        } catch (AbortException e) {
            return failOutcome("Download was aborted unexpectedly");
        } catch (DownloadException e) {
            return failOutcome(e.getMessage());
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.ERROR, "Unexpected runtime error in download task " + download.getId(), e);
            return failOutcome("Unexpected error: " + describe(e));
        } finally {
            allThreads.remove(Thread.currentThread());
            Thread.interrupted();
        }
    }

    private DownloadManager.Outcome pauseOutcome() {
        download.setSpeedBps(0);
        download.markPaused();
        saveCheckpointQuietly();
        return DownloadManager.Outcome.PAUSED;
    }

    private DownloadManager.Outcome failOutcome(String message) {
        download.setSpeedBps(0);
        download.markFailed(message);
        saveCheckpointQuietly();
        return DownloadManager.Outcome.FAILED;
    }

    // ------------------------------------------------------------------ probing and planning

    private ProbeResult probeWithRetries(AppConfig config) throws DownloadException, PauseException, CancelException,
            AbortException {
        int attempt = 0;
        while (true) {
            checkControl();
            try {
                return manager.httpProbe().probe(download.getUrl(), download.getHeaders());
            } catch (DownloadException e) {
                if (!e.isRetryable() || attempt >= config.maxRetries) {
                    throw e;
                }
                attempt++;
                sleepBackoff(config, attempt);
            } catch (InterruptedException e) {
                checkControl();
                throw new PauseException();
            }
        }
    }

    private void prepareFresh(AppConfig config, boolean forceSingleStream) throws DownloadException, PauseException,
            CancelException, AbortException {
        ProbeResult probe = probeWithRetries(config);
        checkControl();
        download.applyProbe(probe.size(), probe.supportsRanges(), probe.etag(), probe.lastModified(), probe.fileName());
        List<Segment> segments = planSegments(probe, config, forceSingleStream);
        download.replaceSegments(segments);
        download.setConnectionCount(segments.size());

        Path directory = Paths.get(download.getDirectory());
        try {
            Files.createDirectories(directory);
        } catch (IOException e) {
            throw new DownloadException("Cannot create download directory " + directory + ": " + describe(e), false);
        }
        if (download.getFilePath() == null) {
            // Selection and assignment happen together under the manager lock, so two concurrent
            // probes cannot both walk away believing they own the same not-yet-created path.
            manager.reserveTargetPath(download, directory, download.getFileName());
        }
        saveCheckpointQuietly();
    }

    private static List<Segment> planSegments(ProbeResult probe, AppConfig config, boolean forceSingleStream) {
        if (probe.size() == 0) {
            return List.of();
        }
        boolean segmentable = probe.supportsRanges() && !forceSingleStream && config.connectionsPerDownload > 1
                && probe.size() >= config.minSegmentSizeBytes;
        if (!segmentable) {
            List<Segment> single = new ArrayList<>(1);
            single.add(new Segment(0, 0, probe.size() > 0 ? probe.size() - 1 : -1, 0));
            return single;
        }
        int count = (int) Math.min(config.connectionsPerDownload, Math.max(1, probe.size() / 65_536L));
        if (count <= 1) {
            List<Segment> single = new ArrayList<>(1);
            single.add(new Segment(0, 0, probe.size() - 1, 0));
            return single;
        }
        long base = probe.size() / count;
        long remainder = probe.size() % count;
        List<Segment> segments = new ArrayList<>(count);
        long start = 0;
        for (int i = 0; i < count; i++) {
            long length = base + (i < remainder ? 1 : 0);
            segments.add(new Segment(i, start, start + length - 1, 0));
            start += length;
        }
        return segments;
    }

    // ------------------------------------------------------------------ worker orchestration

    private void runWorkersAndWait(AppConfig config) throws PauseException, CancelException, AbortException,
            RangeUnsupportedException, EntityChangedException, DownloadException {
        abortRequested = false;
        errors.set(null);

        List<Segment> pending = new ArrayList<>();
        for (Segment segment : download.getSegments()) {
            if (segment.getEnd() >= 0 && segment.getDownloaded() >= segment.getLength()) {
                continue; // already complete from an earlier run
            }
            pending.add(segment);
        }
        if (pending.isEmpty()) {
            return;
        }

        List<Thread> attemptThreads = new ArrayList<>(pending.size());
        for (Segment segment : pending) {
            Thread thread = new Thread(() -> {
                try {
                    runWorker(segment, config);
                } catch (PauseException | CancelException | AbortException e) {
                    if (!pauseRequested && !cancelRequested && !abortRequested) {
                        errors.compareAndSet(null, e);
                    }
                } catch (Throwable t) {
                    errors.compareAndSet(null, t);
                }
            }, "jdm-seg-" + shortId() + "-" + segment.getIndex());
            thread.setDaemon(true);
            attemptThreads.add(thread);
            workerThreads.add(thread);
            allThreads.add(thread);
        }
        for (Thread thread : attemptThreads) {
            thread.start();
        }

        try {
            long lastSample = System.nanoTime();
            long lastDownloaded = download.getDownloaded();
            long lastCheckpoint = lastSample;
            long checkpointEveryNanos = TimeUnit.MILLISECONDS.toNanos(
                    Math.max(1L, manager.currentConfig().checkpointIntervalMillis));
            while (true) {
                Thread alive = null;
                for (Thread thread : attemptThreads) {
                    if (thread.isAlive()) {
                        alive = thread;
                        break;
                    }
                }
                if (alive == null) {
                    break;
                }
                try {
                    alive.join(200);
                } catch (InterruptedException e) {
                    // Pause/cancel interrupts this orchestrator too; the flags drive what happens next.
                    // Clear the interrupt status so waiting for workers does not busy-spin.
                    Thread.interrupted();
                }
                if (!pauseRequested && !cancelRequested && !abortRequested) {
                    Throwable error = errors.get();
                    if (error != null) {
                        abortRequested = true;
                        for (Thread thread : attemptThreads) {
                            thread.interrupt();
                        }
                    } else {
                        long now = System.nanoTime();
                        if (now - lastSample >= SPEED_SAMPLE_NANOS) {
                            long total = download.getDownloaded();
                            double seconds = (now - lastSample) / 1_000_000_000.0;
                            download.setSpeedBps(Math.max(0, Math.round((total - lastDownloaded) / seconds)));
                            lastSample = now;
                            lastDownloaded = total;
                            if (now - lastCheckpoint >= checkpointEveryNanos) {
                                saveCheckpointQuietly();
                                lastCheckpoint = now;
                            }
                        }
                    }
                }
            }
        } finally {
            for (Thread thread : attemptThreads) {
                allThreads.remove(thread);
                workerThreads.remove(thread);
            }
            Thread.interrupted();
        }

        if (cancelRequested) {
            throw new CancelException();
        }
        if (pauseRequested) {
            throw new PauseException();
        }
        Throwable error = errors.get();
        if (error != null) {
            if (error instanceof RangeUnsupportedException e) {
                throw e;
            }
            if (error instanceof EntityChangedException e) {
                throw e;
            }
            if (error instanceof PauseException e) {
                throw e;
            }
            if (error instanceof CancelException) {
                throw new CancelException();
            }
            if (error instanceof PermanentSegmentException e) {
                throw new DownloadException(e.getMessage(), false);
            }
            if (error instanceof RetryableSegmentException e) {
                throw new DownloadException(e.getMessage(), false);
            }
            if (error instanceof DownloadException e) {
                throw e;
            }
            if (error instanceof IOException e) {
                throw new DownloadException("Network error: " + describe(e), e, true);
            }
            if (error instanceof Error e) {
                throw e;
            }
            throw new DownloadException("Unexpected download error: " + describe(error), error, false);
        }
    }

    private void runWorker(Segment segment, AppConfig config) throws Exception {
        int index = segment.getIndex();
        long start = segment.getStart();
        long end = segment.getEnd();
        Path partsDir = manager.paths().partsDir(download.getId());
        Path partFile;
        try {
            Files.createDirectories(partsDir);
            dev.jdm.util.FilePermissions.ownerOnlyDirectory(partsDir);
            partFile = partsDir.resolve("seg-" + index + ".part");
        } catch (IOException e) {
            throw new PermanentSegmentException("Cannot create temporary download folder: " + describe(e));
        }

        SpeedLimiter limiter = manager.speedLimiter();
        long downloaded;
        try (RandomAccessFile raf = new RandomAccessFile(partFile.toFile(), "rw")) {
            dev.jdm.util.FilePermissions.ownerOnlyFile(partFile);
            if (end < 0) {
                raf.setLength(0);
                downloaded = 0;
                download.updateSegmentProgress(index, 0);
            } else {
                long existing = raf.length();
                downloaded = Math.max(0, Math.min(segment.getDownloaded(), existing));
                raf.setLength(downloaded);
                raf.seek(downloaded);
                download.updateSegmentProgress(index, downloaded);
                if (downloaded >= segment.getLength()) {
                    return;
                }
            }

            int retries = 0;
            while (true) {
                checkControl();
                long attemptStart = downloaded;
                try {
                    long startOffset = start + downloaded;
                    String range = end >= 0 ? HttpSupport.formatRange(startOffset, end) : null;
                    // Always send the validator on ranged requests (including offset 0): if the entity
                    // changed since probing, the server must answer 200 instead of a 206 for new bytes.
                    String ifRange = end >= 0 ? validator() : null;
                    HttpResponse<InputStream> response;
                    try {
                        response = HttpSupport.send(manager.httpClient(), "GET", URI.create(download.getUrl()),
                                download.getHeaders(), range, ifRange, REQUEST_TIMEOUT);
                    } catch (IOException e) {
                        checkControl();
                        throw new RetryableSegmentException("Network error: " + describe(e));
                    } catch (InterruptedException e) {
                        checkControl();
                        throw new RetryableSegmentException("Transfer interrupted");
                    }

                    try (InputStream in = response.body()) {
                        int status = response.statusCode();
                        if (status == 206) {
                            HttpSupport.ContentRange contentRange = HttpSupport.parseContentRange(
                                    HttpSupport.firstHeader(response, "Content-Range"));
                            if (contentRange == null || contentRange.start() != startOffset
                                    || contentRange.end() < contentRange.start()) {
                                throw new EntityChangedException();
                            }
                            if (end >= 0 && contentRange.end() > end) {
                                throw new EntityChangedException();
                            }
                            long size = download.getSize();
                            if (size >= 0 && contentRange.total() >= 0 && contentRange.total() != size) {
                                throw new EntityChangedException();
                            }
                            if (responseEtagChanged(response)) {
                                // Covers servers that ignore If-Range and return 206 bytes of a newer entity.
                                throw new EntityChangedException();
                            }
                            long expected = contentRange.end() - startOffset + 1;
                            long before = downloaded;
                            downloaded = streamToFile(in, raf, index, downloaded, expected, limiter);
                            if (downloaded - before != expected) {
                                throw new RetryableSegmentException("Server closed the connection before the range was complete");
                            }
                            if (end >= 0 && downloaded < segment.getLength()) {
                                throw new RetryableSegmentException("Server returned a shorter range than requested");
                            }
                            return;
                        } else if (status == 200) {
                            if (!isSingleFullSegment(segment)) {
                                throw new RangeUnsupportedException();
                            }
                            long size = download.getSize();
                            long contentLength = HttpSupport.parseContentLength(response);
                            if (size >= 0 && contentLength >= 0 && contentLength != size) {
                                throw new EntityChangedException();
                            }
                            download.updateValidators(HttpSupport.firstHeader(response, "ETag"),
                                    HttpSupport.firstHeader(response, "Last-Modified"));
                            if (downloaded > 0) {
                                // Full response: discard the partial file and write this entity from byte 0.
                                raf.setLength(0);
                                raf.seek(0);
                                downloaded = 0;
                                download.updateSegmentProgress(index, 0);
                            }
                            long before = downloaded;
                            boolean unknownLengthReplacement = size >= 0 && contentLength < 0;
                            // For an unknown-length replacement body, read to EOF instead of truncating at the
                            // stale probed size; the final length check below detects a different entity.
                            long limit = size >= 0 && !unknownLengthReplacement ? size - downloaded : -1;
                            downloaded = streamToFile(in, raf, index, downloaded, limit, limiter);
                            if (unknownLengthReplacement) {
                                if (downloaded - before != size) {
                                    throw new EntityChangedException();
                                }
                            } else if (limit >= 0 && downloaded - before != limit) {
                                throw new RetryableSegmentException("Server closed the connection before the download was complete");
                            }
                            return;
                        } else if (status == 416) {
                            throw new EntityChangedException();
                        } else if (HttpStatusException.isRetryableStatus(status)) {
                            throw new RetryableSegmentException(
                                    "HTTP " + status + " " + HttpStatusException.reasonFor(status));
                        } else {
                            throw new PermanentSegmentException(
                                    "HTTP " + status + " " + HttpStatusException.reasonFor(status));
                        }
                    }
                } catch (IOException e) {
                    checkControl();
                    throw new RetryableSegmentException("Network error: " + describe(e));
                } catch (RetryableSegmentException e) {
                    if (downloaded > attemptStart) {
                        // Bytes were persisted before the failure; count this as fresh forward progress.
                        retries = 0;
                    }
                    if (retries >= config.maxRetries) {
                        throw new PermanentSegmentException(
                                e.getMessage() + " (after " + (retries + 1) + " attempts)");
                    }
                    retries++;
                    sleepBackoff(config, retries);
                }
            }
        } catch (IOException e) {
            checkControl();
            throw new PermanentSegmentException("Cannot write download data: " + describe(e));
        }
    }

    private boolean isSingleFullSegment(Segment segment) {
        List<Segment> segments = download.getSegments();
        return segments.size() == 1 && segment.getIndex() == 0 && segments.get(0).getStart() == 0;
    }

    /**
     * Strong validator for If-Range (RFC 9110 forbids weak ETags there): a strong ETag wins,
     * otherwise Last-Modified is used. Returns null when only a weak ETag exists.
     */
    private String validator() {
        String etag = strongEtag(download.getEtag());
        if (etag != null) {
            return etag;
        }
        String lastModified = download.getLastModified();
        return lastModified == null || lastModified.isBlank() ? null : lastModified.trim();
    }

    private static String strongEtag(String etag) {
        if (etag == null) {
            return null;
        }
        String trimmed = etag.trim();
        if (trimmed.isEmpty() || trimmed.regionMatches(true, 0, "W/", 0, 2)) {
            return null;
        }
        return trimmed;
    }

    private boolean responseEtagChanged(HttpResponse<?> response) {
        // Detection uses weak comparison (ignoring a W/ prefix) so even a weak-only ETag exposes a
        // changed representation on 206; If-Range itself still never carries weak ETags.
        String expected = etagValue(download.getEtag());
        String actual = etagValue(HttpSupport.firstHeader(response, "ETag"));
        return expected != null && actual != null && !expected.equals(actual);
    }

    private static String etagValue(String etag) {
        if (etag == null) {
            return null;
        }
        String trimmed = etag.trim();
        if (trimmed.regionMatches(true, 0, "W/", 0, 2)) {
            trimmed = trimmed.substring(2).trim();
        }
        return trimmed.isEmpty() ? null : trimmed;
    }

    private long streamToFile(InputStream in, RandomAccessFile raf, int index, long downloaded, long maxBytes,
                              SpeedLimiter limiter) throws IOException, PauseException, CancelException, AbortException,
            RetryableSegmentException, PermanentSegmentException {
        byte[] buffer = new byte[BUFFER_SIZE];
        long remaining = maxBytes;
        while (remaining != 0) {
            checkControl();
            int toRead = remaining < 0 ? buffer.length : (int) Math.min(buffer.length, remaining);
            int read;
            try {
                read = in.read(buffer, 0, toRead);
            } catch (IOException e) {
                checkControl();
                throw new RetryableSegmentException("Network error while reading: " + describe(e));
            }
            if (read < 0) {
                break;
            }
            if (read == 0) {
                continue;
            }
            try {
                limiter.acquire(read);
            } catch (InterruptedException e) {
                checkControl();
                throw new RetryableSegmentException("Transfer interrupted");
            }
            checkControl();
            try {
                raf.write(buffer, 0, read);
            } catch (IOException e) {
                throw new PermanentSegmentException("Cannot write to temporary download file: " + describe(e));
            }
            downloaded += read;
            download.updateSegmentProgress(index, downloaded);
            if (remaining > 0) {
                remaining -= read;
            }
        }
        return downloaded;
    }

    private void sleepBackoff(AppConfig config, int attempt) throws PauseException, CancelException, AbortException {
        long delay = Math.min(30_000L, config.retryBaseDelayMillis * (1L << Math.min(attempt - 1, 10)));
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(delay);
        while (true) {
            checkControl();
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                return;
            }
            try {
                TimeUnit.NANOSECONDS.sleep(Math.min(remaining, 50_000_000L));
            } catch (InterruptedException e) {
                checkControl();
            }
        }
    }

    // ------------------------------------------------------------------ merge and finalise

    private DownloadManager.Outcome finalizeDownload() throws PauseException, CancelException, AbortException,
            DownloadException, EntityChangedException {
        checkControl();
        long expectedSize = download.getSize();
        List<Segment> segments = download.getSegments();
        Path partsDir = manager.paths().partsDir(download.getId());
        Path directory = Paths.get(download.getDirectory());
        Path mergeTemp = DownloadManager.mergeTemp(directory, download.getId());
        MessageDigest digest = Hashing.newSha256();
        long total = 0;

        try {
            try {
                Files.createDirectories(directory);
                Files.deleteIfExists(mergeTemp);
            } catch (IOException e) {
                throw new DownloadException("Cannot write to download directory " + directory + ": " + describe(e), false);
            }

            try (OutputStream rawOut = Files.newOutputStream(mergeTemp, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE);
                 BufferedOutputStream out = new BufferedOutputStream(rawOut)) {
                byte[] buffer = new byte[BUFFER_SIZE];
                for (Segment segment : segments) {
                    Path part = partsDir.resolve("seg-" + segment.getIndex() + ".part");
                    long expectedLength = segment.getLength();
                    if (!Files.isRegularFile(part)) {
                        throw new DownloadException("Temporary download part is missing; retry the download", false);
                    }
                    if (expectedLength >= 0 && Files.size(part) != expectedLength) {
                        throw new DownloadException("Temporary download part is incomplete; retry the download", false);
                    }
                    try (InputStream in = Files.newInputStream(part)) {
                        int read;
                        while ((read = in.read(buffer)) >= 0) {
                            checkControl();
                            if (read == 0) {
                                continue;
                            }
                            out.write(buffer, 0, read);
                            digest.update(buffer, 0, read);
                            total += read;
                        }
                    }
                }
            } catch (IOException e) {
                checkControl();
                throw new DownloadException("Could not assemble downloaded parts: " + describe(e), false);
            }

            if (expectedSize >= 0 && total != expectedSize) {
                throw new EntityChangedException();
            }
            String sha256 = HexFormat.of().formatHex(digest.digest());
            String expectedSha = download.getExpectedSha256();
            if (expectedSha != null && !Hashing.matches(expectedSha, sha256)) {
                cleanupPartsQuietly();
                download.replaceSegments(List.of());
                throw new DownloadException(
                        "SHA-256 checksum mismatch: expected " + expectedSha + " but got " + sha256, false);
            }

            Path finalPath = publishCompletedFile(mergeTemp, directory);

            download.setFileName(finalPath.getFileName().toString());
            download.setFilePath(finalPath.toString());
            download.markCompleted(finalPath.toString(), total, sha256);
            saveCheckpointQuietly();
            FileUtils.deleteQuietly(partsDir);
            return DownloadManager.Outcome.COMPLETED;
        } finally {
            try {
                Files.deleteIfExists(mergeTemp);
            } catch (IOException ignored) {
                // Best-effort cleanup of the temporary merge file.
            }
        }
    }

    /**
     * Publishes the completed merge temp under a collision-free final name without ever replacing
     * an existing file. A hard link is atomic and fails if the target exists (POSIX rename with
     * ATOMIC_MOVE would silently overwrite the target), then the temp link is removed. Filesystems
     * without hard links fall back to a serialized non-replacing move.
     */
    private Path publishCompletedFile(Path mergeTemp, Path directory) throws DownloadException {
        synchronized (PUBLICATION_LOCK) {
            Path normalizedDir = directory.toAbsolutePath().normalize();
            Path candidate = null;
            String stored = download.getFilePath();
            if (stored != null && !stored.isBlank()) {
                Path preferred = Paths.get(stored).toAbsolutePath().normalize();
                if (preferred.getParent() != null && preferred.getParent().equals(normalizedDir)) {
                    candidate = preferred;
                } else {
                    candidate = normalizedDir.resolve(preferred.getFileName());
                }
                if (Files.exists(candidate)) {
                    candidate = null;
                }
            }
            if (candidate == null) {
                candidate = Paths.get(manager.uniqueTargetPath(normalizedDir, download.getFileName(), download.getId()));
            }
            for (int attempt = 0; attempt < 10; attempt++) {
                try {
                    try {
                        Files.createLink(candidate, mergeTemp);
                        try {
                            Files.deleteIfExists(mergeTemp);
                        } catch (IOException ignored) {
                            // The final hard link is already complete; leftover cleanup is best effort.
                        }
                        return candidate;
                    } catch (FileAlreadyExistsException e) {
                        // Target appeared between check and link; fall through and choose the next name.
                    } catch (IOException | UnsupportedOperationException e) {
                        // Hard links unavailable on this filesystem: use a non-replacing move instead.
                        try {
                            Files.move(mergeTemp, candidate);
                            return candidate;
                        } catch (FileAlreadyExistsException exists) {
                            // Target appeared; fall through and choose the next name.
                        } catch (IOException moveError) {
                            throw new DownloadException(
                                    "Could not move the completed download into place: " + describe(moveError), false);
                        }
                    }
                } catch (SecurityException e) {
                    throw new DownloadException("Could not publish the completed download: " + describe(e), false);
                }
                candidate = Paths.get(manager.uniqueTargetPath(normalizedDir,
                        candidate.getFileName().toString(), download.getId()));
            }
            throw new DownloadException("Could not find a free filename for the completed download", false);
        }
    }

    // ------------------------------------------------------------------ helpers

    private void cleanupPartsQuietly() {
        FileUtils.deleteQuietly(manager.paths().partsDir(download.getId()));
        FileUtils.deleteQuietly(DownloadManager.mergeTemp(Paths.get(download.getDirectory()), download.getId()));
    }

    private void saveCheckpointQuietly() {
        try {
            manager.saveCheckpoint(download);
        } catch (SQLException e) {
            LOG.log(System.Logger.Level.WARNING, "Could not persist checkpoint for download " + download.getId(), e);
        }
    }

    private String shortId() {
        String id = download.getId();
        return id.length() > 8 ? id.substring(0, 8) : id;
    }

    private static String describe(Throwable t) {
        String message = t.getMessage();
        return message == null || message.isBlank() ? t.getClass().getSimpleName() : message;
    }
}
