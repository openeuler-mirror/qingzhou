package qingzhou.command.cmd;

import qingzhou.command.Processor;
import qingzhou.command.cmd.StopPlatform.Probe;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 停止命令：只做流程编排（PID 文件、等待、--force 升级、退出码），
 * 探活/身份校验/优雅停止/强杀的 OS 差异隔离在 {@link StopPlatform} 的子类中。
 * stop.sh/stop.bat 只是薄包装（与 init/token 同款惯例）。
 */
public class Stop extends Processor {
    private static final String PID_FILE = "qingzhou.pid";
    private static final String SIGNAL_FILE = "stop.signal";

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

    /**
     * 返回进程退出码：0 已停止/本就在停，1 拒绝操作或超时未停。包级可见供测试直调。
     */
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

        StopPlatform platform = StopPlatform.forCurrentOs();
        Probe probe = platform.probe(pid, instanceDir.getAbsolutePath());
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
        platform.requestStop(pid, tempDir.resolve(SIGNAL_FILE));

        long waitSeconds = Long.getLong("qingzhou.stop.wait_seconds", 15L);
        for (long i = 0; i < waitSeconds; i++) {
            if (!platform.isAlive(pid)) {
                log("Instance stopped: " + instanceName);
                return 0;
            }
            Thread.sleep(1000);
        }
        if (!platform.isAlive(pid)) {
            log("Instance stopped: " + instanceName);
            return 0;
        }

        if (force) {
            log("Graceful stop timed out, force killing pid " + pid + " (skips graceful cleanup)");
            platform.forceKill(pid);
            Files.deleteIfExists(pidFile);
            Files.deleteIfExists(tempDir.resolve(SIGNAL_FILE));
            log("Instance force killed: " + instanceName);
            return 0;
        }
        log("Stop timed out (" + waitSeconds + "s). Retry, or use --force to kill (skips log flush and snapshot save).");
        return 1;
    }
}