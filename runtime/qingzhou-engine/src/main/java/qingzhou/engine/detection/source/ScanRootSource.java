package qingzhou.engine.detection.source;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import qingzhou.engine.detection.DetectionFacts;

/**
 * 扫描根来源：根目录及其一级子目录作为候选。
 * <p>
 * 子目录列举走 {@link DetectionFacts} 的共享缓存：多个应用配同样的扫描根时，同一份目录只列一次。
 */
public class ScanRootSource implements CandidateSource {
    private static final String USER_HOME_VAR = "user.home";

    private final List<String> rootPaths;
    private final DetectionFacts facts;

    public ScanRootSource(List<String> rootPaths, DetectionFacts facts) {
        this.rootPaths = rootPaths;
        this.facts = facts;
    }

    @Override
    public List<CandidateSource.Candidate> candidates() {
        List<CandidateSource.Candidate> candidates = new ArrayList<>();
        for (String root : rootPaths) {
            File dir = new File(USER_HOME_VAR.equals(root) ? System.getProperty(USER_HOME_VAR) : root);
            if (!dir.isDirectory()) continue;
            candidates.add(new CandidateSource.Candidate(dir, null));
            for (File sub : facts.childDirs(dir)) {
                candidates.add(new CandidateSource.Candidate(sub, null));
            }
        }
        return candidates;
    }
}
