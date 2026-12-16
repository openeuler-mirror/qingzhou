package qingzhou.common;

import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * 唯一读取点契约：总量缓存后跨读取路径一致；动态量在有效区间内。
 * 缺失值的上报策略属各调用模块，不在此测试。
 */
public class OsMemoryTest {

    @Test
    public void totalBytes_isCachedAndConsistentWithSnapshot() {
        long total = OsMemory.totalBytes();
        Assert.assertEquals(OsMemory.totalBytes(), total, "总量应缓存，多次读取不变");
        Assert.assertEquals(OsMemory.read().totalBytes, total, "快照总量与单值读取须同源");
    }

    @Test
    public void read_dynamicValuesWithinValidRanges() {
        OsMemory.Snapshot snapshot = OsMemory.read();
        if (snapshot.totalBytes > 0) {
            Assert.assertTrue(snapshot.freeBytes >= 0 && snapshot.freeBytes <= snapshot.totalBytes,
                    "空闲内存越界: " + snapshot.freeBytes + "/" + snapshot.totalBytes);
        }
        if (snapshot.swapTotalBytes > 0) {
            Assert.assertTrue(snapshot.swapFreeBytes >= 0 && snapshot.swapFreeBytes <= snapshot.swapTotalBytes,
                    "空闲交换区越界: " + snapshot.swapFreeBytes + "/" + snapshot.swapTotalBytes);
        }
    }
}