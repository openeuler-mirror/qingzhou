package qingzhou.app.kafka;

import java.util.List;
import java.util.Map;

import qingzhou.api.action.Page;
import qingzhou.api.action.Show;
import qingzhou.api.annotations.Model;
import qingzhou.api.annotations.ModelField;

@Model(code = "partitions", order = 4, icon = "Grid",
        name = {"分区列表", "en:Partitions"}, info = {"本 Broker 承载的分区日志与偏移", "en:Partition logs and offsets hosted by this broker"})
public class Partitions extends KafkaListModel implements Page, Show {

    @ModelField(id = true, list = false, show = true, readonly = true,
            name = {"分区 ID", "en:Partition ID"}, info = {"主题与分区号组合，如 demo-0", "en:Topic and partition, e.g. demo-0"})
    public String id;
    @ModelField(list = true, show = true, readonly = true, search = true,
            name = {"主题", "en:Topic"}, info = {"分区所属主题", "en:Owning topic"})
    public String topic;
    @ModelField(list = true, show = true, readonly = true, numeric = true,
            name = {"分区号", "en:Partition"}, info = {"分区编号", "en:Partition number"})
    public String partition;
    @ModelField(list = true, show = true, readonly = true, numeric = true,
            name = {"起始偏移", "en:Log Start Offset"}, info = {"日志起始偏移（最早可读位置）", "en:Earliest readable offset"})
    public String startOffset;
    @ModelField(list = true, show = true, readonly = true, numeric = true,
            name = {"结束偏移", "en:Log End Offset"}, info = {"日志结束偏移（下一条写入位置）", "en:Next offset to be written"})
    public String endOffset;
    @ModelField(list = true, show = true, readonly = true, numeric = true,
            name = {"磁盘占用(MB)", "en:Size (MB)"}, info = {"该分区日志文件总大小", "en:Log size of the partition"})
    public String sizeMb;
    @ModelField(list = true, show = true, readonly = true, numeric = true,
            name = {"日志段数", "en:Segments"}, info = {"该分区当前日志段数量", "en:Number of log segments"})
    public String segments;

    @Override
    protected List<Map<String, String>> loadData() throws Exception {
        return read(KafkaJmx::partitions);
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
