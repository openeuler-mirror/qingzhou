package qingzhou.store;

public interface StoreFactory {
    Store getStore(String storeName);

    CacheStore getCacheStore(String storeName);
}
