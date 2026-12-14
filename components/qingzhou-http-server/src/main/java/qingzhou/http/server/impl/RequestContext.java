package qingzhou.http.server.impl;

import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpResponseStatus;
import qingzhou.common.Logs;
import qingzhou.http.server.HttpHandler;
import qingzhou.logger.Logger;
import reactor.core.publisher.Mono;
import reactor.netty.http.server.HttpServerRequest;
import reactor.netty.http.server.HttpServerResponse;

/**
 * 一次请求在准入闸门与 body 处理之间传递的状态：每个 gate 只写自己负责的字段。
 */
final class RequestContext {
    private static final int MAX_LOGGED_PATH = 256; // 路径无长度上限，入日志前截断防刷盘

    final HttpServerRequest request;
    final HttpServerResponse response;
    final AtomicBoolean released = new AtomicBoolean();
    // 取得许可时的信号量快照：OSGi 热更新会重建信号量，归还必须回到取得许可的那一个，
    // 否则旧请求的归还会让新信号量超发、新配置的限流暂时失真
    final Semaphore concurrentSemaphore;
    final Semaphore streamSemaphore;

    // 认证闸门早于 body 处理，且须经响应下发滑动续期 Cookie，故响应对象随请求一次装配
    final HttpResponseImpl httpResponse;

    // 以下字段由 EventLoop 上的各闸门写入，release()/doFinally 可能在业务线程执行，须保证跨线程可见性
    volatile String path; // 规范化后的路径
    volatile HandlerManager.HandlerEntry entry;
    volatile HttpRequestImpl httpRequest;
    volatile HttpHandler.StreamHandler streamHandler;
    volatile boolean streamRequired;
    volatile boolean streamPermitHeld; // 流式分支已取得的并发许可
    volatile long reservedBytes; // 聚合分支已预留的内存配额（long 需防 32 位字撕裂）
    // 逐源并发许可：须归还到取得许可时的限制器实例，热更新重建不得串代
    volatile SourceReservation sourceReservation;

    // 请求进入期超时任务（防 Slowloris）：只覆盖「准入 → 请求体读完」，不覆盖 handler 执行期（SSE 等长响应合法）
    volatile ScheduledFuture<?> intakeTimeout;

    RequestContext(HttpServerRequest request, HttpServerResponse response,
                   Semaphore concurrentSemaphore, Semaphore streamSemaphore) {
        this.request = request;
        this.response = response;
        this.httpResponse = new HttpResponseImpl(response);
        this.concurrentSemaphore = concurrentSemaphore;
        this.streamSemaphore = streamSemaphore;
    }

    /**
     * 请求进入期结束（读完/读失败/响应已发放到 handler 之外）时调用：正常业务耗时不再受进入期超时约束
     */
    void intakeComplete() {
        ScheduledFuture<?> future = intakeTimeout;
        if (future != null) future.cancel(false);
    }

    /**
     * 请求体超限日志的唯一出口：闸门、聚合、流式三条路径共用同一文案与字段。
     * path 由 URL 解码而来且 normalize 不拦控制字符，直接入日志可伪造行（日志注入），故先清洗再截断；
     * size 为触发现场读数，闸门处是声明的 Content-Length，按字节累加处是已接收字节数。
     */
    void logBodyTooLarge(Logger logger, long size, long limit) {
        String loggedPath = Logs.sanitize(path);
        if (loggedPath.length() > MAX_LOGGED_PATH) loggedPath = loggedPath.substring(0, MAX_LOGGED_PATH) + "...";
        logger.warn("request body too large: method=" + request.method() + ", path=" + loggedPath
                + ", remoteHost=" + httpRequest.getRemoteHost() + ", size=" + size + ", limit=" + limit);
    }

    /**
     * 终止响应一律不读请求体并关闭连接：
     * 既避免错误分支被当成免费上传通道，也避免残留请求体在保活连接上被当作下一个请求解析（请求走私）。
     */
    Mono<Void> respond(HttpResponseStatus status) {
        return response.status(status)
                .header(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE)
                .send();
    }

    // 逐源许可随请求传递：释放时回到取得许可的限制器实例，与信号量快照同思路
    static final class SourceReservation {
        final SourceLimiter limiter;
        final String key;

        SourceReservation(SourceLimiter limiter, String key) {
            this.limiter = limiter;
            this.key = key;
        }
    }
}
