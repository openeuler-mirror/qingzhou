package qingzhou.registry;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * WebShell 白名单条目：命令名 → 固定 argv。argv 是命令行的唯一来源，
 * 用户输入只用于查表，永不参与命令行构造；只读 flag（如 ps aux）固化在此，不接受外部参数。
 */
public final class ShellCommand {
    public final String name;
    public final List<String> argv;
    public final long timeoutMillis;

    ShellCommand(String name, long timeoutMillis, String... argv) {
        this.name = name;
        this.timeoutMillis = timeoutMillis;
        this.argv = Collections.unmodifiableList(Arrays.asList(argv));
    }

    // 自定义命令的统一构造入口：argv 为完整形态（首元素必须是 name），安全裁决在 ShellCommandValidator
    public static ShellCommand of(String name, long timeoutMillis, String... argv) {
        return new ShellCommand(name, timeoutMillis, argv);
    }
}