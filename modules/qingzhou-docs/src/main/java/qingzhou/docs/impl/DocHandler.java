package qingzhou.docs.impl;

import java.util.HashMap;
import java.util.Map;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.http.server.HttpHandler;
import qingzhou.http.server.HttpRequest;
import qingzhou.http.server.HttpResponse;
import qingzhou.json.Json;

/**
 * 平台文档的 HTTP 出口：按 name 返回单篇文档，供管控台页面展示，前端不再各自保存一份。
 * 文档读不到（开发目录、精简部署）返回 404，不属于服务异常。
 */
@Component(property = {HttpHandler.HANDLE_PATH + "=/", HttpHandler.HANDLE_METHODS + "=GET"},
        service = HttpHandler.class)
public class DocHandler implements HttpHandler {
    @Reference
    private Json json;
    @Reference
    private DocsImpl docs;

    @Override
    public void handle(HttpRequest httpRequest, HttpResponse httpResponse) throws Exception {
        String path = httpRequest.getPath();
        if (!"/integration".equals(path)) {
            httpResponse.status(404);
            return;
        }

        String name = "集成接口.md";
        String content = docs.text(name); // 表里没有即文档不存在，非法文件名自然落到 404
        Map<String, Object> result = new HashMap<>();
        result.put("name", name);
        result.put("content", content);
        httpResponse.contentTypeJsonUtf8().send(json.toJson(result));
    }
}
