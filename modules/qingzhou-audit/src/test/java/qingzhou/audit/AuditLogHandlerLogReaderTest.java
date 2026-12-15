package qingzhou.audit;

import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;

import java.util.Comparator;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;

import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

public class AuditLogHandlerLogReaderTest {
    private Path dir;

    @BeforeMethod
    public void setUp() throws IOException {
        dir = Files.createTempDirectory("audit-reader-test");
    }

    @AfterMethod
    public void tearDown() throws IOException {
        try (Stream<Path> paths = Files.walk(dir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        }
    }

    private AuditLogReader reader() {
        return new AuditLogReader(dir.toFile(), "audit_{date:yyyy-MM-dd}_{count}.log");
    }

    private static String line(String time, String actor, String action, String result, String detail) {
        return "time=\"" + time + "\" actor=\"" + actor + "\" action=\"" + action
                + "\" targetType=\"app\" targetId=\"demo\" result=\"" + result
                + "\" clientIp=\"10.0.0.1\" traceId=\"t1\" detail=\"" + detail + "\"";
    }

    private static long millis(int y, int mo, int d, int h, int mi, int s) {
        return LocalDateTime.of(y, mo, d, h, mi, s).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    private static long deadline() {
        return System.currentTimeMillis() + 60_000L;
    }

    private void write(String name, String... lines) throws IOException {
        Files.write(dir.resolve(name), String.join("\n", lines).getBytes(StandardCharsets.UTF_8));
    }

    private void writeGz(String name, String... lines) throws IOException {
        try (Writer writer = new OutputStreamWriter(
                new GZIPOutputStream(Files.newOutputStream(dir.resolve(name))), StandardCharsets.UTF_8)) {
            writer.write(String.join("\n", lines));
        }
    }

    @Test
    public void query_returnsNewestFirstAndParsesFields() throws IOException {
        write("audit_2026-12-09_0.log",
                line("2026-12-09 10:00:00.000", "alice", "login", "success", ""),
                line("2026-12-09 11:00:00.000", "bob", "login", "failure", "bad password"));

        AuditLogReader.Result result = reader().query(
                millis(2026, 12, 8, 0, 0, 0), millis(2026, 12, 10, 0, 0, 0),
                null, null, null, null, 0, 20, deadline());

        Assert.assertEquals(result.total, 2);
        Assert.assertFalse(result.truncated);
        Assert.assertEquals(result.items.size(), 2);
        Assert.assertEquals(result.items.get(0).get("actor"), "bob");
        Assert.assertEquals(result.items.get(0).get("time"), millis(2026, 12, 9, 11, 0, 0));
        Assert.assertEquals(result.items.get(1).get("detail"), "");
    }

    @Test
    public void query_filtersAndPaginates() throws IOException {
        write("audit_2026-12-10_0.log",
                line("2026-12-10 08:00:00.000", "alice", "login", "success", ""),
                line("2026-12-10 09:00:00.000", "alice", "update", "success", "name changed"),
                line("2026-12-10 10:00:00.000", "carol", "update", "failure", "forbidden"));

        long from = millis(2026, 12, 10, 0, 0, 0);
        long to = millis(2026, 12, 10, 23, 0, 0);

        Assert.assertEquals(reader().query(from, to, "alice", null, null, null, 0, 20, deadline()).total, 2);
        Assert.assertEquals(reader().query(from, to, null, "update", null, null, 0, 20, deadline()).total, 2);
        Assert.assertEquals(reader().query(from, to, null, null, "failure", null, 0, 20, deadline()).total, 1);
        Assert.assertEquals(reader().query(from, to, null, null, null, "CAROL", 0, 20, deadline()).total, 1);

        AuditLogReader.Result page = reader().query(from, to, null, null, null, null, 1, 1, deadline());
        Assert.assertEquals(page.total, 3);
        Assert.assertEquals(page.items.size(), 1);
        Assert.assertEquals(page.items.get(0).get("actor"), "alice"); // 次新在前
    }

    @Test
    public void query_readsGzAndSkipsLinkAndInvalidLines() throws IOException {
        writeGz("audit_2026-12-09_0.log.gz",
                line("2026-12-09 23:00:00.000", "alice", "login", "success", ""));
        // 固定名称链接与当天文件内容相同，不应被当作第二个文件读到
        write("audit_2026-12-10_0.log",
                line("2026-12-10 08:00:00.000", "bob", "login", "success", ""),
                "garbage line without fields");
        write("audit.log", line("2026-12-10 08:00:00.000", "bob", "login", "success", ""));

        AuditLogReader.Result result = reader().query(
                millis(2026, 12, 9, 0, 0, 0), millis(2026, 12, 10, 23, 0, 0),
                null, null, null, null, 0, 20, deadline());

        Assert.assertEquals(result.total, 2);
        Assert.assertEquals(result.items.get(0).get("actor"), "bob");
    }

    @Test
    public void query_restoresEscapedCharacters() throws IOException {
        write("audit_2026-12-10_0.log",
                "time=\"2026-12-10 09:00:00.000\" actor=\"alice\" action=\"login\" targetType=\"app\" "
                        + "targetId=\"demo\" result=\"denied\" clientIp=\"10.0.0.1\" traceId=\"t1\" "
                        + "detail=\"escaped \\\" quote and\\nnewline\"");

        AuditLogReader.Result result = reader().query(
                millis(2026, 12, 10, 0, 0, 0), millis(2026, 12, 10, 23, 0, 0),
                null, null, null, null, 0, 20, deadline());

        Assert.assertEquals(result.total, 1);
        Assert.assertEquals(result.items.get(0).get("detail"), "escaped \" quote and\nnewline");
    }

    @Test
    public void query_normalizesLegacyDeniedToFailure() throws IOException {
        // 历史日志把权限拒绝记成 denied，读取时归一化为 failure，按 failure 筛选也能命中
        write("audit_2026-12-10_0.log",
                line("2026-12-10 08:00:00.000", "alice", "execute", "failure", "forbidden"));

        long from = millis(2026, 12, 10, 0, 0, 0);
        long to = millis(2026, 12, 10, 23, 0, 0);
        AuditLogReader.Result result = reader().query(from, to, null, null, "failure", null, 0, 20, deadline());

        Assert.assertEquals(result.total, 1);
        Assert.assertEquals(result.items.get(0).get("result"), "failure");
        Assert.assertEquals(result.items.get(0).get("detail"), "forbidden");
    }

    @Test
    public void query_marksTruncatedAndHandlesOffsetBeyondRange() throws IOException {
        write("audit_2026-12-10_0.log", line("2026-12-10 09:00:00.000", "alice", "login", "success", ""));
        long from = millis(2026, 12, 10, 0, 0, 0);
        long to = millis(2026, 12, 10, 23, 0, 0);

        Assert.assertTrue(reader().query(from, to, null, null, null, null, 0, 20, 0L).truncated);
        Assert.assertEquals(reader().query(from, to, null, null, null, null, 500, 20, deadline()).items.size(), 0);
    }

    @Test
    public void query_deepPageAcrossFiles_keepsSliceOrderAndTotal() throws IOException {
        write("audit_2026-12-09_0.log",
                line("2026-12-09 23:00:00.000", "u1", "login", "success", ""),
                line("2026-12-09 23:30:00.000", "u2", "login", "success", ""));
        write("audit_2026-12-10_0.log",
                line("2026-12-10 08:00:00.000", "u3", "login", "success", ""),
                line("2026-12-10 09:00:00.000", "u4", "login", "success", ""),
                line("2026-12-10 10:00:00.000", "u5", "login", "success", ""));

        AuditLogReader.Result page = reader().query(
                millis(2026, 12, 9, 0, 0, 0), millis(2026, 12, 10, 23, 0, 0),
                null, null, null, null, 2, 2, deadline());

        // 新到旧为 u5 u4 u3 u2 u1，offset=2 起取两条
        Assert.assertEquals(page.total, 5);
        Assert.assertFalse(page.truncated);
        Assert.assertEquals(page.items.size(), 2);
        Assert.assertEquals(page.items.get(0).get("actor"), "u3");
        Assert.assertEquals(page.items.get(1).get("actor"), "u2");
    }

    @Test
    public void query_windowLargerThanMatches_returnsRemainder() throws IOException {
        write("audit_2026-12-10_0.log",
                line("2026-12-10 08:00:00.000", "u1", "login", "success", ""),
                line("2026-12-10 09:00:00.000", "u2", "login", "success", ""));

        AuditLogReader.Result page = reader().query(
                millis(2026, 12, 10, 0, 0, 0), millis(2026, 12, 10, 23, 0, 0),
                null, null, null, null, 1, 10, deadline());

        Assert.assertEquals(page.total, 2);
        Assert.assertEquals(page.items.size(), 1);
        Assert.assertEquals(page.items.get(0).get("actor"), "u1");
    }

    @Test
    public void query_parsesOptionalDeviceField() throws IOException {
        write("audit_2026-12-10_0.log",
                line("2026-12-10 08:00:00.000", "alice", "shell", "success", "")
                        + " device=\"Mozilla/5.0 (Windows NT 10.0)\"",
                line("2026-12-10 09:00:00.000", "bob", "login", "success", ""));

        long from = millis(2026, 12, 10, 0, 0, 0);
        long to = millis(2026, 12, 10, 23, 0, 0);
        AuditLogReader.Result result = reader().query(from, to, null, null, null, null, 0, 20, deadline());

        // 新到旧：bob(login)、alice(shell，带可选字段)；没有设备信息的老记录没有该字段
        Assert.assertEquals(result.items.get(1).get("device"), "Mozilla/5.0 (Windows NT 10.0)");
        Assert.assertNull(result.items.get(0).get("device"));
    }
}
