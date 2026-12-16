package qingzhou.command.cmd;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import qingzhou.command.Processor;

/**
 * 停止命令的测试目标进程：模拟引擎行为——写入自身 PID，随后监视停止信号文件，发现即退出；
 * 退出时经 shutdown hook 清理 PID 文件（同真实引擎）。
 * ignore 模式忽略停止信号（含 Unix 的 SIGTERM），模拟挂死进程，用于超时与 --force 路径测试。
 * JDK 8 无法从外部取子进程 PID，故由本进程自写 PID 文件。
 */
public class StopTestTarget {
    public static void main(String[] args) throws Exception {
        int offset = args.length > 0 && args[0].equals("qingzhou.engine.QingzhouMain") ? 1 : 0;
        Path pidFile = Paths.get(args[offset + 1]);
        Path signalFile = Paths.get(args[offset + 2]);
        boolean ignore = args.length > offset + 3 && "ignore".equals(args[offset + 3]);
        if (ignore && !Processor.IS_WINDOWS) {
            // Unix 优雅停止发 SIGTERM，挂死模式须忽略，否则无法进入超时路径
            sun.misc.Signal.handle(new sun.misc.Signal("TERM"), signal -> {
            });
        }

        String pid = ManagementFactory.getRuntimeMXBean().getName().split("@")[0];
        Files.write(pidFile, pid.getBytes(StandardCharsets.UTF_8));
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                Files.deleteIfExists(pidFile);
            } catch (IOException ignored) {
            }
        }));
        while (true) {
            if (!ignore && Files.deleteIfExists(signalFile)) return;
            Thread.sleep(100);
        }
    }
}