package qingzhou.logger.impl;

import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.logger.audit.AuditEvent;
import qingzhou.logger.audit.AuditLogger;
import qingzhou.logger.Logger;
import qingzhou.logger.LoggerProvider;

@Component
public class AuditLoggerImpl implements AuditLogger {
    @Reference
    private LoggerProvider loggerProvider;
    private Logger auditLogger;

    @Activate
    public void init() {
        // 审计必须落到独立 writer：缺少 audit 名称时快速失败，避免回退默认日志器混入 server 日志
        if (!loggerProvider.hasLogger(LOGGER_NAME))
            throw new IllegalStateException("qingzhou-logger.loggers must contain " + LOGGER_NAME);
        auditLogger = loggerProvider.getLogger(LOGGER_NAME);
    }

    @Override
    public void record(AuditEvent event) {
        auditLogger.info(event.toLogLine(System.currentTimeMillis()));
    }
}
