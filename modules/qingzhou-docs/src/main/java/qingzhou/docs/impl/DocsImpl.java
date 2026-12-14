package qingzhou.docs.impl;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.ConfigurationPolicy;
import org.osgi.service.component.annotations.Reference;
import qingzhou.common.Configs;
import qingzhou.logger.Logger;

/**
 * 平台文档读取：首次访问时把 docs 目录读入内存，之后只查内存表，请求路径上不再读盘。
 * 目录随安装包发布、进程内不会变化，故不做重载；读不到按「没有文档」处理，不算服务异常。
 */
@Component(configurationPid = "qingzhou-docs", configurationPolicy = ConfigurationPolicy.REQUIRE,
        service = DocsImpl.class)
public class DocsImpl {
    @Reference
    private Logger logger;

    private Path docsDir;
    private long maxFileBytes;

    private Map<String, String> docs; // null 表示尚未加载

    @Activate
    public void init(Map<String, String> config) {
        Configs configs = new Configs(config);
        // 实例目录向上两级即安装目录，docs 随安装包放在 lib/version<版本> 下
        docsDir = Paths.get(configs.notBlank("qingzhou.instance"), "..", "..",
                "lib", "version" + configs.notBlank("qingzhou.version"), "docs").toAbsolutePath().normalize();
        maxFileBytes = configs.between("doc_max_bytes", 1, 10 * 1024 * 1024, 1024 * 1024);
    }

    Set<String> names() {
        return loaded().keySet();
    }

    String text(String name) {
        return name == null ? null : loaded().get(name);
    }

    // 整目录只读一次：文档量小（数篇、单篇百 KB 内），一次读入比每篇各自计时省事
    private synchronized Map<String, String> loaded() {
        if (docs == null) {
            docs = new TreeMap<>(); // 按文件名排序，保证文档清单与提示词顺序稳定可复现
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(docsDir)) {
                for (Path file : stream) {
                    if (!Files.isRegularFile(file)) continue;

                    long size = Files.size(file);
                    if (size > maxFileBytes) {
                        logger.warn("skip too large doc: " + file.getFileName() + " size: " + size / 1024 + "KB");
                        continue;
                    }

                    // 不限扩展名，按内容判定文本：含 NUL 或非法 UTF-8 替换符即视为二进制
                    String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
                    if (text.isEmpty() || text.indexOf('\u0000') >= 0 || text.indexOf('\uFFFD') >= 0) {
                        logger.info("skip non-text doc: " + file.getFileName());
                        continue;
                    }

                    docs.put(file.getFileName().toString(), text);
                }
            } catch (IOException e) {
                logger.warn("platform docs not loaded from " + docsDir + ", docs will be unavailable", e);
            }
        }

        return docs;
    }
}
