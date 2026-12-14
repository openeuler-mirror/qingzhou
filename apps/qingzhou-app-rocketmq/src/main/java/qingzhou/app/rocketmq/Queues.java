package qingzhou.app.rocketmq;

import java.util.Comparator;
import java.util.List;
import java.util.Map;

import qingzhou.api.action.Page;
import qingzhou.api.action.Show;
import qingzhou.api.annotations.Model;
import qingzhou.api.annotations.ModelField;

/** 队列列表：每个主题的各队列最小/最大偏移与堆积量。 */
@Model(code = "queues", order = 5, icon = "Grid",
        name = {"队列列表", "en:Queues"}, info = {"主题队列的偏移与堆积", "en:Queue offsets and backlog of topics"})
public class Queues extends RocketMqListModel implements Page, Show {

    @ModelField(id = true, list = true, show = true, readonly = true,
            name = {"队列", "en:Queue"}, info = {"主题与队列编号，如 topic-0", "en:Topic and queue id, e.g. topic-0"})
    public String id;
    @ModelField(list = true, show = true, readonly = true, search = true,
            name = {"主题", "en:Topic"}, info = {"所属主题", "en:Topic name"})
    public String topic;
    @ModelField(list = true, show = true, readonly = true,
            name = {"Broker", "en:Broker"}, info = {"队列所在 Broker", "en:Broker hosting the queue"})
    public String broker;
    @ModelField(list = true, show = true, readonly = true,
            name = {"队列编号", "en:Queue ID"}, info = {"队列序号", "en:Queue index"})
    public String queueId;
    @ModelField(list = true, show = true, readonly = true, numeric = true,
            name = {"最小偏移", "en:Min Offset"}, info = {"队列最小可读偏移", "en:Minimum readable offset"})
    public String minOffset;
    @ModelField(list = true, show = true, readonly = true, numeric = true,
            name = {"最大偏移", "en:Max Offset"}, info = {"队列最大偏移", "en:Maximum offset"})
    public String maxOffset;
    @ModelField(list = true, show = true, readonly = true, numeric = true,
            name = {"消息数", "en:Messages"}, info = {"当前队列保留的消息数", "en:Messages currently retained"})
    public String messages;
    @ModelField(list = true, show = true, readonly = true,
            name = {"最后写入", "en:Last Update"}, info = {"队列最近写入时间", "en:Last write time of the queue"})
    public String lastUpdate;

    @Override
    protected List<Map<String, String>> loadData() {
        List<Map<String, String>> rows = admin().queues();
        rows.sort(Comparator.comparing((Map<String, String> row) -> row.get("topic"))
                .thenComparingInt(row -> Integer.parseInt(row.get("queueId"))));
        return rows;
    }

    @Override
    protected String idKey() {
        return "id";
    }

    @Override
    public Map<String, String> show(String id) throws Exception {
        return findById(id);
    }
}
