package qingzhou.command.cmd;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

/**
 * 停止命令的测试目标进程：模拟引擎行为——写入自身 PID，随后监视停止信号文件，发现即退出。
 * ignore 模式忽略信号（模拟挂死进程），用于超时与 --force 路径测试。
 * JDK 8 无法从外部取子进程 PID，故由本进程自写 PID 文件。
 */
public class StopTestTarget {
    public static void main(String[] args) throws Exception {
        int offset = args.length > 0 && args[0].equals("qingzhou.engine.QingzhouMain") ? 1 : 0;
        String pidFile = args[offset + 1];
        String signalFile = args[offset + 2];
        boolean ignore = args.length > offset + 3 && "ignore".equals(args[offset + 3]);

        String pid = ManagementFactory.getRuntimeMXBean().getName().split("@")[0];
        Files.write(Paths.get(pidFile), pid.getBytes(StandardCharsets.UTF_8));
        while (true) {
            if (!ignore && Files.deleteIfExists(Paths.get(signalFile))) return;
            Thread.sleep(100);
        }
    }
}