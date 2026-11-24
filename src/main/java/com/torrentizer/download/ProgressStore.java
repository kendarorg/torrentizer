package com.torrentizer.download;

import com.torrentizer.storage.Store;

/** Where verified-piece progress survives a restart. Writes are queued, never awaited by the download threads. */
public interface ProgressStore {
    /** Queues the bitfield (wire order) of verified pieces. */
    void save(String hash, byte[] verifiedBits);

    /** The saved bitfield, or null. Blocks on the database: call from platform threads only. */
    byte[] load(String hash);

    void delete(String hash);

    /** Progress kept in the SQLite storage layer. */
    static ProgressStore of(Store store, java.util.function.LongSupplier clock) {
        return new ProgressStore() {
            @Override public void save(String hash, byte[] bits) { store.saveProgress(hash, bits, clock.getAsLong()); }
            @Override public byte[] load(String hash) { return store.loadProgress(hash); }
            @Override public void delete(String hash) { store.deleteProgress(hash); }
        };
    }

    ProgressStore NONE = new ProgressStore() {
        @Override public void save(String hash, byte[] bits) {}
        @Override public byte[] load(String hash) { return null; }
        @Override public void delete(String hash) {}
    };
}
