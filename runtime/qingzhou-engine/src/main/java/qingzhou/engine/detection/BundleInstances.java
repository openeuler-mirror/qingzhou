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
    private static final String DETECTED_PLACEHOLDER_KEY_PREFIX = "Qingzhou-Detected-Placeholder.";

    private final BundleContext bundleContext;
    private final Path bundleJar;
    private final String bundleLocation;
    private final String detectedPathKeyPrefix;
    private final String detectedPidKeyPrefix;
    private final String detectedPlaceholderKeyPrefix;

    BundleInstances(Bundle bundle, BundleContext bundleContext) {
        this.bundleContext = bundleContext;
        this.bundleLocation = bundle.getLocation();
        this.detectedPathKeyPrefix = DETECTED_PATH_KEY_PREFIX + bundle.getSymbolicName();
        this.detectedPidKeyPrefix = DETECTED_PID_KEY_PREFIX + bundle.getSymbolicName();
        this.detectedPlaceholderKeyPrefix = DETECTED_PLACEHOLDER_KEY_PREFIX + bundle.getSymbolicName();
        // location 由 toURI() 生成（见 QingzhouMain），须按 URI 解码，否则含空格/中文的路径读不到
        this.bundleJar = Paths.get(URI.create(bundleLocation));
    }

    void start(int seq, String appDetectedPath, String pid) throws Exception {
        if (appDetectedPath != null) {
            System.clearProperty(placeholderKey(seq));
            System.setProperty(pathKey(seq), appDetectedPath);
        } else { // 占位实例没有探测路径：清路径、置占位标记，AppDriver 据此只注册元数据
            System.setProperty(placeholderKey(seq), Boolean.TRUE.toString());
            System.clearProperty(pathKey(seq));
        }
        syncPid(seq, pid);

        String location = locationOf(seq);
        try (InputStream inputStream = Files.newInputStream(bundleJar)) {
            // 本进程启动时已按同一 location 安装过该 bundle（未启动），残留的旧进程/旧路径 bundle 同理；
            // 不先卸载会因 location 重复导致 installBundle 失败
            uninstall(location);
            Bundle bundle = bundleContext.installBundle(location, inputStream);
            bundle.start();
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
        // uninstall 会先停止 bundle：同时释放类加载器与 bundle 存储，避免停止的实例常驻框架
        uninstall(locationOf(seq));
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
        System.clearProperty(placeholderKey(seq));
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

    private String placeholderKey(int seq) {
        return wrapSeq(detectedPlaceholderKeyPrefix, seq);
    }

    private static String wrapSeq(String str, int seq) {
        return seq == 0 ? str : str + "[" + seq + "]";
    }
}
