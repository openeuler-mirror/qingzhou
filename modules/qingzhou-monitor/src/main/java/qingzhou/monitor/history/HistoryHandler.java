package qingzhou.monitor.history;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.http.server.HttpHandler;
import qingzhou.http.server.HttpRequest;
import qingzhou.http.server.HttpResponse;
import qingzhou.json.Json;

/**
 * 监视中心页面的数据接口：GET /history?from=<毫秒时间戳>&to=<毫秒时间戳>&lang=<语言>
 * 一次返回最近一次采集的当前值和时间范围内的历史，只读内存中的结果，不在请求线程里采集。
 * lang 缺省或未识别时回退简体中文；实时接口 /metrics 不受影响。
 * history=false 时只返回当前值：页面先用它渲染，再补取历史，首屏不必等历史传完。
 */
@Component(property = {HttpHandler.HANDLE_PATH + "=/history"})
public class HistoryHandler implements HttpHandler {
    @Reference
    private HistoryMetricsCollector collector;
    @Reference
    private Json json;

    @Override
    public void handle(HttpRequest request, HttpResponse response) throws Exception {
        long to = parse(request.getParameter("to"), System.currentTimeMillis());
        long from = parse(request.getParameter("from"), to - 30 * 60 * 1000L);
        if (from >= to) {
            response.status(400).send("\"from\" must be earlier than \"to\"");
            return;
        }
        String lang = request.getParameter("lang");
        boolean withHistory = !"false".equalsIgnoreCase(request.getParameter("history"));
        response.contentTypeJsonUtf8()
                .send(json.toJson(collector.history(from, to, lang, withHistory)));
    }

    private static long parse(String raw, long defaultValue) {
        if (raw == null || raw.trim().isEmpty()) return defaultValue;
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }
}
