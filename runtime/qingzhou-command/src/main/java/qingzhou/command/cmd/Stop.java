package qingzhou.command.cmd;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import qingzhou.command.Processor;

/**
 * 停止命令：停止语义的跨平台单一实现，stop.sh/stop.bat 只是薄包装（与 init/token 同款惯例）。
 * 读引擎 InstanceGuard 写入的 PID 文件并验明正身后触发优雅停止（Linux SIGTERM / Windows stop.signal），
 * 等待上限 qingzhou.stop.wait_seconds（默认 15 秒）；超时默认只报告，--force 才强杀。
 */
public class Stop extends Processor {
    private static final String ENGINE_MAIN = "qingzhou.engine.QingzhouMain";
    private static final String PID_FILE = "qingzhou.pid";
    private static final String SIGNAL_FILE = "stop.signal";
    private static final long EXEC_TIMEOUT_SECONDS = 10;

    @Override
    public String name() {
        return "stop";
    }

    @Override
    public String info() {
        return "Stop a running instance gracefully. Usage: stop [instance] [--force]";
    }

    @Override
    public String[] supportedArgs() {
        return new String[]{"<instance>", "--force"};
    }

    @Override
    public void doCommandLine(String[] args) throws Exception {
        boolean force = false;
        List<String> rest = new ArrayList<>();
        for (String arg : args) {
            if ("--force".equals(arg)) force = true;
            else rest.add(arg);
        }
        File instanceDir = initInstance(rest.toArray(new String[0]));
        if (instanceDir == null) return;
        int code = stop(instanceDir, force);
        if (code != 0) System.exit(code);
    }

    /** 返回进程退出码：0 已停止/本就在停，1 拒绝操作或超时未停。包级可见供测试直调。 */
    int stop(File instanceDir, boolean force) throws Exception {
        String instanceName = instanceDir.getName();
        Path tempDir = instanceDir.toPath().resolve("temp");
        Path pidFile = tempDir.resolve(PID_FILE);

        if (!Files.exists(pidFile)) {
            log("Instance not running: " + instanceName + " (no pid file)");
            return 0;
        }
        String pid = new String(Files.readAllBytes(pidFile), StandardCharsets.UTF_8).trim();
        if (!pid.matches("[0-9]+")) {
            log("Invalid pid file, cleaned: " + pidFile);
            Files.deleteIfExists(pidFile);
            return 1;
        }

        Probe probe = probe(pid, instanceDir.getAbsolutePath());
        if (probe == Probe.DEAD) {
            log("Instance not running: " + instanceName + " (stale pid file cleaned)");
            Files.deleteIfExists(pidFile);
            return 0;
        }
        if (probe != Probe.OURS) {
            log("PID " + pid + " does not belong to instance " + instanceName + " (or cannot be verified), refuse to stop");
            return 1;
        }

        log("Stopping instance " + instanceName + " (pid " + pid + ")...");
        sendStop(pid, tempDir);

        long waitSeconds = Long.getLong("qingzhou.stop.wait_seconds", 15L);
        for (long i = 0; i < waitSeconds; i++) {
            if (!isAlive(pid)) {
                log("Instance stopped: " + instanceName);
                return 0;
            }
            Thread.sleep(1000);
        }
        if (!isAlive(pid)) {
            log("Instance stopped: " + instanceName);
            return 0;
        }

        if (force) {
            log("Graceful stop timed out, force killing pid " + pid + " (skips graceful cleanup)");
            forceKill(pid);
            Files.deleteIfExists(pidFile);
            Files.deleteIfExists(tempDir.resolve(SIGNAL_FILE));
            log("Instance force killed: " + instanceName);
            return 0;
        }
        log("Stop timed out (" + waitSeconds + "s). Retry, or use --force to kill (skips log flush and snapshot save).");
        return 1;
    }

    private enum Probe { OURS, DEAD, REFUSE }

    private Probe probe(String pid, String instancePath) throws Exception {
        if (IS_WINDOWS) return probeWindows(pid, instancePath);
        if (!isAlive(pid)) return Probe.DEAD;
        String cmdline = readCmdline(pid);
        // 命令行不可读（常见于他人用户进程）：无法验明正身即拒绝，fail-closed
        if (cmdline == null) return Probe.REFUSE;
        return cmdlineBelongs(cmdline, instancePath) ? Probe.OURS : Probe.REFUSE;
    }

