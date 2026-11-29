package qingzhou.store.impl;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import qingzhou.store.Store;

public class MemoryStore implements Store {
    private final Map<String, String> data = new ConcurrentHashMap<>();

    @Override
    public void put(String key, String value) {
        // 覆盖写不改变条目数：只有新增 key 才推进计数
        if (data.put(key, value) == null) StoreMetrics.memoryEntryAdded();
    }

    @Override
    public String get(String key) {
        return data.get(key);
    }

    @Override
    public void delete(String key) {
        if (data.remove(key) != null) StoreMetrics.memoryEntryRemoved();
    }

    @Override
    public boolean contains(String key) {
        return data.containsKey(key);
    }

    @Override
    public Set<String> keys() {
        return new HashSet<>(data.keySet());
    }
}
