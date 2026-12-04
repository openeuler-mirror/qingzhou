package qingzhou.engine.detector;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

/**
 * Spring Boot 进程探测：进程中心来源，零侵入——只扫描命令行与读本地 jar 的 manifest，不 attach。
 * <p>
 * 判据：命令行含 {@code -jar <path>}，且该 jar/war 的 manifest 含 {@code Spring-Boot-Version}
 * 或 {@code Main-Class} 以 {@code org.springframework.boot.loader.} 开头（Spring Boot 打包插件写入的强指纹）。
 * <p>
 * 实例 key 为 jar 的规范路径（同一 jar 重启后路径不变，PID 变化不重装实例）；监视凭据为 PID，
 * 通过 {@link #getPathToPid()} 暴露，由调度器写入系统属性传递给应用。
 */
class SpringBootDetector {
    private static final String BOOT_LOADER_PREFIX = "org.springframework.boot.loader.";
    private static final long CWD_LOOKUP_TIMEOUT_MILLIS = 5_000;

    /** 当次探测命中的 jar 规范路径 → PID；每次 detect() 重建 */
    private final Map<String, String> pathToPid = new HashMap<>();

    List<File> detect() {
        pathToPid.clear();

        List<ProcessParser.ProcessInfo> infos;
        try {
            infos = ProcessParser.processInfos();
        } catch (Exception e) {
            // 来源之间互不影响：进程扫描失败只丢这一路，引导期日志未就绪只能直写 stderr
            System.err.println("springboot detection failed: " + e.getMessage());
            return new ArrayList<>();
        }

        Map<String, File> result = new LinkedHashMap<>();
        for (ProcessParser.ProcessInfo info : infos) {
            if (info.pid == null) continue; // Windows 等拿不到 pid 的平台跳过

            String jarArg = jarArgOf(info.args);
            if (jarArg == null) continue;

            File jarFile = resolveJarFile(jarArg, info.pid);
            if (jarFile == null) continue;

            if (!isSpringBootJar(jarFile)) continue;

            String key = canonicalPath(jarFile);
            // 同一 jar 多进程：先到先得，后者忽略（文档约定不支持同 jar 多实例）
            if (!result.containsKey(key)) {
                result.put(key, jarFile);
                pathToPid.put(key, info.pid);
            }
        }
        return new ArrayList<>(result.values());
    }

    /** 当次探测命中的 jar 规范路径 → PID，仅包含 SpringBoot 来源的条目 */
    Map<String, String> getPathToPid() {
        return pathToPid;
    }

    private static String jarArgOf(String args) {
        if (args == null) return null;
        String[] tokens = args.split("\\s+");
        for (int i = 0; i < tokens.length - 1; i++) {
            if ("-jar".equals(tokens[i])) return tokens[i + 1];
        }
        return null;
    }

    private static File resolveJarFile(String jarArg, String pid) {
        File jarFile = new File(jarArg);
        if (jarFile.isAbsolute()) return jarFile;

        String cwd = cwdOf(pid);
        if (cwd == null) return null;
        return new File(cwd, jarArg);
    }

    private static boolean isSpringBootJar(File jarFile) {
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

    private static String canonicalPath(File file) {
        try {
            return file.getCanonicalPath();
        } catch (Exception e) {
            return file.getAbsolutePath();
        }
    }

    /** 读目标进程的工作目录，用于解析相对 jar 路径：Linux 走 /proc/pid/cwd，macOS 走 lsof。 */
    private static String cwdOf(String pid) {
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
