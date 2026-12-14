package qingzhou.store.impl;

// 带 TTL 的存储实现提供的周期性过期清理入口，由 StoreFactoryImpl 持有的定时执行器统一调用
public interface Sweepable {
    void sweepExpired();
}
