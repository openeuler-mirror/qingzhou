package qingzhou.command.cmd;

import qingzhou.command.Processor;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/**
 * 停止操作的平台抽象：探活、身份校验、优雅停止与强杀的 OS 差异隔离在子类，Stop 只编排流程。
 * 共享的外部命令执行与命令行归属判定放在本基类。
 */
abstract class StopPlatform {
    static final String ENGINE_MAIN = "qingzhou.engine.QingzhouMain";
    private static final long EXEC_TIMEOUT_SECONDS = 10;

    enum Probe {OURS, DEAD, REFUSE}

    static StopPlatform forCurrentOs() {
        return Processor.IS_WINDOWS ? new WindowsStopPlatform() : new UnixStopPlatform();
    }

    /**
     * 探活并校验进程归属：OURS 本实例 / DEAD 进程不存在 / REFUSE 非本实例或无法验证（fail-closed）
     */
    abstract Probe probe(String pid, String instancePath) throws Exception;

    abstract boolean isAlive(String pid) throws Exception;

    /**
     * 触发优雅停止：Unix 发 SIGTERM（忽略 signalFile）；Windows 写 signalFile，由引擎 InstanceGuard 检查
     */
    abstract void requestStop(String pid, Path signalFile) throws Exception;

    abstract void forceKill(String pid) throws Exception;

    static boolean cmdlineBelongs(String cmdline, String instancePath) {
        return cmdline != null && cmdline.contains(ENGINE_MAIN) && cmdline.contains(instancePath);
    }

    static final class ExecResult {
        final int code;
        final String out;

        ExecResult(int code, String out) {
            this.code = code;
            this.out = out;
        }
    }

    // 外部命令统一入口：独立线程排空输出防管道写满阻塞，waitFor 带超时防挂起；
    // 输出按宿主机默认编码解码（中文 Windows 的 tasklist 为 GBK），解析只依赖 ASCII 部分
    static ExecResult exec(String... cmd) throws Exception {
        Process process = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        process.getOutputStream().close();
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        Thread drainer = new Thread(() -> {
            try (InputStream in = process.getInputStream()) {
                byte[] chunk = new byte[4096];
                int n;
                while ((n = in.read(chunk)) >= 0) buffer.write(chunk, 0, n);
            } catch (IOException ignored) {
            }
        });
        drainer.setDaemon(true);
        drainer.start();
        if (!process.waitFor(EXEC_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            drainer.join(1000);
            return new ExecResult(-1, "");
        }
        drainer.join(2000);
        return new ExecResult(process.exitValue(), new String(buffer.toByteArray(), Charset.defaultCharset()));
    }
}