package dev.jdm.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import dev.jdm.core.AppConfig;
import dev.jdm.core.AppPaths;
import dev.jdm.core.DownloadSnapshot;
import dev.jdm.core.DownloadStatus;
import dev.jdm.testsupport.TestHttpServer;
import dev.jdm.util.Hashing;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DownloadManagerTest {
    private static final Duration IDLE_TIMEOUT = Duration.ofSeconds(25);

    @TempDir
    Path temp;

    private AppPaths paths;
    private AppConfig config;
    private DownloadManager manager;

    @BeforeEach
    void setUp() throws Exception {
        paths = new AppPaths(temp.resolve("home"));
        config = AppConfig.defaults();
        config.downloadDirectory = temp.resolve("downloads").toString();
        config.connectionsPerDownload = 4;
        config.maxConcurrentDownloads = 2;
        config.maxRetries = 2;
        config.minSegmentSizeBytes = 256 * 1024;
        config.retryBaseDelayMillis = 15;
        config.checkpointIntervalMillis = 40;
        config.autoResume = true;
        config.speedLimitKbps = 0;
        manager = new DownloadManager(paths, config);
    }

    @AfterEach
    void tearDown() {
        if (manager != null) {
            manager.shutdown();
        }
    }

    private void reconfigure(Consumer<AppConfig> change) {
        AppConfig updated = manager.getConfig();
        change.accept(updated);
        config = manager.updateConfig(updated);
    }

    private void awaitIdle() {
        assertTrue(manager.awaitIdle(IDLE_TIMEOUT), "downloads did not become idle in time");
    }

    private DownloadSnapshot awaitTerminal(String id) {
        awaitIdle();
        return manager.find(id).orElseThrow();
    }

    private static void waitUntil(String description, long timeoutMillis, BooleanSupplier condition) {
        long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail("interrupted while waiting for " + description);
            }
        }
        fail("timed out waiting for " + description);
    }

    @Test
    void segmentedDownloadCompletesWithExactBytesAndChecksum() throws Exception {
        byte[] data = TestHttpServer.pattern(1_200_000, 11);
        try (TestHttpServer server = new TestHttpServer(data)) {
            DownloadSnapshot queued = manager.enqueue(server.url("/files/big.bin"), null, null, null, null);
            DownloadSnapshot done = awaitTerminal(queued.id());
            assertEquals(DownloadStatus.COMPLETED, done.status(), done.error());
            assertEquals(data.length, done.size());
            assertEquals(data.length, done.downloaded());
            assertEquals(4, done.connectionCount());
            assertEquals(0, done.segments().size());
            assertEquals(Hashing.sha256(data), done.checksumSha256());
            assertEquals(1.0, done.progress());

            Path output = Path.of(done.filePath());
            assertEquals(temp.resolve("downloads").toAbsolutePath().normalize().resolve("big.bin"), output.toAbsolutePath().normalize());
            assertArrayEquals(data, Files.readAllBytes(output));
            assertFalse(Files.exists(paths.partsDir(queued.id())), "temporary parts should be cleaned up");

            List<TestHttpServer.RecordedRequest> requests = server.requestsFor("/files/big.bin");
            assertEquals(5, requests.size(), "one probe plus four segment requests");
            List<TestHttpServer.RecordedRequest> segmentRequests = requests.stream()
                    .filter(r -> r.range() != null && !r.range().equals("bytes=0-0")).toList();
            assertEquals(4, segmentRequests.size());
            for (TestHttpServer.RecordedRequest segmentRequest : segmentRequests) {
                assertEquals("\"test-etag-v1\"", segmentRequest.ifRange(),
                        "every ranged request, including offset 0, must carry the strong validator");
            }
        }
    }

    @Test
    void neverSendsWeakEtagsInIfRange() throws Exception {
        byte[] data = TestHttpServer.pattern(600_000, 41);
        try (TestHttpServer server = new TestHttpServer(data, "W/\"weak-etag-v1\"")) {
            DownloadSnapshot queued = manager.enqueue(server.url("/files/weak-etag.bin"), null, null, null, null);
            DownloadSnapshot done = awaitTerminal(queued.id());
            assertEquals(DownloadStatus.COMPLETED, done.status(), done.error());
            assertArrayEquals(data, Files.readAllBytes(Path.of(done.filePath())));
            List<TestHttpServer.RecordedRequest> ranged = server.requestsFor("/files/weak-etag.bin").stream()
                    .filter(r -> r.range() != null && !r.range().equals("bytes=0-0")).toList();
            assertFalse(ranged.isEmpty());
            for (TestHttpServer.RecordedRequest request : ranged) {
                assertNull(request.ifRange(), "RFC 9110 forbids weak ETags in If-Range");
            }
        }
    }

    @Test
    void entityChangeBetweenProbeAndFirstSegmentRequestsRestartsCleanly() throws Exception {
        byte[] oldData = TestHttpServer.pattern(800_000, 42);
        byte[] newData = TestHttpServer.pattern(800_000, 43);
        try (TestHttpServer server = new TestHttpServer(oldData, "\"etag-auto-v1\"")) {
            // Probe (#1) and the first worker (#2) see the old entity; from request #3 onward the
            // server switches to a same-size new entity. Without If-Range on offset 0 a late worker
            // would silently mix new bytes into the old file.
            server.armChangingFlip(2, newData, "\"etag-auto-v2\"");
            DownloadSnapshot queued = manager.enqueue(server.url("/changing/between.bin"), null, null, null, null);
            DownloadSnapshot done = awaitTerminal(queued.id());
            assertEquals(DownloadStatus.COMPLETED, done.status(), done.error());
            assertEquals("\"etag-auto-v2\"", done.etag());
            assertEquals(newData.length, done.size());
            assertEquals(Hashing.sha256(newData), done.checksumSha256());
            assertArrayEquals(newData, Files.readAllBytes(Path.of(done.filePath())));
            assertNotEquals(Hashing.sha256(oldData), done.checksumSha256());
            assertFalse(java.util.Arrays.equals(oldData, newData));
            assertEquals(1, done.connectionCount(), "a range rejection mid-flight restarts as a single verified stream");
        }
    }

    @Test
    void weakEtagChangeOn206RestartsInsteadOfMixingBytes() throws Exception {
        byte[] oldData = TestHttpServer.pattern(800_000, 48);
        byte[] newData = TestHttpServer.pattern(800_000, 49);
        try (TestHttpServer server = new TestHttpServer(oldData, "W/\"weak-flip-v1\"")) {
            // Only weak ETags are available, so If-Range is not sent. The 206 response ETag must
            // still be compared (weak comparison) to notice that the representation changed.
            server.armChangingFlip(2, newData, "W/\"weak-flip-v2\"");
            DownloadSnapshot queued = manager.enqueue(server.url("/changing/weak-flip.bin"), null, null, null, null);
            DownloadSnapshot done = awaitTerminal(queued.id());
            assertEquals(DownloadStatus.COMPLETED, done.status(), done.error());
            assertEquals("W/\"weak-flip-v2\"", done.etag());
            assertEquals(Hashing.sha256(newData), done.checksumSha256());
            assertArrayEquals(newData, Files.readAllBytes(Path.of(done.filePath())));
            assertNotEquals(Hashing.sha256(oldData), done.checksumSha256());
            for (TestHttpServer.RecordedRequest request : server.requestsFor("/changing/weak-flip.bin")) {
                assertNull(request.ifRange(), "weak ETags must never be sent in If-Range");
            }
        }
    }

    @Test
    void chunkedReplacementBodyIsNotTruncatedToTheStaleProbedSize() throws Exception {
        byte[] oldData = TestHttpServer.pattern(600_000, 44);
        byte[] newData = TestHttpServer.pattern(900_000, 45);
        try (TestHttpServer server = new TestHttpServer(oldData, "\"swap-v1\"")) {
            // Probe (#1) reports the old 600 KB file without range support. Worker request #2 gets
            // the replacement 900 KB entity as a chunked 200 response with no Content-Length.
            server.armSwap(1, newData, "\"swap-v2\"", true);
            DownloadSnapshot queued = manager.enqueue(server.url("/chunked-swap/replaced.bin"), null, null, null, null);
            DownloadSnapshot done = awaitTerminal(queued.id());
            assertEquals(DownloadStatus.COMPLETED, done.status(), done.error());
            assertEquals(newData.length, done.size());
            assertEquals("\"swap-v2\"", done.etag());
            assertEquals(Hashing.sha256(newData), done.checksumSha256());
            assertArrayEquals(newData, Files.readAllBytes(Path.of(done.filePath())));
            assertEquals(4, server.requestsFor("/chunked-swap/replaced.bin").size(),
                    "probe old, chunked replacement, re-probe new, full download of new");
        }
    }

    @Test
    void concurrentSameNameDownloadsNeverOverwriteEachOther() throws Exception {
        reconfigure(c -> {
            c.maxConcurrentDownloads = 2;
            c.connectionsPerDownload = 2;
        });
        byte[] dataA = TestHttpServer.pattern(600_000, 46);
        byte[] dataB = TestHttpServer.pattern(600_000, 47);
        try (TestHttpServer serverA = new TestHttpServer(dataA, "\"collision-a\"");
             TestHttpServer serverB = new TestHttpServer(dataB, "\"collision-b\"")) {
            DownloadSnapshot first = manager.enqueue(serverA.url("/files/a.bin"), "collision.bin", null, null, null);
            DownloadSnapshot second = manager.enqueue(serverB.url("/files/b.bin"), "collision.bin", null, null, null);
            DownloadSnapshot doneFirst = awaitTerminal(first.id());
            DownloadSnapshot doneSecond = awaitTerminal(second.id());
            assertEquals(DownloadStatus.COMPLETED, doneFirst.status(), doneFirst.error());
            assertEquals(DownloadStatus.COMPLETED, doneSecond.status(), doneSecond.error());
            assertNotEquals(doneFirst.filePath(), doneSecond.filePath(),
                    "two same-name downloads must never reserve or publish the same path");
            assertEquals(Set.of("collision.bin", "collision (1).bin"),
                    Set.of(Path.of(doneFirst.filePath()).getFileName().toString(),
                            Path.of(doneSecond.filePath()).getFileName().toString()));
            assertArrayEquals(dataA, Files.readAllBytes(Path.of(doneFirst.filePath())));
            assertArrayEquals(dataB, Files.readAllBytes(Path.of(doneSecond.filePath())));
            assertEquals(Hashing.sha256(dataA), Hashing.sha256(Path.of(doneFirst.filePath())));
            assertEquals(Hashing.sha256(dataB), Hashing.sha256(Path.of(doneSecond.filePath())));
        }
    }

    @Test
    void downloadsSingleStreamWhenServerDoesNotSupportRanges() throws Exception {
        byte[] data = TestHttpServer.pattern(600_000, 12);
        try (TestHttpServer server = new TestHttpServer(data)) {
            DownloadSnapshot queued = manager.enqueue(server.url("/no-range/plain.bin"), null, null, null, null);
            DownloadSnapshot done = awaitTerminal(queued.id());
            assertEquals(DownloadStatus.COMPLETED, done.status(), done.error());
            assertFalse(done.supportsRanges());
            assertEquals(1, done.connectionCount());
            assertArrayEquals(data, Files.readAllBytes(Path.of(done.filePath())));
            assertEquals(2, server.requestsFor("/no-range/plain.bin").size(), "probe + one streaming GET");
        }
    }

    @Test
    void fallsBackToSingleStreamWhenServerLiesAboutRangeSupport() throws Exception {
        byte[] data = TestHttpServer.pattern(1_200_000, 13);
        try (TestHttpServer server = new TestHttpServer(data)) {
            DownloadSnapshot queued = manager.enqueue(server.url("/files/lie.bin?lieRange=1"), null, null, null, null);
            DownloadSnapshot done = awaitTerminal(queued.id());
            assertEquals(DownloadStatus.COMPLETED, done.status(), done.error());
            assertEquals(1, done.connectionCount());
            assertArrayEquals(data, Files.readAllBytes(Path.of(done.filePath())));
            assertEquals(Hashing.sha256(data), done.checksumSha256());
            List<TestHttpServer.RecordedRequest> requests = server.requestsFor("/files/lie.bin");
            assertTrue(requests.size() >= 4);
            TestHttpServer.RecordedRequest last = requests.get(requests.size() - 1);
            assertEquals("bytes=0-1199999", last.range(), "fallback request should be one full-file range");
        }
    }

    @Test
    void pauseAndResumeSurvivesManagerRestart() throws Exception {
        byte[] data = TestHttpServer.pattern(1_500_000, 14);
        try (TestHttpServer server = new TestHttpServer(data)) {
            String url = server.url("/files/resume.bin?rate=200000");
            DownloadSnapshot queued = manager.enqueue(url, null, null, null, null);
            awaitPartialProgress(queued.id(), 150_000);

            assertTrue(manager.pause(queued.id()));
            DownloadSnapshot paused = manager.find(queued.id()).orElseThrow();
            assertEquals(DownloadStatus.PAUSED, paused.status());
            assertTrue(paused.downloaded() >= 150_000, "downloaded=" + paused.downloaded());
            assertTrue(paused.downloaded() < paused.size(), "download should not be complete before pause");
            assertEquals(4, paused.segments().size());
            assertTrue(Files.exists(paths.partsDir(queued.id())));

            // Shut down and create a new manager on the same home/database.
            manager.shutdown();
            manager = new DownloadManager(paths, config);
            DownloadSnapshot afterRestart = manager.find(queued.id()).orElseThrow();
            assertEquals(DownloadStatus.PAUSED, afterRestart.status());
            assertTrue(afterRestart.segments().size() == 4);
            assertTrue(afterRestart.downloaded() >= 150_000);

            assertTrue(manager.resume(queued.id()));
            DownloadSnapshot done = awaitTerminal(queued.id());
            assertEquals(DownloadStatus.COMPLETED, done.status(), done.error());
            assertArrayEquals(data, Files.readAllBytes(Path.of(done.filePath())));
            assertEquals(Hashing.sha256(data), done.checksumSha256());
            assertFalse(Files.exists(paths.partsDir(queued.id())));
        }
    }

    @Test
    void entityChangeDuringPauseRestartsSafelyWithNewContent() throws Exception {
        byte[] oldData = TestHttpServer.pattern(800_000, 15);
        byte[] newData = TestHttpServer.pattern(800_000, 16);
        try (TestHttpServer server = new TestHttpServer(oldData, "\"etag-v1\"")) {
            String url = server.url("/changing/update.bin?rate=500000");
            DownloadSnapshot queued = manager.enqueue(url, null, null, null, null);
            awaitPartialProgress(queued.id(), 40_000);
            assertTrue(manager.pause(queued.id()));
            DownloadSnapshot paused = manager.find(queued.id()).orElseThrow();
            assertEquals(DownloadStatus.PAUSED, paused.status());
            assertEquals("\"etag-v1\"", paused.etag());

            server.setVersion(newData, "\"etag-v2\"");
            assertTrue(manager.resume(queued.id()));
            DownloadSnapshot done = awaitTerminal(queued.id());
            assertEquals(DownloadStatus.COMPLETED, done.status(), done.error());
            assertEquals("\"etag-v2\"", done.etag());
            assertEquals(Hashing.sha256(newData), done.checksumSha256());
            byte[] onDisk = Files.readAllBytes(Path.of(done.filePath()));
            assertArrayEquals(newData, onDisk);
            assertFalse(java.util.Arrays.equals(oldData, onDisk), "must not contain stale bytes from the old entity");
            assertEquals(1, done.connectionCount(), "after a range rejection the download restarts as a single stream");
        }
    }

    @Test
    void retriesTransientProbeFailures() throws Exception {
        byte[] data = TestHttpServer.pattern(600_000, 17);
        try (TestHttpServer server = new TestHttpServer(data)) {
            DownloadSnapshot queued = manager.enqueue(server.url("/files/probe-flaky.bin?failFirst=2"), null, null, null, null);
            DownloadSnapshot done = awaitTerminal(queued.id());
            assertEquals(DownloadStatus.COMPLETED, done.status(), done.error());
            assertArrayEquals(data, Files.readAllBytes(Path.of(done.filePath())));
            assertEquals(7, server.requestsFor("/files/probe-flaky.bin").size(),
                    "2 failed probes + successful probe + 4 segments");
        }
    }

    @Test
    void retriesTransientSegmentFailuresAndFailsAfterExhaustion() throws Exception {
        byte[] data = TestHttpServer.pattern(600_000, 18);
        try (TestHttpServer server = new TestHttpServer(data)) {
            DownloadSnapshot queued = manager.enqueue(
                    server.url("/files/worker-flaky.bin?failAfter=1&failCount=2"), null, null, null, null);
            DownloadSnapshot done = awaitTerminal(queued.id());
            assertEquals(DownloadStatus.COMPLETED, done.status(), done.error());
            assertArrayEquals(data, Files.readAllBytes(Path.of(done.filePath())));
            assertTrue(server.requestsFor("/files/worker-flaky.bin").size() >= 5,
                    "probe + failed segment attempts + successful retries");

            DownloadSnapshot exhausted = manager.enqueue(server.url("/files/always.bin?failFirst=99"), null, null, null, null);
            DownloadSnapshot failed = awaitTerminal(exhausted.id());
            assertEquals(DownloadStatus.FAILED, failed.status());
            assertNotNull(failed.error());
            assertTrue(failed.error().startsWith("HTTP 503"), failed.error());
            assertEquals(3, server.requestsFor("/files/always.bin").size(), "initial probe + two retries");
            assertFalse(Files.exists(Path.of(temp.resolve("downloads").toString(), "always.bin")));
        }
    }

    @Test
    void failedDownloadCanBeRetriedSuccessfully() throws Exception {
        byte[] data = TestHttpServer.pattern(300_000, 19);
        try (TestHttpServer server = new TestHttpServer(data)) {
            reconfigure(c -> c.maxRetries = 0);
            server.setToggleFailures(1);
            DownloadSnapshot queued = manager.enqueue(server.url("/toggle/retry.bin"), null, null, null, null);
            DownloadSnapshot failed = awaitTerminal(queued.id());
            assertEquals(DownloadStatus.FAILED, failed.status());
            assertTrue(failed.error().startsWith("HTTP 503"), failed.error());

            assertTrue(manager.retry(queued.id()));
            DownloadSnapshot done = awaitTerminal(queued.id());
            assertEquals(DownloadStatus.COMPLETED, done.status(), done.error());
            assertArrayEquals(data, Files.readAllBytes(Path.of(done.filePath())));
        }
    }

    @Test
    void verifiesExpectedSha256AndRejectsMismatchWithoutLeavingOutput() throws Exception {
        byte[] data = TestHttpServer.pattern(400_000, 20);
        try (TestHttpServer server = new TestHttpServer(data)) {
            String wrong = "0".repeat(64);
            DownloadSnapshot bad = manager.enqueue(server.url("/files/checksum-bad.bin"), null, null, null, wrong);
            DownloadSnapshot failed = awaitTerminal(bad.id());
            assertEquals(DownloadStatus.FAILED, failed.status());
            assertTrue(failed.error().contains("SHA-256 checksum mismatch"), failed.error());
            assertTrue(failed.segments().isEmpty());
            assertFalse(Files.exists(temp.resolve("downloads").resolve("checksum-bad.bin")));
            assertFalse(Files.exists(paths.partsDir(bad.id())), "mismatching data must be discarded");

            String good = Hashing.sha256(data);
            DownloadSnapshot ok = manager.enqueue(server.url("/files/checksum-good.bin"), null, null, null, good);
            DownloadSnapshot done = awaitTerminal(ok.id());
            assertEquals(DownloadStatus.COMPLETED, done.status(), done.error());
            assertEquals(good, done.checksumSha256());
            assertArrayEquals(data, Files.readAllBytes(Path.of(done.filePath())));
        }
    }

    @Test
    void queueHonoursMaximumConcurrentDownloads() throws Exception {
        reconfigure(c -> {
            c.maxConcurrentDownloads = 1;
            c.connectionsPerDownload = 2;
        });
        byte[] data = TestHttpServer.pattern(400_000, 21);
        try (TestHttpServer server = new TestHttpServer(data)) {
            DownloadSnapshot first = manager.enqueue(server.url("/files/first.bin?rate=500000"), null, null, null, null);
            DownloadSnapshot second = manager.enqueue(server.url("/files/second.bin?rate=500000"), null, null, null, null);
            waitUntil("first downloading and second queued", 3000, () ->
                    manager.find(first.id()).orElseThrow().status() == DownloadStatus.DOWNLOADING
                            && manager.find(second.id()).orElseThrow().status() == DownloadStatus.QUEUED);
            DownloadSnapshot doneFirst = awaitTerminal(first.id());
            DownloadSnapshot doneSecond = awaitTerminal(second.id());
            assertEquals(DownloadStatus.COMPLETED, doneFirst.status(), doneFirst.error());
            assertEquals(DownloadStatus.COMPLETED, doneSecond.status(), doneSecond.error());
            assertArrayEquals(data, Files.readAllBytes(Path.of(doneFirst.filePath())));
            assertArrayEquals(data, Files.readAllBytes(Path.of(doneSecond.filePath())));
            assertNotEquals(doneFirst.filePath(), doneSecond.filePath());
            // Each download uses at most 2 parallel requests; a queue violation would allow 4 at once.
            assertTrue(server.maxActive() <= 3, "observed " + server.maxActive() + " concurrent requests");
        }
    }

    @Test
    void globalSpeedLimitThrottlesSingleStreamDownload() throws Exception {
        reconfigure(c -> {
            c.connectionsPerDownload = 1;
            c.speedLimitKbps = 256; // 256 KB/s
        });
        byte[] data = TestHttpServer.pattern(500_000, 22);
        try (TestHttpServer server = new TestHttpServer(data)) {
            long start = System.nanoTime();
            DownloadSnapshot queued = manager.enqueue(server.url("/files/limited.bin"), null, null, null, null);
            DownloadSnapshot done = awaitTerminal(queued.id());
            long elapsedMs = (System.nanoTime() - start) / 1_000_000;
            assertEquals(DownloadStatus.COMPLETED, done.status(), done.error());
            assertArrayEquals(data, Files.readAllBytes(Path.of(done.filePath())));
            // One second of burst tokens (256 KB) is free; the remaining ~244 KB needs ~0.9 s.
            assertTrue(elapsedMs >= 700, "download finished too fast for the 256 KB/s limit: " + elapsedMs + "ms");
            assertEquals(256L * 1024L, manager.getSpeedLimiter().getRate());
        }
    }

    @Test
    void pausedQueuedDownloadNeverStartsAndRemoveDeletesOutputWhenRequested() throws Exception {
        reconfigure(c -> {
            c.maxConcurrentDownloads = 1;
            c.connectionsPerDownload = 2;
        });
        byte[] data = TestHttpServer.pattern(400_000, 23);
        try (TestHttpServer server = new TestHttpServer(data)) {
            DownloadSnapshot first = manager.enqueue(server.url("/files/first-remove.bin?rate=500000"), null, null, null, null);
            DownloadSnapshot second = manager.enqueue(server.url("/files/second-paused.bin"), null, null, null, null);
            waitUntil("first active and second waiting in queue", 3000, () ->
                    manager.find(first.id()).orElseThrow().status() == DownloadStatus.DOWNLOADING
                            && manager.find(second.id()).orElseThrow().status() == DownloadStatus.QUEUED);

            assertTrue(manager.pause(second.id()));
            assertEquals(DownloadStatus.PAUSED, manager.find(second.id()).orElseThrow().status());
            DownloadSnapshot doneFirst = awaitTerminal(first.id());
            assertEquals(DownloadStatus.COMPLETED, doneFirst.status(), doneFirst.error());
            assertEquals(DownloadStatus.PAUSED, manager.find(second.id()).orElseThrow().status());
            assertTrue(server.requestsFor("/files/second-paused.bin").isEmpty(), "paused queued download must not hit the network");

            assertTrue(manager.remove(second.id(), false));
            assertTrue(manager.find(second.id()).isEmpty());
            Path firstFile = Path.of(doneFirst.filePath());
            assertTrue(Files.exists(firstFile));
            assertTrue(manager.remove(first.id(), true));
            assertFalse(Files.exists(firstFile), "deleteFile=true should delete the completed output");
            assertTrue(manager.find(first.id()).isEmpty());
            assertTrue(server.requestsFor("/files/first-remove.bin").get(0).range() != null);
        }
    }

    @Test
    void removingActiveDownloadCancelsWorkersCleansPartsAndPersistsDeletion() throws Exception {
        byte[] data = TestHttpServer.pattern(1_200_000, 24);
        try (TestHttpServer server = new TestHttpServer(data)) {
            DownloadSnapshot queued = manager.enqueue(server.url("/files/cancel-me.bin?rate=100000"), null, null, null, null);
            awaitPartialProgress(queued.id(), 20_000);
            assertTrue(manager.remove(queued.id(), false));
            assertTrue(manager.find(queued.id()).isEmpty());
            assertFalse(Files.exists(paths.partsDir(queued.id())));
            assertFalse(Files.exists(temp.resolve("downloads").resolve("cancel-me.bin")));
            assertFalse(Files.exists(DownloadManager.mergeTemp(temp.resolve("downloads"), queued.id())));

            manager.shutdown();
            manager = new DownloadManager(paths, config);
            assertTrue(manager.find(queued.id()).isEmpty(), "removed download must not come back after restart");
        }
    }

    @Test
    void shutdownWithAutoResumeContinuesInterruptedDownloadOnNextStart() throws Exception {
        byte[] data = TestHttpServer.pattern(600_000, 25);
        try (TestHttpServer server = new TestHttpServer(data)) {
            DownloadSnapshot queued = manager.enqueue(server.url("/files/auto-resume.bin?rate=400000"), null, null, null, null);
            awaitPartialProgress(queued.id(), 30_000);
            manager.shutdown();
            manager = new DownloadManager(paths, config);
            DownloadSnapshot done = awaitTerminal(queued.id());
            assertEquals(DownloadStatus.COMPLETED, done.status(), done.error());
            assertArrayEquals(data, Files.readAllBytes(Path.of(done.filePath())));
        }
    }

    @Test
    void startupWithAutoResumeDisabledLeavesInterruptedDownloadsPaused() throws Exception {
        byte[] data = TestHttpServer.pattern(600_000, 26);
        try (TestHttpServer server = new TestHttpServer(data)) {
            DownloadSnapshot queued = manager.enqueue(server.url("/files/manual-resume.bin?rate=300000"), null, null, null, null);
            awaitPartialProgress(queued.id(), 20_000);
            manager.shutdown();
            config.autoResume = false;
            manager = new DownloadManager(paths, config);
            assertTrue(manager.find(queued.id()).orElseThrow().status() == DownloadStatus.PAUSED);
            Thread.sleep(150);
            assertEquals(DownloadStatus.PAUSED, manager.find(queued.id()).orElseThrow().status());
            assertTrue(manager.resume(queued.id()));
            DownloadSnapshot done = awaitTerminal(queued.id());
            assertEquals(DownloadStatus.COMPLETED, done.status(), done.error());
            assertArrayEquals(data, Files.readAllBytes(Path.of(done.filePath())));
        }
    }

    @Test
    void contentDispositionNamesAvoidOverwritingAndExplicitHintsWin() throws Exception {
        Path downloads = temp.resolve("downloads");
        Files.createDirectories(downloads);
        Files.writeString(downloads.resolve("report.pdf"), "existing file");

        byte[] data = TestHttpServer.pattern(300_000, 27);
        try (TestHttpServer server = new TestHttpServer(data)) {
            String disposition = "attachment; filename*=UTF-8''report.pdf";
            String url = server.url("/files/ignored.bin?disposition=" + TestHttpServer.encode(disposition));
            DownloadSnapshot first = manager.enqueue(url, null, null, null, null);
            DownloadSnapshot doneFirst = awaitTerminal(first.id());
            assertEquals(DownloadStatus.COMPLETED, doneFirst.status(), doneFirst.error());
            assertEquals("report (1).pdf", doneFirst.fileName());
            assertEquals("report (1).pdf", Path.of(doneFirst.filePath()).getFileName().toString());
            assertEquals("existing file", Files.readString(downloads.resolve("report.pdf")));
            assertArrayEquals(data, Files.readAllBytes(Path.of(doneFirst.filePath())));

            DownloadSnapshot second = manager.enqueue(url, "My Custom Name.bin", null, null, null);
            DownloadSnapshot doneSecond = awaitTerminal(second.id());
            assertEquals(DownloadStatus.COMPLETED, doneSecond.status(), doneSecond.error());
            assertEquals("My Custom Name.bin", doneSecond.fileName());
            assertArrayEquals(data, Files.readAllBytes(Path.of(doneSecond.filePath())));
        }
    }

    @Test
    void handlesEmptyFilesAndChunkedUnknownLengthDownloads() throws Exception {
        try (TestHttpServer emptyServer = new TestHttpServer(new byte[0])) {
            DownloadSnapshot empty = manager.enqueue(emptyServer.url("/files/empty.bin"), null, null, null, null);
            DownloadSnapshot done = awaitTerminal(empty.id());
            assertEquals(DownloadStatus.COMPLETED, done.status(), done.error());
            assertEquals(0, done.size());
            assertEquals(0, Files.size(Path.of(done.filePath())));
            assertEquals(Hashing.sha256(new byte[0]), done.checksumSha256());
            assertTrue(done.segments().isEmpty());
        }

        byte[] data = TestHttpServer.pattern(300_000, 28);
        try (TestHttpServer chunkedServer = new TestHttpServer(data)) {
            DownloadSnapshot chunked = manager.enqueue(chunkedServer.url("/chunked/stream.bin"), null, null, null, null);
            DownloadSnapshot done = awaitTerminal(chunked.id());
            assertEquals(DownloadStatus.COMPLETED, done.status(), done.error());
            assertFalse(done.supportsRanges());
            assertEquals(1, done.connectionCount());
            assertEquals(data.length, done.size());
            assertArrayEquals(data, Files.readAllBytes(Path.of(done.filePath())));
            assertEquals(Hashing.sha256(data), done.checksumSha256());
        }
    }

    @Test
    void permanentHttpErrorsFailImmediatelyAndAreRetryableByUser() throws Exception {
        try (TestHttpServer server = new TestHttpServer(TestHttpServer.pattern(1000, 29))) {
            DownloadSnapshot notFound = manager.enqueue(server.url("/status/404"), null, null, null, null);
            DownloadSnapshot failed = awaitTerminal(notFound.id());
            assertEquals(DownloadStatus.FAILED, failed.status());
            assertTrue(failed.error().contains("HTTP 404"), failed.error());
            assertEquals(1, server.requestsFor("/status/404").size(), "404 must not be retried automatically");

            assertTrue(manager.retry(notFound.id()));
            DownloadSnapshot failedAgain = awaitTerminal(notFound.id());
            assertEquals(DownloadStatus.FAILED, failedAgain.status());
            assertEquals(2, server.requestsFor("/status/404").size(), "explicit retry performs a fresh attempt");
        }
    }

    @Test
    void rejectsInvalidEnqueueInput() throws Exception {
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> manager.enqueue("ftp://example.com/file.bin"));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> manager.enqueue("not a url"));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> manager.enqueue("http://example.com/file.bin", null, null, null, "xyz"));
        Path notADirectory = temp.resolve("file-not-dir");
        Files.writeString(notADirectory, "x");
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> manager.enqueue("http://example.com/file.bin", null, notADirectory.toString(), null, null));
        assertTrue(manager.list().isEmpty());
    }

    private void awaitPartialProgress(String id, long minDownloaded) {
        waitUntil("partial progress >= " + minDownloaded + " for " + id, 8000, () -> {
            DownloadSnapshot snapshot = manager.find(id).orElse(null);
            if (snapshot == null) {
                return false;
            }
            if (snapshot.status() == DownloadStatus.FAILED) {
                fail("download failed before partial progress: " + snapshot.error());
            }
            return snapshot.status() == DownloadStatus.DOWNLOADING && snapshot.downloaded() >= minDownloaded
                    && snapshot.downloaded() < snapshot.size();
        });
    }

}
