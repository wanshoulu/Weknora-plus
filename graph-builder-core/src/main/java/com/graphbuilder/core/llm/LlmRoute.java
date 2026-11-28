package com.graphbuilder.core.llm;

/**
 * LLM 路由（对应 {@code tools/llm-client.js} 的 getLLMRoute 返回值）。
 *
 * <p>{@code apiKey} 非空是「有没有模型」的判据：建图/抽取链路靠它决定是否降级，
 * 缺失会静默返回空结果。
 */
public record LlmRoute(String host, String path, String apiKey, String model, String provider) {

    public boolean available() {
        return apiKey != null && !apiKey.isEmpty();
    }
}
