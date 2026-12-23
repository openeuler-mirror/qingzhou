package qingzhou.ai.skill.registry;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.osgi.framework.BundleContext;
import org.osgi.framework.ServiceRegistration;
import org.osgi.service.component.ComponentContext;
import org.osgi.service.component.annotations.*;
import qingzhou.ai.SkillService;
import qingzhou.common.Configs;
import qingzhou.logger.Logger;

/**
 * 按 conf/skills 下的技能包动态注册技能：投放 zip 或目录即可上线
 */
@Component(configurationPid = "qingzhou-ai-skill-registry", configurationPolicy = ConfigurationPolicy.REQUIRE,
        immediate = true)
public class SkillRegistry {
    private static final int MAX_TOTAL_BYTES = 4 * 1024 * 1024; // 包内文本总量上限：全部驻留内存，单文件限长挡不住海量小文件
    private static final int MAX_FILES = 500; // 文本文件数上限：同时约束系统提示词中文件清单的规模
    private static final int MAX_DIR_DEPTH = 16; // 目录形态遍历深度上限：目录没有 zip 的天然边界
    private static final int MAX_DIR_ENTRIES = 10_000; // 目录条目数硬上限：先于文本上限挡住误挂的大目录

    @Reference
    private Logger logger;

    private final List<ServiceRegistration<?>> registrations = new ArrayList<>();

