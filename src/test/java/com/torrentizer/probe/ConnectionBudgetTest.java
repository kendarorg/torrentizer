package com.torrentizer.probe;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ConnectionBudgetTest {
    static final ConnectionBudget.Policy ADAPTIVE = new ConnectionBudget.Policy(true, 20, 100);
    static final long W = ConnectionBudget.WINDOW_MS;

    /** Records n attempts of which the given share fails. */
    static void attempts(ConnectionBudget b, int n, double failShare) {
        int fails = (int) Math.round(n * failShare);
        for (int i = 0; i < n; i++) b.record(i >= fails);
    }

    static void fill(ConnectionBudget b, int configured, int n) {
        for (int i = 0; i < n; i++) assertTrue(b.tryAcquire(configured));
    }

    @Test void fixedPolicyUsesTheConfiguredLimit() {
        ConnectionBudget b = new ConnectionBudget();
        assertEquals(5, b.limit(5));
        fill(b, 5, 5);
        assertFalse(b.tryAcquire(5));
        b.release();
        assertTrue(b.tryAcquire(5));
        attempts(b, 1000, 1.0);
        assertFalse(b.adjust(10 * W, 5));
        assertEquals(5, b.limit(5));
    }

    @Test void adaptiveStartsAtTheConfiguredLimitClampedToTheBounds() {
        ConnectionBudget b = new ConnectionBudget();
        b.configure(ADAPTIVE, 50);
        assertEquals(50, b.limit(50));
        b.configure(new ConnectionBudget.Policy(true, 60, 100), 50);
        assertEquals(60, b.limit(50));
    }

    @Test void shrinksWhenNearlyEveryAttemptFailsDownToTheMinimum() {
        ConnectionBudget b = new ConnectionBudget();
        b.configure(ADAPTIVE, 50);
        long t = 1000;
        assertFalse(b.adjust(t, 50)); // opens the first window
        int prev = 50;
        for (int i = 0; i < 20; i++) {
            attempts(b, 100, 0.99);
            t += W;
            b.adjust(t, 50);
            assertTrue(b.limit(50) <= prev);
            prev = b.limit(50);
        }
        assertEquals(20, prev);
    }

    @Test void growsWhileAttemptsWorkAndTheBudgetIsInUseUpToTheMaximum() {
        ConnectionBudget b = new ConnectionBudget();
        b.configure(ADAPTIVE, 50);
        long t = 1000;
        b.adjust(t, 50);
        for (int i = 0; i < 20; i++) {
            fill(b, 1000, b.limit(50) - b.inUse()); // budget fully used
            attempts(b, 100, 0.3);
            t += W;
            b.adjust(t, 50);
        }
        assertEquals(100, b.limit(50));
    }

    @Test void doesNotGrowWhenTheBudgetIsMostlyIdle() {
        ConnectionBudget b = new ConnectionBudget();
        b.configure(ADAPTIVE, 50);
        b.adjust(1000, 50);
        fill(b, 50, 5);
        attempts(b, 100, 0.1);
        assertFalse(b.adjust(1000 + W, 50));
        assertEquals(50, b.limit(50));
    }

    @Test void holdsWhenTheFailureRateIsTypicalForDeadPeersOrSamplesAreFew() {
        ConnectionBudget b = new ConnectionBudget();
        b.configure(ADAPTIVE, 50);
        b.adjust(1000, 50);
        fill(b, 50, 50);
        attempts(b, 100, 0.85);
        assertFalse(b.adjust(1000 + W, 50));
        attempts(b, ConnectionBudget.MIN_SAMPLES - 1, 1.0);
        assertFalse(b.adjust(1000 + 2 * W, 50));
        assertEquals(50, b.limit(50));
    }

    @Test void evaluatesOncePerWindow() {
        ConnectionBudget b = new ConnectionBudget();
        b.configure(ADAPTIVE, 50);
        b.adjust(1000, 50);
        attempts(b, 100, 1.0);
        assertFalse(b.adjust(1000 + W - 1, 50));
        assertTrue(b.adjust(1000 + W, 50));
        assertEquals(40, b.limit(50));
        assertEquals(1.0, b.status(50).failureRate());
    }

    @Test void switchingToFixedReturnsToTheConfiguredLimit() {
        ConnectionBudget b = new ConnectionBudget();
        b.configure(ADAPTIVE, 50);
        b.adjust(1000, 50);
        attempts(b, 100, 1.0);
        b.adjust(1000 + W, 50);
        assertEquals(40, b.limit(50));
        b.configure(ConnectionBudget.Policy.FIXED, 70);
        assertEquals(70, b.limit(70));
    }

    @Test void adaptiveSettingsRoundTripAndValidation() {
        AdaptiveSettings d = AdaptiveSettings.defaults();
        assertEquals(d, AdaptiveSettings.fromMap(d.toMap()));
        assertFalse(AdaptiveSettings.fromMap(Map.of("connectionsAdaptive", "false")).adaptive());
        assertThrows(IllegalArgumentException.class, () -> AdaptiveSettings.fromMap(Map.of("connectionsMin", "500", "connectionsMax", "100")));
        assertThrows(IllegalArgumentException.class, () -> AdaptiveSettings.fromMap(Map.of("connectionsMin", "0")));
        assertThrows(IllegalArgumentException.class, () -> AdaptiveSettings.fromMap(Map.of("connectionsAdaptive", "maybe")));
    }
}
