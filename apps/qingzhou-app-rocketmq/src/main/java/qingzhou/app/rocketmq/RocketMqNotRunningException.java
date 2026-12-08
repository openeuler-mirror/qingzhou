package qingzhou.app.rocketmq;

/** Broker 未运行或无法 attach 时抛出，由应用级过滤器转换为页面提示。 */
public class RocketMqNotRunningException extends RuntimeException {
    public RocketMqNotRunningException(String home) {
        super("RocketMQ broker is not running or not attachable: " + home);
    }
}
