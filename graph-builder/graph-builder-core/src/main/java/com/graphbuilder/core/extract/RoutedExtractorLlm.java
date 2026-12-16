package com.graphbuilder.core.extract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.http.HttpTransport;
import com.graphbuilder.core.http.HttpTransportException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.logging.AppLog;
import com.graphbuilder.core.logging.AppLogger;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * {@code tools/graph-extractor.js} 的 {@code _callLLM(prompt, systemPrompt)}——<b>逐字</b>移植。
 *
 * <h2>为什么不复用 {@link com.graphbuilder.core.llm.LlmClient}</h2>
 * {@code LlmClient} 移植的是 {@code tools/llm-client.js} 的 {@code callLLMJson}，与 {@code _callLLM}
 * 是<b>两个不同的函数</b>，共六处分叉，任何一处「顺手统一」都会让抽取链路的产物漂移：
 * <ol>
 *   <li><b>路由来源</b>：{@code callLLMJson} 每次从 env 重算（{@code LlmRoutes.getLlmRoute}），
 *       {@code _callLLM} 用<b>构造时注入</b>的 {@code this.llmRoute}（{@code /extract} 路由算一次、
 *       整批分块共用，中途改 env 不影响在跑的抽取）；</li>
 *   <li><b>payload 键序</b>：{@code model, messages, max_tokens, temperature}
 *       （{@code callLLMJson} 是 {@code …, temperature, max_tokens}）——网关按字节做签名 / 缓存键时会分叉；</li>
 *   <li><b>{@code model} 回落</b>：{@code route.model || 'deepseek-chat'}，{@code callLLMJson} 无此回落；</li>
 *   <li><b>状态码文案</b>：非 200 抛 {@code LLM 返回 <status>: <body 前 200 字>}，
 *       {@code callLLMJson} 文案相同但还额外挂 {@code model} 字段；</li>
 *   <li><b>超时文案</b>：{@code LLM 请求超时（300s）}（{@code callLLMJson} 是 {@code LLM 超时}）；</li>
 *   <li><b>system 无默认值</b>：{@code systemPrompt} 为假值时<b>整条 system 消息不下发</b>
 *       （{@code callLLMJson} 会回落到 {@code DEFAULT_SYSTEM_PROMPT}）。</li>
 * </ol>
 *
 * <h2>{@code content} 可以是 {@code null}</h2>
 * Node 侧 {@code resolve(json.choices[0].message.content)}：字段缺失就 resolve {@code undefined}。
 * 调用方（{@code _extractBatch} / {@code extractFromDocsResumable} / …）随后对它调 {@code .match()}
 * 会抛 TypeError 并被各自的 catch 吞成「这一块失败」。Java 侧同样返回 {@code null}，
 * 由 {@code GraphExtractor} 的 {@code parseLlmOutput} 抛 {@link GraphExtractor.LlmCallException}
 * （jsName = {@code TypeError}）复刻这一步。<b>不</b>把 {@code null} 折成空串——
 * 空串会走 {@code parseError} 分支（重试 + 记 failedDocs），与 Node 的「TypeError → 同一分支但文案不同」分叉。
 *
 * <h2>离线 / 私有模型通道怎么接</h2>
 * 本类只做 OpenAI 兼容的公网 / 自定义网关调用。内网 ccbNewClient 信封（含
 * {@code OfflineChatGateway} 接缝）已随离线模块整体删除；对接方注册一个
 * {@link GraphExtractor.LlmCall} Bean 即可接管本调用点——装配层解析到它就不再构造本类
 * （见 {@code server} 侧的 {@code GraphExtractorEngineFactory}）。
 * ⚠ <b>抽取链路必须与 {@code LlmClient} 同源</b>，否则 {@code /extract} 与
 * {@code /fill-gaps} 会分属两条通道；实现方还要自己复刻上面那六处分叉里与通道无关的三条
 * （system 假值不下发 / 超时文案 / {@code null} 不折空串）。
 */
public final class RoutedExtractorLlm implements GraphExtractor.LlmCall {

    /** Node 硬编码的 {@code https.request({port: 443})}——自定义网关也走 443。 */
    static final int PUBLIC_PORT = 443;
    /** Node 硬编码的 {@code max_tokens: 8192}。 */
    static final int MAX_TOKENS = 8192;
    /** Node 硬编码的 {@code temperature: 0.2}（结构化抽取要低温）。 */
    static final double TEMPERATURE = 0.2d;
    /** Node 硬编码的 {@code req.setTimeout(300000, …)}：qwen-plus 实测 ~128s/块，120s 会误杀慢块。 */
    static final long TIMEOUT_MILLIS = 300_000L;
    /** {@code route.model || 'deepseek-chat'} 的回落值。 */
    static final String DEFAULT_MODEL = "deepseek-chat";

