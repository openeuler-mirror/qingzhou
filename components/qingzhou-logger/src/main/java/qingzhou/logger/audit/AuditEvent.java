package qingzhou.logger.audit;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * 审计事件契约：实现方只提供字段值，单行 k=v 的字段顺序与转义由接口统一处理。
 *
 * <p>值统一加双引号并转义反斜杠、引号与换行，防止用户输入破坏日志行边界。</p>
 */
public interface AuditEvent {
    // DateTimeFormatter 不可变且线程安全，静态复用，避免每次写日志重复解析格式串
    DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
    // User-Agent 可能很长（个别客户端会附带扩展信息），落盘前截断
    int MAX_DEVICE_LENGTH = 512;

    String actor();

    String action();

    String targetType();

    String targetId();

    String result();

    String clientIp();

    String traceId();

    String detail();

    /** 操作设备：原始 User-Agent，没有时为 null */
    default String device() {
        return null;
    }

    // 时间由调用方传入，便于测试固定时间，不注入时钟对象
    default String toLogLine(long timeMillis) {
        String time = TIME_FORMAT.format(
                LocalDateTime.ofInstant(Instant.ofEpochMilli(timeMillis), ZoneId.systemDefault()));

        String[] keys = {"time", "actor", "action", "targetType", "targetId", "result", "clientIp", "traceId", "detail"};
        String[] values = {time, actor(), action(),
                targetType(), targetId(), result(), clientIp(), traceId(), detail()};

        StringBuilder line = new StringBuilder();
        for (int i = 0; i < keys.length; i++) {
            append(line, keys[i], values[i]);
        }
        // 可选字段只在有值时追加在行尾：读取侧按 key 解析，多出的键不影响已有记录
        String device = device();
        if (device != null && !device.isEmpty()) {
            append(line, "device", device.length() > MAX_DEVICE_LENGTH ? device.substring(0, MAX_DEVICE_LENGTH) : device);
        }
        return line.toString();
    }

    // 字段之间用空格分隔；值加双引号并转义反斜杠、引号与换行，防止用户输入破坏日志行边界
    static void append(StringBuilder line, String key, String value) {
        if (line.length() > 0) line.append(' ');
        line.append(key).append("=\"");
        String text = value == null ? "" : value;
        for (int j = 0; j < text.length(); j++) {
            char c = text.charAt(j);
            if (c == '\\') {
                line.append("\\\\");
            } else if (c == '"') {
                line.append("\\\"");
            } else if (c == '\r') {
                line.append("\\r");
            } else if (c == '\n') {
                line.append("\\n");
            } else {
                line.append(c);
            }
        }
        line.append('"');
    }

    static AuditEvent of(String actor, String action, String targetType, String targetId,
                         boolean success, String clientIp, String traceId, String detail) {
        return of(actor, action, targetType, targetId, success, clientIp, traceId, detail, null);
    }

    static AuditEvent of(String actor, String action, String targetType, String targetId,
                         boolean success, String clientIp, String traceId, String detail,
                         String device) {
        return new AuditEvent() {
            @Override
            public String actor() {
                return actor;
            }

            @Override
            public String action() {
                return action;
            }

            @Override
            public String targetType() {
                return targetType;
            }

            @Override
            public String targetId() {
                return targetId;
            }

            @Override
            public String result() {
                return success ? "success" : "failure";
            }

            @Override
            public String clientIp() {
                return clientIp;
            }

            @Override
            public String traceId() {
                return traceId;
            }

            @Override
            public String detail() {
                return detail;
            }

            @Override
            public String device() {
                return device;
            }
        };
    }
}
