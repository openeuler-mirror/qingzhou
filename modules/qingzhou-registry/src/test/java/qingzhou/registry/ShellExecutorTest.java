package qingzhou.registry;

import java.util.Map;

import org.testng.Assert;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

/**
 * 白名单与执行器的公开行为：默认拒绝、固定 argv 不变式、真实命令执行与输出回传。
 * 只走公开接口；hostname 在 Linux/Windows 均存在，测试跨平台可跑。
 */
public class ShellExecutorTest {
    private ShellExecutor executor;

    @BeforeClass
    public void startExecutor() {
        executor = new ShellExecutor();
        executor.start();
    }

    @AfterClass(alwaysRun = true)
    public void stopExecutor() {
        executor.stop();
    }

    @Test
    public void catalogRejectsSensitiveAndWriteCommandsByDefault() {
        Map<String, ShellCommand> catalog = BuiltinShellCatalog.forCurrentOs();
        Assert.assertFalse(catalog.isEmpty());
        for (String forbidden : new String[]{"env", "printenv", "set", "history",
                "sh", "bash", "cmd", "powershell", "rm", "kill", "reboot", "sudo", "top", "vi"}) {
            Assert.assertNull(catalog.get(forbidden), "sensitive/write command must not be whitelisted: " + forbidden);
        }
    }

    @Test
    public void everyEntryArgvStartsWithItsName() {
        // 固定 argv 不变式：命令名即 argv 首元素，用户输入没有进入命令线的通道
        for (ShellCommand command : BuiltinShellCatalog.forCurrentOs().values()) {
            Assert.assertEquals(command.argv.get(0), command.name);
            Assert.assertTrue(command.timeoutMillis > 0);
        }
    }

    @Test
    public void executeHostnameReturnsOutput() throws Exception {
        ShellCommand hostname = BuiltinShellCatalog.forCurrentOs().get("hostname");
        Assert.assertNotNull(hostname);
        ShellResult result = executor.execute(hostname);
        Assert.assertEquals(result.exitCode, 0);
        Assert.assertFalse(result.output.trim().isEmpty());
        Assert.assertFalse(result.truncated);
        Assert.assertEquals(result.executed, "hostname");
    }

    @Test
    public void executeWhoamiReturnsIdentity() throws Exception {
        ShellCommand whoami = BuiltinShellCatalog.forCurrentOs().get("whoami");
        Assert.assertNotNull(whoami);
        ShellResult result = executor.execute(whoami);
        Assert.assertEquals(result.exitCode, 0);
        Assert.assertFalse(result.output.trim().isEmpty());
    }
}