package dev.jdm.core;

import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class SpeedLimiterTest {

    @Test
    void unlimitedRateNeverBlocks() {
        SpeedLimiter limiter = new SpeedLimiter(0);
        assertTimeoutPreemptively(Duration.ofMillis(500), () -> limiter.acquire(10_000_000));
    }

    @Test
    void limitsThroughputAfterInitialBurst() throws Exception {
        SpeedLimiter limiter = new SpeedLimiter(1024); // 1 KB/s, one second of burst tokens
        long start = System.nanoTime();
        limiter.acquire(2048);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        assertTrue(elapsedMs >= 800, "expected throttling of at least ~0.8s but took " + elapsedMs + "ms");
    }

    @Test
    void raisingRateReleasesBlockedCaller() throws Exception {
        SpeedLimiter limiter = new SpeedLimiter(256);
        AtomicReference<Throwable> error = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                limiter.acquire(4096);
            } catch (Throwable t) {
                error.set(t);
            }
        });
        worker.start();
        Thread.sleep(150);
        limiter.setRate(0); // unlimited
        worker.join(2000);
        assertTrue(!worker.isAlive(), "worker should have been released by setRate");
        assertTrue(error.get() == null, "worker failed: " + error.get());
    }

    @Test
    void interruptionStopsWaiting() throws Exception {
        SpeedLimiter limiter = new SpeedLimiter(64);
        AtomicReference<Throwable> error = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                limiter.acquire(10_000);
            } catch (Throwable t) {
                error.set(t);
            }
        });
        worker.start();
        Thread.sleep(150);
        worker.interrupt();
        worker.join(2000);
        assertTrue(!worker.isAlive());
        assertTrue(error.get() instanceof InterruptedException);
    }
}
