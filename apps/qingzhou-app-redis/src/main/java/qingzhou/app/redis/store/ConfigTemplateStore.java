package qingzhou.app.redis.store;

import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

import qingzhou.api.AppContext;
import qingzhou.app.redis.store.model.ConfigTemplateEntry;

/** 配置参数模板存储：快照落盘，重启后保留。 */
public class ConfigTemplateStore extends AbstractStore<ConfigTemplateEntry> {

    private static final int MAX_TEMPLATES = 100;

    public ConfigTemplateStore(AppContext appContext) {
        super(appContext, StoreConstants.CONFIG_TEMPLATES_FILE);
    }

    @Override
    protected int getMaxSize() {
        return MAX_TEMPLATES;
    }

    @Override
    protected void load() {
        Snapshot snapshot = loadSnapshot(Snapshot.class);
        if (snapshot != null && snapshot.getTemplates() != null) {
            entries.clear();
            for (ConfigTemplateEntry entry : snapshot.getTemplates()) {
                entries.offerLast(entry);
                restoreSequence(entry.getId());
            }
        }
    }

    public Deque<ConfigTemplateEntry> getTemplates() {
        return entries;
    }

    public ConfigTemplateEntry get(String name) {
        return findById(name);
    }

    /** 新增或覆盖同名模板。 */
    public void save(ConfigTemplateEntry entry) {
        if (entry == null || entry.getId() == null || entry.getId().isEmpty()) return;
        ConfigTemplateEntry existing = get(entry.getId());
        if (existing == null) {
            addEntry(entry);
        } else {
            existing.setParams(entry.getParams());
            existing.setRemark(entry.getRemark());
            existing.setTimestamp(System.currentTimeMillis());
        }
        persist();
    }

    public boolean delete(String name) {
        boolean removed = entries.removeIf(e -> name != null && name.equals(e.getId()));
        if (removed) {
            persist();
        }
        return removed;
    }

    private void persist() {
        Snapshot snapshot = new Snapshot();
        snapshot.setTemplates(new ArrayList<>(entries));
        snapshot.setSequence(sequence.get());
        saveSnapshot(snapshot);
    }

    public static class Snapshot {
        private List<ConfigTemplateEntry> templates = new ArrayList<>();
        private long sequence;

        public List<ConfigTemplateEntry> getTemplates() {
            return templates;
        }

        public void setTemplates(List<ConfigTemplateEntry> templates) {
            this.templates = templates;
        }

        public long getSequence() {
            return sequence;
        }

        public void setSequence(long sequence) {
            this.sequence = sequence;
        }
    }
}
