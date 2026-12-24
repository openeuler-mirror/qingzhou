package qingzhou.ai.skill.registry;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;
import qingzhou.ai.ToolService;
import qingzhou.logger.Logger;

/**
 * 技能包解析用例：资源上限、编码可诊断性、frontmatter 兼容子集
 */
public class SkillPackageTest {
    private static final int MAX_BYTES = 96 * 1024;
    private final List<String> warnings = new ArrayList<>();

    @BeforeMethod
    public void resetWarnings() {
        warnings.clear();
    }

    @Test
    public void validPackageWithRootFolder() throws Exception {
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("pkg/SKILL.md", manifest("demo", "示例技能"));
        entries.put("pkg/guide.md", "使用指南");
        entries.put("pkg/sub/api.md", "接口说明");
        entries.put("pkg/deep/a/b.txt", "深层参考");
        entries.put("pkg/.hidden", "隐藏文件");
        SkillPackage skill = load(entries);

        Assert.assertEquals(skill.name(), "demo");
        Assert.assertEquals(skill.description(), "示例技能");
        String instruction = skill.instruction();
        Assert.assertTrue(instruction.contains("guide.md"));
        Assert.assertTrue(instruction.contains("sub/api.md"));
        Assert.assertFalse(instruction.contains("deep/a/b.txt")); // 深层文件不列清单
        Assert.assertFalse(instruction.contains(".hidden"));

        // 深层文件虽未列出仍可按路径读取
        Assert.assertEquals(readFile(skill, "deep/a/b.txt", null), "深层参考");
        Assert.assertTrue(warnings.isEmpty());
    }

    @Test
    public void bomPrefixedManifestLoads() throws Exception {
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("SKILL.md", "\uFEFF" + manifest("demo", "带 BOM"));
        Assert.assertEquals(load(entries).name(), "demo");
    }

    @Test
    public void foldedDescriptionIsJoined() throws Exception {
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("SKILL.md", "---\nname: demo\ndescription: >\n  第一行\n  第二行\n---\n正文");
        Assert.assertEquals(load(entries).description(), "第一行 第二行");
    }

    @Test
    public void literalDescriptionKeepsNewlines() throws Exception {
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("SKILL.md", "---\nname: demo\ndescription: |-\n  第一行\n  第二行\n---\n正文");
        Assert.assertEquals(load(entries).description(), "第一行\n第二行");
    }

    @Test
    public void oversizedDescriptionIsRejected() throws Exception {
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("SKILL.md", manifest("demo", repeat("长", 1025)));
        Assert.assertTrue(expectFailure(entries).contains("description exceeds 1024"));
    }

    @Test
    public void emptyDescriptionIsRejected() throws Exception {
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("SKILL.md", "---\nname: demo\ndescription: \"\"\n---\n正文");
        Assert.assertTrue(expectFailure(entries).contains("missing name or description"));
    }

    @Test
    public void binaryFileIsSkippedWithWarning() throws Exception {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("SKILL.md", manifest("demo", "示例").getBytes(StandardCharsets.UTF_8));
        entries.put("blob.bin", new byte[]{'a', 0, 'b'});
        SkillPackage skill = loadBytes(entries);
        Assert.assertEquals(skill.name(), "demo");
        Assert.assertEquals(warnings.size(), 1);
        Assert.assertTrue(warnings.get(0).contains("blob.bin"));
        Assert.assertTrue(warnings.get(0).contains("non-UTF-8"));
    }

    @Test
    public void gbkFileIsSkippedWithWarning() throws Exception {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("SKILL.md", manifest("demo", "示例").getBytes(StandardCharsets.UTF_8));
        entries.put("gbk.txt", "中文文档".getBytes(Charset.forName("GBK")));
        loadBytes(entries);
        Assert.assertEquals(warnings.size(), 1);
        Assert.assertTrue(warnings.get(0).contains("gbk.txt"));
    }

    @Test
    public void totalBytesCapIsEnforced() throws Exception {
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("SKILL.md", manifest("demo", "示例"));
        String page = repeat("x", 90 * 1024); // 单文件低于 96KB，50 个合计约 4.4MB 超总量上限
        for (int i = 0; i < 50; i++) entries.put("f" + i + ".txt", page);
        Assert.assertTrue(expectFailure(entries).contains("bytes in total"));
    }

    @Test
    public void fileCountCapIsEnforced() throws Exception {
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("SKILL.md", manifest("demo", "示例"));
        for (int i = 0; i <= 500; i++) entries.put("f" + i + ".txt", "内容" + i);
        Assert.assertTrue(expectFailure(entries).contains("exceeds 500 files"));
    }

