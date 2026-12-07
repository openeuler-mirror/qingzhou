package qingzhou.engine.detection;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Dictionary;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 探测配置：清单项与同名系统属性在这一处解析，键名、默认值与校验只在此定义。
 * <p>
 * 仅在已启用的 bundle 上构造（见 {@link #isEnabled(Dictionary)}）：未启用时其余清单项不解析、不校验，
 * 与"总闸未启用则后续参数全部无效"的契约一致。
 * <p>
 * 字段按消费方分组：目录探测的各类数据项由 {@link qingzhou.engine.detection.impl.InstallDirDetector}
 * 分发给各候选来源；进程产物探测只有开关一项，由
 * {@link qingzhou.engine.detection.impl.SpringBootDetector} 读取。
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

    private static final boolean DEFAULT_ENABLED = false;
    private static final boolean DEFAULT_PROCESS_JAR_SPRINGBOOT = false;

    private final List<String> featureFileNames;
    private final List<String> envVarNames;
    private final List<String> scanRoots;
    private final List<String> processKeywords;
    private final Pattern processHomeRegex;
    private final boolean isProcessJarSpringBootEnabled;

    /**
     * 总闸：单独供启动流程判定，不触发其余清单项的解析与校验。
     */
    public static boolean isEnabled(Dictionary<String, String> headers) {
        return readBoolean(headers.get(ENABLED), DEFAULT_ENABLED);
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
        isProcessJarSpringBootEnabled = readBoolean(headers.get(PROCESS_JAR_SPRINGBOOT), DEFAULT_PROCESS_JAR_SPRINGBOOT);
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
    private static boolean readBoolean(String value, boolean defaultValue) {
        if (value == null || value.trim().isEmpty()) return defaultValue;
        return Boolean.parseBoolean(value.trim());
    }
}
