package qingzhou.dto.meta;

import org.testng.Assert;
import org.testng.annotations.Test;

public class AppStateTest {
    @Test
    public void detectState_detectedAppCoversThreeStates() {
        // 没有安装目录：未发现，与有没有进程号无关
        Assert.assertEquals(App.detectState((String) null, null), App.STATE_NOT_FOUND);
        Assert.assertEquals(App.detectState("", 100L), App.STATE_NOT_FOUND);
        // 有安装目录、没有进程号：未运行
        Assert.assertEquals(App.detectState("/opt/tomcat", null), App.STATE_NOT_RUNNING);
        // 有安装目录、有进程号：运行中
        Assert.assertEquals(App.detectState("/opt/tomcat", 100L), App.STATE_RUNNING);
    }

    @Test
    public void detectState_nonDetectedAppIsAlwaysRunning() {
        // 非探测型应用随平台一起运行：没有安装目录和进程号，状态也固定为运行中
        App app = new App();
        app.state = App.detectState(app, null);

        Assert.assertEquals(app.state, App.STATE_RUNNING);
        // 之后刷新状态时结果不变
        Assert.assertEquals(App.detectState(app, null), App.STATE_RUNNING);
    }

    @Test
    public void state_absentByDefault() {
        // 应用启动时才会写入状态：默认值须为 null，才不会随注册报文下发
        Assert.assertNull(new App().state);
    }
}
