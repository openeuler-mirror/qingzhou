package qingzhou.common;

import org.testng.Assert;
import org.testng.annotations.Test;

public class HansHantTest {
    @Test
    public void toHant_simplifiedText_converted() {
        Assert.assertEquals(HansHant.toHant("系统当前内存使用率"), "系統當前內存使用率");
        Assert.assertEquals(HansHant.toHant("活动连接数"), "活動連接數");
        Assert.assertEquals(HansHant.toHant("AI 记忆"), "AI 記憶");
    }

    @Test
    public void toHant_textWithoutMapping_keptAsIs() {
        Assert.assertEquals(HansHant.toHant("HTTP 200 /metrics"), "HTTP 200 /metrics");
        Assert.assertEquals(HansHant.toHant(""), "");
    }

    @Test
    public void toHant_null_null() {
        Assert.assertNull(HansHant.toHant(null));
    }

    @Test
    public void load_calledRepeatedly_idempotent() {
        HansHant.load();
        HansHant.load();
        Assert.assertEquals(HansHant.toHant("数据库"), "數據庫");
    }
}
