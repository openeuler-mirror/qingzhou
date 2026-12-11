package qingzhou.store;

import java.io.File;

public interface StoreFactory {
    Store getStore(String storeName);

    /**
     * 临时协调数据的存储，调用方无需判断后端是否支持：redis 后端跨节点共享，
     * memory/file 后端退化为进程内实现（语义等价于进程内限流，绝不抛不支持异常）。
     */
    CacheStore cache(String cacheName);

    Store buildMemoryStore();

    Store buildFileStore(File baseDir);
}
