package qingzhou.engine.detection.source;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * 扫描根来源：根目录及其一级子目录作为候选。
 */
public class ScanRootSource implements CandidateSource {
    private static final String USER_HOME_VAR = "user.home";

    private final List<String> rootPaths;

    public ScanRootSource(List<String> rootPaths) {
        this.rootPaths = rootPaths;
    }

    @Override
    public List<CandidateSource.Candidate> candidates() {
        List<CandidateSource.Candidate> candidates = new ArrayList<>();
        for (String root : rootPaths) {
            File dir = new File(USER_HOME_VAR.equals(root) ? System.getProperty(USER_HOME_VAR) : root);
            if (!dir.isDirectory()) continue;
            candidates.add(new CandidateSource.Candidate(dir, null));
            File[] subs = dir.listFiles(File::isDirectory); // 契约约定：I/O 失败返回 null
            if (subs != null) {
                for (File sub : subs) candidates.add(new CandidateSource.Candidate(sub, null));
            }
        }
        return candidates;
    }
}
