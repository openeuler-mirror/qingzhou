package qingzhou.shell;

/**
 * 只读命令执行结果。exitCode 沿用 shell 约定：127 命令不存在，124 超时被杀。
 * executed 是实际执行形态（含固化 flag），供终端回显保持透明。
 */
public final class ShellResult {
    public final int exitCode;
    public final String output;
    public final boolean truncated;
    public final long durationMillis;
    public final String executed;

    public ShellResult(int exitCode, String output, boolean truncated, long durationMillis, String executed) {
        this.exitCode = exitCode;
        this.output = output;
        this.truncated = truncated;
        this.durationMillis = durationMillis;
        this.executed = executed;
    }
}