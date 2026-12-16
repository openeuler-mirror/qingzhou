package qingzhou.engine.detection;

import java.util.List;

/**
 * 平台侧探测策略：找不找、去哪找、多久找。键名、默认值与校验只在此定义，
 * 经实例 conf/qingzhou.properties 的 jvm.arg 以 -D 系统属性注入，重启生效，对所有启用探测的应用生效。
 * <p>
 * 与 {@link DetectionAttributes} 的分工：应用清单声明身份判据与自身收编范围（怎么认出我、收编什么），
 * 扫描根、来源开关与周期属于部署策略，归本类。
 */
public final class DetectionPolicy {
    private static final DetectionPolicy INSTANCE = new DetectionPolicy();

    // 仅允许同包的收敛器持有，经构造参数传给探测器：策略进程内只解析一次
    static DetectionPolicy getInstance() {
        return INSTANCE;
    }

    private static final String INTERVAL_SECONDS = "qingzhou.detect.interval";
    private static final String DIR_SCAN_ENABLED = "qingzhou.detect.dir_scan_enabled";
    private static final String PROCESS_SCAN_ENABLED = "qingzhou.detect.process_scan_enabled";
    private static final String SCAN_ROOTS = "qingzhou.detect.scan_roots";

    private final long intervalSeconds;
    private final boolean isDirScanEnabled;
    private final boolean isProcessScanEnabled;
    private final List<String> scanRoots;

    private DetectionPolicy() {
        intervalSeconds = Long.parseLong(System.getProperty(INTERVAL_SECONDS, "5"));
        isDirScanEnabled = Boolean.parseBoolean(System.getProperty(DIR_SCAN_ENABLED, "true"));
        isProcessScanEnabled = Boolean.parseBoolean(System.getProperty(PROCESS_SCAN_ENABLED, "true"));
        scanRoots = DetectionAttributes.splitCsv(System.getProperty(SCAN_ROOTS, "user.home,/usr/local,/opt"));
    }

    public long intervalSeconds() {
        return intervalSeconds;
    }

    /**
     * 扫描根来源开关：是否枚举扫描根及其一级子目录；环境变量来源读显式配置，不受此开关约束。
     */
    public boolean isDirScanEnabled() {
        return isDirScanEnabled;
    }

    /**
     * 进程类来源开关：进程命令行与 Spring Boot 产物两路候选是否参与。
     */
    public boolean isProcessScanEnabled() {
        return isProcessScanEnabled;
    }

    public List<String> scanRoots() {
        return scanRoots;
    }
}