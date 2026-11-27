package qingzhou.dto;

import java.util.HashMap;
import java.util.Map;

import qingzhou.api.Response;

public class ResponseImpl implements Response {
    // 响应数据
    private boolean success = true;
    private Object data;
    private String msg;
    private MessageLevel messageLevel;
    private int status;
    private String contentType;
    private final Map<String, String> headers = new HashMap<>();

    // 内部数据
    private boolean actionInvoked;

    @Override
    public Response success(boolean success) {
        this.success = success;
        return this;
    }

    @Override
    public Response data(Object data) {
        this.data = data;
        return this;
    }

    @Override
    public Response message(String message) {
        this.msg = message;
        return this;
    }

    @Override
    public Response messageLevel(MessageLevel messageLevel) {
        this.messageLevel = messageLevel;
        return this;
    }

    @Override
    public Response status(int status) {
        this.status = status;
        return this;
    }

    @Override
    public Response contentType(String contentType) {
        this.contentType = contentType;
        return this;
    }

    @Override
    public Response header(String name, String value) {
        this.headers.put(name, value);
        return this;
    }

    @Override
    public Response error(String error) {
        // 状态码默认联动：未显式设置时按 400 下发，否则业务失败会以"HTTP 200 + success:false"返回，
        // 网关/监控/REST 客户端均无法感知失败；调用方可先 status() 覆盖
        if (getStatus() <= 0) status(400);
        this.message(error);
        this.messageLevel(MessageLevel.error);
        this.success(false);
        return this;
    }

    public boolean isSuccess() {
        return success;
    }

    public Object getData() {
        return data;
    }

    public String getMsg() {
        return msg;
    }

    public MessageLevel getMsgLevel() {
        return messageLevel;
    }

    public int getStatus() {
        return status;
    }

    public String getContentType() {
        return contentType;
    }

    public Map<String, String> getHeaders() {
        return headers;
    }

    public boolean isActionInvoked() {
        return actionInvoked;
    }

    public void setActionInvoked(boolean actionInvoked) {
        this.actionInvoked = actionInvoked;
    }

    // 以下 setter 是跨实例报文的反序列化入口：字段为 private，Jackson 默认可见性只认 public 字段与 setter，
    // 缺失时远端响应会被解析成空对象（data/msg/status 全部丢失）。属性名须与 getter 对齐（getMsgLevel -> msgLevel）
    public void setSuccess(boolean success) {
        this.success = success;
    }

    public void setData(Object data) {
        this.data = data;
    }

    public void setMsg(String msg) {
        this.msg = msg;
    }

    public void setMsgLevel(MessageLevel messageLevel) {
        this.messageLevel = messageLevel;
    }

    public void setStatus(int status) {
        this.status = status;
    }

    public void setContentType(String contentType) {
        this.contentType = contentType;
    }
}
