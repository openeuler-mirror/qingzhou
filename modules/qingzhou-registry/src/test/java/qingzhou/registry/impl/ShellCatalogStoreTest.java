package qingzhou.registry.impl;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;
import qingzhou.registry.ShellCommand;

/**
 * 配置文件加载：合法命令进入目录、危险/重复命令被忽略、修改文件后热加载。
 */
public class ShellCatalogStoreTest {
    private Path temp;
    private Path file;
    private ShellCatalogStore store;

    @BeforeMethod
    public void setUp() throws Exception {
        temp = Files.createTempDirectory("shell-store-test-");
        Files.createDirectories(temp.resolve("conf"));
        file = temp.resolve("conf").resolve("shell-commands.conf");
        store = new ShellCatalogStore();
        Map<String, String> config = new HashMap<>();
        config.put("qingzhou.instance", temp.toString());
        store.start(config);
    }

    @AfterMethod(alwaysRun = true)
    public void tearDown() throws Exception {
        try (java.util.stream.Stream<Path> stream = Files.walk(temp)) {
            stream.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (Exception ignored) {
                }
            });
        }
    }

    @Test
    public void loadsReadonlyCustomCommands() throws Exception {
        write("# comment\n" +
                "du -sh /data\n" +
                "journalctl -u qingzhou -n 50\n");
        Map<String, ShellCommand> merged = store.merged("linux");
        Assert.assertNotNull(merged.get("du"));
        Assert.assertNotNull(merged.get("journalctl"));
        // 内建目录仍在
        Assert.assertNotNull(merged.get("hostname"));
    }

    @Test
    public void skipsDangerousAndDuplicateLines() throws Exception {
        write("rm -rf /\n" +
                "uptime\n" +
                "systemctl start nginx\n" +
                "du -sh /data\n");
        Map<String, ShellCommand> merged = store.merged("linux");
        Assert.assertNull(merged.get("rm"));
        Assert.assertNull(merged.get("systemctl"));
        Assert.assertNotNull(merged.get("du"));
        // 重复内建命令不覆盖内建固定 argv
        Assert.assertEquals(merged.get("uptime").argv.get(0), "uptime");
    }

    @Test
    public void reloadsWhenFileChanges() throws Exception {
        write("du -sh /data\n");
        Assert.assertNotNull(store.merged("linux").get("du"));

        write("du -sh /data\nfree -m\n");
        Map<String, ShellCommand> merged = store.merged("linux");
        Assert.assertNotNull(merged.get("free"));
    }

    private void write(String content) throws Exception {
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
        // 保证 mtime 变化可被观测（避免极快的连续写入命中同一时间戳）
        Thread.sleep(10);
        Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 1000));
    }
}
