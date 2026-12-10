package qingzhou.logger.impl;

import java.lang.reflect.Field;
import java.util.HashMap;

import org.testng.Assert;
import org.testng.annotations.Test;
import qingzhou.logger.Logger;
import qingzhou.logger.LoggerProvider;
import qingzhou.logger.audit.AuditEvent;

public class AuditLoggerImplTest {
    @Test
    public void init_auditLoggerMissing_failsFast() {
        AuditLoggerImpl audit = new AuditLoggerImpl();
        setLoggerProvider(audit, new StubProvider(false, null));

        try {
            audit.init(new HashMap<>());
            Assert.fail("缺少 audit 日志器时应快速失败");
        } catch (IllegalStateException expected) {
        }
    }

    @Test
    public void record_writesFormattedLineToAuditLogger() {
        RecordingLogger logger = new RecordingLogger();
        AuditLoggerImpl audit = new AuditLoggerImpl();
        setLoggerProvider(audit, new StubProvider(true, logger));
        audit.init(new HashMap<>());

        audit.record(AuditEvent.of("admin", "login", "success", "ok"));

        Assert.assertNotNull(logger.message);
        Assert.assertTrue(logger.message.startsWith("time=\""), logger.message);
        Assert.assertTrue(logger.message.contains("actor=\"admin\""), logger.message);
        Assert.assertTrue(logger.message.contains("action=\"login\""), logger.message);
    }

    // 反射仅用于注入协作者
    private static void setLoggerProvider(AuditLoggerImpl audit, LoggerProvider provider) {
        try {
            Field field = AuditLoggerImpl.class.getDeclaredField("loggerProvider");
            field.setAccessible(true);
            field.set(audit, provider);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static final class StubProvider implements LoggerProvider {
        private final boolean hasAudit;
        private final Logger logger;

        StubProvider(boolean hasAudit, Logger logger) {
            this.hasAudit = hasAudit;
            this.logger = logger;
        }

        @Override
        public Logger getLogger(String name) {
            return logger;
        }

        @Override
        public boolean hasLogger(String name) {
            return hasAudit;
        }
    }

    private static final class RecordingLogger implements Logger {
        private String message;

        @Override
        public boolean isDebugEnabled() {
            return false;
        }

        @Override
        public void debug(String msg) {
        }

        @Override
        public void debug(String msg, Throwable t) {
        }

        @Override
        public boolean isInfoEnabled() {
            return true;
        }

        @Override
        public void info(String msg) {
            this.message = msg;
        }

        @Override
        public void info(String msg, Throwable t) {
            this.message = msg;
        }

        @Override
        public boolean isWarnEnabled() {
            return false;
        }

        @Override
        public void warn(String msg) {
        }

        @Override
        public void warn(String msg, Throwable t) {
        }

        @Override
        public boolean isErrorEnabled() {
            return false;
        }

        @Override
        public void error(String msg) {
        }

        @Override
        public void error(String msg, Throwable t) {
        }
    }
}
