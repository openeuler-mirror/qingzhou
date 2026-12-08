package qingzhou.monitor;

import java.util.Map;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.http.server.HttpHandler;
import qingzhou.http.server.HttpRequest;
import qingzhou.http.server.HttpResponse;
import qingzhou.json.Json;

/**
 * 监视中心页面的数据接口：GET /history?from=<毫秒时间戳>&to=<毫秒时间戳>
 * 一次返回最近一次采集的当前值和时间范围内的历史，只读内存中的结果，不在请求线程里采集。
 * 实时接口 /metrics 不受影响。
 */
@Component(property = {
        HttpHandler.HANDLE_PATH + "=/history",
        HttpHandler.HANDLE_METHODS + "=GET"})
public class HistoryHandler implements HttpHandler {
    // 单个序列一次最多返回的点数：页面按时间范围取数，点太多时由后端抽稀
    static final int MAX_POINTS = 300;

    @Reference
    private MetricsCollector collector;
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
        response.contentTypeJsonUtf8().send(json.toJson(collector.history(from, to, MAX_POINTS)));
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
