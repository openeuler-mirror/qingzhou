package qingzhou.shell.impl;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Deactivate;
import qingzhou.monitor.api.Metric;
import qingzhou.monitor.api.MetricProvider;
import qingzhou.shell.ShellResult;
import qingzhou.shell.ShellService;

/**
 * {@link ShellService} 的实现：固定 argv 直启、关闭 stdin、超时 kill、输出截断、并发闸与
 * 执行指标采集。中心本地实例与 agent 端点经同一 OSGi 服务使用本实现，安全口径只此一处。
 */
@Component(property = MetricProvider.PROVIDER_ID + "=" + ShellService.METRIC_PROVIDER_ID)
public class ShellServiceImpl implements ShellService, MetricProvider {
    // 只读诊断无需并行，上限防止并发请求把宿主机资源打满
    private static final int MAX_CONCURRENT = 2;
    // netstat/ps 等输出可能很大：截断防止单次响应撑爆内存与加密信封
    private static final int MAX_OUTPUT_BYTES = 64 * 1024;
    // 所有命令统一执行超时上限
    private static final long MAX_TIMEOUT_MILLIS = 30_000;

    private final Semaphore permits = new Semaphore(MAX_CONCURRENT);
    private final AtomicLong executions = new AtomicLong();
    private final AtomicLong timeouts = new AtomicLong();
    private final AtomicLong notFound = new AtomicLong();
    private final AtomicLong errors = new AtomicLong();
    private final AtomicLong busy = new AtomicLong();
    private volatile ScheduledExecutorService watchdog;

    @Activate
    public void start() {
        watchdog = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "qz-shell-watchdog");
            thread.setDaemon(true);
            return thread;
        });
    }

    @Deactivate
    public void stop() {
        watchdog.shutdownNow();
    }

    ShellResult execute(ShellCommand command) throws Exception {
        if (!permits.tryAcquire()) {
            busy.incrementAndGet();
            throw new IllegalStateException("shell executor busy");
        }
        try {
            return run(command, System.currentTimeMillis());
        } catch (Exception e) {
            errors.incrementAndGet();
            throw e;
        } finally {
            permits.release();
        }
    }

    @Override
    public ShellResult execute(Map<?, ?> request) throws Exception {
        Object name = request.get("command");
        if (!(name instanceof String)) {
            throw new IllegalArgumentException("missing command");
        }
        ShellCommand command = ShellCommand.forCurrentOs().get(name);
        if (command == null) { // 内建外一律视为中心授权的自定义命令，argv 由中心下发
            command = customCommand(request);
        }
        ShellCommand.validate(command);
        return execute(command);
    }

    private ShellCommand customCommand(Map<?, ?> request) {
        Object argvObj = request.get("argv");
        if (!(argvObj instanceof List) || ((List<?>) argvObj).isEmpty()) {
            throw new IllegalArgumentException("missing argv");
        }
        List<?> argvList = (List<?>) argvObj;
        String[] argv = new String[argvList.size()];
        for (int i = 0; i < argv.length; i++) {
            if (!(argvList.get(i) instanceof String)) {
                throw new IllegalArgumentException("invalid argv");
            }
            argv[i] = (String) argvList.get(i);
        }
        return ShellCommand.of(argv);
    }

    private ShellResult run(ShellCommand command, long begin) throws Exception {
        Process process;
        try {
            process = new ProcessBuilder(command.argv).redirectErrorStream(true).start();
        } catch (IOException e) {
            // 命令不存在是环境事实而非通道故障：按 shell 约定回 127，让终端直接呈现
            notFound.incrementAndGet();
            return new ShellResult(127, "command not found: " + command.argv.get(0), false,
                    System.currentTimeMillis() - begin, String.join(" ", command.argv));
        }

        String executed = String.join(" ", command.argv);
        AtomicBoolean timedOut = new AtomicBoolean();
        ScheduledFuture<?> kill = watchdog.schedule(() -> {
            timedOut.set(true);
            process.destroyForcibly();
        }, MAX_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);

        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        boolean truncated = false;
        try {
            process.getOutputStream().close(); // 关闭 stdin：交互命令在此直接得到 EOF，不会挂起等输入
            InputStream in = process.getInputStream();
            byte[] chunk = new byte[8192];
            int read;
            while ((read = in.read(chunk)) >= 0) {
                // 超过上限仍继续 draining：停止读取会让管道缓冲区写满阻塞子进程，把截断变成挂起
                if (buffer.size() < MAX_OUTPUT_BYTES) {
                    int keep = Math.min(read, MAX_OUTPUT_BYTES - buffer.size());
                    buffer.write(chunk, 0, keep);
                    if (keep < read) truncated = true;
                } else {
                    truncated = true;
                }
            }
            int exitCode = process.waitFor();
            long duration = System.currentTimeMillis() - begin;
            if (timedOut.get()) {
                timeouts.incrementAndGet();
                String output = decode(buffer) + "\n[execution timeout (" + MAX_TIMEOUT_MILLIS / 1000 + "s), process killed]";
                return new ShellResult(124, output, truncated, duration, executed);
            }
            executions.incrementAndGet();
            return new ShellResult(exitCode, decode(buffer), truncated, duration, executed);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        } finally {
            kill.cancel(false);
            process.destroyForcibly(); // 正常退出后为空操作；异常路径确保无残留进程
        }
    }

    // 系统命令输出跟随宿主机本地编码（中文 Windows 为 GBK）：按 JVM 默认字符集解码尽力对齐
    private static String decode(ByteArrayOutputStream buffer) {
        return new String(buffer.toByteArray(), Charset.defaultCharset());
    }

    @Override
    public Set<Metric> collectMetrics() {
        Set<Metric> metrics = new HashSet<>();
        metrics.add(Metric.of("shell_exec_total", executions.get(), Metric.Type.COUNTER,
                Collections.singletonMap("result", "ok")));
        metrics.add(Metric.of("shell_exec_total", timeouts.get(), Metric.Type.COUNTER,
                Collections.singletonMap("result", "timeout")));
        metrics.add(Metric.of("shell_exec_total", notFound.get(), Metric.Type.COUNTER,
                Collections.singletonMap("result", "not_found")));
        metrics.add(Metric.of("shell_exec_total", errors.get(), Metric.Type.COUNTER,
                Collections.singletonMap("result", "error")));
        metrics.add(Metric.of("shell_busy_total", busy.get(), Metric.Type.COUNTER));
        return metrics;
    }
}
