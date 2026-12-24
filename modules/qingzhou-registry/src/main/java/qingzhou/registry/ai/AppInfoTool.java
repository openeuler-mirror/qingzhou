package qingzhou.registry.ai;

import java.util.Map;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.ai.ToolService;
import qingzhou.json.Json;
import qingzhou.registry.web.AppInfo;
import qingzhou.registry.web.WebParameters;

@Component(property = {
        ToolService.TOOL_LABEL + "=" + InvokeActionSkill.TOOL_LABEL,

        ToolService.TOOL_NAME + "=" + AppInfoTool.NAME,
        ToolService.TOOL_DESCRIPTION + "=该接口返回特定应用的详细信息，内容包括：应用的基本信息（代码标识、名称、描述、所属实例、运行状态等）；" +
                "应用内包含的业务模型列表（模型的代码标识、名称、所属功能菜单，以及每个模型支持的动作编码列表）。" +
                "在确定实例和应用后，用本接口选取 modelCode、判断模型是否支持 monitor 等动作，再调用对应的动作工具。" +
                "只需模型清单时传 brief=true，省略菜单与国际化表，减少返回内容。",

        ToolService.PARAMETER_NAME + ".1=" + WebParameters.INSTANCE_ID,
        ToolService.PARAMETER_DESCRIPTION + ".1=应用所在的轻舟实例的 ID，每个应用都有所属的轻舟实例，只有先确定实例，才能确定应用。",

        ToolService.PARAMETER_NAME + ".2=" + WebParameters.APP_CODE,
        ToolService.PARAMETER_DESCRIPTION + ".2=应用的唯一编码，该编码在同一个轻舟实例下不会重复。",

        ToolService.PARAMETER_NAME + ".3=" + AppInfo.BRIEF,
        ToolService.PARAMETER_DESCRIPTION + ".3=true 时只返回基本信息与模型清单，省略菜单与国际化表；选模型、查动作时传 true。",
        ToolService.PARAMETER_REQUIRED + ".3=false"})
public class AppInfoTool implements ToolService {
    static final String NAME = "AppInfoTool";
    @Reference
    private Json json;
    @Reference
    private AppInfo appInfo;

    @Override
    public String invoke(Map<String, Object> toolArgs) throws Exception {
        return json.toJson(appInfo.getFunction().apply(WebParameters.of(toolArgs)));
    }
}
