package dev.jdm.engine;

import dev.jdm.core.AppConfig;
import dev.jdm.core.AppPaths;
import dev.jdm.core.Download;
import dev.jdm.core.DownloadListener;
import dev.jdm.core.DownloadSnapshot;
import dev.jdm.core.DownloadStatus;
import dev.jdm.core.SpeedLimiter;
import dev.jdm.repo.DownloadRepository;
import dev.jdm.util.FileNames;
import dev.jdm.util.FileUtils;
import dev.jdm.util.Hashing;
import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * Owns the download queue, persisted downloads and worker tasks. Public methods are safe to call
 * from the UI, API and tests concurrently.
 */
public final class DownloadManager implements AutoCloseable {
    private static final System.Logger LOG = System.getLogger(DownloadManager.class.getName());
    private static final long TASK_STOP_TIMEOUT_MS = 60_000;

    enum Outcome { COMPLETED, PAUSED, FAILED, CANCELLED }

    static final class ActiveTask {
        final Download download;
        DownloadTask task;
        final CountDownLatch done = new CountDownLatch(1);

        ActiveTask(Download download) {
            this.download = download;
        }
    }

    private final AppPaths paths;
    private final DownloadRepository repository;
    private final HttpClient httpClient;
    private final HttpProbe httpProbe;
    private final SpeedLimiter speedLimiter;
    private final ExecutorService taskExecutor;
    private final Object lock = new Object();
    private final Map<String, Download> downloads = new LinkedHashMap<>();
    private final Map<String, ActiveTask> activeTasks = new LinkedHashMap<>();
    private final List<DownloadListener> listeners = new CopyOnWriteArrayList<>();

    private volatile AppConfig config;
    private volatile boolean shuttingDown;

