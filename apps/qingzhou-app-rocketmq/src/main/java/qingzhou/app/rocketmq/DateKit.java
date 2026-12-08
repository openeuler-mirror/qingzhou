package qingzhou.app.rocketmq;

import java.text.SimpleDateFormat;
import java.util.Date;

final class DateKit {
    private DateKit() {
    }

    static String now() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date());
    }

    static String format(Date date) {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(date);
    }
}
