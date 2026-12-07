package qingzhou.engine.detection.source;

import java.io.File;
import java.util.List;

/**
 * 候选目录来源：只负责"目录从哪来"，不做命中判定——判定统一由
 * {@link qingzhou.engine.detection.impl.InstallDirDetector} 的特征文件完成。
 * 返回无序且允许重叠；去重与"同一路径优先取带 pid 的一条"由合并层负责。
 */
public interface CandidateSource {
    List<Candidate> candidates();

    /**
     * 候选目录：路径待判定。
     * <p>
     * {@code pid} 仅在来源能从命令行直接定位到目标进程时给出（如进程命令行来源），其余来源为 {@code null}；
     * 它随判定结果一起进入探测结果，使这类实例也能通过 {@code getDetectedPid()} 取到 PID。
     * <p>
     * {@code dir} 保留来源给出的原始形态，不做规范化：候选不参与比较、去重与取号，
     * 规范化只在 {@link qingzhou.engine.detection.InstanceDetector.DetectedInstance} 构造时做一次——
     * 扫描根每拍产出全量一级子目录，在候选层规范化会让未命中项也付一次路径 IO。
     */
    class Candidate {
        public final File dir;
        public final String pid;

        public Candidate(File dir, String pid) {
            this.dir = dir;
            this.pid = pid;
        }
    }
}
