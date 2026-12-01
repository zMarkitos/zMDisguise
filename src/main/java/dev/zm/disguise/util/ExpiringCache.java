package dev.zm.disguise.util;

import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Small bounded cache with per-entry TTL and eviction.
 *
 * Designed for hot paths: reads are lock-free, expired entries are removed
 * lazily on access and periodically by {@link #cleanup()}. The map is bounded so
 * an attacker cannot grow it indefinitely with random names.
 */
public final class ExpiringCache<K, V> {

    private static final class Entry<V> {
        final V value;
        final long expiresAt;

        Entry(V value, long expiresAt) {
            this.value = value;
            this.expiresAt = expiresAt;
        }
    }

    private final Map<K, Entry<V>> entries = new ConcurrentHashMap<>();
    private final long ttlMillis;
    private final int maxSize;
    private final AtomicLong lastCleanup = new AtomicLong();

    public ExpiringCache(long ttlMillis, int maxSize) {
        this.ttlMillis = Math.max(1L, ttlMillis);
        this.maxSize = Math.max(1, maxSize);
    }

    public V get(K key) {
        if (key == null) return null;
        Entry<V> entry = entries.get(key);
        if (entry == null) return null;
        if (entry.expiresAt <= System.currentTimeMillis()) {
            entries.remove(key, entry);
            return null;
        }
        return entry.value;
    }

    public V getOrLoad(K key, Supplier<V> loader) {
        V cached = get(key);
        if (cached != null) return cached;
        V loaded = loader.get();
        if (loaded != null) put(key, loaded);
        return loaded;
    }

    public void put(K key, V value) {
        put(key, value, ttlMillis);
    }

    /**
     * Stores a value with a custom lifetime. Used for short-lived negative
     * entries (failed lookups) that must not block retries for the full TTL.
     */
    public void put(K key, V value, long entryTtlMillis) {
        if (key == null || value == null) return;
        if (entries.size() >= maxSize) {
            // Cheap eviction: one expired entry, otherwise one arbitrary entry.
            // Avoids an O(n) scan on every hot-path insert.
            Iterator<Map.Entry<K, Entry<V>>> it = entries.entrySet().iterator();
            while (it.hasNext()) {
                if (it.next().getValue().expiresAt <= System.currentTimeMillis()) {
                    it.remove();
                    break;
                }
            }
            if (entries.size() >= maxSize) {
                Iterator<K> keys = entries.keySet().iterator();
                if (keys.hasNext()) entries.remove(keys.next());
            }
        }
        long lifetime = Math.max(1L, entryTtlMillis);
        entries.put(key, new Entry<>(value, System.currentTimeMillis() + lifetime));
    }

    public void invalidate(K key) {
        if (key != null) entries.remove(key);
    }

    public void clear() {
        entries.clear();
    }

    public int size() {
        return entries.size();
    }

    /** Removes expired entries. Call periodically from an async task. */
    public void cleanup() {
        long now = System.currentTimeMillis();
        entries.entrySet().removeIf(e -> e.getValue().expiresAt <= now);
        lastCleanup.set(now);
    }

    public long getTtlMillis() {
        return ttlMillis;
    }
}
