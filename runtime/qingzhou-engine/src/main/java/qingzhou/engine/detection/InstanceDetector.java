package qingzhou.engine.detection;

import java.io.File;
import java.util.List;

/**
 * 实例探测器：每拍给出该 bundle 已确认存在的目标实例。
 * <p>
 * 契约只承诺"当拍的已确认结果"，不限定探测方式，目前有两类实现：
 * <ul>
 *   <li>目录类（{@link qingzhou.engine.detection.impl.InstallDirDetector}）：多来源候选目录合并后按特征文件确认，内部是"来源 + 单一判据"的组合器；</li>
 *   <li>进程类（{@link qingzhou.engine.detection.impl.SpringBootDetector}）：以进程命令行 + 产物特征自证，不自建候选来源。</li>
 * </ul>
 * 两类实现组合方式不同不是缺陷：前者要发现"同一软件的多个安装"，后者要发现"同一产物的运行进程"，产物形态不同。
 */
public interface InstanceDetector {
    /**
     * 当拍命中的全部实例；可能含重复 path（同一目录多路来源命中、同一 jar 多进程）。
     * 去重由调用方按 path 完成，同一 path 优先保留带 pid 的一条。结果无序，调用方不得依赖位次。
     * <p>
     * "当拍"是采样时刻而非真实时刻：进程视图带缓存，拍间隔内可能读到同一份旧快照，
     * 因此不保证不同探测器看到的世界随时一致，也不保证结果反映调用瞬间的进程状态。
     */
    List<DetectedInstance> detect();

    /**
     * 探测命中的一个实例：{@code path} 为实例身份（规范路径，进程重启不变），{@code pid} 为监视凭据。
     * <p>
     * path 的形态由探测器决定：目录类为安装目录，进程类为 jar 文件路径，由应用自行解释。
     * pid 只有在来源能定位到目标进程时才有（进程命令行来源、进程产物来源），否则为 {@code null}。
     */
    class DetectedInstance {
        final String path;
        final String pid;

        public DetectedInstance(File path, String pid) {
            this.path = canonicalPath(path);
            this.pid = pid;
        }

        private String canonicalPath(File file) {
            try {
                return file.getCanonicalPath();
            } catch (Exception e) {
                return file.getAbsolutePath();
            }
        }
    }
}