    @Activate
    public void init(ComponentContext context, Map<String, String> config) throws IOException {
        Configs configs = new Configs(config);
        int maxBytes = (int) configs.between("doc_max_bytes", 1024, 1024 * 1024, 96 * 1024);
        Path skillsDir = Paths.get(configs.notBlank("qingzhou.instance"), "conf", "skills");
        if (!Files.isDirectory(skillsDir)) {
            logger.info("no skill packages: " + skillsDir);
            return;
        }

        List<Path> candidates = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(skillsDir)) {
            for (Path path : stream) {
                String fileName = path.getFileName().toString();
                if (fileName.startsWith(".")) continue; // 隐藏目录/文件不视为技能
                if (Files.isRegularFile(path) && fileName.endsWith(".zip")) candidates.add(path);
                else if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) candidates.add(path); // 符号链接目录不追
            }
        }
        // 文件系统遍历顺序不稳定：重名时哪个包存活须跨机器可复现，zip 与目录统一按名称排序
        candidates.sort(Comparator.comparing(p -> p.getFileName().toString()));

        List<SkillPackage> packages = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (Path path : candidates) {
            try {
                SkillPackage skill = Files.isDirectory(path)
                        ? loadDir(path, maxBytes, logger)
                        : loadZip(path, maxBytes, logger);
                if (!names.add(skill.name())) {
                    logger.warn("skip duplicated skill name [" + skill.name() + "] in " + path.getFileName());
                    continue;
                }
                packages.add(skill);
            } catch (Exception e) {
                logger.warn("skip invalid skill package [" + path.getFileName() + "]: " + e.getMessage());
            }
        }

        BundleContext bundleContext = context.getBundleContext();
        for (SkillPackage skill : packages) {
            Hashtable<String, Object> properties = new Hashtable<>();
            properties.put(SkillService.SKILL_NAME, skill.name());
            properties.put(SkillService.SKILL_DESCRIPTION, skill.description());
            registrations.add(bundleContext.registerService(SkillService.class, skill, properties));
            logger.info("loaded skill package [" + skill.name() + "]");
        }
    }

    @Deactivate
    public void destroy() {
        registrations.forEach(ServiceRegistration::unregister);
    }

    static SkillPackage loadZip(Path zipFile, int maxBytes, Logger logger) throws IOException {
        try (ZipFile zip = new ZipFile(zipFile.toFile())) {
            Map<String, ZipEntry> entries = new TreeMap<>(); // 有序遍历，保证提示词里的文件清单稳定
            for (ZipEntry entry : Collections.list(zip.entries())) {
                if (entries.put(entry.getName(), entry) != null) {
                    logger.warn("duplicate zip entry [" + entry.getName() + "] in " + zipFile.getFileName() + ", last one wins");
                }
            }
            return assemble(zipFile.getFileName().toString(), entries, maxBytes, logger,
                    entry -> {
                        try (InputStream in = zip.getInputStream(entry)) {
                            ByteArrayOutputStream out = new ByteArrayOutputStream();
                            byte[] buffer = new byte[8192];
                            int count;
                            while ((count = in.read(buffer)) != -1) {
                                if (out.size() + count > maxBytes) return null;
                                out.write(buffer, 0, count);
                            }
                            return out.toByteArray();
                        }
                    });
        }
    }

    // 目录形态：一个目录即一个技能，内部结构与 zip 解压后一致；隐藏目录/文件与符号链接不入包
    static SkillPackage loadDir(Path dir, int maxBytes, Logger logger) throws IOException {
        Map<String, Path> entries = new TreeMap<>();
        Files.walkFileTree(dir, EnumSet.noneOf(FileVisitOption.class), MAX_DIR_DEPTH, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes attrs) {
                if (!path.equals(dir) && path.getFileName().toString().startsWith(".")) {
                    return FileVisitResult.SKIP_SUBTREE; // .git 等隐藏目录可能体量巨大，整棵剪掉
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (!attrs.isRegularFile()) return FileVisitResult.CONTINUE; // 符号链接等非常规文件
                if (file.getFileName().toString().startsWith(".")) return FileVisitResult.CONTINUE;
                if (entries.size() >= MAX_DIR_ENTRIES) {
                    throw new IllegalArgumentException("directory exceeds " + MAX_DIR_ENTRIES + " entries");
                }
                entries.put(dir.relativize(file).toString().replace('\\', '/'), file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exc) {
                logger.warn("skip unreadable file [" + dir.relativize(file) + "] in " + dir.getFileName()
                        + ": " + exc.getMessage());
                return FileVisitResult.CONTINUE;
            }
        });
        return assemble(dir.getFileName().toString(), entries, maxBytes, logger,
                file -> {
                    if (Files.size(file) > maxBytes) return null;
                    return Files.readAllBytes(file);
                });
    }

    // zip 与目录共用的装配核心：SKILL.md 定位、frontmatter 校验、文件收集与全部上限
    private static <E> SkillPackage assemble(String source, Map<String, E> entries, int maxBytes,
                                             Logger logger, EntryReader<E> reader) throws IOException {
        String manifestName = null;
        for (String entryName : entries.keySet()) {
            if (entryName.equals(Manifest.MANIFEST) || entryName.endsWith("/" + Manifest.MANIFEST)) {
                if (manifestName != null)
                    throw new IllegalArgumentException("multiple " + Manifest.MANIFEST + " found");
                manifestName = entryName;
            }
        }
        if (manifestName == null) throw new IllegalArgumentException(Manifest.MANIFEST + " not found");

        byte[] manifestBytes = reader.read(entries.get(manifestName));
        if (manifestBytes == null)
            throw new IllegalArgumentException(Manifest.MANIFEST + " exceeds " + maxBytes + " bytes");

        Manifest head = new Manifest(new String(manifestBytes, StandardCharsets.UTF_8));
        // 名称会拼进工具名，OpenAI 函数名只允许字母、数字、下划线与连字符
        if (!head.name.matches("[A-Za-z0-9_-]{1,50}")) {
            throw new IllegalArgumentException("name must match [A-Za-z0-9_-]{1,50}: " + head.name);
        }

        String root = manifestName.substring(0, manifestName.lastIndexOf('/') + 1);
        Map<String, String> files = new LinkedHashMap<>();
        int totalBytes = manifestBytes.length;
        for (Map.Entry<String, E> entry : entries.entrySet()) {
            String entryName = entry.getKey();
            if (!entryName.startsWith(root) || entryName.equals(manifestName)) continue;

            String relative = entryName.substring(root.length());
            if (relative.isEmpty() || relative.endsWith("/")) continue;
            if (relative.substring(relative.lastIndexOf('/') + 1).startsWith(".")) continue; // 隐藏文件不入清单

            byte[] content = reader.read(entry.getValue());
            if (content == null) throw new IllegalArgumentException(relative + " exceeds " + maxBytes + " bytes");

            totalBytes += content.length;
            if (totalBytes > MAX_TOTAL_BYTES)
                throw new IllegalArgumentException("package exceeds " + MAX_TOTAL_BYTES + " bytes in total");

            String text = new String(content, StandardCharsets.UTF_8);
            if (text.isEmpty()) continue;
            if (text.indexOf('\u0000') >= 0 || text.indexOf('\uFFFD') >= 0) {
                // GBK 等非 UTF-8 文本按 UTF-8 解码必出替换符；静默消失无法排查，须留痕
                logger.warn("skip binary or non-UTF-8 file [" + relative + "] in " + source);
                continue;
            }

            if (files.size() >= MAX_FILES)
                throw new IllegalArgumentException("package exceeds " + MAX_FILES + " files");

            files.put(relative, text);
        }
        return new SkillPackage(head, files);
    }

    // 条目字节读取：超过单文件上限返回 null，zip 与目录各自的实现
    private interface EntryReader<E> {
        byte[] read(E entry) throws IOException;
    }
}
