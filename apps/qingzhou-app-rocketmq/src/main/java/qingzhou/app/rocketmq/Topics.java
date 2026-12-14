package qingzhou.app.rocketmq;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import qingzhou.api.action.Page;
import qingzhou.api.action.Show;
import qingzhou.api.annotations.Model;
import qingzhou.api.annotations.ModelField;

/** 主题列表：生产/消费 TPS、24 小时消息量、堆积量与消费组。 */
@Model(code = "topics", order = 4, icon = "Collection",
        name = {"主题管理", "en:Topics"}, info = {"RocketMQ 业务主题及其流量与堆积", "en:RocketMQ business topics with traffic and backlog"})
public class Topics extends RocketMqListModel implements Page, Show {

    @ModelField(id = true, list = true, show = true, readonly = true, search = true,
            name = {"主题名称", "en:Topic Name"}, info = {"主题名称", "en:Topic name"})
    public String name;
    @ModelField(list = true, show = true, readonly = true, numeric = true,
            name = {"生产 TPS", "en:In TPS"}, info = {"当前消息写入速率", "en:Current message produce rate"})
    public String inTps;
    @ModelField(list = true, show = true, readonly = true, numeric = true,
            name = {"消费 TPS", "en:Out TPS"}, info = {"当前消息消费速率", "en:Current message consume rate"})
    public String outTps;
    @ModelField(list = true, show = true, readonly = true, numeric = true,
            name = {"24小时写入", "en:In 24h"}, info = {"最近 24 小时写入的消息数", "en:Messages written in the last 24 hours"})
    public String in24h;
    @ModelField(list = true, show = true, readonly = true, numeric = true,
            name = {"24小时消费", "en:Out 24h"}, info = {"最近 24 小时消费的消息数", "en:Messages consumed in the last 24 hours"})
    public String out24h;
    @ModelField(list = true, show = true, readonly = true, numeric = true,
            name = {"堆积量", "en:Backlog"}, info = {"尚未被消费的消息数", "en:Unconsumed messages"})
    public String accumulation;
    @ModelField(list = true, show = true, readonly = true,
            name = {"消费组", "en:Consumer Groups"}, info = {"订阅该主题的消费组", "en:Consumer groups subscribing to this topic"})
    public String group;

    @Override
    protected List<Map<String, String>> loadData() {
        RocketMqAdmin admin = admin();
        Map<String, Map<String, String>> stats = admin.topicStats();
        List<Map<String, String>> rows = new ArrayList<>();
        for (String topic : admin.topics()) {
            Map<String, String> row = stats.get(topic);
            if (row == null) {
                row = new LinkedHashMap<>();
                row.put("name", topic);
                row.put("inTps", "0.00");
                row.put("outTps", "0.00");
                row.put("in24h", "0");
                row.put("out24h", "0");
                row.put("accumulation", "0");
                row.put("group", "");
            }
            rows.add(row);
        }
        return rows;
    }

    @Override
    protected String idKey() {
        return "name";
    }

    @Override
    public Map<String, String> show(String id) throws Exception {
        return findById(id);
    }
}
