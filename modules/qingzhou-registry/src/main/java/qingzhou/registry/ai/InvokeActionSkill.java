package qingzhou.registry.ai;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import org.osgi.service.component.annotations.*;
import qingzhou.ai.*;
import qingzhou.registry.web.Instance;
import qingzhou.registry.web.WebParameters;

@Component(property = {
        SkillService.SKILL_NAME + "=" + InvokeActionSkill.NAME,
        // 描述只供技能匹配器路由（每次提问都会连同全部技能描述送入一次匹配调用，且按长度挤占对话历史预算），
        // 详细操作手册放 instruction()，激活后才注入
        SkillService.SKILL_DESCRIPTION + "=查询与操作轻舟平台的实例、应用、模型和业务数据：实例列表与 IP、某实例/IP 上的应用数量、" +
                "某应用的跨实例部署分布、应用与模型详情、业务数据列表/详情/新建、实时监控（资源用量、系统健康、告警阈值）。"})
public class InvokeActionSkill implements SkillService {
    static final String NAME = "执行操作";
    public static final String TOOL_LABEL = Constants.TOOL_LABEL_INVOKE_ACTION;
    // 概览快照逐实例明细的实例数上限：超过只给总数并指引工具，防提示词随实例数膨胀
    private static final int SNAPSHOT_INSTANCE_LIMIT = 20;

    private final Map<ToolService, Map<String, Object>> aiTools = new ConcurrentHashMap<>();

    // 概览快照数据源：与 InstanceListTool 同源，复用其 brief 输出（纯内存、无远程调用）
    @Reference
    private Instance instance;

    @Reference(policy = ReferencePolicy.DYNAMIC, cardinality = ReferenceCardinality.MULTIPLE,
            target = "(" + ToolService.TOOL_LABEL + "=" + TOOL_LABEL + ")", // 按服务属性过滤
            unbind = "unbindAiTool")
    public void bindAiTool(ToolService tool, Map<String, Object> properties) {
        aiTools.put(tool, properties);
    }

    // OSGI 框架根据名称规则自动识别调用此方法或在子类的 @Reference 中指定
    public void unbindAiTool(ToolService tool) {
        aiTools.remove(tool);
    }

    @Override
    public Map<ToolService, Map<String, Object>> tools() {
        return Collections.unmodifiableMap(aiTools); // 只读视图：外部不得修改内部注册表
    }

