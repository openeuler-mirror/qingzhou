package qingzhou.app.springboot;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import qingzhou.api.annotations.Model;
import qingzhou.api.annotations.ModelField;

/** JVM 启动参数与 VM 标志：核对目标进程是否带上预期的 -X / -XX / -D 参数。 */
@Model(code = "vmOptions", menu = "diagnose", order = 4, icon = "Setting",
        name = {"VM 参数", "en:VM Options"},
        info = {"目标进程的启动参数与 HotSpot VM 标志（敏感参数已脱敏）", "en:JVM input arguments and HotSpot flags, secrets masked"})
public class VmOptions extends SpringBootListModel {

    @ModelField(name = {"来源", "en:Source"}, info = {"启动参数或 VM 标志", "en:Input argument or VM flag"}, list = true, search = true)
    public String source;
    @ModelField(name = {"参数", "en:Option"}, info = {"参数内容，敏感项已脱敏", "en:Option value, secrets masked"}, list = true, search = true)
    public String option;

    @Override
    protected List<Map<String, String>> loadData() throws Exception {
        return read((server, properties, pid) -> rows(server));
    }

    @Override
    protected String idKey() {
        return "option";
    }

    private static List<Map<String, String>> rows(javax.management.MBeanServerConnection server) throws Exception {
        List<Map<String, String>> rows = new ArrayList<>();
        Object inputArguments = Diagnostics.raw(server, Diagnostics.RUNTIME, "InputArguments");
        if (inputArguments instanceof Object[]) {
            for (Object argument : (Object[]) inputArguments) {
                if (argument != null) rows.add(row("启动参数", Masking.argument(String.valueOf(argument))));
            }
        }
        for (String line : Diagnostics.lines(Diagnostics.diagnostic(server, "vmFlags"))) {
            for (String flag : line.split("\\s+")) {
                if (!flag.isEmpty()) rows.add(row("VM 标志", flag));
            }
        }
        return rows;
    }

    private static Map<String, String> row(String source, String option) {
        Map<String, String> row = new LinkedHashMap<>();
        row.put("source", source);
        row.put("option", option);
        return row;
    }
}
