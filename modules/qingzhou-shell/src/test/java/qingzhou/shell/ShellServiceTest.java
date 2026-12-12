package qingzhou.shell;

import java.util.Collections;
import java.util.Map;

import org.testng.Assert;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;
import qingzhou.shell.impl.ShellCommand;
import qingzhou.shell.impl.ShellServiceImpl;

/**
 * 白名单与执行器的公开行为：默认拒绝、真实命令执行与输出回传。
 * 只走公开接口；hostname 在 Linux/Windows 均存在，测试跨平台可跑。
 */
public class ShellServiceTest {
    private ShellServiceImpl executor;

    @BeforeClass
    public void startExecutor() {
        executor = new ShellServiceImpl();
        executor.start();
    }

    @AfterClass(alwaysRun = true)
    public void stopExecutor() {
        executor.stop();
    }

    @Test
    public void catalogRejectsSensitiveAndWriteCommandsByDefault() {
        Map<String, ShellCommand> catalog = ShellCommand.forCurrentOs();
        Assert.assertFalse(catalog.isEmpty());
        for (String forbidden : new String[]{"env", "printenv", "set", "history",
                "sh", "bash", "cmd", "powershell", "rm", "kill", "reboot", "sudo", "top", "vi"}) {
            Assert.assertNull(catalog.get(forbidden), "sensitive/write command must not be whitelisted: " + forbidden);
        }
    }

    @Test
    public void executeHostnameReturnsOutput() throws Exception {
        Assert.assertNotNull(ShellCommand.forCurrentOs().get("hostname"));
        ShellResult result = executor.execute(Collections.singletonMap("command", "hostname"));
        Assert.assertEquals(result.exitCode, 0);
        Assert.assertFalse(result.output.trim().isEmpty());
        Assert.assertFalse(result.truncated);
        Assert.assertEquals(result.executed, "hostname");
    }

    @Test
    public void executeWhoamiReturnsIdentity() throws Exception {
        Assert.assertNotNull(ShellCommand.forCurrentOs().get("whoami"));
        ShellResult result = executor.execute(Collections.singletonMap("command", "whoami"));
        Assert.assertEquals(result.exitCode, 0);
        Assert.assertFalse(result.output.trim().isEmpty());
    }
}