package qingzhou.dto;

import java.util.*;

import qingzhou.api.Request;
import qingzhou.dto.meta.Model;
import qingzhou.dto.meta.ModelAction;

public class RequestImpl implements Request {
    private transient ResponseImpl response = new ResponseImpl();
    private transient Model currentModel;
    private transient ModelAction currentModelAction;

    private String principal;
    private String[] roles;
    private String instance;
    private String app;
    private String model;
    private String action;
    private String id;
    private final Map<String, String> parameters = new HashMap<>();
    private final Map<String, String> parametersView = Collections.unmodifiableMap(parameters);
    private final Set<String> uploadFileFields = new HashSet<>();

    @Override
    public ResponseImpl getResponse() {
        return response;
    }

    public String getInstance() {
        return instance;
    }

    public String getApp() {
        return app;
    }

    @Override
    public String getModel() {
        return model;
    }

    @Override
    public String getAction() {
        return action;
    }

    @Override
    public String getId() {
        return id;
    }

    @Override
    public String getParameter(String name) {
        return parameters.get(name);
    }

    @Override
    public Map<String, String> getParameters() {
        return parametersView;
    }

    @Override
    public String getPrincipal() {
        return principal;
    }

    @Override
    public String[] getRoles() {
        return roles;
    }

    // Jackson 反序列化入口：RequestImpl 是跨实例报文载体，无 setter 时 Jackson 回写不可变视图会失败
    public void setParameters(Map<String, String> parameters) {
        this.parameters.clear();
        this.parameters.putAll(parameters);
    }

    // 平台输入边界写入通道；应用侧只持有 Request 接口，无此方法
    public void setParameter(String name, String value) {
        parameters.put(name, value);
    }

    public Set<String> getUploadFileFields() {
        return uploadFileFields;
    }

    public void setResponse(ResponseImpl response) {
        this.response = response;
    }

    public void setInstance(String instance) {
        this.instance = instance;
    }

    public void setApp(String app) {
        this.app = app;
    }

    public void setModel(String model) {
        this.model = model;
    }

    public void setAction(String action) {
        this.action = action;
    }

    public void setId(String id) {
        this.id = id;
    }

    public Model getCurrentModel() {
        return currentModel;
    }

    public void setCurrentModel(Model currentModel) {
        this.currentModel = currentModel;
    }

    public ModelAction getCurrentModelAction() {
        return currentModelAction;
    }

    public void setCurrentModelAction(ModelAction currentModelAction) {
        this.currentModelAction = currentModelAction;
    }

    public void setPrincipal(String principal) {
        this.principal = principal;
    }

    public void setRoles(String[] roles) {
        this.roles = roles;
    }
}
