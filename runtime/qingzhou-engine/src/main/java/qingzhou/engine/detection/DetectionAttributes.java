package qingzhou.engine.detection;

import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 探测配置：清单项与同名系统属性在这一处解析，键名、默认值与校验只在此定义。
 * <p>
 * 仅在已启用的 bundle 上构造（见 {@link #isEnabled(Dictionary)}）：未启用时其余清单项不解析、不校验，
 * 与"总闸未启用则后续参数全部无效"的契约一致。
 * <p>
 * 字段按消费方分组：目录探测的各类数据项由 {@link qingzhou.engine.detection.impl.InstallDirDetector}
 * 分发给各候选来源；进程产物探测由 {@link qingzhou.engine.detection.impl.SpringBootDetector} 读取
 * （manifest 指纹与 jar 内条目前缀两种判据）。
 */
public final class DetectionAttributes {
    private static final String KEY_PREFIX = "Qingzhou-Detection-";
    private static final String ENABLED = KEY_PREFIX + "Enabled";
    private static final String FEATURE_FILES = KEY_PREFIX + "Feature-Files";
    private static final String ENV_VARS = KEY_PREFIX + "Env-Vars";
    // 同名系统属性用于部署期追加扫描范围，与清单值合并，故两处共用这一键名
    private static final String SCAN_ROOTS = KEY_PREFIX + "Scan-Roots";
    private static final String PROCESS_KEYWORDS = KEY_PREFIX + "Process-Keywords";
    private static final String PROCESS_HOME_REGEX = KEY_PREFIX + "Process-Home-Regex";
    private static final String PROCESS_JAR_SPRINGBOOT = KEY_PREFIX + "Process-Jar-SpringBoot";
    // 同名前缀的系统属性用于部署期追加排除项，与清单值合并
    private static final String PROCESS_JAR_SPRINGBOOT_EXCLUDE = KEY_PREFIX + "Process-Jar-SpringBoot-Exclude";
    // 进程产物按 jar 内容识别（外壳是 Spring Boot、身份在内部依赖里的应用）：
    // jar 内条目路径前缀（逗号分隔，命中任一即确认）；配了即启用该模式，无需另设开关
    private static final String PROCESS_JAR_ENTRIES = KEY_PREFIX + "Process-Jar-Entries";

    private final List<String> featureFileNames;
    private final List<String> envVarNames;
    private final List<String> scanRoots;
    private final List<String> processKeywords;
    private final Pattern processHomeRegex;
    private final boolean isProcessJarSpringBootEnabled;
    private final List<String> processJarSpringBootExcludes;
    private final List<String> processJarEntries;

    /**
     * 总闸：单独供启动流程判定，不触发其余清单项的解析与校验。
     */
    public static boolean isEnabled(Dictionary<String, String> headers) {
        return readBoolean(headers.get(ENABLED));
    }

    public DetectionAttributes(Dictionary<String, String> headers) {
        featureFileNames = splitCsv(headers.get(FEATURE_FILES));
        envVarNames = splitCsv(headers.get(ENV_VARS));

        // 清单声明应用自身的常用路径，系统属性用于部署期追加扫描范围；两者合并，
        // 避免全局 -DQingzhou-Detection-Scan-Roots 把应用清单里的路径整体覆盖掉
        Set<String> roots = new LinkedHashSet<>(splitCsv(headers.get(SCAN_ROOTS)));
        roots.addAll(splitCsv(System.getProperty(SCAN_ROOTS)));
        scanRoots = Collections.unmodifiableList(new ArrayList<>(roots));

        // 关键字保留原样：匹配在来源内按大小写不敏感比较，避免为每条命令行生成小写副本
        processKeywords = splitCsv(headers.get(PROCESS_KEYWORDS));
        processHomeRegex = compileHomeRegex(headers.get(PROCESS_HOME_REGEX));
        isProcessJarSpringBootEnabled = readBoolean(headers.get(PROCESS_JAR_SPRINGBOOT));
        processJarEntries = splitCsv(headers.get(PROCESS_JAR_ENTRIES));

        // 排除项与扫描根同一套合并口径：清单声明默认值，系统属性用于部署期追加，
        // 统一小写并校验为 jar 文件名（不含路径分隔符），避免"按路径子串"误伤用户自己的服务
        Set<String> excludes = new LinkedHashSet<>();
        for (String name : splitCsv(headers.get(PROCESS_JAR_SPRINGBOOT_EXCLUDE))) {
            excludes.add(normalizeJarName(name));
        }
        for (String name : splitCsv(System.getProperty(PROCESS_JAR_SPRINGBOOT_EXCLUDE))) {
            excludes.add(normalizeJarName(name));
        }
        processJarSpringBootExcludes = Collections.unmodifiableList(new ArrayList<>(excludes));
    }

    // 只接受 jar 文件名（可省略 .jar）：路径分隔符意味着配错，早失败好过静默误判
    private static String normalizeJarName(String name) {
        String trimmed = name.trim();
        if (trimmed.indexOf('/') >= 0 || trimmed.indexOf('\\') >= 0) {
            throw new IllegalArgumentException(
                    PROCESS_JAR_SPRINGBOOT_EXCLUDE + " must be jar file names, not paths: " + name);
        }
        return trimmed.toLowerCase(Locale.ROOT);
    }

    /**
     * 目标安装目录的判定依据；为空则任何候选目录都不命中。
     */
    public List<String> featureFileNames() {
        return featureFileNames;
    }

    public List<String> envVarNames() {
        return envVarNames;
    }

    public List<String> scanRoots() {
        return scanRoots;
    }

    public List<String> processKeywords() {
        return processKeywords;
    }

    public Pattern processHomeRegex() {
        return processHomeRegex;
    }

    public boolean isProcessJarSpringBootEnabled() {
        return isProcessJarSpringBootEnabled;
    }

    /**
     * jar 内条目路径前缀（如 BOOT-INF/lib/ 下的容器或框架依赖名）；非空即启用 jar 内容模式。
     */
    public List<String> processJarEntries() {
        return processJarEntries;
    }

    /**
     * 不按 Spring Boot 应用收编的 jar 文件名（小写，可省略 .jar 后缀）。
     */
    public List<String> processJarSpringBootExcludes() {
        return processJarSpringBootExcludes;
    }

    // 正则须含捕获组：缺组时 group(1) 会在每拍探测里抛异常，故在配置边界一次校验
    private static Pattern compileHomeRegex(String homeRegex) {
        if (homeRegex == null || homeRegex.isEmpty()) return null;
        Pattern pattern = Pattern.compile(homeRegex);
        if (pattern.matcher("").groupCount() < 1) {
            throw new IllegalArgumentException(PROCESS_HOME_REGEX + " must contain a capture group: " + homeRegex);
        }
        return pattern;
    }

    // 清单值允许逗号后带空格，故逐项 trim
    private static List<String> splitCsv(String value) {
        if (value == null) return Collections.emptyList();
        return Arrays.stream(value.split(","))
                .map(String::trim)
                .filter(token -> !token.isEmpty())
                .collect(Collectors.toList());
    }

    // 清单值为空时取默认值，默认值只在此定义一次
    private static boolean readBoolean(String value) {
        if (value == null || value.trim().isEmpty()) return false;
        return Boolean.parseBoolean(value.trim());
    }
}
