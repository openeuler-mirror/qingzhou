package qingzhou.logger.impl;

import java.util.Map;

import org.osgi.service.component.annotations.*;
import qingzhou.logger.Logger;
import qingzhou.logger.LoggerProvider;
import qingzhou.logger.audit.AuditEvent;
import qingzhou.logger.audit.AuditLogger;

@Component(configurationPid = "qingzhou-logger", configurationPolicy = ConfigurationPolicy.REQUIRE)
public class AuditLoggerImpl implements AuditLogger {
    // 对应配置文件 qingzhou-logger."audit".*
    private static final String AUDIT_LOGGER_NAME = "audit";

    @Reference
    private LoggerProvider loggerProvider;
    private Logger auditLogger;

    @Activate
    public void init(Map<String, Object> config) {
        // 审计必须落到独立 writer：缺少 audit 名称时快速失败，避免回退默认日志器混入 server 日志
        if (!loggerProvider.hasLogger(AUDIT_LOGGER_NAME))
            throw new IllegalStateException("qingzhou-logger.loggers must contain " + AUDIT_LOGGER_NAME);
        auditLogger = loggerProvider.getLogger(AUDIT_LOGGER_NAME);

        // tinylog 会把 writer 级别抬到不低于全局级别：全局高于 info 时审计的 info 事件会被静默丢弃
        String level = String.valueOf(config.getOrDefault("level", "info"));
        if (level.equalsIgnoreCase("warn") || level.equalsIgnoreCase("error") || level.equalsIgnoreCase("off")) {
            throw new IllegalArgumentException("qingzhou-logger level must be info or lower when audit is enabled, got: " + level);
        }
    }

    @Override
    public void record(AuditEvent event) {
        auditLogger.info(event.toLogLine(System.currentTimeMillis()));
    }
}
