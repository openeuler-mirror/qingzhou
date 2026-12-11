package qingzhou.registry;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * WebShell 内建命令目录（fail-closed 基线）：agent 端点与中心共用。
 * 只收录零参数只读命令或固化只读 flag 的形态；敏感命令（env/printenv/history）、
 * shell 解释器（sh/bash/cmd/powershell）与交互命令（top/vi，Windows 的 date/time/wmic）一律不入表。
 * 自定义命令由中心 ShellCatalogStore 从配置文件加载，与本内建目录合并后使用；内建条目不可被自定义覆盖。
 */
public final class BuiltinShellCatalog {
    // 只读诊断命令都应秒级返回；慢命令（systeminfo）在条目上单独放宽
    private static final long DEFAULT_TIMEOUT_MILLIS = 10_000;
    private static final long SLOW_TIMEOUT_MILLIS = 30_000;

    private static final Map<String, ShellCommand> LINUX = catalog(
            new ShellCommand("uptime", DEFAULT_TIMEOUT_MILLIS, "uptime"),
            new ShellCommand("date", DEFAULT_TIMEOUT_MILLIS, "date"),
            new ShellCommand("hostname", DEFAULT_TIMEOUT_MILLIS, "hostname"),
            new ShellCommand("vmstat", DEFAULT_TIMEOUT_MILLIS, "vmstat"),
            new ShellCommand("uname", DEFAULT_TIMEOUT_MILLIS, "uname", "-a"),
            new ShellCommand("lscpu", DEFAULT_TIMEOUT_MILLIS, "lscpu"),
            new ShellCommand("nproc", DEFAULT_TIMEOUT_MILLIS, "nproc"),
            new ShellCommand("free", DEFAULT_TIMEOUT_MILLIS, "free", "-m"),
            new ShellCommand("df", DEFAULT_TIMEOUT_MILLIS, "df", "-h"),
            new ShellCommand("whoami", DEFAULT_TIMEOUT_MILLIS, "whoami"),
            new ShellCommand("id", DEFAULT_TIMEOUT_MILLIS, "id"),
            new ShellCommand("pwd", DEFAULT_TIMEOUT_MILLIS, "pwd"),
            new ShellCommand("w", DEFAULT_TIMEOUT_MILLIS, "w"),
            new ShellCommand("last", DEFAULT_TIMEOUT_MILLIS, "last"),
            new ShellCommand("ifconfig", DEFAULT_TIMEOUT_MILLIS, "ifconfig"),
            new ShellCommand("netstat", DEFAULT_TIMEOUT_MILLIS, "netstat", "-tuln"),
            new ShellCommand("ss", DEFAULT_TIMEOUT_MILLIS, "ss", "-tuln"),
            new ShellCommand("ps", DEFAULT_TIMEOUT_MILLIS, "ps", "aux"),
            new ShellCommand("jps", DEFAULT_TIMEOUT_MILLIS, "jps"));

    private static final Map<String, ShellCommand> WINDOWS = catalog(
            new ShellCommand("hostname", DEFAULT_TIMEOUT_MILLIS, "hostname"),
            new ShellCommand("whoami", DEFAULT_TIMEOUT_MILLIS, "whoami"),
            new ShellCommand("ipconfig", DEFAULT_TIMEOUT_MILLIS, "ipconfig"),
            new ShellCommand("tasklist", DEFAULT_TIMEOUT_MILLIS, "tasklist"),
            new ShellCommand("netstat", DEFAULT_TIMEOUT_MILLIS, "netstat", "-an"),
            new ShellCommand("systeminfo", SLOW_TIMEOUT_MILLIS, "systeminfo"),
            new ShellCommand("jps", DEFAULT_TIMEOUT_MILLIS, "jps"));

    private BuiltinShellCatalog() {
    }

    public static String osName() {
        return isWindowsOs(System.getProperty("os.name", "")) ? "windows" : "linux";
    }

    public static Map<String, ShellCommand> forCurrentOs() {
        return forOs(System.getProperty("os.name", ""));
    }

    /**
     * 按实例上报的 os 字符串（os.name + os.version + os.arch）取目录：含 win 视为 Windows，否则 Linux。
     * 同时兼容本机 osName() 的归一化值 "windows"/"linux"。
     */
    public static Map<String, ShellCommand> forOs(String os) {
        return isWindowsOs(os) ? WINDOWS : LINUX;
    }

    public static boolean isWindowsOs(String os) {
        return os != null && os.toLowerCase(Locale.ROOT).contains("win");
    }

    private static Map<String, ShellCommand> catalog(ShellCommand... commands) {
        Map<String, ShellCommand> map = new LinkedHashMap<>();
        for (ShellCommand command : commands) {
            map.put(command.name, command);
        }
        return Collections.unmodifiableMap(map);
    }
}
