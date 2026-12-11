package qingzhou.registry;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * WebShell 命令白名单（单一真源）：agent 端点与中心本地执行共用此表，默认拒绝。
 * 只收录零参数只读命令或固化只读 flag 的形态；敏感命令（env/printenv/history）、
 * shell 解释器（sh/bash/cmd/powershell）与交互命令（top/vi，Windows 的 date/time/wmic）一律不入表。
 * 增删命令只改这里，中心与前端不持有副本。
 */
public final class ShellCatalog {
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
            new ShellCommand("systeminfo", SLOW_TIMEOUT_MILLIS, "systeminfo"));

    private ShellCatalog() {
    }

    public static String osName() {
        return isWindows() ? "windows" : "linux";
    }

    public static Map<String, ShellCommand> forCurrentOs() {
        return isWindows() ? WINDOWS : LINUX;
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    private static Map<String, ShellCommand> catalog(ShellCommand... commands) {
        Map<String, ShellCommand> map = new LinkedHashMap<>();
        for (ShellCommand command : commands) {
            map.put(command.name, command);
        }
        return Collections.unmodifiableMap(map);
    }
}