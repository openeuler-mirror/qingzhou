package qingzhou.logger.audit;

/**
 * 审计日志入口：以 info 级别写入独立的 audit 日志器，
 * 不经过 warn/error 的限流窗口，避免关键审计事件被合并。
 */
public interface AuditLogger {
    String LOGGER_NAME = "audit";

    void record(AuditEvent event);
}
