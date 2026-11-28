package com.graphbuilder.core.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.http.HttpTransport;
import com.graphbuilder.core.http.HttpTransportException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.logging.AppLog;
import com.graphbuilder.core.logging.AppLogger;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * env 驱动的 LLM 客户端：公网内置路由表 + 自定义 OpenAI 兼容网关，一个入口。
 * 逐字移植 {@code tools/llm-client.js} 的 {@code callLLMJson}。
 *
 * <p><b>为什么与 {@code server} 侧的 {@code OpenAiCompatibleLlmClient} 并存</b>：那一个是
 * properties 驱动的近似实现（宿主可用 {@code graph-builder.llm.*} 直接钉死路由），
 * 本类是 env 驱动、带完整四级优先级链与逐字错误文案的实现，作为默认 Bean。
 * 两者的对外契约（{@link LlmClient}）一致，装配层按配置二选一。
 *
 * <p><b>离线 / 私有接口怎么接</b>：本类只负责「按 env 路由表挑一条 OpenAI 兼容路由并逐字复刻
 * Node 的报文与错误文案」。对接方<b>不要</b>改本类，而是在容器里注册自己的
 * {@link LlmClient} Bean——装配层 {@code @ConditionalOnMissingBean} 让位，本类整体退避。
 *
 * <p>三处刻意保留的 Node 口径：
 * <ul>
 *   <li>{@code temperature} 恒为 {@value LlmClient#DEFAULT_TEMPERATURE}，<b>不读</b>
 *       {@link LlmClient.Options#temperature()}——Node 侧就是硬编码，
 *       结构化 JSON 输出要低温，放开会让同一段 prompt 的产物漂移；</li>
 *   <li>公网通道恒用 {@code https} + {@code 443}，自定义网关也不例外
 *       （Node 硬编码 {@code https.request({port:443})}）；</li>
 *   <li>{@code max_tokens} 走 JS 真值判定：{@code 0} 视为未设，回落 8192。</li>
 * </ul>
 */
public final class RoutedLlmClient implements LlmClient {

    /** Node 侧硬编码的 {@code port: 443}。 */
    static final int PUBLIC_PORT = 443;

    private static final AppLogger LOG = AppLog.createLogger("llm-client");

    private final Map<String, String> env;
    private final HttpTransport transport;
    private final java.util.function.LongSupplier clock;

    /**
     * @param env       环境变量（密钥与 {@code LLM_*} 三件套）
     * @param transport 出站 HTTP 接缝
     */
    public RoutedLlmClient(Map<String, String> env, HttpTransport transport) {
        this(env, transport, null);
    }

    /**
     * @param clock 毫秒时钟（{@code durationMs}）；null 表示 {@link System#currentTimeMillis()}
     */
    public RoutedLlmClient(Map<String, String> env, HttpTransport transport,
                           java.util.function.LongSupplier clock) {
        if (transport == null) {
            throw new IllegalStateException("RoutedLlmClient 需要 HttpTransport 实例");
        }
        this.env = env == null ? Map.of() : env;
        this.transport = transport;
        this.clock = clock == null ? System::currentTimeMillis : clock;
    }

    @Override
    public boolean available() {
        return route() != null;
    }

    @Override
    public LlmRoute route() {
        return LlmRoutes.getLlmRoute(env);
    }

    @Override
    public String chat(String prompt, String system, Options options) {
        Options opts = options == null ? Options.defaults() : options;
        int maxTokens = opts.maxTokensOr(DEFAULT_MAX_TOKENS);
        String systemPrompt = system == null || system.isEmpty() ? DEFAULT_SYSTEM_PROMPT : system;
        long timeout = opts.timeoutOr(DEFAULT_TIMEOUT_MILLIS);

        long startedAt = clock.getAsLong();
        int promptChars = prompt == null ? 0 : prompt.length();
        LlmRoute route = route();
        if (route == null) {
            LOG.error("LLM 路由不可用：未配置任何 API Key");
            throw new GraphBuilderException("LLM_UNAVAILABLE", "未配置 LLM API Key", 503);
        }
        LOG.debug("LLM 请求发出", AppLog.fields()
                .put("provider", route.provider())
                .put("model", route.model())
                .put("host", route.host())
                .put("promptChars", promptChars)
                .put("maxTokens", maxTokens)
                .build());

        ObjectNode payload = Json.obj();
        payload.put("model", route.model());
        ArrayNode messages = Json.arr();
        messages.add(message("system", systemPrompt));
        messages.add(message("user", prompt));
        payload.set("messages", messages);
        Json.putNumber(payload, "temperature", DEFAULT_TEMPERATURE);
        Json.putNumber(payload, "max_tokens", maxTokens);
        // 强制思考型模型默认思考耗时长且占用 max_tokens 额度（正文被截断），经自定义网关调用时
        // 降低思考强度；LLM_REASONING_EFFORT=off 可恢复默认思考
        if ("custom".equals(route.provider())) {
            String effort = env.get("LLM_REASONING_EFFORT");
            if (!"off".equals(effort)) {
                payload.put("reasoning_effort", effort == null || effort.isEmpty() ? "low" : effort);
            }
        }
        String body = Json.stringify(payload);

        HttpTransport.Request request = new HttpTransport.Request(url(route))
                .method("POST")
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + route.apiKey())
                .header("Content-Length", String.valueOf(body.getBytes(StandardCharsets.UTF_8).length))
                .body(body)
                .timeoutMillis(timeout);

        HttpTransport.Result result;
        try {
            result = transport.exchange(request);
        } catch (HttpTransportException failure) {
            // Node 的 req.on('timeout') 单独抛 'LLM 超时'，req.on('error') 原样透传底层消息
            if (failure.abort()) {
                LOG.error("LLM 请求超时", AppLog.fields()
                        .put("provider", route.provider())
                        .put("model", route.model())
                        .put("host", route.host())
                        .put("timeoutMs", timeout)
                        .build());
                throw new IllegalStateException("LLM 超时");
            }
            LOG.error("LLM 网络请求失败", AppLog.fields()
                    .put("provider", route.provider())
                    .put("model", route.model())
                    .put("host", route.host())
                    .put("durationMs", clock.getAsLong() - startedAt)
                    .error("error", failure)
                    .build());
            throw failure;
        }
        long durationMs = clock.getAsLong() - startedAt;
        if (result.status() != 200) {
            LOG.error("LLM 调用失败", AppLog.fields()
                    .put("provider", route.provider())
                    .put("model", route.model())
                    .put("host", route.host())
                    .put("statusCode", result.status())
                    .put("durationMs", durationMs)
                    .put("responseSnippet", slice(result.body(), 200))
                    .build());
            // Node: Object.assign(new Error(…), { statusCode, model })——调用方按状态码分流限流/鉴权
            throw new LlmHttpStatusException(result.status(), route.model(),
                    "LLM 返回 " + result.status() + ": " + slice(result.body(), 200));
        }
        JsonNode json;
        try {
            json = parse(result.body());
        } catch (RuntimeException failure) {
            LOG.error("LLM 响应解析失败", AppLog.fields()
                    .put("model", route.model())
                    .put("durationMs", durationMs)
                    .put("responseSnippet", slice(result.body(), 200))
                    .error("error", failure)
                    .build());
            throw failure;
        }
        JsonNode content = json.path("choices").path(0).path("message").get("content");
        String text = JsonValues.truthy(content) ? JsonValues.jsString(content) : "";
        LOG.debug("LLM 调用完成", AppLog.fields()
                .put("model", route.model())
                .put("durationMs", durationMs)
                .put("contentChars", text.length())
                .build());
        return text;
    }

    /**
     * 非 200 的 LLM 响应，对应 Node 的 {@code Object.assign(new Error(…), {statusCode, model})}。
     *
     * <p>继承 {@link IllegalStateException} 以保持既有调用方的 catch 口径不变，
     * 额外挂上状态码与模型名——401（鉴权）与 429（限流）的处置完全不同，
     * 只靠解析 message 文本判断太脆。
     */
    public static final class LlmHttpStatusException extends IllegalStateException {

        private final int statusCode;
        private final String model;

        public LlmHttpStatusException(int statusCode, String model, String message) {
            super(message);
            this.statusCode = statusCode;
            this.model = model;
        }

        public int statusCode() {
            return statusCode;
        }

        public String model() {
            return model;
        }
    }

    /** {@code https.request({hostname, port:443, path})} 的等价 URL；端口显式写出便于对拍。 */
    static String url(LlmRoute route) {
        return "https://" + route.host() + ":" + PUBLIC_PORT + route.path();
    }

    /**
     * {@code JSON.parse(data)}。
     *
     * <p>空响应体要显式判：Jackson 的 {@code readTree("")} 返回 MissingNode 而不抛，
     * Node 的 {@code JSON.parse('')} 则抛 SyntaxError——不补这一判，200 + 空体会静默变成
     * 空正文而不是报错。
     */
    private static JsonNode parse(String body) {
        JsonNode json = Json.read(body == null ? "" : body);
        if (json == null || json.isMissingNode()) {
            throw new UncheckedIOException(new IOException("No content to map due to end-of-input"));
        }
        return json;
    }

    /** {@code data.slice(0, 200)}：按 UTF-16 码元截断，与 JS 的 String#slice 同口径。 */
    private static String slice(String body, int limit) {
        String text = body == null ? "" : body;
        return text.length() > limit ? text.substring(0, limit) : text;
    }

    private static ObjectNode message(String role, String content) {
        ObjectNode message = Json.obj();
        message.put("role", role);
        message.put("content", content);
        return message;
    }
}
