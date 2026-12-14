package qingzhou.shell.impl;

import java.util.*;
import java.util.regex.Pattern;

/**
 * WebShell 命令域：白名单条目数据 + 内建目录（fail-closed 基线）+ 危险校验（中心与 agent 同口径）。
 * argv 是命令行的唯一来源，用户输入只用于查表；只读 flag 固化在内建目录，不接受外部参数。
 * 注意：危险校验是黑名单口径，只防误用与常见危险形态，不构成安全边界（解释器变体等可绕过）；
 * 真正的边界是信封加密与中心的可信地位，见 agent 侧 Shell 端点的信任模型说明。
 */
final class ShellCommand {
    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9_-]{0,31}");

    // —— 危险校验 ——
    // shell/解释器、破坏、越权、下载、定时、版本控制（可触发钩子）一律拒绝
    private static final Set<String> DANGEROUS_COMMANDS = new HashSet<>(Arrays.asList(
            "sh", "bash", "dash", "zsh", "ksh", "cmd", "powershell", "python", "perl", "ruby", "node",
            "rm", "mv", "dd", "mkfs", "fdisk", "parted", "truncate",
            "sudo", "su", "chmod", "chown", "chgrp", "useradd", "userdel", "passwd",
            "reboot", "shutdown", "halt", "poweroff",
            "kill", "killall", "pkill",
            "mount", "umount",
            "curl", "wget", "nc", "scp", "rsync", "ssh", "telnet", "ftp",
            "crontab", "at",
            "git"));

    // 灰命令只放行只读子命令，其余一律拒绝；新增灰命令只需在此加一行
    private static final Map<String, Set<String>> READONLY_SUBCOMMANDS = new HashMap<>();

    static {
        READONLY_SUBCOMMANDS.put("systemctl", readonly("status", "list-units", "list-unit-files", "show", "is-active", "is-enabled"));
        READONLY_SUBCOMMANDS.put("docker", readonly("ps", "images", "logs", "inspect", "stats", "version", "info",
                "network ls", "volume ls"));
        READONLY_SUBCOMMANDS.put("kubectl", readonly("get", "describe", "logs", "top", "explain", "version"));
    }

    // 危险形态：虽不走 shell，仍从严拒绝，避免管理员误写依赖 shell 语义的命令
    private static final String[] DANGEROUS_TOKENS =
            {"|", ";", "&", ">", "<", "$(", "`", "*", "?", "-delete", "-exec", "-ok", "--force"};

    // 高敏感路径子串（凭据/密钥），命中即拒
    private static final String[] SENSITIVE_PATHS =
            {"/etc/shadow", "/etc/gshadow", "id_rsa", "id_dsa", ".pem", ".key",
                    ".aws/credentials", "kubeconfig", ".kube/config", "token"};

    // —— 内建目录（只收零参数只读或固化只读 flag 的形态） ——
    private static final Map<String, ShellCommand> LINUX = catalog(
            "uptime",
            "date",
            "hostname",
            "vmstat",
            "uname -a",
            "lscpu",
            "nproc",
            "free -m",
            "df -h",
            "whoami",
            "id",
            "pwd",
            "w",
            "last",
            "ifconfig",
            "netstat -tuln",
            "ss -tuln",
            "ps aux",
            "jps");

    private static final Map<String, ShellCommand> WINDOWS = catalog(
            "hostname",
            "whoami",
            "ipconfig",
            "tasklist",
            "netstat -an",
            "systeminfo",
            "jps");

    final List<String> argv;

    private ShellCommand(String... argv) {
        this.argv = Collections.unmodifiableList(Arrays.asList(argv));
    }

    // 自定义命令统一构造入口：argv 为完整形态（首元素即命令名），安全裁决在 validate
    static ShellCommand of(String... argv) {
        return new ShellCommand(argv);
    }

    enum Os {
        WINDOWS, LINUX;

        // 按实例上报的 os 字符串取值：含 win 视为 Windows，否则 Linux
        static Os of(String os) {
            return os != null && os.toLowerCase(Locale.ROOT).contains("win") ? WINDOWS : LINUX;
        }
    }

    static Map<String, ShellCommand> forCurrentOs() {
        return forOs(Os.of(System.getProperty("os.name", "")));
    }

    static Map<String, ShellCommand> forOs(Os os) {
        return os == Os.WINDOWS ? WINDOWS : LINUX;
    }

    static boolean isInvalidName(String name) {
        return name == null || !NAME.matcher(name).matches();
    }

    static void validate(ShellCommand command) {
        if (command == null || command.argv == null || command.argv.isEmpty()
                || isInvalidName(command.argv.get(0))) {
            throw new IllegalArgumentException("invalid command name");
        }

        // NAME 只允许小写字母/数字/下划线/连字符，argv[0] 已无路径分隔符与大小写差异
        String base = command.argv.get(0).toLowerCase(Locale.ROOT);
        if (DANGEROUS_COMMANDS.contains(base)) {
            throw new IllegalArgumentException("dangerous command");
        }

        Set<String> readonly = READONLY_SUBCOMMANDS.get(base);
        if (readonly != null && !isReadonly(readonly, command.argv)) {
            throw new IllegalArgumentException("non-readonly subcommand");
        }

        for (String arg : command.argv) {
            for (String token : DANGEROUS_TOKENS) {
                if (arg.contains(token)) {
                    throw new IllegalArgumentException("dangerous argument");
                }
            }
            String lower = arg.toLowerCase(Locale.ROOT);
            for (String sensitive : SENSITIVE_PATHS) {
                if (lower.contains(sensitive)) {
                    throw new IllegalArgumentException("sensitive path");
                }
            }
        }
    }

    // 子命令须与白名单完全一致，或以“白名单项 + 空格”开头（其后为参数）；支持 network ls 这类多词子命令
    private static boolean isReadonly(Set<String> readonly, List<String> argv) {
        StringBuilder joined = new StringBuilder();
        for (int i = 1; i < argv.size(); i++) {
            joined.append(i > 1 ? " " : "").append(argv.get(i).toLowerCase(Locale.ROOT));
        }
        String sub = joined.toString();
        for (String allowed : readonly) {
            if (sub.equals(allowed) || sub.startsWith(allowed + " ")) return true;
        }
        return false;
    }

    private static Set<String> readonly(String... subcommands) {
        return Collections.unmodifiableSet(new HashSet<>(Arrays.asList(subcommands)));
    }

    private static Map<String, ShellCommand> catalog(String... commandLines) {
        Map<String, ShellCommand> map = new LinkedHashMap<>();
        for (String line : commandLines) {
            ShellCommand command = new ShellCommand(line.split("\\s+"));
            map.put(command.argv.get(0), command);
        }
        return Collections.unmodifiableMap(map);
    }
}
