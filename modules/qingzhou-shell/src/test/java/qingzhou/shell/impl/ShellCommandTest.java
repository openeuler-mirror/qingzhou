package qingzhou.shell.impl;

import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * 危险校验器口径：内建命令全部放行、危险/敏感/危险形态/非只读子命令一律拒绝。
 */
public class ShellCommandTest {

    @Test
    public void allBuiltinCommandsPass() {
        for (ShellCommand.Os os : ShellCommand.Os.values()) {
            for (ShellCommand command : ShellCommand.forOs(os).values()) {
                ShellCommand.validate(command); // 不应抛异常
            }
        }
    }

    @Test
    public void rejectsDangerousExecutables() {
        assertRejected(ShellCommand.of("rm", "-rf", "/"));
        assertRejected(ShellCommand.of("sudo", "cat", "/etc/shadow"));
        assertRejected(ShellCommand.of("sh", "-c", "whoami"));
        assertRejected(ShellCommand.of("curl", "http://127.0.0.1"));
        assertRejected(ShellCommand.of("scp", "a", "b"));
        assertRejected(ShellCommand.of("git", "status"));
    }

    @Test
    public void rejectsSensitivePaths() {
        assertRejected(ShellCommand.of("cat", "/etc/shadow"));
        assertRejected(ShellCommand.of("cat", "/root/.ssh/id_rsa"));
        assertRejected(ShellCommand.of("cat", "/home/u/.kube/config"));
        assertRejected(ShellCommand.of("cat", "/home/u/.aws/credentials"));
    }

    @Test
    public void rejectsDangerousTokens() {
        assertRejected(ShellCommand.of("ls", "-l", "|", "grep"));
        assertRejected(ShellCommand.of("echo", "$(whoami)"));
        assertRejected(ShellCommand.of("find", "/", "-delete"));
        assertRejected(ShellCommand.of("cat", "a;b"));
        assertRejected(ShellCommand.of("cat", "a>b"));
    }

    @Test
    public void rejectsNonReadonlyGreySubcommand() {
        assertRejected(ShellCommand.of("systemctl", "start", "nginx"));
        assertRejected(ShellCommand.of("docker", "exec", "-it", "x", "sh"));
        assertRejected(ShellCommand.of("kubectl", "delete", "pod"));
    }

    @Test
    public void rejectsBadShape() {
        assertRejected(ShellCommand.of("UPPER")); // 大写名（name 即 argv[0]）
    }

    @Test
    public void allowsReadonlyCustomCommands() {
        assertAllowed(ShellCommand.of("du", "-sh", "/data"));
        assertAllowed(ShellCommand.of("journalctl", "-u", "qingzhou", "-n", "50"));
        assertAllowed(ShellCommand.of("docker", "ps"));
        assertAllowed(ShellCommand.of("systemctl", "status", "nginx"));
        assertAllowed(ShellCommand.of("kubectl", "get", "pods"));
        assertAllowed(ShellCommand.of("docker", "network", "ls")); // 多词子命令
    }

    private static void assertAllowed(ShellCommand command) {
        try {
            ShellCommand.validate(command);
        } catch (IllegalArgumentException e) {
            Assert.fail("should allow " + command.argv.get(0) + ": " + e.getMessage());
        }
    }

    private static void assertRejected(ShellCommand command) {
        try {
            ShellCommand.validate(command);
            Assert.fail("should reject " + command.argv.get(0));
        } catch (IllegalArgumentException ignored) {
            // expected
        }
    }
}
