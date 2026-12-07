package qingzhou.registry;

import qingzhou.api.AppContext;
import qingzhou.dto.meta.App;

public interface AppStubLocal extends AppStub {
    AppContext getAppContext();

    /**
     * 探测型应用的当前状态，每次调用现读进程号，反映最新一轮探测的结果。
     * <p>
     * 只对探测型应用生效：内置型应用没有状态，返回 null。
     * 判定规则见 {@link App#detectState(String, Long)}。
     */
    static String detectState(AppStubLocal stub) {
        App app = stub.getAppMeta().getApp();
        // 内置型应用启动时没有写入状态，保持为空
        if (app.state == null) return null;
        return App.detectState(app.detectedPath, stub.getAppContext().getDetectedPid());
    }
}
