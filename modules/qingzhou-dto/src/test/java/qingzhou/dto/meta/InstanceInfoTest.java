package qingzhou.dto.meta;

import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * 注册侧系统信息填充：内存总量经共享读取点 OsMemory 取值，
 * Linux 下即使扩展接口不可用也有 /proc/meminfo 兜底，构建环境（HotSpot）应能取到正值。
 */
public class InstanceInfoTest {

    @Test
    public void fillSystemInfo_populatesHardwareFacts() {
        InstanceInfo info = new InstanceInfo();
        info.fillSystemInfo();
        Assert.assertTrue(info.getCpuCores() > 0, "CPU 核数应可读取");
        Assert.assertFalse(info.getOs().isEmpty(), "系统描述不应为空");
        Assert.assertTrue(info.getTotalMemoryBytes() > 0, "HotSpot 或 Linux 环境内存总量应可读取");
    }
}