    @Test
    public void multipleManifestsAreRejected() throws Exception {
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("SKILL.md", manifest("demo", "示例"));
        entries.put("sub/SKILL.md", manifest("other", "嵌套"));
        Assert.assertTrue(expectFailure(entries).contains("multiple SKILL.md"));
    }

    @Test
    public void invalidNameIsRejected() throws Exception {
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("SKILL.md", manifest("非法名称", "示例"));
        Assert.assertTrue(expectFailure(entries).contains("name must match"));
    }

    @Test
    public void missingFrontmatterIsRejected() throws Exception {
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("SKILL.md", "# 没有 frontmatter");
        Assert.assertTrue(expectFailure(entries).contains("missing frontmatter"));
    }

    @Test
    public void readFilePagesLongContent() throws Exception {
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("SKILL.md", manifest("demo", "示例"));
        entries.put("long.txt", repeat("字", 9000));
        SkillPackage skill = load(entries);

        String first = readFile(skill, "long.txt", null);
        Assert.assertTrue(first.contains("offset=8000")); // 页尾给出续读位置
        String second = readFile(skill, "long.txt", 8000);
        Assert.assertFalse(second.contains("offset=")); // 末页无续读提示
        Assert.assertEquals(first.substring(0, 8000).length() + second.length(), 9000);
    }

