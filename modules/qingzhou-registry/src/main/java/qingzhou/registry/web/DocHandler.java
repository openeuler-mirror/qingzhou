package qingzhou.registry.web;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;

import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.ConfigurationPolicy;
import org.osgi.service.component.annotations.Reference;
import qingzhou.http.server.HttpHandler;
import qingzhou.http.server.HttpRequest;
import qingzhou.http.server.HttpResponse;
import qingzhou.json.Json;
import qingzhou.logger.Logger;

/**
 * 平台文档读取入口：返回安装包 {@code lib/version<版本>/docs} 下的 Markdown 文档，供管控台页面展示，
 * 前端不再各自保存一份。文档读取不到（开发目录、精简部署）时返回 404，不属于服务异常。
 */
@Component(configurationPid = "qingzhou-registry", configurationPolicy = ConfigurationPolicy.REQUIRE,
        property = {HttpHandler.HANDLE_PATH + "=/doc", HttpHandler.HANDLE_METHODS + "=GET"},
        service = HttpHandler.class)
public class DocHandler implements HttpHandler {
    // 「集成接口」页签展示的文档；name 参数缺省时读取它
    public static final String INTEGRATION_DOC = "集成接口.md";

    @Reference
    private Json json;
    @Reference
    private Logger logger;

    private Path docsDir;

    @Activate
    public void init(Map<String, String> config) {
        // 与平台知识技能同一口径：实例目录向上两级即安装目录。目录在激活时定位一次，文件是否存在在请求时判断
        try {
            docsDir = Paths.get(config.get("qingzhou.instance")).resolve("..").resolve("..")
                    .resolve("lib").resolve("version" + config.get("qingzhou.version")).resolve("docs").normalize();
        } catch (Exception e) {
            logger.warn("docs directory is not located, platform docs will not be served", e);
        }
    }

    @Override
    public void handle(HttpRequest httpRequest, HttpResponse httpResponse) throws Exception {
        String name = httpRequest.getParameter("name");
        String content = read(name == null || name.isEmpty() ? INTEGRATION_DOC : name);
        if (content == null) {
            httpResponse.status(404).finish();
            return;
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("name", name);
        result.put("content", content);
        httpResponse.contentTypeJsonUtf8().send(json.toJson(result));
    }

    // 读取 docs 目录下的单个文件；返回 null 表示文档不可用。只接受文件名，不接受路径
    String read(String name) {
        if (docsDir == null || name.isEmpty() || name.contains("/") || name.contains("\\") || name.contains("..")) {
            return null;
        }

        Path file = docsDir.resolve(name);
        try {
            if (!Files.isRegularFile(file)) return null;
            return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        } catch (Exception e) {
            logger.warn("failed to read platform doc: " + name, e);
            return null;
        }
    }
}
