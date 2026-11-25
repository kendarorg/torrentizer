package com.torrentizer.auth;

import com.torrentizer.storage.Store;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import javax.crypto.Mac;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * One account. The password is stored as a salted PBKDF2 hash. A session is a signed cookie value "expiry.signature"; the
 * signing secret is created together with the account, so removing the account (--reset-password) or setting a new one
 * signs everybody out. Nothing is kept in memory except a short cache of the stored row, so a reset made by another
 * process (for example {@code docker compose run ... --reset-password}) takes effect within seconds.
 */
public final class AuthService {
    public static final int MIN_PASSWORD = 8;
    public static final long SESSION_MS = 30L * 24 * 3600 * 1000;
    static final int ITERATIONS = 210_000;
    private static final long CACHE_MS = 2000;
    private static final int MAX_FAILS = 5;
    private static final long LOCK_MS = 60_000;

    /** Thrown for a rejected login attempt; {@code retryAfterSec} > 0 when the client is locked out. */
    public static final class Denied extends RuntimeException {
        public final int retryAfterSec;
        public Denied(String message, int retryAfterSec) { super(message); this.retryAfterSec = retryAfterSec; }
    }

    private record Cached(Optional<Store.AuthRow> row, long at) {}
    private record Fails(int count, long lockedUntil) {}

    private final Store store;
    private final LongSupplier clock;
    private final SecureRandom random = new SecureRandom();
    private final ConcurrentHashMap<String, Fails> fails = new ConcurrentHashMap<>();
    private volatile Cached cache;

    public AuthService(Store store, LongSupplier clock) {
        this.store = store;
        this.clock = clock;
    }

    /** Whether an account exists. */
    public boolean configured() { return row().isPresent(); }

    /** Creates the account. Only possible while there is none. */
    public synchronized void setup(String username, String password) {
        String user = username == null ? "" : username.trim();
        if (user.isEmpty() || user.length() > 64) throw new IllegalArgumentException("username must be 1 to 64 characters");
        if (password == null || password.length() < MIN_PASSWORD) throw new IllegalArgumentException("password must be at least " + MIN_PASSWORD + " characters");
        if (password.length() > 256) throw new IllegalArgumentException("password is too long");
        byte[] salt = new byte[16], secret = new byte[32];
        random.nextBytes(salt);
        random.nextBytes(secret);
        Store.AuthRow r = new Store.AuthRow(user, salt, hash(password, salt, ITERATIONS), ITERATIONS, secret);
        if (!store.saveAuthIfAbsent(r, clock.getAsLong())) throw new IllegalStateException("an account already exists");
        cache = null;
    }

    /** Checks the credentials and returns the session token. {@code client} identifies the caller for the lockout (its address). */
    public String login(String username, String password, String client) {
        long now = clock.getAsLong();
        Fails f = fails.get(client);
        if (f != null && f.lockedUntil() > now) throw new Denied("too many attempts", (int) ((f.lockedUntil() - now + 999) / 1000));
        Store.AuthRow r = row().orElseThrow(() -> new IllegalStateException("no account yet"));
        // Always hash, so a wrong username takes as long as a wrong password.
        byte[] h = hash(password == null ? "" : password, r.salt(), r.iterations());
        boolean ok = MessageDigest.isEqual(h, r.hash()) & MessageDigest.isEqual(
                (username == null ? "" : username.trim()).getBytes(StandardCharsets.UTF_8), r.username().getBytes(StandardCharsets.UTF_8));
        if (!ok) {
            Fails n = fails.merge(client, new Fails(1, 0), (o, x) -> new Fails(o.count() + 1, 0));
            if (n.count() >= MAX_FAILS) {
                fails.put(client, new Fails(0, now + LOCK_MS));
                throw new Denied("too many attempts", (int) (LOCK_MS / 1000));
            }
            throw new Denied("wrong username or password", 0);
        }
        fails.remove(client);
        long expiry = now + SESSION_MS;
        return expiry + "." + sign(r.secret(), Long.toString(expiry));
    }

    /** True when the token is a live session of the current account. */
    public boolean valid(String token) {
        if (token == null) return false;
        int dot = token.indexOf('.');
        if (dot < 1) return false;
        Optional<Store.AuthRow> r = row();
        if (r.isEmpty()) return false;
        try {
            long expiry = Long.parseLong(token.substring(0, dot));
            if (expiry < clock.getAsLong()) return false;
            return MessageDigest.isEqual(sign(r.get().secret(), token.substring(0, dot)).getBytes(StandardCharsets.UTF_8),
                    token.substring(dot + 1).getBytes(StandardCharsets.UTF_8));
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /** Removes the account (used by --reset-password). */
    public static void reset(Store store) { store.clearAuth(); }

    private Optional<Store.AuthRow> row() {
        Cached c = cache;
        long now = clock.getAsLong();
        if (c != null && now - c.at() < CACHE_MS) return c.row();
        Optional<Store.AuthRow> r = store.loadAuth();
        cache = new Cached(r, now);
        return r;
    }

    private static byte[] hash(String password, byte[] salt, int iterations) {
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(new PBEKeySpec(password.toCharArray(), salt, iterations, 256)).getEncoded();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String sign(byte[] secret, String data) {
        try {
            Mac m = Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(secret, "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(m.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
