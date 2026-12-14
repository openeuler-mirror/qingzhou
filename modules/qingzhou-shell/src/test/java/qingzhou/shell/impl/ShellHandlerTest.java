package qingzhou.shell.impl;

import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * 中心 shell 端点的路径解析：实例编号取自 /shell/ 之后的一段，防止把 bundle 前缀误当实例编号。
 */
public class ShellHandlerTest {

    @Test
    public void instanceIdStripsShellPrefix() {
        Assert.assertEquals(ShellHandler.instanceIdOf("/shell/abc-123"), "abc-123");
        Assert.assertEquals(ShellHandler.instanceIdOf("/shell/-"), "-");
        Assert.assertNull(ShellHandler.instanceIdOf("/shell/"));
        Assert.assertNull(ShellHandler.instanceIdOf("/shell"));
        Assert.assertNull(ShellHandler.instanceIdOf("/shell/a/b"));
        Assert.assertNull(ShellHandler.instanceIdOf("/other/a"));
        Assert.assertNull(ShellHandler.instanceIdOf(null));
    }
}
