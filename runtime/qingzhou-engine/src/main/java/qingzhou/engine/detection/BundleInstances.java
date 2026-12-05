package qingzhou.engine.detection;

import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.osgi.framework.Bundle;
import org.osgi.framework.BundleContext;
import org.osgi.framework.BundleException;

/**
 * 一个 bundle 的实例执行器：只做 OSGi 装卸与探测属性写回，不含"该起哪个、该停哪个"的决策。
 * <p>
 * 属性键前缀与 jar 位置在这里一次算好，避免决策层与执行层各拼一遍。
 */
class BundleInstances {
    // 键格式是与 qingzhou-app-driver 共享的跨模块契约，改动须同步 AppDriver 的读取侧
    private static final String DETECTED_PATH_KEY_PREFIX = "Qingzhou-Detected-Path.";
    private static final String DETECTED_PID_KEY_PREFIX = "Qingzhou-Detected-Pid.";

    private final BundleContext bundleContext;
    private final Path bundleJar;
    private final String bundleLocation;
    private final String detectedPathKeyPrefix;
    private final String detectedPidKeyPrefix;

    BundleInstances(Bundle bundle, BundleContext bundleContext) {
        this.bundleContext = bundleContext;
        this.bundleLocation = bundle.getLocation();
        this.detectedPathKeyPrefix = DETECTED_PATH_KEY_PREFIX + bundle.getSymbolicName();
        this.detectedPidKeyPrefix = DETECTED_PID_KEY_PREFIX + bundle.getSymbolicName();
        // location 由 toURI() 生成（见 QingzhouMain），须按 URI 解码，否则含空格/中文的路径读不到
        this.bundleJar = Paths.get(URI.create(bundleLocation));
    }

    void start(int seq, String appDetectedPath, String pid) throws Exception {
        System.setProperty(pathKey(seq), appDetectedPath);
        syncPid(seq, pid);
        String location = locationOf(seq);
        try (InputStream inputStream = Files.newInputStream(bundleJar)) {
            // 同 location 的 bundle 可能来自上个进程或已回收的旧路径，其内容未必对应当前路径，须卸载后重装
            Bundle existing = bundleContext.getBundle(location);
            if (existing != null) existing.uninstall();
            bundleContext.installBundle(location, inputStream).start();
        } catch (Exception e) {
            // 启动失败不留半成品：清掉探测标记并卸载，重试时机由调用方决定
            clear(seq);
            try {
                uninstall(location);
            } catch (BundleException ex) {
                e.addSuppressed(ex);
            }
            throw e;
        }
    }

    void stop(int seq) throws BundleException {
        Bundle bundle = bundleContext.getBundle(locationOf(seq));
        if (bundle != null) bundle.stop(); // 已被外部卸载时视为已停止
        clear(seq);
    }

    void syncPid(int seq, String pid) {
        String key = pidKey(seq);
        if (pid == null) System.clearProperty(key);
        else System.setProperty(key, pid);
    }

    private void clear(int seq) {
        System.clearProperty(pathKey(seq));
        System.clearProperty(pidKey(seq));
    }

    private void uninstall(String location) throws BundleException {
        Bundle bundle = bundleContext.getBundle(location);
        if (bundle != null) bundle.uninstall();
    }

    // 序号只作为本进程内的 bundle 身份：同路径跨拍复用同一序号，路径消失即回收，重启后重新取号即可
    private String locationOf(int seq) {
        return wrapSeq(bundleLocation, seq);
    }

    private String pathKey(int seq) {
        return wrapSeq(detectedPathKeyPrefix, seq);
    }

    private String pidKey(int seq) {
        return wrapSeq(detectedPidKeyPrefix, seq);
    }

    private static String wrapSeq(String str, int seq) {
        return seq == 0 ? str : str + "[" + seq + "]";
    }
}
