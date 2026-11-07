package com.hyfuse.bridge;
import com.hyfuse.bridge.sense.BrainStore;
import com.hyfuse.bridge.sense.MemoryStore;
/** Test stub: real MemoryStore in a temp file, stub BrainStore. */
public final class HyFuseClient {
    private static MemoryStore store;
    public static synchronized MemoryStore memoryStore() {
        if (store == null) store = new MemoryStore(java.nio.file.Path.of(System.getProperty("java.io.tmpdir"), "hyfuse-stub-memory.json"));
        store.loadIfNeeded();
        return store;
    }
    public static BrainStore brainStore() { return new BrainStore(); }
    public static String currentServerId() { return null; }
}
