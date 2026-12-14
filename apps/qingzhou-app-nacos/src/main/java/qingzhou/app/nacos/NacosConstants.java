package qingzhou.app.nacos;

/**
 * Nacos 应用常量：默认值、Open API 路径与失败提示。
 */
public final class NacosConstants {
    private NacosConstants() {
    }

    // 默认值
    public static final String PUBLIC_NAMESPACE = "public";
    public static final String EMPTY_NAMESPACE = "";
    public static final String DEFAULT_GROUP = "DEFAULT_GROUP";
    public static final String DEFAULT_CLUSTER = "DEFAULT";
    public static final String DEFAULT_CONFIG_TYPE = "properties";
    public static final double DEFAULT_WEIGHT = 1.0;

    // API 路径：服务端状态与监控（2.x）
    public static final String SERVER_STATE_PATH = "/nacos/v1/console/server/state";
    public static final String OPERATOR_METRICS_PATH = "/nacos/v1/ns/operator/metrics";
    public static final String CLUSTER_NODES_PATH = "/nacos/v1/core/cluster/nodes";
    public static final String HEALTH_READINESS_PATH = "/nacos/v1/console/health/readiness";
    public static final String HEALTH_LIVENESS_PATH = "/nacos/v1/console/health/liveness";

    // API 路径：配置（2.x）
    public static final String CONFIGS_PATH = "/nacos/v1/cs/configs";

    // API 路径：服务与实例（2.x）
    public static final String CATALOG_SERVICES_PATH = "/nacos/v1/ns/catalog/services";
    public static final String CATALOG_INSTANCES_PATH = "/nacos/v1/ns/catalog/instances";
    public static final String SERVICE_DETAIL_PATH = "/nacos/v1/ns/service";
    public static final String INSTANCE_LIST_PATH = "/nacos/v1/ns/instance/list";
    public static final String INSTANCE_PATH = "/nacos/v1/ns/instance";
    public static final String SERVICE_PATH = "/nacos/v1/ns/service";

    // API 路径：命名空间（2.x）
    public static final String NAMESPACES_PATH = "/nacos/v1/console/namespaces";

    // API 路径：3.x 运维 API（3.2 起 v1/v2 已从主发行包移除，只能走这里）
    public static final String V3_STATE_PATH = "/nacos/v3/admin/core/state";
    public static final String V3_READINESS_PATH = "/nacos/v3/admin/core/state/readiness";
    public static final String V3_LIVENESS_PATH = "/nacos/v3/admin/core/state/liveness";
    public static final String V3_CLUSTER_NODES_PATH = "/nacos/v3/admin/core/cluster/node/list";
    public static final String V3_NAMESPACE_PATH = "/nacos/v3/admin/core/namespace";
    public static final String V3_NAMESPACES_PATH = "/nacos/v3/admin/core/namespace/list";
    public static final String V3_CONFIG_PATH = "/nacos/v3/admin/cs/config";
    public static final String V3_CONFIG_LIST_PATH = "/nacos/v3/admin/cs/config/list";
    public static final String V3_SERVICE_PATH = "/nacos/v3/admin/ns/service";
    public static final String V3_SERVICE_LIST_PATH = "/nacos/v3/admin/ns/service/list";
    public static final String V3_INSTANCE_PATH = "/nacos/v3/admin/ns/instance";
    public static final String V3_INSTANCE_LIST_PATH = "/nacos/v3/admin/ns/instance/list";

    // 3.x 令牌请求头，避免 token 出现在 URL 与访问日志里
    public static final String HEADER_ACCESS_TOKEN = "accessToken";

    // 失败提示
    public static final String ERROR_PUBLIC_NAMESPACE_READONLY = "public 命名空间不允许修改或删除";
    public static final String ERROR_NAMESPACE_NOT_EXISTS = "命名空间不存在";
    public static final String ERROR_CONFIG_PUBLISH_FAILED = "发布配置";
    public static final String ERROR_CONFIG_UPDATE_FAILED = "更新配置";
    public static final String ERROR_CONFIG_DELETE_FAILED = "删除配置";
    public static final String ERROR_SERVICE_REGISTER_FAILED = "注册服务";
    public static final String ERROR_SERVICE_DELETE_FAILED = "删除服务";
    public static final String ERROR_NAMESPACE_CREATE_FAILED = "创建命名空间";
    public static final String ERROR_NAMESPACE_UPDATE_FAILED = "更新命名空间";
    public static final String ERROR_NAMESPACE_DELETE_FAILED = "删除命名空间";
    public static final String ERROR_INSTALL_NOT_FOUND = "未探测到 Nacos 安装目录";
    public static final String ERROR_V3_AUTH_DENIED = "Nacos 3.x 管理接口需要鉴权：请在实例 conf/application.properties 中配置 "
            + "nacos.core.auth.server.identity.key/value（应用会自动读取并作为请求头携带），"
            + "或关闭 nacos.core.auth.admin.enabled；使用 ldap 等外部鉴权插件时需另行适配。";
}
