package qingzhou.ai.skill.health.check;

import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Reference;
import qingzhou.http.server.HttpHandler;
import qingzhou.http.server.HttpRequest;
import qingzhou.http.server.HttpResponse;
import qingzhou.logger.Logger;
import qingzhou.store.StoreFactory;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 巡检报告预览：GET /ai/inspection/report/{id}，按 id 从巡检报告专用的 Store 取回 HTML 原样输出。
 * <p>
 * 路径本身就绑定到唯一的 store，前端只凭 id 即可访问，不必知道报告存放在哪个 store。
 * <p>
 * 报告内容由模型生成，属不可信 HTML：同样有登陆态可用的同源页面，必须用 CSP 沙箱隔离成不透明来源，
 * 否则报告里的脚本能以当前用户身份读写平台接口。
 */
@Component(property = {
        HttpHandler.HANDLE_PATH + "=" + HealthCheckSkill.PATH,
        HttpHandler.HANDLE_PATH_ABSOLUTE + "=true",
        HttpHandler.HANDLE_METHODS + "=GET"},
        service = HttpHandler.class)
public class InspectionReportPreview implements HttpHandler {
    private static final String HTML = "text/html; charset=UTF-8";
    private static final String TEXT = "text/plain; charset=UTF-8";
    // 沙箱来源 + 只放行内联样式与 data 图片：报告不需要脚本，也不该能发起任何请求
    private static final String CSP = "sandbox; default-src 'none'; style-src 'unsafe-inline'; img-src data:; font-src data:";

    @Reference
    private StoreFactory storeFactory;
    @Reference
    private Logger logger;

    private volatile ThreadPoolExecutor readers;

    @Activate
    void activate() {
        // 读盘不能占用网络 IO 线程：file 后端每次预览都要读一个文件，直接读会阻塞同一条 IO 线程上的全部连接
        readers = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(32), runnable -> {
            Thread thread = new Thread(runnable, "inspection-report-preview");
            thread.setDaemon(true);
            return thread;
        }, new ThreadPoolExecutor.AbortPolicy());
    }

    @Deactivate
    void deactivate() {
        ThreadPoolExecutor pool = readers;
        if (pool != null) pool.shutdownNow();
    }

    @Override
    public void handle(HttpRequest request, HttpResponse response) throws Exception {
        String id = HealthCheckSkill.idOf(request.getPath());
        if (id == null) {
            response.status(404).contentType(TEXT).send("巡检报告不存在");
            return;
        }

        response.async();
        try {
            readers.execute(() -> write(response, id));
        } catch (RejectedExecutionException e) {
            response.status(503).contentType(TEXT).send("服务繁忙，请稍后重试");
            response.finish();
        }
    }

    private void write(HttpResponse response, String id) {
        try {
            String html;
            try {
                html = storeFactory.getStore(HealthCheckSkill.STORE_NAME).get(id);
            } catch (RuntimeException e) {
                // 存储层异常不外泄细节，客户端只需要知道失败
                logger.warn("读取巡检报告失败: " + id, e);
                response.status(500).contentType(TEXT).send("读取巡检报告失败");
                return;
            }
            if (html == null) {
                response.status(404).contentType(TEXT).send("巡检报告不存在");
                return;
            }
            response.header("Content-Security-Policy", CSP)
                    .contentType(HTML)
                    .send(html);
        } catch (RuntimeException e) {
            logger.warn("输出巡检报告失败: " + id, e);
        } finally {
            response.finish();
        }
    }

}
