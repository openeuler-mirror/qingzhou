package qingzhou.ai.agent.impl;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.ai.agent.AgentService;
import qingzhou.ai.agent.AgentTask;
import qingzhou.http.server.HttpHandler;
import qingzhou.http.server.HttpRequest;
import qingzhou.http.server.HttpResponse;
import qingzhou.json.Json;
import qingzhou.logger.Logger;

/**
 * 任务端点：POST 提交、GET 查询、DELETE 取消，同一路径按方法分派（允许的方法已由框架按 HANDLE_METHODS 过滤）。
 * 提交后立即返回 202，长耗时执行在业务线程完成，与 HTTP 连接生命周期解耦。
 */
@Component(property = {
        HttpHandler.HANDLE_PATH + "=/ai/agent/tasks",
        HttpHandler.HANDLE_PATH_ABSOLUTE + "=true",
        HttpHandler.HANDLE_METHODS + "=GET,POST,DELETE"})
public class AgentEndpoint implements HttpHandler {
    private static final int MAX_GOAL_CHARS = 10_000;
    private static final String PARAM_ID = "id";

    @Reference
    private AgentService agentService;
    @Reference
    private Json json;
    @Reference
    private Logger logger;

    @Override
    public void handle(HttpRequest httpRequest, HttpResponse httpResponse) throws Exception {
        String method = httpRequest.getMethod();
        if ("POST".equals(method)) {
            String goal = parseGoal(httpRequest);
            if (goal == null) {
                write(httpResponse, 400, error("goal is required and must be within " + MAX_GOAL_CHARS + " chars"));
                return;
            }
            // 身份须在此定格：任务在 worker 线程执行，工具授权只能依赖提交时捕获的主体与角色
            write(httpResponse, 202, Collections.singletonMap("id",
                    agentService.submit(goal, httpRequest.getPrincipal(), httpRequest.getRoles())));
            return;
        }

        // 他人任务在服务层即按不存在返回，端点据此统一回 404，不区分“无权限”与“无此任务”
        String principal = httpRequest.getPrincipal();
        AgentTask task = agentService.get(httpRequest.getParameter(PARAM_ID), principal);
        if (task == null) {
            write(httpResponse, 404, error("task not found"));
            return;
        }

        if ("DELETE".equals(method) && !agentService.cancel(task.getId(), principal)) {
            write(httpResponse, 409, error("task is already " + task.getStatus().name().toLowerCase()));
            return;
        }

        // GET 返回任务状态
        write(httpResponse, 200, task);
    }

    // 非法输入一律 400：目标是唯一入参，超时与并发由服务端配置决定
    private String parseGoal(HttpRequest httpRequest) {
        byte[] body = httpRequest.getBody();
        if (body == null || body.length == 0) return null;
        String text = new String(body, StandardCharsets.UTF_8);
        try {
            Map<String, Object> params = json.fromJson(text, HashMap.class);
            Object goal = params.get("goal");
            if (!(goal instanceof String)) return null;
            String goalText = ((String) goal).trim();
            return goalText.isEmpty() || goalText.length() > MAX_GOAL_CHARS ? null : goalText;
        } catch (Exception e) {
            // 仅记录长度与异常，不输出原文：目标文本可能含业务数据
            logger.error("failed to convert agent request to JSON, body length=" + text.length(), e);
            return null;
        }
    }

    private void write(HttpResponse httpResponse, int status, Object body) throws Exception {
        httpResponse.status(status).contentTypeJsonUtf8().send(json.toJson(body));
    }

    private static Map<String, Object> error(String message) {
        return Collections.singletonMap("error", message);
    }
}
