package com.torrentizer.probe;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * The global count of simultaneous peer connections, shared by the probe engine and the download engine.
 * The limit is either the configured one or, in adaptive mode, a value that follows the observed connection failure rate:
 * it shrinks when nearly every attempt fails (the network or the VPN is saturated), grows when attempts mostly work and the
 * budget is in use, and always stays between the configured minimum and maximum. Starts at the configured value.
 */
public final class ConnectionBudget {
    /** adaptive: follow the failure rate; min/max: bounds of the adaptive limit. */
    public record Policy(boolean adaptive, int min, int max) {
        public static final Policy FIXED = new Policy(false, 1, 1);
    }

    public record Status(int inUse, int limit, boolean adaptive, int min, int max, double failureRate) {}

    /** Failure rates above HIGH_FAILURE shrink the limit, rates below LOW_FAILURE (with the budget in use) grow it. Dead peers make high rates normal. */
    static final double HIGH_FAILURE = 0.92, LOW_FAILURE = 0.70;
    static final long WINDOW_MS = 10_000;
    static final int MIN_SAMPLES = 30;

    private final AtomicInteger inUse = new AtomicInteger();
    private final AtomicInteger attempts = new AtomicInteger(), failures = new AtomicInteger();
    private volatile Policy policy = Policy.FIXED;
    private volatile int current;           // the adaptive limit, 0 until first used
    private volatile long windowStart;
    private volatile double lastRate;

    /** Takes one slot if fewer than the effective limit are in use. {@code configured} is the limit from the settings. */
    public boolean tryAcquire(int configured) {
        int limit = limit(configured);
        while (true) {
            int cur = inUse.get();
            if (cur >= limit) return false;
            if (inUse.compareAndSet(cur, cur + 1)) return true;
        }
    }

    public void release() { inUse.decrementAndGet(); }

    public int inUse() { return inUse.get(); }

    /** The limit in force: the configured one, or the adaptive one. */
    public int limit(int configured) {
        Policy p = policy;
        if (!p.adaptive()) return configured;
        int c = current;
        return clamp(c > 0 ? c : configured, p);
    }

    /** Applies the policy (from the settings). Switching to adaptive starts from the configured limit. */
    public synchronized void configure(Policy p, int configured) {
        policy = p;
        current = p.adaptive() ? clamp(current > 0 ? current : configured, p) : 0;
        reset(0);
    }

    /** The outcome of one connection attempt: connected (even if the peer then failed) or not. */
    public void record(boolean connected) {
        attempts.incrementAndGet();
        if (!connected) failures.incrementAndGet();
    }

    /**
     * Re-evaluates the adaptive limit once per window, if enough attempts were recorded. Returns true if the limit changed.
     * Called regularly (every dispatch round) with the current time.
     */
    public synchronized boolean adjust(long now, int configured) {
        Policy p = policy;
        if (!p.adaptive()) return false;
        if (current <= 0) current = clamp(configured, p);
        if (windowStart == 0) { reset(now); return false; }
        if (now - windowStart < WINDOW_MS) return false;
        int n = attempts.get(), f = failures.get();
        reset(now);
        if (n < MIN_SAMPLES) return false;
        double rate = (double) f / n;
        lastRate = rate;
        int old = current, next = old;
        if (rate > HIGH_FAILURE) next = (int) (old * 0.8);
        else if (rate < LOW_FAILURE && inUse.get() >= old * 0.8) next = old + Math.max(5, old / 10);
        next = clamp(next, p);
        current = next;
        return next != old;
    }

    public Status status(int configured) {
        Policy p = policy;
        return new Status(inUse.get(), limit(configured), p.adaptive(), p.min(), p.max(), lastRate);
    }

    private void reset(long now) {
        windowStart = now;
        attempts.set(0);
        failures.set(0);
    }

    private static int clamp(int v, Policy p) { return Math.max(p.min(), Math.min(p.max(), v)); }
}
