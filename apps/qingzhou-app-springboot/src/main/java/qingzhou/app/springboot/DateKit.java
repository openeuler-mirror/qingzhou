package qingzhou.app.springboot;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Date;

/**
 * 应用内统一时间格式（{@code yyyy-MM-dd HH:mm:ss}）与文件名时间戳。
 */
final class DateKit {
    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private DateKit() {
    }

    static String now() {
        return FMT.format(LocalDateTime.now());
    }

    static String format(Date date) {
        return FMT.format(LocalDateTime.ofInstant(date.toInstant(), ZoneId.systemDefault()));
    }

    static String format(LocalDateTime ldt) {
        return FMT.format(ldt);
    }

    static String stamp() {
        return STAMP.format(LocalDateTime.now());
    }
}
