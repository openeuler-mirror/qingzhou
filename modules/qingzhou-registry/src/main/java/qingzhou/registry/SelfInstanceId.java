package qingzhou.registry;

import java.util.UUID;

/**
 * 本进程实例的对外编号：类加载时一次性自生成、不可变，无外部写入。
 * agent 取 {@link #id()} 随注册上报，registry 用 {@link #matches(String)} 识别“自己注册自己”，
 * 两端读同一个值，无需用 IP、端口、网卡去猜目标是不是自己。
 * 与 {@link Constants#LOCAL_INSTANCE_ID}（对内固定为 "-"）是同一实例的两个身份。
 */
public final class SelfInstanceId {
    private static final String VALUE = UUID.randomUUID().toString();

    private SelfInstanceId() {
    }

    public static String id() {
        return VALUE;
    }

    public static boolean matches(String instanceId) {
        return VALUE.equals(instanceId);
    }
}
