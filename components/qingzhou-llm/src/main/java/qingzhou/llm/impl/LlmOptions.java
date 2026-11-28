package qingzhou.llm.impl;

import qingzhou.llm.ChatModelFactory;

/**
 * 一次补全调用的可调项清单。
 * 新建与派生 builder 共用本清单：新增参数只改此处，避免多处逐项抄写造成漏项。
 */
public final class LlmOptions {
    public int maxTokens; // 0 表示不限制
    public int maxToolIterations;
    public int maxRetries;
    public int maxToolResultChars;
    public int maxDocChars;
    public int connectTimeout;
    public int readTimeout;

    public void applyTo(ChatModelFactory.ChatModelBuilder builder) {
        builder.maxTokens(maxTokens)
                .maxToolIterations(maxToolIterations)
                .maxRetries(maxRetries)
                .maxToolResultChars(maxToolResultChars)
                .maxDocChars(maxDocChars)
                .connectTimeout(connectTimeout)
                .readTimeout(readTimeout);
    }
}
