package qingzhou.engine.detection.impl;

import qingzhou.engine.detection.DetectionAttributes;
import qingzhou.engine.detection.DetectionFacts;
import qingzhou.engine.detection.InstanceDetector;
import qingzhou.engine.detection.ProcessSnapshot;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

/**
 * 进程类探测器：以进程命令行 + 产物自证，不自建候选来源，也不经特征文件。
 * <p>
 * 零侵入——只扫描命令行与读本地 jar，不 attach。判据：命令行含 {@code -jar <path>}，再按模式二选一：
 * <ul>
 * <li>Spring Boot 模式（{@code Process-Jar-SpringBoot}）：jar 的 manifest 含 {@code Spring-Boot-Version}
 * 或 {@code Main-Class} 以 {@code org.springframework.boot.loader.} 开头（Spring Boot 打包插件写入的强指纹）；</li>
 * <li>jar 内容模式（{@code Process-Jar-Entries}）：jar 内存在任一配置前缀的条目。
 * 用于"外壳是 Spring Boot、身份在内部依赖里"的应用：manifest 指纹与普通 Spring Boot 无异、
 * jar 名不可预知，唯一可靠判据是 BOOT-INF/lib 下的特征依赖。</li>
 * </ul>
 * <p>
 * 实例 key 为 jar 的规范路径（同一 jar 重启后路径不变，PID 变化不重装实例）；监视凭据为 PID。
 * 同一 jar 多进程会各产一条，去重由调用方按 path 先到先得。
 */
public class SpringBootDetector implements InstanceDetector {
    private static final String BOOT_LOADER_PREFIX = "org.springframework.boot.loader.";
    private static final long CWD_LOOKUP_TIMEOUT_MILLIS = 5_000;

    private final boolean isEnabled;
    // jar 内容模式：前缀非空即生效，优先于 Spring Boot 模式
    private final boolean isJarEntriesMode;
    private final List<String> entryPrefixes;
    private final List<String> excludes;
    private final ProcessSnapshot processSnapshot;
    private final DetectionFacts facts;

    public SpringBootDetector(DetectionAttributes attributes, ProcessSnapshot processSnapshot, DetectionFacts facts) {
        isEnabled = attributes.isProcessJarSpringBootEnabled();
        entryPrefixes = attributes.processJarEntries();
        isJarEntriesMode = !entryPrefixes.isEmpty();
        excludes = attributes.processJarSpringBootExcludes();
        this.processSnapshot = processSnapshot;
        this.facts = facts;
    }

    @Override
    public List<DetectedInstance> detect() {
        if (!isEnabled && !isJarEntriesMode) return Collections.emptyList();

        List<ProcessSnapshot.ProcessInfo> infos;
        try {
            infos = processSnapshot.processes();
        } catch (Exception e) {
            // 来源之间互不影响：进程扫描失败只丢这一路，引导期日志未就绪只能直写 stderr
            System.err.println("springboot detection failed: " + e.getMessage());
            return Collections.emptyList();
        }

        List<DetectedInstance> detected = new ArrayList<>();
        for (ProcessSnapshot.ProcessInfo info : infos) {
            if (info.pid == null) continue; // Windows 等拿不到 pid 的平台跳过

            String jarArg = jarArgOf(info.args);
            if (jarArg == null) continue;

            File jarFile = resolveJarFile(jarArg, info.pid);
            if (jarFile == null) continue;

            // 排除名单只约束 Spring Boot 模式：jar 内容模式认的是容器依赖，与文件名无关
            if (!isJarEntriesMode && isExcluded(jarFile)) continue;

            // tag 区分判定规则：多个应用共享事实缓存，同一 jar 在不同模式下的结论不得互相串味
            boolean hit = isJarEntriesMode
                    ? facts.jarVerdict("jar-entries:" + String.join(",", entryPrefixes), jarFile, this::hasEntry)
                    : facts.jarVerdict("springboot", jarFile, this::isSpringBootJar);
            if (!hit) continue;

            detected.add(new DetectedInstance(jarFile, info.pid));
        }
        return detected;
    }

    private String jarArgOf(String args) {
        String[] tokens = args.split("\\s+");
        for (int i = 0; i < tokens.length - 1; i++) {
            if ("-jar".equals(tokens[i])) return tokens[i + 1];
        }
        return null;
    }

    private File resolveJarFile(String jarArg, String pid) {
        File jarFile = new File(jarArg);
        if (jarFile.isAbsolute()) return jarFile;

        String cwd = cwdOf(pid);
        if (cwd == null) return null;
        return new File(cwd, jarArg);
    }

    /**
     * 中间件自证排除：只看 jar 文件名，不看路径，避免项目目录名（如 kafka-demo）连坐。
     * 配 {@code nacos} 命中 {@code nacos-server.jar}；配 {@code nacos-server.jar} 只命中同名文件。
     */
    private boolean isExcluded(File jarFile) {
        if (excludes.isEmpty()) return false;
        String name = jarFile.getName().toLowerCase(Locale.ROOT);
        for (String exclude : excludes) {
            if (name.equals(exclude) || name.startsWith(exclude + "-") || name.startsWith(exclude + ".")) return true;
        }
        return false;
    }

    // jar 内容模式：存在任一配置前缀的条目即命中（前缀由应用清单声明，如 BOOT-INF/lib/ 下的特征依赖名）
    private boolean hasEntry(File jarFile) {
        if (!jarFile.isFile()) return false;
        try (JarFile jar = new JarFile(jarFile)) {
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                String name = entries.nextElement().getName();
                for (String prefix : entryPrefixes) {
                    if (name.startsWith(prefix)) return true;
                }
            }
        } catch (Exception e) {
            // 非 jar / 损坏 / 无权限：静默跳过，不当作命中
        }
        return false;
    }

    // 判定规则本身留在探测器；DetectionFacts 只按 jar 身份缓存结论
    private boolean isSpringBootJar(File jarFile) {
        if (!jarFile.isFile()) return false;
        try (JarFile jar = new JarFile(jarFile)) {
            Manifest manifest = jar.getManifest();
            if (manifest == null) return false;
            Attributes attrs = manifest.getMainAttributes();
            String version = attrs.getValue("Spring-Boot-Version");
            if (version != null && !version.isEmpty()) return true;
            String mainClass = attrs.getValue("Main-Class");
            return mainClass != null && mainClass.startsWith(BOOT_LOADER_PREFIX);
        } catch (Exception e) {
            // 非 jar / 损坏 / 无权限：静默跳过，不当作 SpringBoot
            return false;
        }
    }

    /**
     * 读目标进程的工作目录，用于解析相对 jar 路径：Linux 走 /proc/pid/cwd，macOS 走 lsof。
     */
    private String cwdOf(String pid) {
        if (System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win")) return null;

        File procCwd = new File("/proc/" + pid + "/cwd");
        if (procCwd.exists()) {
            try {
                return procCwd.getCanonicalPath();
            } catch (Exception ignored) {
                // 回退到 lsof
            }
        }

        Process process = null;
        try {
            process = new ProcessBuilder("lsof", "-a", "-p", pid, "-d", "cwd", "-Fn")
                    .redirectErrorStream(true).start();
            if (!process.waitFor(CWD_LOOKUP_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                return null;
            }
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.startsWith("n") && line.length() > 1) return line.substring(1);
                }
            }
        } catch (Exception e) {
            return null;
        } finally {
            if (process != null) process.destroyForcibly();
        }
        return null;
    }
}
