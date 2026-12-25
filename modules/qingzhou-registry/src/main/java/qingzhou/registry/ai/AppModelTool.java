package qingzhou.registry.ai;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.ai.ToolService;
import qingzhou.json.Json;
import qingzhou.registry.web.AppModel;
import qingzhou.registry.web.WebParameters;

import java.util.Map;

@Component(property = {
        ToolService.TOOL_LABEL + "=" + InvokeActionSkill.TOOL_LABEL,

        ToolService.TOOL_NAME + "=" + AppModelTool.NAME,
        ToolService.TOOL_DESCRIPTION + "=该接口返回特定应用的特定模型的详细信息，内容包括：模型的概要信息和模型内定义的数据字段列表和支持的动作列表。对于数据字段，可提供每个字段的数据类型、显示行为、取值校验等信息，每个动作包含代码、图标、顺序、动作名称、描述，以及该动作在列表头、列表行或批处理场景下的可用性标识。通过该接口可理解一个功能模型有哪些可用的数据字段、每个字段的填写和展示规则，以及该模型支持哪些动作，从而动态生成数据管理界面或执行相应的数据操作。" +
                "执行 page、show、monitor、add 等动作前，先用本接口确认模型支持该动作并了解字段规则；若只需判断模型是否具有某动作，改用 " + IfActionExistsTool.NAME + "，不必调用本接口。",

        ToolService.PARAMETER_NAME + ".1=" + WebParameters.INSTANCE_ID,
        ToolService.PARAMETER_DESCRIPTION + ".1=应用所在的轻舟实例的 ID，每个应用都有所属的轻舟实例，只有先确定实例，才能确定应用。",

        ToolService.PARAMETER_NAME + ".2=" + WebParameters.APP_CODE,
        ToolService.PARAMETER_DESCRIPTION + ".2=应用的唯一编码，该编码在同一个轻舟实例下不会重复。",

        ToolService.PARAMETER_NAME + ".3=" + WebParameters.MODEL_CODE,
        ToolService.PARAMETER_DESCRIPTION + ".3=模型的唯一编码，该编码在同一个应用内不会重复。"})
public class AppModelTool implements ToolService {
    static final String NAME = "AppModelTool";

    @Reference
    private Json json;
    @Reference
    private AppModel appModel;

    @Override
    public String invoke(Map<String, Object> toolArgs) throws Exception {
        return json.toJson(appModel.getFunction().apply(WebParameters.of(toolArgs)));
    }
}
