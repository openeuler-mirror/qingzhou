package qingzhou.registry;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * WebShell 命令危险校验器：中心下发前与 agent 执行前共用，口径一致。
 * 启发式判定，从严（宁可误拒不可漏放）：拦破坏 / 越权 / 执行代码 / 读取密钥类高危命令，
 * 其余读取类风险由 shell_roles（建议仅 admin）与逐次审计兜底，不是本类的职责边界。
 */
public final class ShellCommandValidator {
    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9_-]{0,31}");
    private static final long MAX_TIMEOUT_MILLIS = 30_000;

    private static final Set<String> DANGEROUS_COMMANDS = new HashSet<>(Arrays.asList(
            // shell / 解释器：防绕过
            "sh", "bash", "dash", "zsh", "ksh", "cmd", "powershell", "python", "perl", "ruby", "node",
            // 写 / 破坏
            "rm", "mv", "dd", "mkfs", "fdisk", "parted", "truncate",
            // 权限 / 身份
            "sudo", "su", "chmod", "chown", "chgrp", "useradd", "userdel", "passwd",
            // 开关机
            "reboot", "shutdown", "halt", "poweroff",
            // 进程
            "kill", "killall", "pkill",
            // 挂载
            "mount", "umount",
            // 下载 / 远程
            "curl", "wget", "nc", "scp", "rsync", "ssh", "telnet", "ftp",
            // 定时 / 任务
            "crontab", "at",
            // 版本控制（可触发钩子）
            "git"));

    // 灰命令只放行只读子命令，其余一律拒绝
    private static final Set<String> READONLY_SUBCOMMANDS = new HashSet<>(Arrays.asList(
            "systemctl status", "systemctl list-units", "systemctl list-unit-files", "systemctl show",
            "systemctl is-active", "systemctl is-enabled",
            "docker ps", "docker images", "docker logs", "docker inspect", "docker stats", "docker version",
            "docker info", "docker network ls", "docker volume ls",
            "kubectl get", "kubectl describe", "kubectl logs", "kubectl top", "kubectl explain", "kubectl version"));

    // 危险形态：虽不走 shell，仍从严拒绝，避免管理员误写依赖 shell 语义的命令
    private static final String[] DANGEROUS_TOKENS =
            {"|", ";", "&", ">", "<", "$(", "`", "*", "?", "-delete", "-exec", "-ok", "--force"};

    // 高敏感路径子串（凭据/密钥），命中即拒；可扩展
    private static final String[] SENSITIVE_PATHS =
            {"/etc/shadow", "/etc/gshadow", "id_rsa", "id_dsa", ".pem", ".key",
                    ".aws/credentials", "kubeconfig", ".kube/config", "token"};

    private ShellCommandValidator() {
    }

    public static void validate(ShellCommand command) {
        if (command == null || command.name == null || !NAME.matcher(command.name).matches()) {
            throw new IllegalArgumentException("invalid command name");
        }
        if (command.argv == null || command.argv.isEmpty()) {
            throw new IllegalArgumentException("empty argv");
        }
        if (!command.name.equals(command.argv.get(0))) {
            throw new IllegalArgumentException("argv must start with command name");
        }
        if (command.timeoutMillis <= 0 || command.timeoutMillis > MAX_TIMEOUT_MILLIS) {
            throw new IllegalArgumentException("illegal timeout");
        }

        String base = baseName(command.argv.get(0)).toLowerCase(Locale.ROOT);
        if (DANGEROUS_COMMANDS.contains(base)) {
            throw new IllegalArgumentException("dangerous command");
        }

        if (isGreyCommand(base)) {
            String sub = command.argv.size() < 2 ? "" : command.argv.get(1).toLowerCase(Locale.ROOT);
            if (!READONLY_SUBCOMMANDS.contains(base + " " + sub)) {
                throw new IllegalArgumentException("non-readonly subcommand");
            }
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

    private static boolean isGreyCommand(String base) {
        return "systemctl".equals(base) || "docker".equals(base) || "kubectl".equals(base);
    }

    private static String baseName(String path) {
        int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        return slash >= 0 ? path.substring(slash + 1) : path;
    }
}
