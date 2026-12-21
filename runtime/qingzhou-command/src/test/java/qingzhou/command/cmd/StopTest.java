package qingzhou.command.cmd;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.testng.Assert;
import org.testng.annotations.Test;

import qingzhou.command.Processor;

/**
 * 停止命令测试：纯函数单测 + 真实子进程集成测试（优雅停止、残留 PID、异己进程拒绝、超时报告、--force）。
 * 集成测试拉起 StopTestTarget 模拟引擎：命令行含引擎主类与实例路径标记，自写 PID，监视信号文件。
 */
public class StopTest {
    private final List<Process> spawned = new ArrayList<>();

    // ---------- 纯函数单测 ----------

    @Test
    public void cmdlineBelongs_requiresBothMarkers() {
        String dir = "/opt/qingzhou/instances/default";
        Assert.assertTrue(StopPlatform.cmdlineBelongs("java -Dqingzhou.instance=" + dir + " qingzhou.engine.QingzhouMain", dir));
        Assert.assertFalse(StopPlatform.cmdlineBelongs("java qingzhou.engine.QingzhouMain", dir));
        Assert.assertFalse(StopPlatform.cmdlineBelongs("java -Dqingzhou.instance=" + dir + " some.OtherMain", dir));
        Assert.assertFalse(StopPlatform.cmdlineBelongs(null, dir));
    }

    @Test
    public void tasklistContainsPid_matchesImageLineOnly() {
        String output = "java.exe                     1234 Console                    1     12,345 K\r\n";
        Assert.assertTrue(WindowsStopPlatform.tasklistContainsPid(output, "1234"));
        Assert.assertFalse(WindowsStopPlatform.tasklistContainsPid(output, "123"));
        Assert.assertFalse(WindowsStopPlatform.tasklistContainsPid(output, "12345"));
        // 无任务时的提示行（随系统语言变化）不得误判为存活
        Assert.assertFalse(WindowsStopPlatform.tasklistContainsPid("INFO: There are no running tasks.\r\n", "1234"));
        Assert.assertFalse(WindowsStopPlatform.tasklistContainsPid("信息: 没有运行的任务匹配指定标准。\r\n", "1234"));
    }

    // ---------- 集成测试 ----------

    @Test
    public void gracefulStop_stopsTargetAndReturnsZero() throws Exception {
        File instanceDir = newInstanceDir();
        Path pidFile = pidFile(instanceDir);
        Process target = spawn(instanceDir, true, false);
        try {
            int code = new Stop().stop(instanceDir, false);
            Assert.assertEquals(code, 0);
            Assert.assertTrue(target.waitFor() == 0 || !target.isAlive());
        } finally {
            cleanup(target, instanceDir);
        }
    }

    @Test
    public void stalePidFile_cleanedAndIdempotent() throws Exception {
        File instanceDir = newInstanceDir();
        Path pidFile = pidFile(instanceDir);
        Files.write(pidFile, "999999999".getBytes(StandardCharsets.UTF_8));
        try {
            int code = new Stop().stop(instanceDir, false);
            Assert.assertEquals(code, 0);
            Assert.assertFalse(Files.exists(pidFile));
        } finally {
            cleanup(null, instanceDir);
        }
    }

    @Test
    public void foreignProcess_refusedAndLeftAlive() throws Exception {
        File instanceDir = newInstanceDir();
        // 不带引擎主类标记：命令行不含 QingzhouMain，须拒绝且不得动该进程
        Process target = spawn(instanceDir, false, false);
        try {
            int code = new Stop().stop(instanceDir, false);
            Assert.assertEquals(code, 1);
            Assert.assertTrue(target.isAlive());
        } finally {
            cleanup(target, instanceDir);
        }
    }

    @Test
    public void timeout_withoutForce_reportsAndLeavesAlive() throws Exception {
        File instanceDir = newInstanceDir();
        Process target = spawn(instanceDir, true, true); // ignore 模式模拟挂死
        String old = System.getProperty("qingzhou.stop.wait_seconds");
        System.setProperty("qingzhou.stop.wait_seconds", "2");
        try {
            int code = new Stop().stop(instanceDir, false);
            Assert.assertEquals(code, 1);
            Assert.assertTrue(target.isAlive());
        } finally {
            restore(old);
            cleanup(target, instanceDir);
        }
    }

    @Test
    public void timeout_withForce_killsAndReturnsZero() throws Exception {
        File instanceDir = newInstanceDir();
        Path pidFile = pidFile(instanceDir);
        Process target = spawn(instanceDir, true, true);
        String old = System.getProperty("qingzhou.stop.wait_seconds");
        System.setProperty("qingzhou.stop.wait_seconds", "2");
        try {
            int code = new Stop().stop(instanceDir, true);
            Assert.assertEquals(code, 0);
            target.waitFor();
            Assert.assertFalse(target.isAlive());
            Assert.assertFalse(Files.exists(pidFile));
        } finally {
            restore(old);
            cleanup(target, instanceDir);
        }
    }

    // ---------- 辅助 ----------

    private static void restore(String old) {
        if (old == null) System.clearProperty("qingzhou.stop.wait_seconds");
        else System.setProperty("qingzhou.stop.wait_seconds", old);
    }

    private File newInstanceDir() throws Exception {
        Path dir = Files.createTempDirectory("qz-stop-test");
        Files.createDirectories(dir.resolve("temp"));
        return dir.toFile();
    }

    private static Path pidFile(File instanceDir) {
        return instanceDir.toPath().resolve("temp/qingzhou.pid");
    }

    // ours=true 时命令行携带引擎主类标记，使身份校验通过；ignore=true 时目标忽略停止信号
    private Process spawn(File instanceDir, boolean ours, boolean ignore) throws Exception {
        Path pidFile = pidFile(instanceDir);
        Path signalFile = instanceDir.toPath().resolve("temp/stop.signal");
        String java = Paths.get(System.getProperty("java.home"), "bin",
                Processor.IS_WINDOWS ? "java.exe" : "java").toString();
        List<String> cmd = new ArrayList<>(Arrays.asList(
                java, "-cp", System.getProperty("java.class.path"), StopTestTarget.class.getName()));
        if (ours) cmd.add("qingzhou.engine.QingzhouMain");
        cmd.add(instanceDir.getAbsolutePath());
        cmd.add(pidFile.toString());
        cmd.add(signalFile.toString());
        if (ignore) cmd.add("ignore");

        Process process = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        spawned.add(process);
        try {
            // 子进程创建文件和写入 PID 之间存在间隔，按 stop 的格式要求等待内容就绪。
            for (int i = 0; i < 200 && process.isAlive(); i++) {
                if (Files.exists(pidFile)) {
                    String pid = new String(Files.readAllBytes(pidFile), StandardCharsets.UTF_8).trim();
                    if (pid.matches("[0-9]+")) return process;
                }
                Thread.sleep(50);
            }
            throw new IllegalStateException("target did not write a valid PID within 10s");
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            cleanup(process, instanceDir);
            throw e;
        }
    }

    private void cleanup(Process target, File instanceDir) {
        if (target != null && target.isAlive()) target.destroyForcibly();
        for (Process p : spawned) if (p.isAlive()) p.destroyForcibly();
        spawned.clear();
        deleteRecursively(instanceDir.toPath());
    }

    private static void deleteRecursively(Path path) {
        try {
            if (!Files.exists(path)) return;
            try (java.util.stream.Stream<Path> walk = Files.walk(path)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (Exception ignored) {
                    }
                });
            }
        } catch (Exception ignored) {
        }
    }
}