package qingzhou.api.action;

/**
 * 应用概览页的能力：实现本接口的模型是一个概览页，模型 code 即概览的标识。
 * <p>
 * 其他模型的监视字段用 {@code @ModelField.overview} 写明进入哪个概览。框架为概览模型生成内置动作
 * {@code overview}，一次返回进入这个概览的全部字段的数据；模型同时实现 {@link Monitor} 时，
 * 它自己的监视字段也显示在概览页上。概览数据由注册中心按模型组合，逐个模型校验权限。
 */
public interface Overview {
}
