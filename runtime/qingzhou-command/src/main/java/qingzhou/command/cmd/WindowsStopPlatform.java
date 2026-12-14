package qingzhou.command.cmd;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

/**
 * Windows 停止实现：无 SIGTERM，优雅停止靠写信号文件由引擎自行收尾；
 * 探活用 tasklist，身份校验用一次 PowerShell 调用同时完成探活与命令行比对。
 */
class WindowsStopPlatform extends StopPlatform {

    // 一次 PowerShell 调用同时完成探活与身份校验：exit 0=本实例，2=进程不存在，其余=拒绝
    @Override
    Probe probe(String pid, String instancePath) throws Exception {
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

    @Override
    boolean isAlive(String pid) throws Exception {
        ExecResult result = exec("tasklist", "/fi", "PID eq " + pid, "/nh");
        return result.code == 0 && tasklistContainsPid(result.out, pid);
    }

    @Override
    void requestStop(String pid, Path signalFile) throws Exception {
        Files.write(signalFile, "stop".getBytes(StandardCharsets.UTF_8));
    }

    @Override
    void forceKill(String pid) throws Exception {
        exec("taskkill", "/f", "/pid", pid);
    }

    // tasklist /nh 行形如 "java.exe    1234 Console    1    12,345 K"：按行首镜像名+PID 精确匹配，
    // 不匹配提示文本（无任务时的 INFO 行随系统语言变化）
    static boolean tasklistContainsPid(String output, String pid) {
        return Pattern.compile("(?m)^\\S+\\s+" + Pattern.quote(pid) + "\\s").matcher(output).find();
    }
}