    static final String ROUTE_MISSING = "LLM 路由未配置（llmRoute.apiKey 缺失），拒绝返回空结果";
    static final String TIMEOUT_MESSAGE = "LLM 请求超时（300s）";

    /** {@code https.request} 的 URL 反解（对拍 fake 用它还原 hostname / port / path 三元组）。 */
    static final Pattern REQUEST_URL = Pattern.compile("^https://([^:/]+):(\\d+)(.*)$");

    private final JsonNode route;
    private final Map<String, String> env;
    private final HttpTransport transport;
    private final AppLogger logger;
    private final LongSupplier clock;

    /**
     * @param route     Node 的 {@code this.llmRoute}：{@code {host, path, apiKey, model[, provider]}}
     * @param env       环境变量（只读 {@code LLM_REASONING_EFFORT}）
     * @param transport 出站 HTTP 接缝
     */
    public RoutedExtractorLlm(JsonNode route, Map<String, String> env, HttpTransport transport) {
        this(route, env, transport, null, null);
    }

    /**
     * @param logSink 日志接缝；null 表示走 {@link AppLog} 的全局输出端。对拍时传收集器，
     *                只收 error 级（Node 侧 golden 捕获的是 {@code console.error}）
     * @param clock   毫秒时钟（{@code durationMs}）；null 表示 {@link System#currentTimeMillis()}
     */
    public RoutedExtractorLlm(JsonNode route, Map<String, String> env, HttpTransport transport,
                              GraphExtractor.LogSink logSink, LongSupplier clock) {
        if (transport == null) {
            throw new IllegalStateException("RoutedExtractorLlm 需要 HttpTransport 实例");
        }
        this.route = route;
        this.env = env == null ? Map.of() : env;
        this.transport = transport;
        this.clock = clock == null ? System::currentTimeMillis : clock;
        this.logger = AppLog.createLogger("graph-extractor", logSink == null ? null
                : (level, line) -> {
                    if ("error".equals(level)) {
                        logSink.line(line);
                    } else {
                        AppLog.defaultSink().write(level, line);
                    }
                });
    }

    @Override
    public String call(String prompt, String systemPrompt) {
        // 缺路由必须抛：静默空串会被当成功写进断点缓存（与 9-28 的 0 实体事故同根因）
        if (route == null || !JsonValues.truthy(route.get("apiKey"))) {
            throw new GraphExtractor.LlmCallException("Error", ROUTE_MISSING);
        }
        long startedAt = clock.getAsLong();
        logger.debug("分块抽取 LLM 请求", AppLog.fields()
                .put("model", route.get("model"))
                .put("host", route.get("host"))
                .put("promptChars", prompt == null ? 0 : prompt.length())
                .build());
        ObjectNode payload = Json.obj();
        JsonNode model = route.get("model");
        if (JsonValues.truthy(model)) {
            payload.set("model", model.deepCopy());
        } else {
            payload.put("model", DEFAULT_MODEL);
        }
        ArrayNode messages = Json.arr();
        if (systemPrompt != null && !systemPrompt.isEmpty()) {
            messages.add(message("system", systemPrompt));
        }
        messages.add(message("user", prompt));
        payload.set("messages", messages);
        payload.put("max_tokens", MAX_TOKENS);
        Json.putNumber(payload, "temperature", TEMPERATURE);
        // 强制思考型模型（如 glm-5.3-flash）的思考内容占用 max_tokens 导致 JSON 截断 / 空输出，
        // 自定义网关调用时降低思考强度（LLM_REASONING_EFFORT=off 可恢复默认思考）
        if (isCustomProvider()) {
            String effort = env.get("LLM_REASONING_EFFORT");
            if (!"off".equals(effort)) {
                payload.put("reasoning_effort", effort == null || effort.isEmpty() ? "low" : effort);
            }
        }
        String body = Json.stringify(payload);

        HttpTransport.Request request = new HttpTransport.Request(url())
                .method("POST")
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + jsString(route.get("apiKey")))
                .header("Content-Length", String.valueOf(body.getBytes(StandardCharsets.UTF_8).length))
                .body(body)
                .timeoutMillis(TIMEOUT_MILLIS);

