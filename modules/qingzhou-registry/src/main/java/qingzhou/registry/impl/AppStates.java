package qingzhou.registry.impl;

import qingzhou.api.AppContext;
import qingzhou.dto.meta.App;
import qingzhou.registry.AppStubLocal;

/**
 * 应用运行状态的唯一判定：应用中心徽标、台账接口与监视采集共用同一口径，
 * 避免出现"界面显示未运行、采集仍在调用它"这类分叉。
 */
public final class AppStates {
    private static final String RUNNING = "running";
    private static final String NOT_FOUND = "notFound";
    private static final String NOT_RUNNING = "notRunning";

    private AppStates() {
    }

    // 非探测型应用（随平台常驻，如 demo、oauth）没有目标进程，恒为运行中；
    // 探测型按「是否找到安装路径、是否有进程号」判定：路径缺失为未安装，路径在而进程号缺失为未运行。
    // 进程号：本地实例取自运行时上下文（上下文未建立时没有进程号），远端实例随注册报文上报，直接从元数据取。
    public static String getState(App app, AppStubLocal appStubLocal, boolean online) {
        if (!online) return NOT_RUNNING;

        if (!app.detectionEnabled) return RUNNING;

        if (app.detectedPath == null || app.detectedPath.isEmpty()) return NOT_FOUND;

        Long detectedPid;
        if (appStubLocal != null) {
            AppContext appContext = appStubLocal.getAppContext();
            // 上下文未建立时没有进程号，按未运行处理
            detectedPid = appContext == null ? null : appContext.getDetectedPid();
        } else {
            detectedPid = app.detectedPid;
        }
        return detectedPid == null ? NOT_RUNNING : RUNNING;
    }

    public static boolean isRunning(App app, AppStubLocal appStubLocal) {
        return RUNNING.equals(getState(app, appStubLocal, true));
    }
}
