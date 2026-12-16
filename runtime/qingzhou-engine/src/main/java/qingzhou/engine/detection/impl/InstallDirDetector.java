package qingzhou.engine.detection.impl;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import qingzhou.engine.detection.*;
import qingzhou.engine.detection.source.*;

/**
 * 目录类探测器：把多个候选目录来源按同一判据逐一过滤。
 * <p>
 * 环境变量、扫描根（自身与一级子目录）、进程命令行反推三路候选来源只决定"候选目录从哪来"，
 * 任一来源命中即计入，不按来源短路——配置目录与运行态目录可能是不同实例，都要发现。
 * 扫描根与进程命令行来源分别受平台开关控制（见 {@link DetectionPolicy}）；
 * 环境变量来源读的是显式配置，不枚举文件系统，不受开关约束。
 * <p>
 * 候选自带的 pid 原样带入结果：进程命令行来源能同时给出目标进程，另两路拿不到，为 {@code null}；
 * 同一目录多路命中时由合并层取带 pid 的一条。
 */
public class InstallDirDetector implements InstanceDetector {
    private final List<String> featureFileNames;
    private final DetectionFacts facts;
    private final List<CandidateSource> sources;

    public InstallDirDetector(DetectionAttributes attributes, DetectionPolicy policy,
                              ProcessSnapshot processSnapshot, DetectionFacts facts) {
        this.facts = facts;
        featureFileNames = attributes.featureFileNames();
        List<CandidateSource> sources = new ArrayList<>();
        sources.add(new EnvVarSource(attributes.envVarNames()));
        if (policy.isDirScanEnabled()) {
            sources.add(new ScanRootSource(policy.scanRoots(), facts));
        }
        if (policy.isProcessScanEnabled()) {
            sources.add(new ProcessCommandLineSource(attributes.processKeywords(),
                    attributes.processHomeRegex(), processSnapshot));
        }
        this.sources = sources;
    }

    @Override
    public List<DetectedInstance> detect() {
        List<DetectedInstance> detected = new ArrayList<>();
        for (CandidateSource source : sources) {
            for (CandidateSource.Candidate candidate : source.candidates()) {
                if (hasFeatureFile(candidate.dir)) {
                    detected.add(new DetectedInstance(candidate.dir, candidate.pid));
                }
            }
        }
        return detected;
    }

    // 唯一的"是不是目标安装目录"判据：三路来源共用，存在性结果由共享事实缓存
    private boolean hasFeatureFile(File dir) {
        return facts.hasFeatureFile(dir, featureFileNames);
    }
}
