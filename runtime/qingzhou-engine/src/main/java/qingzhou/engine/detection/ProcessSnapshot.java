package qingzhou.engine.detection;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * 进程快照：某一时刻的进程表（pid + 完整命令行），带 30 秒缓存。
 * <p>
 * 是读侧的共享数据源，不是探测器。由 {@link InstanceReconciler} 作为进程级单例持有，与单线程执行器同寿命：
 * 所有探测任务串行执行，故缓存无需加锁，且每拍只跑一次 ps，不随启用探测的应用数量增长。
 * <p>
 * 缓存期为 30 秒而调度周期默认 5 秒，故快照可能落后实际进程状态至多一个缓存期。
 */
public class ProcessSnapshot {
    private static final ProcessSnapshot INSTANCE = new ProcessSnapshot();

    // 仅允许同包的收敛器持有：多份缓存会让每拍多跑 ps
    static ProcessSnapshot getInstance() {
        return INSTANCE;
    }

    // 探测调度为 5 秒一次，进程扫描缓存须明显长于该周期
    private static final long CACHE_MILLIS = 30_000;
    // 单次扫描读超时：子进程挂起时强杀，读阻塞随流关闭解除，避免探测线程被永久卡死
    private static final long READ_TIMEOUT_MILLIS = 10_000;

    private List<ProcessInfo> cachedProcesses;
    private long lastScanAt;

    private ProcessSnapshot() {
    }

    public List<ProcessInfo> processes() throws Exception {
        if (cachedProcesses == null || System.currentTimeMillis() - lastScanAt >= CACHE_MILLIS) {
            cachedProcesses = Collections.unmodifiableList(runProcessScan());
            lastScanAt = System.currentTimeMillis();
        }
        return cachedProcesses;
    }

    private List<ProcessInfo> runProcessScan() throws Exception {
        Process process = new ProcessBuilder(processScanCommand()).redirectErrorStream(true).start();
        Thread watchdog = new Thread(() -> {
            try {
                Thread.sleep(READ_TIMEOUT_MILLIS);
            } catch (InterruptedException e) {
                return; // 读完后被取消
            }
            process.destroyForcibly();
        }, "qz-process-scan-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();

        List<ProcessInfo> processes = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                ProcessInfo info = parseProcessLine(line);
                if (info != null) processes.add(info);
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
        return processes;
    }

    // 两路扫描命令均输出 "<pid> <命令行>"：ps 的 pid 前有填充空格，trim 后首 token 为纯数字；
    // 首 token 非数字时仍按命令行整体保留，避免单行脏数据影响后续进程扫描
    private ProcessInfo parseProcessLine(String line) {
        String trimmed = line.trim();
        if (trimmed.isEmpty()) return null;

        int end = 0;
        while (end < trimmed.length() && !Character.isWhitespace(trimmed.charAt(end))) end++;
        String head = trimmed.substring(0, end);
        if (!isDigits(head)) return new ProcessInfo(null, trimmed);

        String args = end < trimmed.length() ? trimmed.substring(end).trim() : "";
        return new ProcessInfo(head, args);
    }

    private boolean isDigits(String str) {
        if (str.isEmpty()) return false;
        for (int i = 0; i < str.length(); i++) {
            if (!Character.isDigit(str.charAt(i))) return false;
        }
        return true;
    }

    private String[] processScanCommand() {
        if (System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win")) {
            // wmic 已在新版 Windows 中被移除，改取 WMI 的 ProcessId + CommandLine；
            // Get-WmiObject 随 Windows PowerShell 全版本可用（2.0~5.1），比 Get-CimInstance 覆盖更广；
            // CommandLine 中的换行会拆行，必须先压平；输出编码固定为 UTF-8 与读取端一致
            return new String[]{"powershell", "-NoProfile", "-Command",
                    "[Console]::OutputEncoding = New-Object System.Text.UTF8Encoding -ArgumentList $false; "
                            + "Get-WmiObject Win32_Process -ErrorAction SilentlyContinue | ForEach-Object { "
                            + "if ($_.CommandLine) { '{0} {1}' -f $_.ProcessId, ($_.CommandLine -replace '\\r|\\n', ' ') } }"};
        }
        // 直接 exec 而非经 sh -c：命令无 shell 语法，少依赖一层 shell，更利于裁剪过的基础镜像；
        // -ww 避免 macOS 长命令行被截断；pid= 供进程产物探测（Process-Jar-SpringBoot）取目标进程 pid
        return new String[]{"ps", "-ww", "-e", "-o", "pid=,args="};
    }

    /**
     * 单个进程的条目：pid 与完整命令行。pid 由扫描命令解析；首 token 非数字时为 null。
     */
    public static final class ProcessInfo {
        public final String pid;
        public final String args;

        private ProcessInfo(String pid, String args) {
            this.pid = pid;
            this.args = args;
        }
    }
}
