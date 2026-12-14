package qingzhou.app.redis.store;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

import qingzhou.api.AppContext;
import qingzhou.app.redis.store.model.AuditEntry;
import qingzhou.json.Json;

public class AuditStore extends AbstractStore<AuditEntry> {

    private static final int MAX_ENTRIES = 100000;
    private static final long MAX_FILE_SIZE_BYTES = 50L * 1024 * 1024;

    public AuditStore(AppContext appContext) {
        super(appContext, StoreConstants.AUDIT_LOG_FILE);
    }

    @Override
    protected int getMaxSize() {
        return MAX_ENTRIES;
    }

    @Override
    protected void load() {
        loadAppendEntries(AuditEntry.class);
    }

    public synchronized void log(AuditEntry entry) {
        addEntry(entry);
        appendToFile(entry);
        compactIfNeeded();
    }

    /** 追加文件超过阈值时，用内存中的条目覆盖写回，截断历史，防止审计文件无限增长。 */
    private void compactIfNeeded() {
        try {
            Path storageFile = snapshotFile.path();
            if (!Files.exists(storageFile) || Files.size(storageFile) <= MAX_FILE_SIZE_BYTES) {
                return;
            }
            Json json = snapshotFile.json();
            if (json == null) return;
            List<String> lines = new ArrayList<>(entries.size());
            for (AuditEntry entry : entries) {
                lines.add(json.toJson(entry));
            }
            Files.write(storageFile, lines, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        } catch (Exception e) {
            snapshotFile.warn("failed to compact audit log", e);
        }
    }

    public List<AuditEntry> query(String keyword, String type, int pageNum, int pageSize) {
        List<AuditEntry> filtered = filter(keyword, type);
        return paginate(filtered, pageNum, pageSize);
    }

    public int total(String keyword, String type) {
        return filter(keyword, type).size();
    }

    private List<AuditEntry> filter(String keyword, String type) {
        String kw = keyword == null ? "" : keyword.toLowerCase();
        String tp = type == null ? "" : type;
        List<AuditEntry> result = new ArrayList<>();
        for (AuditEntry entry : entries) {
            if (!tp.isEmpty() && !tp.equals(entry.getOperationType())) {
                continue;
            }
            if (!kw.isEmpty()) {
                boolean match = containsIgnoreCase(entry.getOperator(), kw)
                        || containsIgnoreCase(entry.getTargetType(), kw)
                        || containsIgnoreCase(entry.getTargetId(), kw)
                        || containsIgnoreCase(entry.getDetail(), kw)
                        || containsIgnoreCase(entry.getInstanceName(), kw);
                if (!match) {
                    continue;
                }
            }
            result.add(entry);
        }
        Collections.reverse(result);
        return result;
    }

    private boolean containsIgnoreCase(String value, String keyword) {
        return value != null && value.toLowerCase().contains(keyword);
    }

    public AuditEntry getById(String id) {
        return findById(id);
    }
}
