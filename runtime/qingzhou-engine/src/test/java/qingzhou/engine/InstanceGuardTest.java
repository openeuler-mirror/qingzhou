package qingzhou.engine;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * 实例守卫测试：锁互斥（同 JVM 重叠加锁路径）、PID 写入与清理、残留信号/ PID 文件的启动期清理。
 * 跨进程互斥由 OS 文件锁保证，不在单测内起第二 JVM 验证。
 */
public class InstanceGuardTest {
    private static String currentPid() {
        return ManagementFactory.getRuntimeMXBean().getName().split("@")[0];
    }

    @Test
    public void acquire_writesPidFile_andRejectsSecondAcquire() throws Exception {
        Path instanceDir = Files.createTempDirectory("qz-guard-test");
        try {
            Assert.assertTrue(InstanceGuard.acquire(instanceDir.toString()));

            Path pidFile = instanceDir.resolve("temp/qingzhou.pid");
            Assert.assertTrue(Files.exists(pidFile));
            Assert.assertEquals(new String(Files.readAllBytes(pidFile), StandardCharsets.UTF_8).trim(), currentPid());
            Assert.assertTrue(Files.exists(instanceDir.resolve("temp/qingzhou.lock")));

            // 锁已持有：同 JVM 重复获取须立即失败，而非阻塞
            Assert.assertFalse(InstanceGuard.acquire(instanceDir.toString()));
        } finally {
            InstanceGuard.release();
        }
    }

    @Test
    public void release_removesPidFile_andAllowsReacquire() throws Exception {
        Path instanceDir = Files.createTempDirectory("qz-guard-test");
        try {
            Assert.assertTrue(InstanceGuard.acquire(instanceDir.toString()));
            InstanceGuard.release();

            Assert.assertFalse(Files.exists(instanceDir.resolve("temp/qingzhou.pid")));
            // 锁文件保留（删除会破坏互斥），但锁已释放，可再次获取
            Assert.assertTrue(Files.exists(instanceDir.resolve("temp/qingzhou.lock")));
            Assert.assertTrue(InstanceGuard.acquire(instanceDir.toString()));
        } finally {
            InstanceGuard.release();
        }
    }

    @Test
    public void acquire_cleansStaleSignalAndOverwritesStalePid() throws Exception {
        Path instanceDir = Files.createTempDirectory("qz-guard-test");
        Path tempDir = Files.createDirectories(instanceDir.resolve("temp"));
        // 模拟上次强杀遗留：停止信号与旧 PID 文件
        Files.write(tempDir.resolve("stop.signal"), "stop".getBytes(StandardCharsets.UTF_8));
        Path pidFile = tempDir.resolve("qingzhou.pid");
        Files.write(pidFile, "999999".getBytes(StandardCharsets.UTF_8));
        // 保留旧文件的硬链接，原地截断写入会连带改写这份内容。
        Path previous = Files.createLink(tempDir.resolve("previous.pid"), pidFile);
        try {
            Assert.assertTrue(InstanceGuard.acquire(instanceDir.toString()));

            Assert.assertFalse(Files.exists(tempDir.resolve("stop.signal")));
            Assert.assertEquals(new String(Files.readAllBytes(previous), StandardCharsets.UTF_8), "999999");
            Assert.assertEquals(new String(Files.readAllBytes(pidFile), StandardCharsets.UTF_8).trim(), currentPid());
        } finally {
            InstanceGuard.release();
            Files.deleteIfExists(previous);
        }
    }
}