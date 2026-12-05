package qingzhou.logger;

import org.testng.Assert;
import org.testng.annotations.Test;
import qingzhou.logger.audit.AuditEvent;

public class AuditEventTest {
    private static final String TIME = "time=\"\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3}\"";

    @Test
    public void toLogLine_fieldsInFixedOrder() {
        AuditEvent event = AuditEvent.of("admin", "login", "user", "u1",
                "success", "127.0.0.1", "t1", "ok");

        Assert.assertTrue(event.toLogLine(0L).matches(TIME
                + " actor=\"admin\" action=\"login\""
                + " targetType=\"user\" targetId=\"u1\" result=\"success\""
                + " clientIp=\"127.0.0.1\" traceId=\"t1\" detail=\"ok\""), event.toLogLine(0L));
    }

    @Test
    public void toLogLine_timeKeepsMillisForEveryTimestamp() {
        AuditEvent event = AuditEvent.of("admin", "login", "success", "ok");

        String line = event.toLogLine(1700000000123L);
        Assert.assertTrue(line.matches(TIME + " .*"), line);
    }

    @Test
    public void toLogLine_escapesBackslashQuoteAndLineBreak() {
        AuditEvent event = AuditEvent.of("a\"b\\c", "login", "success", "line1\nline2\r");

        String line = event.toLogLine(0L);
        Assert.assertTrue(line.contains("actor=\"a\\\"b\\\\c\""), line);
        Assert.assertTrue(line.contains("detail=\"line1\\nline2\\r\""), line);
        Assert.assertFalse(line.contains("\n"), line);
        Assert.assertFalse(line.contains("\r"), line);
    }

    @Test
    public void toLogLine_nullFieldAsEmpty() {
        String line = AuditEvent.of(null, null, null, null).toLogLine(0L);
        Assert.assertTrue(line.contains("actor=\"\""), line);
    }
}
