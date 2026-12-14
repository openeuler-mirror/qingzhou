package qingzhou.app.jetty;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Date;

/**
 * 统一 Jetty 应用内的时间戳格式（{@code yyyy-MM-dd HH:mm:ss}）。
 */
final class DateKit {
    private static final DateTimeFormatter FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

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
}