    @Test
    public void directoryWithManifestAtRoot() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("SKILL.md", manifest("demo", "示例技能"));
        files.put("guide.md", "使用指南");
        files.put("sub/api.md", "接口说明");
        files.put("deep/a/b.txt", "深层参考");
        Path root = dir(files);
        try {
            SkillPackage skill = SkillRegistry.loadDir(root, MAX_BYTES, recordingLogger());
            Assert.assertEquals(skill.name(), "demo");
            Assert.assertTrue(skill.instruction().contains("guide.md"));
            Assert.assertTrue(skill.instruction().contains("sub/api.md"));
            Assert.assertFalse(skill.instruction().contains("deep/a/b.txt"));
            Assert.assertEquals(readFile(skill, "deep/a/b.txt", null), "深层参考");
            Assert.assertTrue(warnings.isEmpty());
        } finally {
            deleteTree(root);
        }
    }

    @Test
    public void directoryWithWrapperFolder() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("wrapper/SKILL.md", manifest("demo", "示例"));
        files.put("wrapper/guide.md", "指南");
        Path root = dir(files);
        try {
            SkillPackage skill = SkillRegistry.loadDir(root, MAX_BYTES, recordingLogger());
            Assert.assertEquals(skill.name(), "demo");
            Assert.assertEquals(readFile(skill, "guide.md", null), "指南"); // 根目录前缀被剥掉
        } finally {
            deleteTree(root);
        }
    }

    @Test
    public void hiddenDirectoryAndFilesAreSkipped() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("SKILL.md", manifest("demo", "示例"));
        files.put(".git/config", "git 配置");
        files.put(".hidden", "隐藏文件");
        Path root = dir(files);
        try {
            SkillPackage skill = SkillRegistry.loadDir(root, MAX_BYTES, recordingLogger());
            Assert.assertFalse(skill.instruction().contains(".git"));
            Assert.assertFalse(skill.instruction().contains(".hidden"));
            Assert.assertTrue(warnings.isEmpty());
        } finally {
            deleteTree(root);
        }
    }

    @Test
    public void directoryBinaryFileIsSkippedWithWarning() throws Exception {
        Path root = dir(java.util.Collections.singletonMap("SKILL.md", manifest("demo", "示例")));
        try {
            Files.write(root.resolve("blob.bin"), new byte[]{'a', 0, 'b'});
            SkillPackage skill = SkillRegistry.loadDir(root, MAX_BYTES, recordingLogger());
            Assert.assertEquals(skill.name(), "demo");
            Assert.assertEquals(warnings.size(), 1);
            Assert.assertTrue(warnings.get(0).contains("blob.bin"));
        } finally {
            deleteTree(root);
        }
    }

    @Test
    public void directorySymlinkIsSkipped() throws Exception {
        Path outside = Files.createTempFile("skill-outside", ".txt");
        Files.write(outside, "外部内容".getBytes(StandardCharsets.UTF_8));
        Path root = dir(java.util.Collections.singletonMap("SKILL.md", manifest("demo", "示例")));
        try {
            Files.createSymbolicLink(root.resolve("link.txt"), outside);
            SkillPackage skill = SkillRegistry.loadDir(root, MAX_BYTES, recordingLogger());
            Assert.assertFalse(skill.instruction().contains("link.txt"));
        } finally {
            deleteTree(root);
            Files.deleteIfExists(outside);
        }
    }

    @Test
    public void directoryWithoutManifestIsRejected() throws Exception {
        Path root = dir(java.util.Collections.singletonMap("guide.md", "指南"));
        try {
            SkillRegistry.loadDir(root, MAX_BYTES, recordingLogger());
            Assert.fail("expected missing SKILL.md to be rejected");
        } catch (IllegalArgumentException e) {
            Assert.assertTrue(e.getMessage().contains("SKILL.md not found"));
        } finally {
            deleteTree(root);
        }
    }

    @Test
    public void directoryWithMultipleManifestsIsRejected() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("SKILL.md", manifest("demo", "示例"));
        files.put("sub/SKILL.md", manifest("other", "嵌套"));
        Path root = dir(files);
        try {
            SkillRegistry.loadDir(root, MAX_BYTES, recordingLogger());
            Assert.fail("expected multiple SKILL.md to be rejected");
        } catch (IllegalArgumentException e) {
            Assert.assertTrue(e.getMessage().contains("multiple SKILL.md"));
        } finally {
            deleteTree(root);
        }
    }

    @Test
    public void directoryOversizedFileIsRejected() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("SKILL.md", manifest("demo", "示例"));
        files.put("big.txt", repeat("x", MAX_BYTES + 1));
        Path root = dir(files);
        try {
            SkillRegistry.loadDir(root, MAX_BYTES, recordingLogger());
            Assert.fail("expected oversized file to be rejected");
        } catch (IllegalArgumentException e) {
            Assert.assertTrue(e.getMessage().contains("exceeds"));
        } finally {
            deleteTree(root);
        }
    }

    private static Path dir(Map<String, String> files) throws IOException {
        Path root = Files.createTempDirectory("skill-dir-test");
        for (Map.Entry<String, String> entry : files.entrySet()) {
            Path file = root.resolve(entry.getKey());
            Files.createDirectories(file.getParent());
            Files.write(file, entry.getValue().getBytes(StandardCharsets.UTF_8));
        }
        return root;
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (Stream<Path> walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.delete(path);
                } catch (IOException ignored) {
                }
            });
        }
    }

    private static String manifest(String name, String description) {
        return "---\nname: " + name + "\ndescription: " + description + "\n---\n# 使用说明\n正文";
    }

    private SkillPackage load(Map<String, String> entries) throws IOException {
        Map<String, byte[]> bytes = new LinkedHashMap<>();
        entries.forEach((path, text) -> bytes.put(path, text.getBytes(StandardCharsets.UTF_8)));
        return loadBytes(bytes);
    }

    private SkillPackage loadBytes(Map<String, byte[]> entries) throws IOException {
        Path zip = zip(entries);
        try {
            return SkillRegistry.loadZip(zip, MAX_BYTES, recordingLogger());
        } finally {
            Files.deleteIfExists(zip);
        }
    }

    private String expectFailure(Map<String, String> entries) throws IOException {
        try {
            load(entries);
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
        throw new AssertionError("expected package to be rejected");
    }

    private Path zip(Map<String, byte[]> entries) throws IOException {
        Path file = Files.createTempFile("skill-test", ".zip");
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(file))) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                out.putNextEntry(new ZipEntry(entry.getKey()));
                out.write(entry.getValue());
                out.closeEntry();
            }
        }
        return file;
    }

    private static String readFile(SkillPackage skill, String path, Object offset) {
        Map<ToolService, Map<String, Object>> tools = skill.tools();
        Assert.assertEquals(tools.size(), 1);
        ToolService tool = tools.keySet().iterator().next();
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("path", path);
        if (offset != null) args.put("offset", offset);
        try {
            return tool.invoke(args);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private Logger recordingLogger() {
        return (Logger) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{Logger.class}, (proxy, method, args) -> {
                    if ("warn".equals(method.getName()) && args != null && args.length > 0) {
                        warnings.add(String.valueOf(args[0]));
                        return null;
                    }
                    if (method.getName().startsWith("is") && method.getReturnType() == boolean.class) return false;
                    switch (method.getName()) {
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return args != null && args.length > 0 && proxy == args[0];
                        case "toString":
                            return "stub";
                    }
                    return null;
                });
    }

    private static String repeat(String text, int times) {
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < times; i++) builder.append(text);
        return builder.toString();
    }
}