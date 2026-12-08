package qingzhou.app.kafka;

/**
 * attach 失败时抛出：探测到的安装路径下没有运行中的 Kafka Broker，或目标 PID 已被系统复用。
 * 继承 Error 而非 RuntimeException：{@link KafkaJmx#read} 的 catch(Exception) 重试会穿透它，
 * 模型层的异常包装也会穿透它，最终由 {@link KafkaApp} 注册的 ActionFilter 转为 response.error()。
 */
class KafkaNotRunningException extends Error {
    KafkaNotRunningException(String kafkaHome) {
        super("未找到与安装路径匹配的运行中 Kafka Broker: " + kafkaHome);
    }
}
