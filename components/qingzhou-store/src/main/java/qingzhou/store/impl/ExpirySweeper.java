package qingzhou.store.impl;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 外置的共享定时执行器：进程内缓存的 TTL 过期清理统一由它驱动，单线程避免各 store 自建线程。
 * 生命周期归 StoreFactoryImpl：激活时创建、停用时关闭。
 */
final class ExpirySweeper {
    private final ScheduledExecutorService executor;

    ExpirySweeper() {
        executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "store-expiry-sweep");
            t.setDaemon(true);
            return t;
        });
    }

    // fixedDelay 而非 fixedRate：单轮清扫耗时超过间隔时顺延，不会在队列里堆积
    void schedule(Runnable task, long intervalMillis) {
        executor.scheduleWithFixedDelay(task, intervalMillis, intervalMillis, TimeUnit.MILLISECONDS);
    }

    void shutdown() {
        executor.shutdownNow();
    }
}
