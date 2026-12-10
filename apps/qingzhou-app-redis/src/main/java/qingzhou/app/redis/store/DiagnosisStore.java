package qingzhou.app.redis.store;

import java.util.*;

import qingzhou.api.AppContext;
import qingzhou.app.redis.store.model.DiagnosisReport;

public class DiagnosisStore extends AbstractStore<DiagnosisReport> {

    private static final int MAX_REPORTS = 5000;

    public DiagnosisStore(AppContext appContext) {
        super(appContext, StoreConstants.DIAGNOSIS_FILE);
    }

    @Override
    protected int getMaxSize() {
        return MAX_REPORTS;
    }

    @Override
    protected void load() {
        Snapshot snapshot = loadSnapshot(Snapshot.class);
        if (snapshot != null) {
            entries.clear();
            if (snapshot.getReports() != null) {
                // 存量去重：同一问题（分类+诊断项）只保留最新一条，清理历史周期重复记录
                Map<String, DiagnosisReport> latest = new LinkedHashMap<>();
                for (DiagnosisReport report : snapshot.getReports()) {
                    latest.put(report.getCategory() + "|" + report.getTitle(), report);
                }
                for (DiagnosisReport report : latest.values()) {
                    entries.offerLast(report);
                }
            }
            sequence.set(snapshot.getSequence());
        }
    }

    public void add(DiagnosisReport report) {
        addEntry(report);
        saveSnapshot(buildSnapshot());
    }

    public List<DiagnosisReport> query(String category, int pageNum, int pageSize) {
        List<DiagnosisReport> filtered = new ArrayList<>();
        for (DiagnosisReport report : entries) {
            if (category != null && !category.isEmpty() && !category.equals(report.getCategory())) {
                continue;
            }
            filtered.add(report);
        }
        Collections.reverse(filtered);
        return paginate(filtered, pageNum, pageSize);
    }

    public int total(String category) {
        int count = 0;
        for (DiagnosisReport report : entries) {
            if (category == null || category.isEmpty() || category.equals(report.getCategory())) {
                count++;
            }
        }
        return count;
    }

    public DiagnosisReport getById(String id) {
        return findById(id);
    }

    public void clear() {
        entries.clear();
        saveSnapshot(buildSnapshot());
    }

    /** 是否存在同分类同诊断项、仍未处理的记录。 */
    public boolean hasUnresolved(String category, String title) {
        for (DiagnosisReport report : entries) {
            if ("未处理".equals(report.getStatus())
                    && category.equals(report.getCategory())
                    && title.equals(report.getTitle())) {
                return true;
            }
        }
        return false;
    }

    /** 将「未处理」且本轮诊断未再出现的问题标记为「已恢复」。 */
    public int markResolved(Set<String> activeKeys) {
        int changed = 0;
        for (DiagnosisReport report : entries) {
            if ("未处理".equals(report.getStatus())) {
                String key = report.getCategory() + "|" + report.getTitle();
                if (!activeKeys.contains(key)) {
                    report.setStatus("已恢复");
                    changed++;
                }
            }
        }
        if (changed > 0) {
            saveSnapshot(buildSnapshot());
        }
        return changed;
    }

    public Deque<DiagnosisReport> getReports() {
        return entries;
    }

    private Snapshot buildSnapshot() {
        Snapshot snapshot = new Snapshot();
        snapshot.setReports(new ArrayList<>(entries));
        snapshot.setSequence(sequence.get());
        return snapshot;
    }

    public static class Snapshot {
        private List<DiagnosisReport> reports = new ArrayList<>();
        private long sequence;

        public List<DiagnosisReport> getReports() {
            return reports;
        }

        public void setReports(List<DiagnosisReport> reports) {
            this.reports = reports;
        }

        public long getSequence() {
            return sequence;
        }

        public void setSequence(long sequence) {
            this.sequence = sequence;
        }
    }
}
