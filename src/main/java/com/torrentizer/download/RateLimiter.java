package com.torrentizer.download;

import java.util.concurrent.locks.LockSupport;

/**
 * Limits a byte stream to a rate that can change at any time (0 = unlimited). The hook for per-download and global
 * throttling: callers {@link #acquire} before moving bytes and sleep (a virtual thread just parks) when over the rate.
 */
public final class RateLimiter {
    private volatile long bytesPerSec;
    private long next = System.nanoTime();
    private long total;

    public RateLimiter(long bytesPerSec) { this.bytesPerSec = bytesPerSec; }

    public void setRate(long bytesPerSec) { this.bytesPerSec = Math.max(0, bytesPerSec); }

    public long rate() { return bytesPerSec; }

    /** Total bytes that went through, whether limited or not. */
    public synchronized long total() { return total; }

    /** Accounts for the bytes and returns how many nanoseconds the caller should wait before moving them. */
    public long reserve(int bytes) {
        long rate = bytesPerSec;
        synchronized (this) {
            total += bytes;
            if (rate <= 0) return 0;
            long now = System.nanoTime();
            if (next < now) next = now;
            long wait = next - now;
            next += (long) (bytes * 1_000_000_000.0 / rate);
            return wait;
        }
    }

    /** Blocks until the bytes may be moved. */
    public void acquire(int bytes) {
        long wait = reserve(bytes);
        long end = System.nanoTime() + wait;
        while (wait > 0 && !Thread.currentThread().isInterrupted()) {
            LockSupport.parkNanos(wait);
            wait = end - System.nanoTime();
        }
    }
}
