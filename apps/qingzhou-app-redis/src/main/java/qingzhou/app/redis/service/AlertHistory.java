package qingzhou.app.redis.service;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;

import qingzhou.api.InputType;
import qingzhou.api.Request;
import qingzhou.api.action.*;
import qingzhou.api.annotations.*;
import qingzhou.app.redis.RedisApp;
import qingzhou.app.redis.RedisModelBase;
import qingzhou.app.redis.store.model.AlertRecord;

@Model(code = "alertHistory", icon = "Warning", menu = "redis-monitor", order = 8, roles = "viewer,operator,admin",
        name = {"告警历史", "en:Alert History"},
        info = {"查看已触发的告警记录并确认处理", "en:View and confirm triggered alert records"})
public class AlertHistory extends RedisModelBase implements Page, Show {

    @ModelField(id = true, list = true, show = true, readonly = true, name = {"记录 ID", "en:Record ID"},
            info = {"告警记录唯一标识", "en:Unique alert record ID"})
    public String id;

    @ModelField(list = true, show = true, readonly = true, name = {"规则名称", "en:Rule Name"},
            info = {"触发告警的规则名称", "en:Name of the rule that triggered"})
    public String ruleName;

    @ModelField(list = true, show = true, readonly = true,
            color = {"严重:#F56C6C", "警告:#E6A23C"}, name = {"级别", "en:Level"},
            info = {"告警级别", "en:Alert level"})
    public String level;

    @ModelField(show = true, readonly = true, numeric = true, name = {"触发值", "en:Triggered Value"},
            info = {"触发告警时的指标值", "en:Metric value when triggered"})
    public String value;

    @ModelField(show = true, readonly = true, numeric = true, name = {"阈值", "en:Threshold"},
            info = {"告警阈值", "en:Alert threshold"})
    public String threshold;

    @ModelField(list = true, show = true, search = true, readonly = true,
            options = {"未确认", "已确认", "已恢复"},
            input_type = InputType.select,
            color = {"未确认:#F56C6C", "已确认:#67C23A", "已恢复:#909399"}, name = {"状态", "en:Status"},
            info = {"告警状态", "en:Alert status"})
    public String status;

    @ModelField(list = true, show = true, readonly = true, name = {"触发时间", "en:Triggered At"},
            info = {"告警触发时间", "en:Alert trigger time"})
    public String triggeredAt;

    @ModelField(show = true, readonly = true, name = {"确认人", "en:Confirmed By"},
            info = {"确认该告警的操作人", "en:Operator who confirmed the alert"})
    public String confirmedBy;

    @ModelField(show = true, readonly = true, name = {"确认时间", "en:Confirmed At"},
            info = {"确认时间", "en:Confirm time"})
    public String confirmedAt;

    private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    @Override
    public List<String[]> page(int pageNum, int pageSize, Map<String, String> query, String[] listFields) throws Exception {
        String status = query != null ? query.get("status") : null;
        List<AlertRecord> records = RedisApp.getAlertStore().queryRecords(status, pageNum, pageSize);
        List<String[]> rows = new ArrayList<>();
        for (AlertRecord record : records) {
            rows.add(new String[]{
                    record.getId(),
                    record.getRuleName(),
                    record.getLevel(),
                    record.getStatus(),
                    formatTime(record.getTriggeredAt())
            });
        }
        return rows;
    }

    @Override
    public int total(Map<String, String> query) {
        String status = query != null ? query.get("status") : null;
        return RedisApp.getAlertStore().totalRecords(status);
    }

    @Override
    public boolean contains(String id) {
        return id != null && RedisApp.getAlertStore().getRecord(id) != null;
    }

    @Override
    public Map<String, String> show(String id) throws Exception {
        AlertRecord record = RedisApp.getAlertStore().getRecord(id);
        if (record == null) {
            throw new Exception("告警记录不存在: " + id);
        }
        Map<String, String> data = new LinkedHashMap<>();
        data.put("id", record.getId());
        data.put("ruleName", record.getRuleName());
        data.put("level", record.getLevel());
        data.put("value", String.valueOf(record.getValue()));
        data.put("threshold", String.valueOf(record.getThreshold()));
        data.put("status", record.getStatus());
        data.put("triggeredAt", formatTime(record.getTriggeredAt()));
        data.put("confirmedBy", record.getConfirmedBy() == null ? "-" : record.getConfirmedBy());
        data.put("confirmedAt", record.getConfirmedAt() > 0 ? formatTime(record.getConfirmedAt()) : "-");
        return data;
    }

    @ModelAction(name = {"确认告警", "en:Confirm Alert"}, show = true,
            info = {"确认该告警已处理", "en:Confirm this alert has been handled"}, roles = "operator,admin")
    public void confirm(Request request) throws Exception {
        String id = request.getId();
        String operator = request.getPrincipal();
        if (operator == null || operator.isEmpty()) {
            operator = request.getParameter("operator");
        }
        if (operator == null || operator.isEmpty()) {
            operator = "unknown";
        }
        RedisApp.getAlertStore().confirmRecord(id, operator);
    }

    private String formatTime(long millis) {
        return millis > 0 ? Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).format(DATE_FORMAT) : "-";
    }
}
