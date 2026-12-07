package qingzhou.engine.detection;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.osgi.framework.Bundle;
import org.osgi.framework.BundleContext;
import org.osgi.framework.BundleException;
import qingzhou.engine.detection.impl.InstallDirDetector;
import qingzhou.engine.detection.impl.SpringBootDetector;

/**
 * 实例收敛器：按拍收敛一个 bundle 的实例集合——比对"已确认实例"与"已运行实例"，缺则启动、多则停止，再同步 pid。
 * 定时只是外壳（见 {@link #start()}），核心语义是收敛而非排期；装卸与属性写回交给 {@link BundleInstances}。
 */
public class InstanceReconciler {
    private static final String RECONCILER_NAME = "qz-detector";
    private static final DateTimeFormatter LOG_TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    // 所有 bundle 的探测任务共用单线程，任务间天然串行：共享的进程快照因此无需加锁
    private static final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, RECONCILER_NAME);
        thread.setDaemon(true);
        return thread;
    });
    // 进程快照与执行器同寿命：引擎 bundle 与应用 bundle 分两批启动，若由调用方按批创建就会各持一份缓存，每拍跑两次 ps
    private static final ProcessSnapshot PROCESS_SNAPSHOT = ProcessSnapshot.getInstance();

    private final List<InstanceDetector> instanceDetectors;
    private final BundleInstances bundleInstances;
    private final String symbolicName;

    // 序号只作为本进程内的 bundle 身份：同路径跨拍复用同一序号，路径消失即回收该序号，
    // 重启后重新探测、重新取号即可（实例隔离靠不同 bundle 的类加载器，与重启前后序号是否一致无关）
    private final Map<String, Integer> running = new HashMap<>();
    private boolean isAbsenceLogged;
    private boolean isPlaceholderRunning;

    public InstanceReconciler(Bundle bundle, BundleContext bundleContext) {
        // 清单只解析一次，两个探测器共享同一份配置
        DetectionAttributes attributes = new DetectionAttributes(bundle.getHeaders());
        this.instanceDetectors = Arrays.asList(
                new InstallDirDetector(attributes, PROCESS_SNAPSHOT),
                new SpringBootDetector(attributes, PROCESS_SNAPSHOT));
        this.symbolicName = bundle.getSymbolicName();
        this.bundleInstances = new BundleInstances(bundle, bundleContext);
    }

    public void start() {
        executor.scheduleAtFixedRate(this::detectOnce, 0,
                Long.parseLong(System.getProperty("qingzhou.detect.interval", "5")),
                TimeUnit.SECONDS);
    }

    public static void shutdown() {
        executor.shutdownNow();
    }

    private void detectOnce() {
        try {
            // 去重只在合并处做一次：探测器可以放心返回重复项。
            // 同一路径优先保留带 pid 的一条——目录来源给不出 pid，进程来源能给出
            Map<String, InstanceDetector.DetectedInstance> detected = new LinkedHashMap<>();
            for (InstanceDetector instanceDetector : instanceDetectors) {
                for (InstanceDetector.DetectedInstance instance : instanceDetector.detect()) {
                    InstanceDetector.DetectedInstance existing = detected.get(instance.path);
                    if (existing == null || (existing.pid == null && instance.pid != null)) {
                        detected.put(instance.path, instance);
                    }
                }
            }

            logAbsence(detected.isEmpty());

            // 真实实例出现时先停占位：单实例要复用 0 号身份，且不能让占位与真实实例同时注册
            if (!detected.isEmpty() && isPlaceholderRunning && !stopPlaceholder()) return;

            stopGone(detected);
            startAdded(detected);

            // 全部实例消失且已停止干净时补占位：仅注册应用元数据，不执行应用与模块的 start
            if (detected.isEmpty() && running.isEmpty() && !isPlaceholderRunning) startPlaceholder();

            // 刷新已运行实例的 PID：进程重启时 PID 变但路径不变，不重装 bundle，应用按次读取即拿到新 PID
            for (Map.Entry<String, Integer> entry : running.entrySet()) {
                InstanceDetector.DetectedInstance instance = detected.get(entry.getKey());
                if (instance == null) continue; // 停止失败的实例本拍不在结果中
                bundleInstances.syncPid(entry.getValue(), instance.pid);
            }
        } catch (Exception e) {
            // 捕获并打印，保证任务不被取消；引导模块先于日志体系启动，只能直写 stderr
            logWarn(RECONCILER_NAME + " task error: " + e.getMessage());
        }
    }

    private void stopGone(Map<String, InstanceDetector.DetectedInstance> detected) {
        for (String path : new ArrayList<>(running.keySet())) {
            if (detected.containsKey(path)) continue;
            try {
                bundleInstances.stop(running.get(path));
                running.remove(path);
            } catch (BundleException e) {
                // 停止失败保留 running，下一拍重试；其余实例不受影响
                logWarn("App " + symbolicName + " failed to stop, path: " + path + " : " + e.getMessage());
            }
        }
    }

    private void startAdded(Map<String, InstanceDetector.DetectedInstance> detected) {
        if (detected.size() == 1 && running.isEmpty()) {
            String path = detected.keySet().iterator().next();
            startInstance(path, 0, detected.get(path).pid);
            return;
        }

        // 探测结果顺序不稳定（listFiles 与 ps 输出顺序均未定义），新增路径按字典序取号，使分配结果与探测顺序无关
        List<String> added = new ArrayList<>(detected.keySet());
        added.removeAll(running.keySet());
        Collections.sort(added);
        Set<Integer> used = new HashSet<>(running.values());
        for (String path : added) {
            int seq = 1;
            while (used.contains(seq)) seq++;
            used.add(seq);
            startInstance(path, seq, detected.get(path).pid);
        }
    }

    private void startInstance(String path, int seq, String pid) {
        try {
            bundleInstances.start(seq, path, pid);
            running.put(path, seq);
        } catch (Exception e) {
            // 执行器已清理半成品，下一拍按新序号重试
            logWarn("App " + symbolicName + " failed to start, path: " + path + " : " + e.getMessage());
        }
    }

    private void startPlaceholder() {
        try {
            bundleInstances.start(0, null, null);
            isPlaceholderRunning = true;
        } catch (Exception e) {
            logWarn("App " + symbolicName + " failed to start placeholder: " + e.getMessage());
        }
    }

    private boolean stopPlaceholder() {
        try {
            bundleInstances.stop(0);
            isPlaceholderRunning = false;
            return true;
        } catch (BundleException e) {
            // 停止失败留到下一拍重试，本拍不让真实实例与占位并存
            logWarn("App " + symbolicName + " failed to stop placeholder: " + e.getMessage());
            return false;
        }
    }

    // 只在"未探测到 → 探测到"的状态切换处记一条，避免按探测周期重复刷屏；引导期日志体系未就绪，直写 stdout
    private void logAbsence(boolean isDetectedEmpty) {
        if (!isDetectedEmpty) {
            isAbsenceLogged = false;
            return;
        }
        if (isAbsenceLogged) return;
        isAbsenceLogged = true;
        logInfo(RECONCILER_NAME + ": no instance of " + symbolicName + " detected, start placeholder");
    }

    private static void logInfo(String message) {
        System.out.println(LocalDateTime.now().format(LOG_TIME_FORMAT) + " [INFO] " + message);
    }

    private static void logWarn(String message) {
        System.err.println(LocalDateTime.now().format(LOG_TIME_FORMAT) + " [WARN] " + message);
    }
}
