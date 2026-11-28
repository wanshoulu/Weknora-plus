package com.graphbuilder.server.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.llm.LlmClient;
import com.graphbuilder.core.llm.LlmRoute;
import com.graphbuilder.server.config.GraphBuilderProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * OpenAI 兼容网关的 LLM 客户端，移植自 {@code tools/llm-client.js} 的 {@code callLLMJson}。
 *
 * <p>与 Node 侧保持一致的关键参数：{@code temperature=0.2}（结构化 JSON 输出要低温）、
 * {@code max_tokens} 默认 8192、超时默认 5 分钟（大批量 JSON 生成可达 2-4 分钟）。
 * 自定义网关（provider=custom）下额外携带 {@code reasoning_effort}，
 * 避免强制思考型模型把正文额度吃光导致 JSON 被截断。
 *
 * <p>离线 / 私有化部署的私有模型接口<b>不</b>改本类：另注册一个
 * {@link com.graphbuilder.core.llm.LlmClient} Bean，装配层 {@code @ConditionalOnMissingBean}
 * 会让本类整体退避（接缝清单见 {@code GraphBuilderServerConfiguration} 的类注释）。
 */
public class OpenAiCompatibleLlmClient implements LlmClient {

    private static final Logger LOG = LoggerFactory.getLogger(OpenAiCompatibleLlmClient.class);

    private final GraphBuilderProperties.Llm config;
    private final HttpClient httpClient;

    public OpenAiCompatibleLlmClient(GraphBuilderProperties.Llm config) {
        this.config = config;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(30))
                .build();
    }

    @Override
    public boolean available() {
        return route() != null;
    }

    @Override
    public LlmRoute route() {
        String apiKey = config.getApiKey();
        if (apiKey == null || apiKey.trim().isEmpty()) {
            return null;
        }
        String base = config.getBaseUrl() == null ? "" : config.getBaseUrl().trim();
        URI uri = URI.create(base + config.getPath());
        return new LlmRoute(uri.getHost(), uri.getRawPath(), apiKey.trim(),
                config.getModel(), config.getProvider());
    }

    @Override
    public String chat(String prompt, String system, Options options) {
        LlmRoute route = route();
        if (route == null) {
            throw new GraphBuilderException("LLM_UNAVAILABLE", "未配置 LLM API Key", 503);
        }
        Options opts = options == null ? Options.defaults() : options;
        String systemPrompt = system == null || system.trim().isEmpty() ? DEFAULT_SYSTEM_PROMPT : system;

        ArrayNode messages = Json.arr();
        messages.add(message("system", systemPrompt));
        messages.add(message("user", prompt));

        ObjectNode payload = Json.obj();
        payload.put("model", route.model());
        payload.set("messages", messages);
        payload.put("temperature", opts.temperatureOr(DEFAULT_TEMPERATURE));
        payload.put("max_tokens", opts.maxTokensOr(config.getMaxTokens()));
        if ("custom".equals(route.provider())) {
            String effort = config.getReasoningEffort();
            if (effort != null && !"off".equalsIgnoreCase(effort)) {
                payload.put("reasoning_effort", effort.isEmpty() ? "low" : effort);
            }
        }

        long timeout = opts.timeoutOr(config.getTimeoutMillis());
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(config.getBaseUrl() + config.getPath()))
                .timeout(Duration.ofMillis(timeout))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + route.apiKey())
                .POST(HttpRequest.BodyPublishers.ofString(Json.write(payload), StandardCharsets.UTF_8))
                .build();
        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                String snippet = response.body() == null ? ""
                        : response.body().substring(0, Math.min(200, response.body().length()));
                throw new GraphBuilderException("LLM_HTTP_ERROR",
                        "LLM 返回 " + response.statusCode() + ": " + snippet, 502);
            }
            JsonNode json = Json.read(response.body());
            return JsonValues.asText(json.path("choices").path(0).path("message").get("content"));
        } catch (IOException error) {
            LOG.warn("[llm] 调用失败：{}", error.getMessage());
            throw new GraphBuilderException("LLM_IO_ERROR", "LLM 调用失败：" + error.getMessage(), 502);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new GraphBuilderException("LLM_TIMEOUT", "LLM 超时", 504);
        }
    }

    private static ObjectNode message(String role, String content) {
        ObjectNode message = Json.obj();
        message.put("role", role);
        message.put("content", content);
        return message;
    }
}