        HttpTransport.Result result;
        try {
            result = transport.exchange(request);
        } catch (HttpTransportException failure) {
            // Node: req.setTimeout 的回调里 req.destroy(new Error('LLM 请求超时（300s）'))，
            // destroy 触发 'error' ⇒ req.on('error', reject) 把它原样 reject 出去
            logger.error("分块抽取 LLM 网络请求失败", AppLog.fields()
                    .put("model", route.get("model"))
                    .put("host", route.get("host"))
                    .put("durationMs", clock.getAsLong() - startedAt)
                    .error("error", failure.abort()
                            ? new GraphExtractor.LlmCallException("Error", TIMEOUT_MESSAGE) : failure)
                    .build());
            if (failure.abort()) {
                throw new GraphExtractor.LlmCallException("Error", TIMEOUT_MESSAGE);
            }
            throw new GraphExtractor.LlmCallException("Error", messageOf(failure));
        }
        // 状态码必须显式判断：401/429 的响应体没有 choices，直接解析会变成无意义的 TypeError，
        // 进而被当成「解析失败」重试，真实原因（鉴权 / 限流）反而丢失
        if (result.status() != 200) {
            logger.error("分块抽取 LLM 调用失败", AppLog.fields()
                    .put("model", route.get("model"))
                    .put("host", route.get("host"))
                    .put("statusCode", result.status())
                    .put("durationMs", clock.getAsLong() - startedAt)
                    .put("responseSnippet", slice(result.body(), 200))
                    .build());
            throw new GraphExtractor.LlmCallException("Error",
                    "LLM 返回 " + result.status() + ": " + slice(result.body(), 200), result.status());
        }
        JsonNode json;
        try {
            json = Json.parseStrict(result.body());
        } catch (RuntimeException failure) {
            logger.error("分块抽取 LLM 响应解析失败", AppLog.fields()
                    .put("model", route.get("model"))
                    .put("durationMs", clock.getAsLong() - startedAt)
                    .put("responseSnippet", slice(result.body(), 200))
                    .error("error", failure)
                    .build());
            throw new GraphExtractor.LlmCallException("SyntaxError", messageOf(failure));
        }
        JsonNode choices = json.get("choices");
        JsonNode first = choices == null || choices.isNull() ? null : choices.get(0);
        if (first == null || first.isNull()) {
            throw new GraphExtractor.LlmCallException("TypeError",
                    "Cannot read properties of undefined (reading 'message')");
        }
        JsonNode messageNode = first.get("message");
        if (messageNode == null || messageNode.isNull()) {
            throw new GraphExtractor.LlmCallException("TypeError",
                    "Cannot read properties of undefined (reading 'content')");
        }
        JsonNode content = messageNode.get("content");
        logger.debug("分块抽取 LLM 调用完成", AppLog.fields()
                .put("model", route.get("model"))
                .put("durationMs", clock.getAsLong() - startedAt)
                .put("contentChars", content == null || content.isNull() ? 0 : jsString(content).length())
                .build());
        // Node: resolve(json.choices[0].message.content)——字段缺失就是 undefined
        return content == null || content.isNull() ? null : jsString(content);
    }

    /** {@code String(data || '').slice(0, 200)}。 */
    private static String slice(String text, int limit) {
        String value = text == null ? "" : text;
        return value.length() > limit ? value.substring(0, limit) : value;
    }

    /** {@code route.provider === 'custom'}（严格相等，非字符串一律为假）。 */
    private boolean isCustomProvider() {
        JsonNode provider = route.get("provider");
        return provider != null && provider.isTextual() && "custom".equals(provider.textValue());
    }

    /** {@code https.request({hostname: route.host, port: 443, path: route.path})} 的等价 URL。 */
    String url() {
        return "https://" + jsString(route.get("host")) + ":" + PUBLIC_PORT + jsString(route.get("path"));
    }

    /**
     * {@code {role, content}}；{@code content} 为 {@code null} 时<b>不写这个键</b>——
     * {@code JSON.stringify({role:'user', content: undefined})} 就是 {@code {"role":"user"}}。
     */
    private static ObjectNode message(String role, String content) {
        ObjectNode node = Json.obj();
        node.put("role", role);
        if (content != null) {
            node.put("content", content);
        }
        return node;
    }

    private static String jsString(JsonNode value) {
        return JsonValues.jsString(value);
    }

    private static String messageOf(Throwable failure) {
        String message = failure.getMessage();
        return message == null ? failure.toString() : message;
    }
}
