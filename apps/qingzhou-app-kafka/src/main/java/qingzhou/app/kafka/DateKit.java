package qingzhou.app.kafka;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Date;

/** 时间格式化工具：统一本应用内监控时间戳与日志修改时间的展示格式。 */
final class DateKit {
    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private DateKit() {
    }

    static String now() {
        return FMT.format(LocalDateTime.now());
    }

    static String format(Date date) {
        return FMT.format(LocalDateTime.ofInstant(date.toInstant(), ZoneId.systemDefault()));
    }
}
