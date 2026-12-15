package qingzhou.engine;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 实例守卫：文件锁保证单实例单进程（冲突立即失败，而非静默等待 Felix 缓存锁）；
 * PID 文件供 stop 脚本寻址；停止信号文件为 Windows 提供进程外的优雅停止触发器。
 * 锁由 OS 持有，进程死亡（含强杀）自动释放，无残留锁死；PID/信号文件只是约定，残留不影响互斥。
 */
final class InstanceGuard {
    private static final String LOCK_FILE = "qingzhou.lock";
    private static final String PID_FILE = "qingzhou.pid";
    private static final String STOP_SIGNAL_FILE = "stop.signal";

    // 锁与通道须持有到进程结束：静态引用防止被回收；锁文件本身不删除，
    // 否则 Linux 下第二进程可对新建文件加锁，互斥即失效
    private static FileChannel lockChannel;
    private static FileLock lock;

    private static Path pidFile;
    private static Path stopSignalFile;

    private static ScheduledExecutorService signalWatcher;

    private InstanceGuard() {
    }

    /**
     * 锁已被持有（其他进程或本进程重复调用）时返回 false，由调用方决定退出。
     */
    static boolean acquire(String instanceDir) throws IOException {
        Path tempDir = Paths.get(instanceDir, "temp");
        Files.createDirectories(tempDir);

        FileChannel channel = FileChannel.open(tempDir.resolve(LOCK_FILE),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock fileLock;
        try {
            fileLock = channel.tryLock();
        } catch (OverlappingFileLockException e) {
            fileLock = null; // 同 JVM 内重复获取
        }
        if (fileLock == null) {
            channel.close();
            return false;
        }
        lockChannel = channel;
        lock = fileLock;

        pidFile = tempDir.resolve(PID_FILE);
        // JDK 8 无 ProcessHandle：RuntimeMXBean 名称形如 pid@host
        String pid = ManagementFactory.getRuntimeMXBean().getName().split("@")[0];
        Files.write(pidFile, pid.getBytes(StandardCharsets.UTF_8));

        stopSignalFile = tempDir.resolve(STOP_SIGNAL_FILE);
        // 上次强杀/停止失败遗留的信号：不清掉会让本次启动随即退出
        Files.deleteIfExists(stopSignalFile);

        signalWatcher = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "qz-stop-signal");
            thread.setDaemon(true);
            return thread;
        });
        // 信号检查是毫秒级轻量操作，定频与定延时无实质差异，用 scheduleAtFixedRate 即可
        signalWatcher.scheduleAtFixedRate(InstanceGuard::checkStopSignal, 1, 1, TimeUnit.SECONDS);
        return true;
    }

    /**
     * 供 shutdown hook 末尾调用：先停框架再释放锁，避免旧进程收尾期间新进程抢跑。
     */
    static void release() {
        if (signalWatcher != null) signalWatcher.shutdownNow();
        try {
            if (pidFile != null) Files.deleteIfExists(pidFile);
        } catch (IOException ignored) { // 清理失败不影响退出，残留 PID 由 stop 脚本验明正身兜底
        }
        try {
            if (lock != null) lock.release();
        } catch (IOException ignored) {
        }
        try {
            if (lockChannel != null) lockChannel.close();
        } catch (IOException ignored) {
        }
    }

    private static void checkStopSignal() {
        try {
            if (Files.deleteIfExists(stopSignalFile)) {
                System.err.println("stop signal received, shutting down");
                System.exit(0); // 触发 shutdown hook，与 Ctrl+C 同一条优雅停止链路
            }
        } catch (IOException e) {
            // 信号检查失败不影响运行，下一拍重试；不得抛出，否则定时任务被取消
        }
    }
}