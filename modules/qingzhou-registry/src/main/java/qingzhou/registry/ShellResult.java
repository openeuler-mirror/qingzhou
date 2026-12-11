package qingzhou.registry;

import java.util.LinkedHashMap;
import java.util.Map;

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

    ShellResult(int exitCode, String output, boolean truncated, long durationMillis, String executed) {
        this.exitCode = exitCode;
        this.output = output;
        this.truncated = truncated;
        this.durationMillis = durationMillis;
        this.executed = executed;
    }

    // 响应字段的唯一出口：中心本地路径与 agent 端点共用，避免两处各自拼装造成契约漂移
    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("exitCode", exitCode);
        map.put("output", output);
        map.put("truncated", truncated);
        map.put("durationMillis", durationMillis);
        map.put("executed", executed);
        return map;
    }
}