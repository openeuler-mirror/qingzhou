package qingzhou.registry;

import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * 危险校验器口径：内建命令全部放行、危险/敏感/危险形态/非只读子命令一律拒绝。
 */
public class ShellCommandValidatorTest {

    @Test
    public void allBuiltinCommandsPass() {
        for (String os : new String[]{"linux", "windows"}) {
            for (ShellCommand command : BuiltinShellCatalog.forOs(os).values()) {
                ShellCommandValidator.validate(command); // 不应抛异常
            }
        }
    }

    @Test
    public void rejectsDangerousExecutables() {
        assertRejected(ShellCommand.of("rm", 10_000, "rm", "-rf", "/"));
        assertRejected(ShellCommand.of("sudo", 10_000, "sudo", "cat", "/etc/shadow"));
        assertRejected(ShellCommand.of("sh", 10_000, "sh", "-c", "whoami"));
        assertRejected(ShellCommand.of("curl", 10_000, "curl", "http://127.0.0.1"));
        assertRejected(ShellCommand.of("scp", 10_000, "scp", "a", "b"));
        assertRejected(ShellCommand.of("git", 10_000, "git", "status"));
    }

    @Test
    public void rejectsSensitivePaths() {
        assertRejected(ShellCommand.of("cat", 10_000, "cat", "/etc/shadow"));
        assertRejected(ShellCommand.of("cat", 10_000, "cat", "/root/.ssh/id_rsa"));
        assertRejected(ShellCommand.of("cat", 10_000, "cat", "/home/u/.kube/config"));
        assertRejected(ShellCommand.of("cat", 10_000, "cat", "/home/u/.aws/credentials"));
    }

    @Test
    public void rejectsDangerousTokens() {
        assertRejected(ShellCommand.of("ls", 10_000, "ls", "-l", "|", "grep"));
        assertRejected(ShellCommand.of("echo", 10_000, "echo", "$(whoami)"));
        assertRejected(ShellCommand.of("find", 10_000, "find", "/", "-delete"));
        assertRejected(ShellCommand.of("cat", 10_000, "cat", "a;b"));
        assertRejected(ShellCommand.of("cat", 10_000, "cat", "a>b"));
    }

    @Test
    public void rejectsNonReadonlyGreySubcommand() {
        assertRejected(ShellCommand.of("systemctl", 10_000, "systemctl", "start", "nginx"));
        assertRejected(ShellCommand.of("docker", 10_000, "docker", "exec", "-it", "x", "sh"));
        assertRejected(ShellCommand.of("kubectl", 10_000, "kubectl", "delete", "pod"));
    }

    @Test
    public void rejectsBadShape() {
        assertRejected(ShellCommand.of("UPPER", 10_000, "UPPER")); // 大写名
        assertRejected(ShellCommand.of("cat", 10_000, "ls", "-l")); // argv[0] != name
        assertRejected(ShellCommand.of("cat", 31_000, "cat")); // 超时越界
        assertRejected(ShellCommand.of("cat", 0, "cat")); // 超时非法
    }

    @Test
    public void allowsReadonlyCustomCommands() {
        assertAllowed(ShellCommand.of("du", 10_000, "du", "-sh", "/data"));
        assertAllowed(ShellCommand.of("journalctl", 10_000, "journalctl", "-u", "qingzhou", "-n", "50"));
        assertAllowed(ShellCommand.of("docker", 10_000, "docker", "ps"));
        assertAllowed(ShellCommand.of("systemctl", 10_000, "systemctl", "status", "nginx"));
        assertAllowed(ShellCommand.of("kubectl", 10_000, "kubectl", "get", "pods"));
    }

    private static void assertAllowed(ShellCommand command) {
        try {
            ShellCommandValidator.validate(command);
        } catch (IllegalArgumentException e) {
            Assert.fail("should allow " + command.name + ": " + e.getMessage());
        }
    }

    private static void assertRejected(ShellCommand command) {
        try {
            ShellCommandValidator.validate(command);
            Assert.fail("should reject " + command.name);
        } catch (IllegalArgumentException ignored) {
            // expected
        }
    }
}