    // 一次 PowerShell 调用同时完成探活与身份校验：exit 0=本实例，2=进程不存在，其余=拒绝
    private Probe probeWindows(String pid, String instancePath) throws Exception {
        String script = "$p = Get-CimInstance Win32_Process -Filter 'ProcessId=" + pid + "';"
                + " if (-not $p) { exit 2 };"
                + " if ($p.CommandLine -and $p.CommandLine.Contains('" + ENGINE_MAIN + "')"
                + " -and $p.CommandLine.Contains('" + instancePath.replace("'", "''") + "')) { exit 0 };"
                + " exit 1";
        ExecResult result = exec("powershell", "-NoProfile", "-Command", script);
        if (result.code == 0) return Probe.OURS;
        if (result.code == 2) return Probe.DEAD;
        return Probe.REFUSE;
    }

    private void sendStop(String pid, Path tempDir) throws Exception {
        if (IS_WINDOWS) {
            // Windows 无 SIGTERM：写信号文件，引擎 InstanceGuard 每秒检查，发现即走 shutdown hook
            Files.write(tempDir.resolve(SIGNAL_FILE), "stop".getBytes(StandardCharsets.UTF_8));
        } else {
            exec("kill", "-TERM", pid);
        }
    }

    private void forceKill(String pid) throws Exception {
        if (IS_WINDOWS) exec("taskkill", "/f", "/pid", pid);
        else exec("kill", "-9", pid);
    }

    private boolean isAlive(String pid) throws Exception {
        if (IS_WINDOWS) {
            ExecResult result = exec("tasklist", "/fi", "PID eq " + pid, "/nh");
            return result.code == 0 && tasklistContainsPid(result.out, pid);
        }

        Path stat = Paths.get("/proc", pid, "stat");
        if (Files.exists(stat)) {
            String content = new String(Files.readAllBytes(stat), StandardCharsets.UTF_8);
            int commEnd = content.lastIndexOf(')');
            if (commEnd >= 0) {
                String rest = content.substring(commEnd + 1).trim();
                // 状态位 Z：已退出尚未收尸，按死亡处理，避免把僵尸当活进程等到超时
                return !rest.isEmpty() && rest.charAt(0) != 'Z';
            }
            return true;
        }

        if (Files.isDirectory(Paths.get("/proc"))) return false;
        return exec("ps", "-p", pid).code == 0; // 无 /proc 的平台（如 macOS）退回 ps
    }

    private String readCmdline(String pid) {
        Path cmdline = Paths.get("/proc", pid, "cmdline");
        if (Files.exists(cmdline)) {
            try {
                return new String(Files.readAllBytes(cmdline), StandardCharsets.UTF_8).replace('\0', ' ');
            } catch (IOException e) {
                return null;
            }
        }
        try {
            ExecResult result = exec("ps", "-p", pid, "-o", "args=");
            return result.code == 0 ? result.out : null;
        } catch (Exception e) {
            return null;
        }
    }

    static boolean cmdlineBelongs(String cmdline, String instancePath) {
        return cmdline != null && cmdline.contains(ENGINE_MAIN) && cmdline.contains(instancePath);
    }

    // tasklist /nh 行形如 "java.exe    1234 Console    1    12,345 K"：按行首镜像名+PID 精确匹配，
    // 不匹配提示文本（无任务时的 INFO 行随系统语言变化）
    static boolean tasklistContainsPid(String output, String pid) {
        return Pattern.compile("(?m)^\\S+\\s+" + Pattern.quote(pid) + "\\s").matcher(output).find();
    }

    private static final class ExecResult {
        final int code;
        final String out;

        ExecResult(int code, String out) {
            this.code = code;
            this.out = out;
        }
    }

    // 外部命令统一入口：独立线程排空输出防管道写满阻塞，waitFor 带超时防挂起；
    // 输出按宿主机默认编码解码（中文 Windows 的 tasklist 为 GBK），解析只依赖 ASCII 部分
    private static ExecResult exec(String... cmd) throws Exception {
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