    public DownloadManager(AppPaths paths, AppConfig config) throws IOException, SQLException {
        this.paths = paths;
        AppConfig normalized = config == null ? AppConfig.defaults() : config.copy();
        normalized.normalize();
        this.config = normalized;
        paths.ensureDirectories();
        this.repository = new DownloadRepository(paths.dbFile());
        this.httpClient = HttpSupport.newClient();
        this.httpProbe = new HttpProbe(httpClient);
        this.speedLimiter = new SpeedLimiter(normalized.speedLimitBytesPerSecond());
        this.taskExecutor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "jdm-download");
            t.setDaemon(true);
            return t;
        });
        loadExisting();
        dispatch();
    }

    private void loadExisting() throws SQLException {
        List<DownloadSnapshot> saved = repository.findAll();
        List<DownloadSnapshot> updates = new ArrayList<>();
        synchronized (lock) {
            for (DownloadSnapshot snapshot : saved) {
                Download d = Download.restore(snapshot);
                DownloadStatus status = d.getStatus();
                if (!config.autoResume && (status == DownloadStatus.QUEUED || status == DownloadStatus.DOWNLOADING)) {
                    d.markPaused();
                    updates.add(d.snapshot());
                } else if (status == DownloadStatus.DOWNLOADING) {
                    // The previous process stopped mid-transfer (crash or kill); resume from checkpoint.
                    d.markQueued();
                    updates.add(d.snapshot());
                }
                downloads.put(d.getId(), d);
            }
        }
        for (DownloadSnapshot update : updates) {
            repository.save(update);
        }
    }

    // ------------------------------------------------------------------ listeners

    public void addListener(DownloadListener listener) {
        if (listener != null) {
            listeners.add(listener);
        }
    }

    public void removeListener(DownloadListener listener) {
        listeners.remove(listener);
    }

    private void notifyUpdated(DownloadSnapshot snapshot) {
        for (DownloadListener listener : listeners) {
            try {
                listener.onDownloadUpdated(snapshot);
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "Download listener failed", e);
            }
        }
    }

    private void notifyCompleted(DownloadSnapshot snapshot) {
        for (DownloadListener listener : listeners) {
            try {
                listener.onDownloadCompleted(snapshot);
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "Download listener failed", e);
            }
        }
    }

    private void notifyFailed(DownloadSnapshot snapshot) {
        for (DownloadListener listener : listeners) {
            try {
                listener.onDownloadFailed(snapshot);
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "Download listener failed", e);
            }
        }
    }

    // ------------------------------------------------------------------ queries

    public List<DownloadSnapshot> list() {
        synchronized (lock) {
            List<DownloadSnapshot> result = new ArrayList<>(downloads.size());
            for (Download download : downloads.values()) {
                result.add(download.snapshot());
            }
            return result;
        }
    }

    public Optional<DownloadSnapshot> find(String id) {
        synchronized (lock) {
            Download download = downloads.get(id);
            return download == null ? Optional.empty() : Optional.of(download.snapshot());
        }
    }

    public AppConfig getConfig() {
        return config.copy();
    }

    public SpeedLimiter getSpeedLimiter() {
        return speedLimiter;
    }

    public Path partsDir() {
        return paths.partsDir();
    }

    /** Waits until there are no active or queued downloads, or the timeout elapses. */
    public boolean awaitIdle(java.time.Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        synchronized (lock) {
            while (true) {
                boolean busy = !activeTasks.isEmpty();
                if (!busy) {
                    for (Download download : downloads.values()) {
                        if (download.getStatus() == DownloadStatus.QUEUED) {
                            busy = true;
                            break;
                        }
                    }
                }
                if (!busy) {
                    return true;
                }
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    return false;
                }
                try {
                    TimeUnit.NANOSECONDS.timedWait(lock, Math.min(remaining, 100_000_000L));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
    }

    // ------------------------------------------------------------------ mutations

    /**
     * Adds a download to the queue. {@code directory}, {@code fileNameHint}, {@code headers} and
     * {@code expectedSha256} are optional.
     */
    public DownloadSnapshot enqueue(String url, String fileNameHint, String directory, Map<String, String> headers,
                                    String expectedSha256) throws IOException {
        HttpSupport.validateHttpUrl(url);
        String trimmedUrl = url.trim();
        AppConfig current = config;
        String dir = directory == null || directory.isBlank() ? current.downloadDirectory : directory.trim();
        Path dirPath;
        try {
            dirPath = Paths.get(dir).toAbsolutePath().normalize();
        } catch (InvalidPathException e) {
            throw new IllegalArgumentException("Invalid download directory: " + dir);
        }
        if (Files.exists(dirPath) && !Files.isDirectory(dirPath)) {
            throw new IllegalArgumentException("Download directory is not a directory: " + dirPath);
        }
        String hint = fileNameHint == null || fileNameHint.isBlank()
                ? null : FileNames.baseName(fileNameHint.trim());
        String expected = Hashing.normalizeOptional(expectedSha256);
        Map<String, String> safeHeaders = HttpSupport.sanitizeRequestHeaders(headers);

        Download download = new Download(UUID.randomUUID().toString(), trimmedUrl, dirPath.toString(), hint,
                safeHeaders, expected, System.currentTimeMillis());
        DownloadSnapshot snapshot;
        synchronized (lock) {
            downloads.put(download.getId(), download);
            snapshot = download.snapshot();
            try {
                repository.save(snapshot);
            } catch (SQLException e) {
                downloads.remove(download.getId());
                throw new IOException("Could not save the new download", e);
            }
            lock.notifyAll();
        }
        notifyUpdated(snapshot);
        dispatch();
        return snapshot;
    }

    public DownloadSnapshot enqueue(String url) throws IOException {
        return enqueue(url, null, null, null, null);
    }

    /** Applies a new configuration snapshot to the running engine. */
    public AppConfig updateConfig(AppConfig updated) {
        AppConfig copy = updated == null ? AppConfig.defaults() : updated.copy();
        copy.normalize();
        synchronized (lock) {
            this.config = copy;
            speedLimiter.setRate(copy.speedLimitBytesPerSecond());
            lock.notifyAll();
        }
        dispatch();
        return copy;
    }

    public boolean pause(String id) throws IOException {
        Download download;
        CountDownLatch latch = null;
        DownloadSnapshot pausedSnapshot = null;
        synchronized (lock) {
            download = downloads.get(id);
            if (download == null) {
                return false;
            }
            DownloadStatus status = download.getStatus();
            if (status == DownloadStatus.QUEUED) {
                if (activeTasks.containsKey(id)) {
                    return false;
                }
                download.markPaused();
                try {
                    repository.save(download.snapshot());
                } catch (SQLException e) {
                    download.markQueued();
                    throw new IOException("Could not save paused state", e);
                }
                pausedSnapshot = download.snapshot();
                lock.notifyAll();
            } else if (status == DownloadStatus.DOWNLOADING) {
                ActiveTask active = activeTasks.get(id);
                if (active == null) {
                    return false;
                }
                active.task.requestPause();
                latch = active.done;
            } else {
                return false;
            }
        }
        if (latch != null) {
            awaitLatch(latch);
            synchronized (lock) {
                lock.notifyAll();
                return downloads.get(id) == download && download.getStatus() == DownloadStatus.PAUSED;
            }
        }
        notifyUpdated(pausedSnapshot);
        return true;
    }

    public int pauseAll() throws IOException {
        List<String> ids = new ArrayList<>();
        synchronized (lock) {
            for (Download download : downloads.values()) {
                DownloadStatus status = download.getStatus();
                if (status == DownloadStatus.QUEUED || status == DownloadStatus.DOWNLOADING) {
                    ids.add(download.getId());
                }
            }
        }
        int paused = 0;
        for (String id : ids) {
            if (pause(id)) {
                paused++;
            }
        }
        return paused;
    }

    public boolean resume(String id) throws IOException {
        Download download;
        DownloadSnapshot snapshot;
        synchronized (lock) {
            download = downloads.get(id);
            if (download == null || download.getStatus() != DownloadStatus.PAUSED || activeTasks.containsKey(id)) {
                return false;
            }
            download.markQueued();
            try {
                repository.save(download.snapshot());
            } catch (SQLException e) {
                download.markPaused();
                throw new IOException("Could not save resumed state", e);
            }
            snapshot = download.snapshot();
            lock.notifyAll();
        }
        notifyUpdated(snapshot);
        dispatch();
        return true;
    }

    public int resumeAll() throws IOException {
        List<String> ids = new ArrayList<>();
        synchronized (lock) {
            for (Download download : downloads.values()) {
                if (download.getStatus() == DownloadStatus.PAUSED) {
                    ids.add(download.getId());
                }
            }
        }
        int resumed = 0;
        for (String id : ids) {
            if (resume(id)) {
                resumed++;
            }
        }
        return resumed;
    }

    /** Retries a failed download from scratch. */
    public boolean retry(String id) throws IOException {
        Download download;
        DownloadSnapshot snapshot;
        synchronized (lock) {
            download = downloads.get(id);
            if (download == null || download.getStatus() != DownloadStatus.FAILED || activeTasks.containsKey(id)) {
                return false;
            }
            // Remove old parts before publishing QUEUED, while holding the lock, so a concurrent
            // enqueue/updateConfig dispatch cannot start the retried download and lose new parts.
            cleanupPartsQuietly(download);
            download.resetForRetry();
            try {
                repository.save(download.snapshot());
            } catch (SQLException e) {
                download.markFailed("Could not save retry state: " + e.getMessage());
                throw new IOException("Could not save retry state", e);
            }
            snapshot = download.snapshot();
            lock.notifyAll();
        }
        notifyUpdated(snapshot);
        dispatch();
        return true;
    }

    /**
     * Removes a download, cancelling it first when active. Temporary parts are always deleted;
     * a completed output file is deleted only when {@code deleteFile} is true.
     */
    public boolean remove(String id, boolean deleteFile) throws IOException {
        Download download;
        ActiveTask active;
        synchronized (lock) {
            download = downloads.get(id);
            if (download == null) {
                return false;
            }
            active = activeTasks.get(id);
            if (active != null) {
                active.task.requestCancel();
            }
        }
        if (active != null) {
            awaitLatch(active.done);
        }
        String fileToDelete = null;
        boolean completed = false;
        synchronized (lock) {
            if (downloads.get(id) != download) {
                return false;
            }
            try {
                repository.delete(id);
            } catch (SQLException e) {
                download.markFailed("Could not remove download from database: " + e.getMessage());
                try {
                    repository.save(download.snapshot());
                } catch (SQLException ignored) {
                    // Keep the original failure.
                }
                throw new IOException("Could not remove download", e);
            }
            downloads.remove(id);
            if (download.getStatus() == DownloadStatus.COMPLETED) {
                completed = true;
                fileToDelete = download.getFilePath();
            }
            lock.notifyAll();
        }
        cleanupPartsQuietly(download);
        if (deleteFile && completed && fileToDelete != null) {
            try {
                Files.deleteIfExists(Paths.get(fileToDelete));
            } catch (IOException e) {
                LOG.log(System.Logger.Level.WARNING, "Could not delete output file " + fileToDelete, e);
            }
        }
        return true;
    }

    // ------------------------------------------------------------------ queue

    private void dispatch() {
        List<ActiveTask> starting = new ArrayList<>();
        synchronized (lock) {
            if (shuttingDown) {
                return;
            }
            int slots = config.maxConcurrentDownloads - activeTasks.size();
            if (slots <= 0) {
                return;
            }
            for (Download download : downloads.values()) {
                if (slots <= 0) {
                    break;
                }
                if (activeTasks.containsKey(download.getId())
                        || download.getStatus() != DownloadStatus.QUEUED) {
                    continue;
                }
                ActiveTask active = new ActiveTask(download);
                active.task = new DownloadTask(this, download);
                activeTasks.put(download.getId(), active);
                download.markDownloading();
                starting.add(active);
                slots--;
            }
        }
        boolean needsRedispatch = false;
        for (ActiveTask active : starting) {
            Download download = active.download;
            DownloadSnapshot snapshot;
            try {
                snapshot = download.snapshot();
                repository.save(snapshot);
            } catch (SQLException e) {
                LOG.log(System.Logger.Level.WARNING, "Could not persist start of download " + download.getId(), e);
                download.markFailed("Could not start download: " + e.getMessage());
                try {
                    repository.save(download.snapshot());
                } catch (SQLException ignored) {
                    // Nothing else we can persist.
                }
                synchronized (lock) {
                    activeTasks.remove(download.getId(), active);
                    active.done.countDown();
                    lock.notifyAll();
                }
                notifyUpdated(download.snapshot());
                notifyFailed(download.snapshot());
                needsRedispatch = true;
                continue;
            }
            notifyUpdated(snapshot);
            try {
                taskExecutor.submit(() -> runActive(active));
            } catch (RejectedExecutionException e) {
                synchronized (lock) {
                    activeTasks.remove(download.getId(), active);
                    active.done.countDown();
                    lock.notifyAll();
                }
            }
        }
        if (needsRedispatch) {
            dispatch();
        }
    }

    private void runActive(ActiveTask active) {
        Download download = active.download;
        Outcome outcome;
        try {
            outcome = active.task.run();
        } catch (Throwable t) {
            LOG.log(System.Logger.Level.ERROR, "Unexpected failure in download task " + download.getId(), t);
            outcome = handleTaskCrash(active, t);
        }
        boolean stillPresent;
        synchronized (lock) {
            activeTasks.remove(download.getId(), active);
            active.done.countDown();
            lock.notifyAll();
            stillPresent = downloads.get(download.getId()) == download;
        }
        if (stillPresent && outcome != Outcome.CANCELLED) {
            DownloadSnapshot snapshot = download.snapshot();
            notifyUpdated(snapshot);
            if (outcome == Outcome.COMPLETED) {
                notifyCompleted(snapshot);
            } else if (outcome == Outcome.FAILED) {
                notifyFailed(snapshot);
            }
        }
        dispatch();
    }

    private Outcome handleTaskCrash(ActiveTask active, Throwable t) {
        Download download = active.download;
        try {
            if (active.task.isCancelRequested()) {
                return Outcome.CANCELLED;
            }
            if (active.task.isPauseRequested()) {
                download.setSpeedBps(0);
                download.markPaused();
                repository.save(download.snapshot());
                return Outcome.PAUSED;
            }
            download.setSpeedBps(0);
            download.markFailed("Unexpected error: " + safeMessage(t));
            repository.save(download.snapshot());
            return Outcome.FAILED;
        } catch (SQLException e) {
            LOG.log(System.Logger.Level.WARNING, "Could not persist task crash state", e);
            return active.task.isCancelRequested() ? Outcome.CANCELLED
                    : active.task.isPauseRequested() ? Outcome.PAUSED : Outcome.FAILED;
        }
    }

    private static String safeMessage(Throwable t) {
        String message = t.getMessage();
        return message == null || message.isBlank() ? t.getClass().getSimpleName() : message;
    }

    private static void awaitLatch(CountDownLatch latch) {
        boolean interrupted = false;
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TASK_STOP_TIMEOUT_MS);
        while (true) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                break;
            }
            try {
                if (latch.await(Math.min(remaining, 200_000_000L), TimeUnit.NANOSECONDS)) {
                    break;
                }
            } catch (InterruptedException e) {
                interrupted = true;
                break;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    // ------------------------------------------------------------------ shutdown

    /**
     * Stops workers and checkpoints them. With auto-resume enabled, interrupted downloads return to
     * the queue on the next start; otherwise they are persisted as paused. User-paused downloads are
     * never auto-resumed.
     */
    public void shutdown() {
        List<ActiveTask> actives = new ArrayList<>();
        synchronized (lock) {
            if (shuttingDown) {
                return;
            }
            shuttingDown = true;
            actives.addAll(activeTasks.values());
            for (ActiveTask active : actives) {
                active.task.requestPause();
            }
        }
        for (ActiveTask active : actives) {
            awaitLatch(active.done);
        }
        synchronized (lock) {
            if (config.autoResume) {
                for (ActiveTask active : actives) {
                    Download download = active.download;
                    if (downloads.get(download.getId()) == download
                            && download.getStatus() == DownloadStatus.PAUSED) {
                        download.markQueued();
                        try {
                            repository.save(download.snapshot());
                        } catch (SQLException e) {
                            LOG.log(System.Logger.Level.WARNING, "Could not checkpoint download on shutdown", e);
                        }
                    }
                }
            }
            lock.notifyAll();
        }
        taskExecutor.shutdown();
        try {
            if (!taskExecutor.awaitTermination(10, TimeUnit.SECONDS)) {
                taskExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            taskExecutor.shutdownNow();
        }
        synchronized (lock) {
            try {
                repository.close();
            } catch (SQLException e) {
                LOG.log(System.Logger.Level.WARNING, "Could not close the download database", e);
            }
        }
    }

    @Override
    public void close() {
        shutdown();
    }

    // ------------------------------------------------------------------ task hooks

    AppConfig currentConfig() {
        return config;
    }

    SpeedLimiter speedLimiter() {
        return speedLimiter;
    }

    AppPaths paths() {
        return paths;
    }

    HttpClient httpClient() {
        return httpClient;
    }

    HttpProbe httpProbe() {
        return httpProbe;
    }

    void saveCheckpoint(Download download) throws SQLException {
        repository.save(download.snapshot());
    }

    /**
     * Atomically chooses a collision-free target path (treating paths assigned to other records as
     * taken) and stores it on {@code download} before releasing the manager lock. This is the
     * planning-time reservation; concurrent probes cannot both reserve the same path.
     */
    String reserveTargetPath(Download download, Path directory, String fileName) {
        synchronized (lock) {
            String chosen = uniqueTargetPathLocked(directory, fileName, download.getId());
            Path target = Paths.get(chosen);
            download.setFileName(target.getFileName().toString());
            download.setFilePath(chosen);
            return chosen;
        }
    }

    /**
     * Chooses a collision-free target path for {@code excludeDownloadId}, treating paths assigned to
     * other records (including not-yet-finished downloads) as taken. Used at publication time if
     * the preferred path is already occupied.
     */
    String uniqueTargetPath(Path directory, String fileName, String excludeDownloadId) {
        synchronized (lock) {
            return uniqueTargetPathLocked(directory, fileName, excludeDownloadId);
        }
    }

    private String uniqueTargetPathLocked(Path directory, String fileName, String excludeDownloadId) {
        Path target = FileNames.unique(directory, fileName, candidate -> {
            String normalized = candidate.toAbsolutePath().normalize().toString();
            for (Download other : downloads.values()) {
                if (other.getId().equals(excludeDownloadId)) {
                    continue;
                }
                String reserved = other.getFilePath();
                if (reserved != null && reserved.equals(normalized)) {
                    return true;
                }
            }
            return false;
        });
        return target.toAbsolutePath().normalize().toString();
    }

    private void cleanupPartsQuietly(Download download) {
        FileUtils.deleteQuietly(paths.partsDir(download.getId()));
        String filePath = download.getFilePath();
        if (filePath != null) {
            Path parent = Paths.get(filePath).toAbsolutePath().getParent();
            if (parent != null) {
                FileUtils.deleteQuietly(mergeTemp(parent, download.getId()));
            }
        }
        // Even when filePath is unset, a merge temp may exist in the configured directory.
        if (filePath == null) {
            FileUtils.deleteQuietly(mergeTemp(Paths.get(download.getDirectory()), download.getId()));
        }
    }

    static Path mergeTemp(Path directory, String id) {
        return directory.resolve(".jdm-" + id + "-merge.tmp");
    }
}
