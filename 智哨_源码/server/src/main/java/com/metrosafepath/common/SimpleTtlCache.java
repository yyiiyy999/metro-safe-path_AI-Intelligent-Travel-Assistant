package com.metrosafepath.common;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * O13 慢接口治理：零依赖的轻量 TTL 结果缓存。
 * 用于模型自检、风险周报、坑人车次等计算/聚合密集型接口，
 * 相同参数在 TTL 内直接返回缓存结果，显著降低重复请求的 P95。
 * 容量有上限，超过时清理过期项，避免无界增长。
 */
public final class SimpleTtlCache {

    private final ConcurrentHashMap<String, Entry> store = new ConcurrentHashMap<>();
    private final long ttlMs;
    private final int maxEntries;

    public SimpleTtlCache(long ttlSeconds, int maxEntries) {
        this.ttlMs = ttlSeconds * 1000L;
        this.maxEntries = maxEntries;
    }

    @SuppressWarnings("unchecked")
    public <T> T get(String key) {
        Entry e = store.get(key);
        if (e == null) return null;
        if (System.currentTimeMillis() - e.at > ttlMs) {
            store.remove(key, e);
            return null;
        }
        return (T) e.value;
    }

    public void put(String key, Object value) {
        if (store.size() >= maxEntries) evictExpired();
        store.put(key, new Entry(value, System.currentTimeMillis()));
    }

    public void clear() {
        store.clear();
    }

    public int size() {
        evictExpired();
        return store.size();
    }

    private void evictExpired() {
        long now = System.currentTimeMillis();
        for (Map.Entry<String, Entry> e : store.entrySet()) {
            if (now - e.getValue().at > ttlMs) store.remove(e.getKey(), e.getValue());
        }
    }

    private static final class Entry {
        final Object value;
        final long at;
        Entry(Object value, long at) { this.value = value; this.at = at; }
    }
}
