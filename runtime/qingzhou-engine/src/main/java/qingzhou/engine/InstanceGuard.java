package qingzhou.engine;

import java.io.File;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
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
    private static final int PID_MOVE_RETRIES = 20;
    private static final int PID_RETRY_MILLIS = 10;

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
        try {
            FileLock fileLock = channel.tryLock();
            if (fileLock == null) return false;

            // 必须先清理上次残留信号，否则可能误删新 PID 发布后收到的停止请求。
            stopSignalFile = tempDir.resolve(STOP_SIGNAL_FILE);
            Files.deleteIfExists(stopSignalFile);
            pidFile = publishPid(tempDir);
            lockChannel = channel;
            lock = fileLock;
        } catch (OverlappingFileLockException e) {
            return false; // 同 JVM 内重复获取
        } finally {
            // 启动失败时尚未注册关闭钩子，关闭通道同时释放文件锁。
            if (lockChannel != channel) channel.close();
        }

        signalWatcher = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "qz-stop-signal");
            thread.setDaemon(true);
            return thread;
        });
        // 信号检查是毫秒级轻量操作，定频与定延时无实质差异，用 scheduleAtFixedRate 即可
        signalWatcher.scheduleAtFixedRate(InstanceGuard::checkStopSignal, 1, 1, TimeUnit.SECONDS);
        return true;
    }

    private static Path publishPid(Path tempDir) throws IOException {
        // JDK 8 无 ProcessHandle：RuntimeMXBean 名称形如 pid@host
        String pid = ManagementFactory.getRuntimeMXBean().getName().split("@")[0];
        // 同目录写完再原子替换，避免 stop 将尚未写完的 PID 当成无效文件删除。
        Path temp = File.createTempFile(PID_FILE, ".tmp", tempDir.toFile()).toPath();
        try {
            Files.write(temp, pid.getBytes(StandardCharsets.UTF_8));
            return replacePid(temp, tempDir.resolve(PID_FILE));
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static Path replacePid(Path temp, Path target) throws IOException {
        for (int retry = 0; ; retry++) {
            try {
                return Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AccessDeniedException e) {
                // Windows 上旧 PID 文件被短暂打开时，原子替换会被拒绝。
                if (retry >= PID_MOVE_RETRIES || !System.getProperty("os.name").startsWith("Windows")
                        || !Files.isRegularFile(target)) throw e;
                try {
                    Thread.sleep(PID_RETRY_MILLIS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while publishing PID", interrupted);
                }
            }
        }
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