package qingzhou.registry.impl.builtin;

import java.util.HashMap;
import java.util.Map;

import org.osgi.service.component.annotations.Component;
import qingzhou.dto.RequestImpl;
import qingzhou.registry.AppStub;

/**
 * 图标请求：图标内容随注册元数据上报，这里只从中心持有的元数据应答。
 *
 * <p>不能改为转发到应用侧：远端实例会因此多一次跨节点往返，而中心已持有同一份内容。</p>
 */
@Component
public class IconAppHandler implements BuiltinAppHandler {
    // 客户端以 /-/icon 单独读取图标：模型段 "-" 与动作 "icon" 属对外约定，改名需同步前端与本类。
    // 图标内容本身随注册元数据上报；请求是否属系统内置、能否豁免模型级校验，只看对应处理器是否注册
    private static final String BUILTIN_MODEL_CODE = "-";
    private static final String BUILTIN_ACTION_CODE_ICON = "icon";

    @Override
    public boolean matches(String modelCode, String actionCode) {
        return BUILTIN_MODEL_CODE.equals(modelCode) && BUILTIN_ACTION_CODE_ICON.equals(actionCode);
    }

    // 模型段 "-" 不在应用元数据中：仅校验应用级角色，不写模型审计
    @Override
    public boolean modelBacked() {
        return false;
    }

    // 响应形状 {icon, encoding:"base64"} 是与客户端的既有约定，改动需同步前端
    @Override
    public void handle(AppStub app, RequestImpl request) {
        request.getResponse().setActionInvoked(true);

        String iconBase64 = app.getAppMeta().getApp().iconBase64;
        if (iconBase64 == null || iconBase64.isEmpty()) {
            request.getResponse().success(false);
            return;
        }

        Map<String, String> data = new HashMap<>();
        data.put("icon", iconBase64);
        data.put("encoding", "base64");
        request.getResponse().data(data);
    }
}
