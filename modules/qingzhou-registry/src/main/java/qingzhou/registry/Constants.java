package qingzhou.registry;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

public interface Constants {
    // 本 bundle 全部 MetricProvider 共用的出口标识：三处组件声明须一致，分叉即同名序列在渲染边界被拦
    String METRIC_PROVIDER_ID = "registry";

    // 平台内部动作码
    String ACTION_CODE_ADD = "add";
    String ACTION_CODE_UPDATE = "update";
    String ACTION_CODE_SHOW = "show";
    String ACTION_CODE_DELETE = "delete";
    String ACTION_CODE_PAGE = "page";
    String ACTION_CODE_CURRENT = "current";
    String ACTION_CODE_MONITOR = "monitor";
    String ACTION_CODE_OVERVIEW = "overview";
    String ACTION_CODE_NAMESPACE = "namespace";
    String ACTION_CODE_FILE = "file";
    String ACTION_CODE_DOWNLOAD = "download";

    // 只读动作不审计：web 通道与 AI 工具通道共用此口径，避免两处各维护一份白名单
    Set<String> READ_ONLY_ACTIONS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            ACTION_CODE_PAGE, ACTION_CODE_SHOW, ACTION_CODE_MONITOR, ACTION_CODE_OVERVIEW,
            ACTION_CODE_FILE, ACTION_CODE_CURRENT)));

    // 单应用图标原文上限：应用侧编码前按此丢弃，中心侧按 Base64 膨胀 4/3 换算后校验，两侧共用同一个值
    int MAX_ICON_BYTES = 64 * 1024;

    // 本实例编号：中心自身在实例列表中的固定标识（RegistryImpl 与实例中心页面共用）
    String LOCAL_INSTANCE_ID = "-";

    String REQUEST_PARAMETER_IDS = "ids";
    String WEB_REQUEST_PARAMETER_PAGE_NUM = "pageNum";
    String WEB_REQUEST_PARAMETER_PAGE_SIZE = "pageSize";
    String WEB_RESPONSE_PARAMETER_PAGE_NUM = "pageNum";
    String WEB_RESPONSE_PARAMETER_PAGE_SIZE = "pageSize";
    String WEB_RESPONSE_PARAMETER_TOTAL_SIZE = "totalSize";

    String REMOTE_REGISTER_URI = "/register";
    String REMOTE_INVOKE_URI = "/invoke";
    String REMOTE_UPLOAD_URI = "/upload";
    String REMOTE_METRICS_URI = "/metrics";
    String REMOTE_PARAMETER_DOMAIN_ID = "d";
    String REMOTE_PARAMETER_INSTANCE_ID = "i";
    String REMOTE_PARAMETER_FILE_KEY = "f";
    String REMOTE_PARAMETER_FILE_OFFSET = "o";
    String REMOTE_UPLOAD_TEMP_KEY_FILE_SP = "=";
    String REMOTE_UPLOAD_MULTIPLE_FILE_SP = ",";
}
