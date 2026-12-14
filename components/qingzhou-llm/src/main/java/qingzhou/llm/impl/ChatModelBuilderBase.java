package qingzhou.llm.impl;

import java.util.Collection;
import java.util.List;

import qingzhou.llm.*;

public abstract class ChatModelBuilderBase implements ChatModelFactory.ChatModelBuilder {
    // 字段对 llm 内部可见、对外不可见：实现类位于未导出包，客户端只能拿到 ChatModelBuilder 接口，
    // 因此客户端无法直写字段，sealed 对接口 setter 的拦截依然成立；内部读取方只读，不回写
    public final String baseUrl;
    public final String apiKey;
    public final String model;

    public String systemPrompt;
    public List<String> docs;
    public ChatMemory chatMemory;
    public Interceptor interceptor;
    public Collection<Tool> tools;
    public Collection<Skill> skills;

    // 调用参数的默认值统一由 ChatModelFactoryImpl 从配置注入，此处不设默认值，避免形成第二套真源
    public final LlmOptions llmOptions = new LlmOptions();

    private boolean sealed;

    protected ChatModelBuilderBase(String baseUrl, String apiKey, String model) {
        this.baseUrl = baseUrl;
        this.apiKey = apiKey;
        this.model = model;
    }

    protected void checkSealed() {
        if (sealed) throw new IllegalStateException(this.getClass().getSimpleName() + " has been sealed.");
    }

    @Override
    public ChatModelBuilderBase systemPrompt(String systemPrompt) {
        checkSealed();
        this.systemPrompt = systemPrompt;
        return this;
    }

    @Override
    public ChatModelBuilderBase docs(List<String> docs) {
        checkSealed();
        this.docs = docs;
        return this;
    }

    @Override
    public ChatModelFactory.ChatModelBuilder chatMemory(ChatMemory chatMemory) {
        checkSealed();
        this.chatMemory = chatMemory;
        return this;
    }

    @Override
    public ChatModelBuilderBase tools(Collection<Tool> tools) {
        checkSealed();
        this.tools = tools;
        return this;
    }

    @Override
    public ChatModelBuilderBase skills(Collection<Skill> skills) {
        checkSealed();
        this.skills = skills;
        return this;
    }

    @Override
    public ChatModelFactory.ChatModelBuilder maxToolResultChars(int maxToolResultChars) {
        checkSealed();
        if (maxToolResultChars < 0) throw new IllegalArgumentException("maxToolResultChars can not be negative");
        llmOptions.maxToolResultChars = maxToolResultChars;
        return this;
    }

    @Override
    public ChatModelFactory.ChatModelBuilder maxDocChars(int maxDocChars) {
        checkSealed();
        if (maxDocChars < 0) throw new IllegalArgumentException("maxDocChars can not be negative");
        llmOptions.maxDocChars = maxDocChars;
        return this;
    }

    @Override
    public ChatModelFactory.ChatModelBuilder maxRetries(int maxRetries) {
        checkSealed();
        if (maxRetries < 0) throw new IllegalArgumentException("maxRetries can not be negative");
        llmOptions.maxRetries = maxRetries;
        return this;
    }

    @Override
    public ChatModelFactory.ChatModelBuilder maxToolIterations(int maxToolIterations) {
        checkSealed();
        if (maxToolIterations < 0) throw new IllegalArgumentException("maxToolIterations can not be negative");
        llmOptions.maxToolIterations = maxToolIterations;
        return this;
    }

    @Override
    public ChatModelFactory.ChatModelBuilder maxTokens(int maxTokens) {
        checkSealed();
        if (maxTokens < 0) throw new IllegalArgumentException("maxTokens can not be negative");
        llmOptions.maxTokens = maxTokens;
        return this;
    }

    @Override
    public ChatModelFactory.ChatModelBuilder connectTimeout(int connectTimeout) {
        checkSealed();
        if (connectTimeout < 0) throw new IllegalArgumentException("connectTimeout can not be negative");
        llmOptions.connectTimeout = connectTimeout;
        return this;
    }

    @Override
    public ChatModelFactory.ChatModelBuilder readTimeout(int readTimeout) {
        checkSealed();
        if (readTimeout < 0) throw new IllegalArgumentException("readTimeout can not be negative");
        llmOptions.readTimeout = readTimeout;
        return this;
    }

    @Override
    public ChatModelFactory.ChatModelBuilder interceptor(Interceptor interceptor) {
        checkSealed();
        this.interceptor = interceptor;
        return this;
    }

    @Override
    public ChatModel build() {
        checkSealed();
        sealed = true;
        return buildInternal();
    }

    protected abstract ChatModel buildInternal();
}
