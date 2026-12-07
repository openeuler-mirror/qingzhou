package qingzhou.dto.meta;

import org.testng.Assert;
import org.testng.annotations.Test;

public class AppStateTest {
    @Test
    public void detectState_coversThreeStates() {
        // 没有安装目录：未发现，与有没有进程号无关
        Assert.assertEquals(App.detectState(null, null), App.STATE_NOT_FOUND);
        Assert.assertEquals(App.detectState("", 100L), App.STATE_NOT_FOUND);
        // 有安装目录、没有进程号：未运行
        Assert.assertEquals(App.detectState("/opt/tomcat", null), App.STATE_NOT_RUNNING);
        // 有安装目录、有进程号：运行中
        Assert.assertEquals(App.detectState("/opt/tomcat", 100L), App.STATE_RUNNING);
    }

    @Test
    public void state_absentByDefault() {
        // 内置型应用不设置状态：默认值须为 null，才不会随注册报文下发
        Assert.assertNull(new App().state);
    }
}
