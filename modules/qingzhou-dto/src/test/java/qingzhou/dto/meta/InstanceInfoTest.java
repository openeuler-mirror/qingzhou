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

    @Test
    public void copySystemInfo_copiesFactsOnly() {
        InstanceInfo source = new InstanceInfo();
        source.fillSystemInfo();
        source.setId("source-id");
        InstanceInfo target = new InstanceInfo();
        target.fillSystemInfo();

        target.copySystemInfo(source);

        Assert.assertEquals(target.getOs(), source.getOs());
        Assert.assertEquals(target.getCpuCores(), source.getCpuCores());
        Assert.assertEquals(target.getTotalMemoryBytes(), source.getTotalMemoryBytes());
        Assert.assertEquals(target.getPid(), source.getPid());
        Assert.assertEquals(target.getJvmVersion(), source.getJvmVersion());
        Assert.assertEquals(target.getJavaHome(), source.getJavaHome());
        Assert.assertEquals(target.getHome(), source.getHome());
        // 实例编号不是系统信息：复制不能改掉目标自己的编号
        Assert.assertNull(target.getId(), "实例编号不应被系统信息复制覆盖");
    }
}