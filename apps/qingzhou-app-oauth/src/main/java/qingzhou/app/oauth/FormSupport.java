package qingzhou.app.oauth;

import qingzhou.api.Request;

/**
 * 表单动作的公共适配：把业务校验失败转成表单可读错误。
 * <p>
 * 内置动作由驱动反射调用，模型未获得 Request 参数，{@link qingzhou.api.ModelBase#getCurrentRequest()} 在默认动作中为空；
 * 由应用过滤器在请求线程上绑定，供默认动作写回成功/失败消息。
 */
final class FormSupport {
    private static final String SAVE_FAILED_PREFIX = "保存失败：";
    private static final ThreadLocal<Request> CURRENT_REQUEST = new ThreadLocal<>();

    private FormSupport() {
    }

    static void bind(Request request) {
        CURRENT_REQUEST.set(request);
    }

    static void unbind() {
        CURRENT_REQUEST.remove();
    }

    static void save(Operation operation) throws Exception {
        Request request = CURRENT_REQUEST.get();
        if (request == null) throw new IllegalStateException("表单保存必须在请求线程内执行");
        try {
            operation.run();
            request.getResponse().success(true).message("保存成功");
        } catch (IllegalArgumentException e) {
            // error() 未显式设置状态码时默认 400，而控制台表单只展示 2xx 响应的 msg（400 仅识别字段级错误格式），
            // 原因会被页面丢弃；此处显式回到 200，让失败原因随 msg 展示
            String reason = e.getMessage() == null ? e.toString() : e.getMessage();
            request.getResponse().status(200).error(SAVE_FAILED_PREFIX + reason);
        }
    }

    interface Operation {
        void run() throws Exception;
    }
}
