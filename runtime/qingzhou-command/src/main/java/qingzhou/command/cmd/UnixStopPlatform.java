package qingzhou.command.cmd;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Unix 停止实现：SIGTERM 触发优雅停止；探活与身份校验优先 /proc（Linux），
 * 无 /proc 的平台（如 macOS）退回 ps。命令行不可读时拒绝操作（fail-closed）。
 */
class UnixStopPlatform extends StopPlatform {

    @Override
    Probe probe(String pid, String instancePath) throws Exception {
        if (!isAlive(pid)) return Probe.DEAD;
        String cmdline = readCmdline(pid);
        // 命令行不可读（常见于他人用户进程）：无法验明正身即拒绝
        if (cmdline == null) return Probe.REFUSE;
        return cmdlineBelongs(cmdline, instancePath) ? Probe.OURS : Probe.REFUSE;
    }

    @Override
    boolean isAlive(String pid) throws Exception {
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
        return exec("ps", "-p", pid).code == 0;
    }

    @Override
    void requestStop(String pid, Path signalFile) throws Exception {
        exec("kill", "-TERM", pid);
    }

    @Override
    void forceKill(String pid) throws Exception {
        exec("kill", "-9", pid);
    }

    private String readCmdline(String pid) {
        Path cmdline = Paths.get("/proc", pid, "cmdline");
        if (Files.exists(cmdline)) {
            try {
                // /proc 的 argv 以 NUL 分隔，替换为空格后便于与实例路径做包含匹配
                return new String(Files.readAllBytes(cmdline), StandardCharsets.UTF_8).replace('\0', ' ');
            } catch (IOException e) {
                // 存在但不可读（常见于他人进程）：不回退 ps，避免绕过权限拿到/掩盖身份，交给调用方按 fail-closed 拒绝
                return null;
            }
        }
        // 无 /proc 的平台（如 macOS）用 ps 兜底；args= 只输出命令行、不带表头，失败或无结果均返回 null
        try {
            ExecResult result = exec("ps", "-p", pid, "-o", "args=");
            return result.code == 0 ? result.out : null;
        } catch (Exception e) {
            return null;
        }
    }
}