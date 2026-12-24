package qingzhou.api.action;

/**
 * 应用概览页的能力：把本应用其他监视模型的数据分区放在同一页展示。
 * <p>
 * 实现本接口的模型作为应用的概览页；模型仍可实现 {@link Monitor} 提供概览自身的监视字段，
 * 不实现时概览页只有被引用的分区。
 */
public interface Overview {
    /**
     * 组成概览的监视模型 code，数组顺序即页面上的排列顺序。
     * <p>
     * 被引用的模型须属于本应用并具备监视能力：实现 {@link Monitor}（一条数据）或声明行级
     * {@code monitor} 动作（多条记录）。引用无效时只影响对应的分区，不影响应用启动。
     */
    String[] monitorModels();
}
