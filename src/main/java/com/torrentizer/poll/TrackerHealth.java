package com.torrentizer.poll;

/** Health of one tracker: consecutive failures drive a progressive backoff and finally disable it. */
public final class TrackerHealth {
    public enum State { UNKNOWN, OK, BACKOFF, DISABLED }

    public record Snapshot(State state, int failures, long nextAttemptAt, long lastOkAt, String lastError) {}

    private int failures;
    private long nextAttemptAt;
    private long lastOkAt;
    private String lastError;
    private boolean disabled;

    public TrackerHealth() {}

    public TrackerHealth(Snapshot s) {
        failures = s.failures();
        nextAttemptAt = s.nextAttemptAt();
        lastOkAt = s.lastOkAt();
        lastError = s.lastError();
        disabled = s.state() == State.DISABLED;
    }

    /** base * 2^(failures-1), capped at max. */
    public static long backoffMs(int failures, PollSettings s) {
        if (failures <= 0) return 0;
        long ms = s.backoffBaseMs();
        for (int i = 1; i < failures && ms < s.backoffMaxMs(); i++) ms *= 2;
        return Math.min(ms, s.backoffMaxMs());
    }

    public synchronized boolean canPoll(long now) {
        return !disabled && now >= nextAttemptAt;
    }

    public synchronized boolean disabled() { return disabled; }

    public synchronized long nextAttemptAt() { return nextAttemptAt; }

    public synchronized void success(long now) {
        failures = 0;
        nextAttemptAt = 0;
        lastOkAt = now;
        lastError = null;
    }

    public synchronized void failure(long now, String error, PollSettings s) {
        failures++;
        lastError = error;
        if (failures >= s.maxFailures()) disabled = true;
        nextAttemptAt = now + backoffMs(failures, s);
    }

    public synchronized void enable() {
        disabled = false;
        failures = 0;
        nextAttemptAt = 0;
    }

    public synchronized Snapshot snapshot(long now) {
        State st = disabled ? State.DISABLED : failures > 0 ? State.BACKOFF : lastOkAt > 0 ? State.OK : State.UNKNOWN;
        return new Snapshot(st, failures, nextAttemptAt, lastOkAt, lastError);
    }
}
