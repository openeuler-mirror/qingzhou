package qingzhou.app.redis.util;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * 指定 PID 的 Redis 进程级资源采样（CPU%、RSS）。仅本机进程可采，跨平台：Windows 用 PowerShell、Linux 用 /proc。
 * 采样失败返回 -1，由调用方按“采集不到省略”处理，不阻塞页面。
 */
public final class RedisProcessInfo {

    private static final boolean IS_WINDOWS = System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win");
    private static final long CLK_TCK = 100L; // Linux 常见时钟节拍；个别平台不同仅影响 CPU% 量纲
    private static final int SAMPLE_INTERVAL_MS = 150;

    private RedisProcessInfo() {
    }

    /** 进程 RSS（字节），失败返回 -1。 */
    public static long rss(String pid) {
        if (pid == null || pid.isEmpty()) return -1;
        try {
            return IS_WINDOWS ? sampleWindows(pid).rss : sampleLinux(pid).rss;
        } catch (Exception e) {
            return -1;
        }
    }

    /** 进程 CPU 使用率（% of 单核，可超过 100），失败返回 -1。采用两段采样求增量。 */
    public static double cpuPercent(String pid) {
        if (pid == null || pid.isEmpty()) return -1;
        try {
            Sample first = sample(pid);
            if (first == null) return -1;
            Thread.sleep(SAMPLE_INTERVAL_MS);
            Sample second = sample(pid);
            if (second == null) return -1;
            double deltaSeconds = (second.timestamp - first.timestamp) / 1000.0;
            if (deltaSeconds <= 0) return -1;
            return (second.cpuSeconds - first.cpuSeconds) / deltaSeconds * 100;
        } catch (Exception e) {
            return -1;
        }
    }

    private static final class Sample {
        double cpuSeconds;
        long rss = -1;
        long timestamp = System.currentTimeMillis();
    }

    private static Sample sample(String pid) {
        return IS_WINDOWS ? sampleWindows(pid) : sampleLinux(pid);
    }

    // 同一端口重启后 PID 也可能复用。stat 的第 22 项为进程启动时刻，去掉 pid 和 comm 后下标为 19。
    static long startTicks(String pid) {
        if (pid == null) return -1;
        String[] fields = statFields(pid);
        try {
            return fields.length > 19 ? Long.parseLong(fields[19]) : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    // 和 stat 中的启动时刻使用同一时间基准，不依赖系统日期或 Redis 主机时钟。
    static long uptimeTicks() {
        String line = firstLine("/proc/uptime");
        if (line == null) return -1;
        int separator = line.indexOf(' ');
        if (separator < 1) return -1;
        try {
            return Math.round(Double.parseDouble(line.substring(0, separator)) * CLK_TCK);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String[] statFields(String pid) {
        String stat = firstLine("/proc/" + pid + "/stat");
        if (stat == null) return new String[0];
        int close = stat.lastIndexOf(')');
        if (close < 1 || close + 2 >= stat.length()) return new String[0];
        return stat.substring(close + 2).split("\\s+");
    }

    private static Sample sampleLinux(String pid) {
        try {
            Sample sample = new Sample();
            String[] fields = statFields(pid);
            if (fields.length > 12) {
                long utime = Long.parseLong(fields[11]);
                long stime = Long.parseLong(fields[12]);
                sample.cpuSeconds = (utime + stime) / (double) CLK_TCK;
            }
            for (String line : readLines("/proc/" + pid + "/status")) {
                if (line.startsWith("VmRSS:")) {
                    sample.rss = firstNumber(line.substring("VmRSS:".length())) * 1024L;
                    break;
                }
            }
            return sample;
        } catch (Exception e) {
            return null;
        }
    }

    private static Sample sampleWindows(String pid) {
        try {
            String out = exec("powershell", "-NoProfile", "-Command",
                    "$p=Get-Process -Id " + pid + " -ErrorAction SilentlyContinue; if($p){'{0} {1}' -f $p.CPU, $p.WorkingSet64}");
            Sample sample = new Sample();
            if (out != null) {
                String[] parts = out.trim().split("\\s+");
                if (parts.length >= 2) {
                    sample.cpuSeconds = Double.parseDouble(parts[0]);
                    sample.rss = Long.parseLong(parts[1]);
                }
            }
            return sample;
        } catch (Exception e) {
            return null;
        }
    }

    private static String firstLine(String path) {
        try {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(new FileInputStream(path), StandardCharsets.UTF_8))) {
                return reader.readLine();
            }
        } catch (Exception e) {
            return null;
        }
    }

    private static java.util.List<String> readLines(String path) throws IOException {
        java.util.List<String> lines = new java.util.ArrayList<>();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(new FileInputStream(path), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                lines.add(line);
            }
        }
        return lines;
    }

    private static long firstNumber(String text) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= '0' && c <= '9') {
                sb.append(c);
            } else if (sb.length() > 0) {
                break;
            }
        }
        return sb.length() == 0 ? 0 : Long.parseLong(sb.toString());
    }

    private static String exec(String... command) {
        Process process = null;
        try {
            process = new ProcessBuilder(command).redirectErrorStream(true).start();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                StringBuilder sb = new StringBuilder();
                while ((line = reader.readLine()) != null) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(line);
                }
                return sb.toString();
            }
        } catch (Exception e) {
            return null;
        } finally {
            if (process != null) process.destroyForcibly();
        }
    }
}
