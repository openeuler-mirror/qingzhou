package qingzhou.app.redis.store.model;

/** 配置参数模板：一组可一键应用的 CONFIG SET 参数。 */
public class ConfigTemplateEntry implements StoreEntry {
    /** 模板名称（同时作为主键） */
    private String id;
    /** 参数列表，每行一条：param=value */
    private String params;
    private String remark;
    private long timestamp;

    @Override
    public String getId() {
        return id;
    }

    @Override
    public void setId(String id) {
        this.id = id;
    }

    public String getParams() {
        return params;
    }

    public void setParams(String params) {
        this.params = params;
    }

    public String getRemark() {
        return remark;
    }

    public void setRemark(String remark) {
        this.remark = remark;
    }

    @Override
    public long getTimestamp() {
        return timestamp;
    }

    @Override
    public void setTimestamp(long timestamp) {
        this.timestamp = timestamp;
    }
}
