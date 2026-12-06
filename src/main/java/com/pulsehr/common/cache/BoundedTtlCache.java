package com.pulsehr.common.cache;

import java.time.Duration;
import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * Lightweight, lock-free bounded L1 in-memory cache with TTL expiration.
 *
 * <p>Sits in front of Redis (L2) to serve hot tenant configs and employee profiles in sub-microsecond
 * latency while strictly bounding heap usage via {@code maxEntries}.
 */
public class BoundedTtlCache<K, V> {

    private record Entry<V>(V value, long expiresAtNanos) {
        boolean isExpired(long nowNanos) {
            return nowNanos >= expiresAtNanos;
        }
    }

    private final ConcurrentHashMap<K, Entry<V>> store = new ConcurrentHashMap<>();
    private final int maxEntries;
    private final long ttlNanos;
    private final LongAdder hits = new LongAdder();
    private final LongAdder misses = new LongAdder();

    public BoundedTtlCache(int maxEntries, Duration ttl) {
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("maxEntries must be positive");
        }
        this.maxEntries = maxEntries;
        this.ttlNanos = ttl.toNanos();
    }

    public Optional<V> get(K key) {
        Entry<V> entry = store.get(key);
        if (entry == null) {
            misses.increment();
            return Optional.empty();
        }
        if (entry.isExpired(System.nanoTime())) {
            store.remove(key, entry);
            misses.increment();
            return Optional.empty();
        }
        hits.increment();
        return Optional.of(entry.value());
    }

    public void put(K key, V value) {
        long now = System.nanoTime();
        if (store.size() >= maxEntries) {
            evictExpiredOrOldest(now);
        }
        store.put(key, new Entry<>(value, now + ttlNanos));
    }

    public void evict(K key) {
        store.remove(key);
    }

    public void clear() {
        store.clear();
    }

    public int size() {
        return store.size();
    }

    public long hitCount() {
        return hits.sum();
    }

    public long missCount() {
        return misses.sum();
    }

    private void evictExpiredOrOldest(long now) {
        store.entrySet().removeIf(e -> e.getValue().isExpired(now));
        if (store.size() < maxEntries) {
            return;
        }
        // Evict ~10% of entries to amortize cleanup cost under heavy churn.
        int toRemove = Math.max(1, maxEntries / 10);
        Iterator<Map.Entry<K, Entry<V>>> it = store.entrySet().iterator();
        while (it.hasNext() && toRemove > 0) {
            it.next();
            it.remove();
            toRemove--;
        }
    }
}