    // 技能激活后注入系统提示词的操作手册：层级与铁律、问题到工具的路由、统计口径。
    // 分页规则等单工具细节写在各工具描述里，此处不重复
    @Override
    public String instruction() {
        return "【平台层级】实例（一台服务器，有唯一 instanceId 和 IP，本机实例 ID 固定为 -）→ 应用（归属于某个实例，"
                + "appCode 仅在实例内唯一，同一应用可部署在多个实例上）→ 模型 → 业务数据。\n"
                + "【铁律】执行任何操作必须先限定实例，再确定应用和模型：用户给出 IP 时，先用 " + InstanceListTool.NAME
                + " 把 IP（host）换算成 instanceId（传 brief=true）；给出应用名称时，先用 " + AppListTool.NAME
                + " 查出 appCode 及其所属实例（传 brief=true）；存在多个候选实例或应用时，先向用户确认，不得擅自挑选。\n"
                + "【问题→工具】\n"
                + "- 实例总数、各实例 IP 与在线状态：" + InstanceListTool.NAME + "（传 brief=true 省略系统信息）\n"
                + "- 某 IP/实例上部署了几个应用、哪些在运行：" + InstanceAppsTool.NAME + "（可直接传 IP）\n"
                + "- 某应用部署/运行在几个实例、都在哪些 IP：" + AppDeploymentsTool.NAME + "（可传编码或名称）\n"
                + "- 应用详情与模型清单：" + AppInfoTool.NAME + "（只要模型清单时传 brief=true）；模型字段与动作规则：" + AppModelTool.NAME
                + "；只判断模型是否有某动作：" + IfActionExistsTool.NAME + "\n"
                + "- 业务数据列表：" + ActionsToolRegistry.TOOL_NAME_PREFIX + qingzhou.registry.Constants.ACTION_CODE_PAGE
                + "；详情：" + ActionsToolRegistry.TOOL_NAME_PREFIX + qingzhou.registry.Constants.ACTION_CODE_SHOW
                + "；实时状态/监控：" + ActionsToolRegistry.TOOL_NAME_PREFIX + qingzhou.registry.Constants.ACTION_CODE_MONITOR
                + "；新建：" + ActionsToolRegistry.TOOL_NAME_PREFIX + qingzhou.registry.Constants.ACTION_CODE_ADD + "\n"
                + "【口径】部署（登记）数不等于运行数；state：running 运行中 / notRunning 未运行 / notFound 未探测到程序；"
                + "实例离线时其上应用一律按未运行计。数量统计以工具返回的服务端计数为准，不要自行对列表计数。\n"
                + "【监控】查看多个实例或多个应用的监控状态时，按实例逐个调用 monitor 后汇总，并注明各结果所属的实例（IP）。\n"
                // 示例演示路由表传达不了的多步解析顺序、多候选确认与追问延续，不重复路由表本身
                + "【示例】\n"
                + "- “192.168.1.10 上部署了几个应用？”→ " + InstanceAppsTool.NAME + "(ip=\"192.168.1.10\")，直接采用返回的应用计数，无需先查实例列表。\n"
                + "- “订单应用运行在几个实例？”→ " + AppDeploymentsTool.NAME + "(app=\"订单\")，按返回的部署数/运行数作答；名称命中多个候选时先列候选请用户确认，不擅自挑选。\n"
                + "- “第 2 页”（紧接上轮数据列表的追问）→ 沿用上一轮已限定的实例与应用，调业务数据列表动作工具并传 page=2，不要重新解析实例或改用别的技能。\n"
                + "- “新建一条业务数据”→ 先按铁律限定实例与应用（缺失则先问用户），再调新建动作工具。\n"
                // 底线管“无数据时不造数”，与【口径】的“怎么计数”互补；概览豁免给快照，其余事实仍须来自工具
                + "【底线】实例数/IP/在线/各实例应用数等概览可据【平台概览】快照作答；其余事实（应用清单明细、运行状态、监控数值等）必须来自工具返回；"
                + "工具未调用、调用失败或返回为空时，如实说明“未获取到/调用失败”，禁止编造或凭常识补全；分页结论仅基于已返回页，不臆测其他页。"
                + platformSnapshot();
    }

    // 平台概览快照：复用 Instance 的 brief 输出（纯内存、无远程），让实例级概览问题首答即得、省一轮工具往返。
    // instruction 每请求求值故当轮新鲜；取数失败返回空串退回纯工具路径，不阻断技能
    private String platformSnapshot() {
        try {
            Object data = instance.getFunction().apply(
                    WebParameters.of(Collections.singletonMap(Instance.BRIEF, "true")));
            if (!(data instanceof List)) return "";
            List<?> instances = (List<?>) data;
            int total = instances.size();
            int online = 0;
            long appTotal = 0;
            StringBuilder lines = new StringBuilder();
            for (Object item : instances) {
                if (!(item instanceof Map)) continue;
                Map<?, ?> ins = (Map<?, ?>) item;
                if ("true".equals(ins.get(Instance.ONLINE))) online++;
                long appCount = parseLong(ins.get(Instance.APP_COUNT));
                appTotal += appCount;
                if (total <= SNAPSHOT_INSTANCE_LIMIT) {
                    lines.append("- instanceId=").append(ins.get(WebParameters.INSTANCE_ID))
                            .append(" | host=").append(ins.get(Instance.HOST))
                            .append(" | online=").append(ins.get(Instance.ONLINE))
                            .append(" | appCount=").append(appCount).append('\n');
                }
            }
            StringBuilder sb = new StringBuilder("\n【平台概览】（激活时快照，当轮新鲜。实例数/IP/在线/各实例应用数可据此直答，无需调工具；")
                    .append("逐应用跨实例分布、运行状态细节、实时监控、写操作仍须调工具，精确/实时以工具返回为准）\n")
                    .append("实例总数 ").append(total).append("（在线 ").append(online).append("），登记应用总数 ").append(appTotal).append("。\n");
            if (total <= SNAPSHOT_INSTANCE_LIMIT) {
                sb.append(lines);
            } else {
                sb.append("实例较多，逐实例明细请用 ").append(InstanceListTool.NAME).append("(brief=true)。\n");
            }
            return sb.toString();
        } catch (Exception e) {
            return ""; // 取数失败退回纯工具路径，不阻断技能
        }
    }

    private static long parseLong(Object value) {
        if (value == null) return 0;
        try {
            return Long.parseLong(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
