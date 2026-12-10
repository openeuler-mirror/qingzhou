package qingzhou.engine.detection.source;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import qingzhou.engine.detection.ProcessSnapshot;

/**
 * 进程命令行来源：关键字大小写不敏感地确认目标进程并定位入口，配了提取正则则优先用捕获组取更准的目录，
 * 否则取关键字之前的路径前缀；关键字未配置时可仅靠正则，两者都未配置时不产出候选。
 */
public class ProcessCommandLineSource implements CandidateSource {
    private final List<String> processKeywords;
    private final Pattern homeRegex;
    private final ProcessSnapshot processSnapshot;

    public ProcessCommandLineSource(List<String> processKeywords, Pattern homeRegex, ProcessSnapshot processSnapshot) {
        this.processKeywords = processKeywords;
        this.homeRegex = homeRegex;
        this.processSnapshot = processSnapshot;
    }

    @Override
    public List<CandidateSource.Candidate> candidates() {
        if (processKeywords.isEmpty() && homeRegex == null) return Collections.emptyList();

        List<ProcessSnapshot.ProcessInfo> infos;
        try {
            infos = processSnapshot.processes();
        } catch (Exception e) {
            // 来源之间互不影响：进程来源依赖外部命令（ps/powershell），失败只丢这一路候选，
            // 环境变量与扫描根仍照常生效；引导期日志体系未就绪，只能直写 stderr
            System.err.println("process detection failed: " + e.getMessage());
            return Collections.emptyList();
        }

        List<CandidateSource.Candidate> candidates = new ArrayList<>();
        for (ProcessSnapshot.ProcessInfo info : infos) {
            File dir = dirOf(info);
            // 目录与进程同出一行命令行：pid 随候选带出，判定通过后即可作为该实例的监视凭据
            if (dir != null) candidates.add(new CandidateSource.Candidate(dir, info.pid));
        }
        return candidates;
    }

    // 关键字是入口锚点也是目标进程身份：配了关键字而命令行未命中，即不是目标进程。
    // 关键字命中即试正则：避免关键字恰在行首时丢掉本可由正则命中的目录；正则取不到再退回关键字前缀
    private File dirOf(ProcessSnapshot.ProcessInfo info) {
        String line = info.args;
        int cut = -1;
        if (!processKeywords.isEmpty()) {
            cut = entryIndex(line);
            if (cut < 0) return null;
        }

        if (homeRegex != null) {
            Matcher matcher = homeRegex.matcher(line);
            if (matcher.find()) {
                String path = firstGroup(matcher);
                if (path != null) return new File(unquote(path.trim()));
            }
        }

        // 相对路径或裸命令名启动时，命令行前缀随调用方工作目录漂移；
        // 优先取内核记录的二进制真实路径（/proc/pid/exe），它跟随 symlink 且不受相对路径影响
        File exeDir = exeDirOf(info.pid);
        if (exeDir != null) return exeDir;

        return cut > 0 ? new File(line.substring(0, cut).trim()) : null;
    }

    // Linux 下 /proc/pid/exe 指向进程当前真实二进制；其它平台返回 null，回退到命令行前缀。
    private File exeDirOf(String pid) {
        if (pid == null) return null;
        try {
            return new File("/proc/" + pid + "/exe").getCanonicalFile().getParentFile();
        } catch (Exception e) {
            return null;
        }
    }

    // 兼容“带引号路径”和“多个候选捕获组”的写法：取第一个非空捕获组；
    // Windows 命令行中的 -Dxxx.home 值通常带双引号，路径含空格时也只能由引号界定
    private static String firstGroup(Matcher matcher) {
        for (int i = 1; i <= matcher.groupCount(); i++) {
            String value = matcher.group(i);
            if (value != null && !value.isEmpty()) return value;
        }
        return null;
    }

    // 只剥离首尾成对引号，避免把路径内部的引号误当成分隔符
    private static String unquote(String value) {
        if (value.length() < 2) return value;
        char first = value.charAt(0);
        char last = value.charAt(value.length() - 1);
        if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }

    // 取所有关键字中最靠左的出现位置：入口名最早出现处才是程序路径的起点，其后的同名片段属参数。
    // 逐字符比较而非先整体小写：不为每条命令行生成副本，也不会因 toLowerCase 改变长度而错位
    private int entryIndex(String line) {
        int earliest = -1;
        for (String keyword : processKeywords) {
            int idx = indexOfIgnoreCase(line, keyword);
            if (idx >= 0 && (earliest < 0 || idx < earliest)) earliest = idx;
        }
        return earliest;
    }

    private static int indexOfIgnoreCase(String source, String target) {
        int maxIndex = source.length() - target.length();
        for (int i = 0; i <= maxIndex; i++) {
            if (source.regionMatches(true, i, target, 0, target.length())) return i;
        }
        return -1;
    }
}
