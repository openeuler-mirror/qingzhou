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

    String actor();

    String action();

    String targetType();

    String targetId();

    String result();

    String clientIp();

    String traceId();

    String detail();

    // 时间由调用方传入，便于测试固定时间，不注入时钟对象
    default String toLogLine(long timeMillis) {
        String time = TIME_FORMAT.format(
                LocalDateTime.ofInstant(Instant.ofEpochMilli(timeMillis), ZoneId.systemDefault()));

        String[] keys = {"time", "actor", "action", "targetType", "targetId", "result", "clientIp", "traceId", "detail"};
        String[] values = {time, actor(), action(),
                targetType(), targetId(), result(), clientIp(), traceId(), detail()};

        StringBuilder line = new StringBuilder();
        for (int i = 0; i < keys.length; i++) {
            if (i > 0) line.append(' ');
            line.append(keys[i]).append("=\"");
            String value = values[i] == null ? "" : values[i];
            for (int j = 0; j < value.length(); j++) {
                char c = value.charAt(j);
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
        return line.toString();
    }

    static AuditEvent of(String actor, String action, String targetType, String targetId,
                         String result, String clientIp, String traceId, String detail) {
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
                return result;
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
        };
    }

    static AuditEvent of(String actor, String action, String result, String detail) {
        return of(actor, action, "", "", result, "", "", detail);
    }
}
