package qingzhou.engine;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

public final class Log {
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private Log() {
    }

    public static void warn(String message) {
        System.err.println(LocalDateTime.now().format(TIME_FORMAT) + " [WARN] " + message);
    }
}
