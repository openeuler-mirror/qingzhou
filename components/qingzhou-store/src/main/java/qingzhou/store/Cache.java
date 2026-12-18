package qingzhou.store;

import java.util.Set;

/**
 * 临时协调数据：限流、失败锁定、防重放这类只在一段时间内有意义的数据。
 * 与 {@link Store} 的分界是数据性质而非实现：这里的每个 key 都有存活期，过期即失效。
 * <p>
 * 实现契约（三种后端必须一致，调用方无需感知后端）：
 * <ol>
 *     <li>{@code ttlMillis} 必须为正，存活期自本次写入时刻起算；</li>
 *     <li>对同一 key 的并发调用必须具备原子性，不得出现丢更新；</li>
 *     <li>过期后的 key 在读取语义上视同不存在，不要求等待后台清扫；</li>
 *     <li>存活期不承诺跨进程重启保留：单机后端重启即清空，需要跨节点共享时部署为 redis 后端。</li>
 * </ol>
 */
public interface Cache {
    /**
     * 写入并设定存活期，覆盖已有值的同时重置存活期。
     */
    void put(String key, String value, long ttlMillis);

    /**
     * 读取当前值，不存在或已过期返回 null。
     */
    String get(String key);

    void delete(String key);

    /**
     * 原子自增，返回自增后的值。
     * 仅在 key 不存在或已过期时设置存活期，即固定的计数窗口不随每次自增滑动；
     * 已有值不可解析为整数时抛出 {@link IllegalStateException}，且不改变原值。
     */
    long incrementAndGet(String key, long ttlMillis);

    /**
     * 原子占位：仅当 key 不存在或已过期时登记成功并返回 true，否则返回 false 且不改变原值与原存活期。
     */
    boolean setIfAbsent(String key, long ttlMillis);

    /**
     * 当前未过期的 key 快照：已过期的 key 视同不存在，不得出现在结果里。
     * <p>
     * 成本与条目数成正比（redis 后端按游标分批扫描），只用于低频查询，不要在请求热路径调用。
     */
    Set<String> keys();
}
