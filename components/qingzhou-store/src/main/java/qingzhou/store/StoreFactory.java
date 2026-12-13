package qingzhou.store;

public interface StoreFactory {
    Store getStore(String storeName);

    Cache getCache(String cacheName);
}
