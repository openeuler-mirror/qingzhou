package qingzhou.engine.detection.source;

import java.io.File;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * 环境变量来源：变量值直接作为安装目录，不再下钻子目录。
 */
public class EnvVarSource implements CandidateSource {
    private final List<String> envVarNames;

    public EnvVarSource(List<String> envVarNames) {
        this.envVarNames = envVarNames;
    }

    @Override
    public List<CandidateSource.Candidate> candidates() {
        return envVarNames.stream()
                .map(System::getenv)
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(value -> !value.isEmpty())
                .map(value -> new CandidateSource.Candidate(new File(value), null))
                .collect(Collectors.toList());
    }
}
