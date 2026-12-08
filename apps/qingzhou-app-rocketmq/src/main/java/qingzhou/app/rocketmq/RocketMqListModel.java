package qingzhou.app.rocketmq;

import java.util.List;
import java.util.Map;

import qingzhou.api.action.Page;

/** 列表模型模板：读数据 → 过滤 → 分页；子类只提供数据源与主键。 */
public abstract class RocketMqListModel extends RocketMqModelBase implements Page {

    protected abstract List<Map<String, String>> loadData() throws Exception;

    protected abstract String idKey();

    @Override
    public List<String[]> page(int pageNum, int pageSize, Map<String, String> query, String[] listFields) throws Exception {
        return buildListResult(filterByQuery(loadData(), query), pageNum, pageSize, listFields);
    }

    @Override
    public int total(Map<String, String> query) {
        return filterByQuery(loadDataUnchecked(), query).size();
    }

    @Override
    public boolean contains(String id) {
        return loadDataUnchecked().stream().anyMatch(m -> id.equals(m.get(idKey())));
    }

    private List<Map<String, String>> loadDataUnchecked() {
        try {
            return loadData();
        } catch (RocketMqNotRunningException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("failed to load RocketMQ data", e);
        }
    }

    protected Map<String, String> findById(String id) throws Exception {
        return loadData().stream().filter(m -> id.equals(m.get(idKey()))).findFirst().orElse(null);
    }
}
