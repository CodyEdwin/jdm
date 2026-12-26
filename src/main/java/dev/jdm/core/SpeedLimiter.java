package dev.jdm.core;

import java.util.concurrent.TimeUnit;

/**
 * Global token-bucket bandwidth limiter shared by every download worker. A rate of 0 (or less)
 * means unlimited. One second worth of tokens may be burst immediately; callers then wait for
 * refills. Waiting is done with {@code timedWait} so interrupt-driven pause/cancel stays responsive.
 */
public final class SpeedLimiter {
    private final Object lock = new Object();
    private long bytesPerSecond;
    private double tokens;
    private long lastRefillNanos;

    public SpeedLimiter(long bytesPerSecond) {
        this.bytesPerSecond = Math.max(0, bytesPerSecond);
        this.tokens = Math.min(Math.max(0, bytesPerSecond), 1024 * 1024);
        this.lastRefillNanos = System.nanoTime();
    }

    public long getRate() {
        return bytesPerSecond;
    }

    public void setRate(long bytesPerSecond) {
        long newRate = Math.max(0, bytesPerSecond);
        synchronized (lock) {
            refill(this.bytesPerSecond);
            this.bytesPerSecond = newRate;
            double cap = Math.max(1.0, newRate);
            if (newRate > 0 && tokens > cap) {
                tokens = cap;
            }
            lock.notifyAll();
        }
    }

    /** Blocks until {@code bytes} may be transferred or the calling thread is interrupted. */
    public void acquire(long bytes) throws InterruptedException {
        if (bytes <= 0) {
            return;
        }
        synchronized (lock) {
            long remaining = bytes;
            while (remaining > 0) {
                long rate = bytesPerSecond;
                if (rate <= 0) {
                    return;
                }
                refill(rate);
                double capacity = Math.max(1.0, rate);
                if (tokens > capacity) {
                    tokens = capacity;
                }
                long need = Math.min(remaining, (long) capacity);
                if (tokens >= need) {
                    tokens -= need;
                    remaining -= need;
                } else {
                    double missing = need - tokens;
                    long waitNanos = (long) Math.ceil(missing / (double) rate * 1_000_000_000.0);
                    waitNanos = Math.max(1_000_000L, Math.min(waitNanos, 200_000_000L));
                    TimeUnit.NANOSECONDS.timedWait(lock, waitNanos);
                }
            }
        }
    }

    private void refill(long rate) {
        long now = System.nanoTime();
        long elapsed = now - lastRefillNanos;
        lastRefillNanos = now;
        if (rate > 0 && elapsed > 0) {
            tokens += elapsed * (double) rate / 1_000_000_000.0;
        }
    }
}
