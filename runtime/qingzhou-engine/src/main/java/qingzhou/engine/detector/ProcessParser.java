package qingzhou.engine.detector;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

class ProcessParser {
    // 探测调度为 5 秒一次（见 PathDetectionScheduler），进程扫描缓存须明显长于该周期
    private static final long SCAN_CACHE_MILLIS = 30_000;
    // 单次扫描读超时：子进程挂起时强杀，读阻塞随流关闭解除，避免探测线程被永久卡死
    private static final long SCAN_READ_TIMEOUT_MILLIS = 10_000;

    /** 单个进程的扫描快照：pid 与完整命令行。pid 在部分平台（如 Windows 当前命令）不可得，此时为 null。 */
    static final class ProcessInfo {
        final String pid;
        final String args;
        ProcessInfo(String pid, String args) {
            this.pid = pid;
            this.args = args;
        }
    }

    // 须为 static：探测任务全部在单线程执行器内串行执行（见 PathDetectionScheduler），访问无需加锁，故不加 volatile
    private static List<ProcessInfo> cachedScanInfos;
    private static long lastScanAt;

    private final List<String> processKeywords;
    private final Pattern homeRegex;

    ProcessParser(List<String> processKeywords, Pattern homeRegex) {
        this.processKeywords = processKeywords;
        this.homeRegex = homeRegex;
    }

    List<File> processCandidateDirs() {
        if (processKeywords.isEmpty()) return Collections.emptyList();

        List<String> lines;
        try {
            lines = processLines();
        } catch (Exception e) {
            // 来源之间互不影响：进程来源依赖外部命令（ps/powershell），失败只丢这一路候选，
            // 环境变量与扫描根仍照常生效；引导期日志体系未就绪，只能直写 stderr
            System.err.println("process detection failed: " + e.getMessage());
            return Collections.emptyList();
        }

        List<File> dirs = new ArrayList<>();
        for (String line : lines) {
            File dir = installDirOf(line.trim());
            if (dir != null) dirs.add(dir);
        }
        return dirs;
    }

    /** 进程扫描快照（pid+args），带 30 秒缓存；供 SpringBoot 等进程中心探测复用，避免重复 ps。 */
    static List<ProcessInfo> processInfos() throws Exception {
        if (cachedScanInfos == null || System.currentTimeMillis() - lastScanAt >= SCAN_CACHE_MILLIS) {
            cachedScanInfos = runProcessScan();
            lastScanAt = System.currentTimeMillis();
        }
        return cachedScanInfos;
    }

    // 关键字确认"是目标进程"后再定位安装目录：配置了 home 提取正则就用它，否则退回关键字之前的路径前缀
    private File installDirOf(String line) {
        String lowerLine = line.toLowerCase(Locale.ROOT);
        for (String keyword : processKeywords) {
            int idx = lowerLine.indexOf(keyword);
            if (idx <= 0) continue;

            if (homeRegex != null) {
                Matcher matcher = homeRegex.matcher(line);
                if (matcher.find()) return new File(matcher.group(1));
            }
            return new File(line.substring(0, idx).trim());
        }
        return null;
    }

    private static List<String> processLines() throws Exception {
        List<ProcessInfo> infos = processInfos();
        List<String> lines = new ArrayList<>(infos.size());
        for (ProcessInfo info : infos) lines.add(info.args);
        return lines;
    }

    private static List<ProcessInfo> runProcessScan() throws Exception {
        Process process = new ProcessBuilder(processScanCommand()).redirectErrorStream(true).start();
        Thread watchdog = new Thread(() -> {
            try {
                Thread.sleep(SCAN_READ_TIMEOUT_MILLIS);
            } catch (InterruptedException e) {
                return; // 读完后被取消
            }
            process.destroyForcibly();
        }, "qz-process-scan-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();

        List<ProcessInfo> infos = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                ProcessInfo info = parseProcessLine(line);
                if (info != null) infos.add(info);
            }
        } finally {
            watchdog.interrupt();
            process.destroyForcibly(); // 读取提前结束（超时/异常）时同样要回收，否则每次扫描残留一个僵尸进程
            try {
                process.waitFor(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                // 回收属关闭路径，恢复中断位即可，不覆盖主流程异常
                Thread.currentThread().interrupt();
            }
        }
        return infos;
    }

    // ps -o pid=,args= 每行形如 "<pid> <命令行>"（pid 前有填充空格）；Windows 命令只输出进程 Path，
    // 首 token 非纯数字即判定无 pid，整行作为命令行，无需再按平台分支
    private static ProcessInfo parseProcessLine(String line) {
        String trimmed = line.trim();
        if (trimmed.isEmpty()) return null;

        int end = 0;
        while (end < trimmed.length() && !Character.isWhitespace(trimmed.charAt(end))) end++;
        String head = trimmed.substring(0, end);
        if (!isDigits(head)) return new ProcessInfo(null, trimmed);

        String args = end < trimmed.length() ? trimmed.substring(end).trim() : "";
        return new ProcessInfo(head, args);
    }

    private static boolean isDigits(String str) {
        if (str.isEmpty()) return false;
        for (int i = 0; i < str.length(); i++) {
            if (!Character.isDigit(str.charAt(i))) return false;
        }
        return true;
    }

    private static String[] processScanCommand() {
        if (System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win")) {
            // wmic 已在新版 Windows 中被移除；-ErrorAction SilentlyContinue 屏蔽读取受保护进程 Path 的报错，防止其混入输出
            return new String[]{"powershell", "-NoProfile", "-Command",
                    "Get-Process | Select-Object -ExpandProperty Path -ErrorAction SilentlyContinue"};
        }
        // 直接 exec 而非经 sh -c：命令无 shell 语法，少依赖一层 shell，更利于裁剪过的基础镜像；
        // -ww 避免 macOS 长命令行被截断；pid= 用于进程中心探测（SpringBoot）取目标进程 pid
        return new String[]{"ps", "-ww", "-e", "-o", "pid=,args="};
    }
}
