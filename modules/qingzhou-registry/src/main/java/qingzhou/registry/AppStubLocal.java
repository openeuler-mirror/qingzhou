package qingzhou.registry;

import qingzhou.api.AppContext;
import qingzhou.dto.meta.App;

public interface AppStubLocal extends AppStub {
    AppContext getAppContext();

    /**
     * 应用的当前状态，每次调用现读进程号，反映最新一轮探测的结果。
     * <p>
     * 非探测型应用固定为运行中，探测型应用按探测结果判定；判定规则见 {@link App#detectState(App, Long)}。
     */
    static String detectState(AppStubLocal stub) {
        App app = stub.getAppMeta().getApp();
        // 由旧版本驱动启动的应用没有写入状态，保持为空
        if (app.state == null) return null;
        return App.detectState(app, stub.getAppContext().getDetectedPid());
    }
}
