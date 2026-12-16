package com.graphbuilder.core.llm;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.embedding.EmbeddingRoute;
import com.graphbuilder.core.embedding.EmbeddingRoutes;
import com.graphbuilder.core.http.JsUrl;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * 模型路由注册表（单一事实来源）。移植自 {@code config/api-keys.js} 与
 * {@code tools/llm-client.js} 的 {@code getLLMRoute()}。
 *
 * <p>所有 LLM 访问都从这里取路由与密钥。密钥一律通过环境变量注入，本类不提交任何真实密钥：
 * {@code DEEPSEEK_KEY} / {@code QWEN_KEY} / {@code KIMI_KEY} / {@code GLM_KEY} /
 * {@code VOLCANO_KEY}（格式 {@code id:secret}）/ {@code SILICONFLOW_KEY} /
 * {@code QWEN_EMBEDDING_API_KEY} / {@code LLM_KEY}。未配置任何 key 时服务照样能启动，
 * 但 AI 辅助功能会在调用时返回明确的 {@code LLM_UNAVAILABLE}——模板校验、草稿管理、
 * 应用/回滚等离线能力不受影响。
 *
 * <p><b>为什么每条路由都存成 {@link ObjectNode} 而不是 record</b>：Node 侧 {@code API_ROUTES}
 * 是一个字面量对象，它的<b>键序</b>与<b>缺省键</b>都是可观测契约（{@code qwen-plus} 就是没有
 * {@code model} 键，所以 {@code getLLMRoute} 要回落 {@code r.model || pref}；
 * {@code siliconflow-embedding} 的 {@code dimensions} 只在 qwen3-embedding 系列上才存在）。
 * 用 record 会把"没有这个键"和"这个键是 null"抹平，路由表的对拍就没法逐字比对。
 *
 * <p>注册顺序也是契约：17 条内置路由 → 自定义网关（{@code LLM_MODEL} 名）。
 */
public final class LlmRoutes {

    /** {@code API_ROUTES} 的内置路由数（不含自定义网关条目）。 */
    public static final int BUILTIN_ROUTE_COUNT = 17;

    public static final String DEEPSEEK_CHAT = "deepseek-chat";
    public static final String DEEPSEEK_V4_PRO = "deepseek-v4-pro";
    public static final String QWEN_PLUS = "qwen-plus";

    public static final String FALLBACK_CHAT_MODEL = "deepseek-v4-pro";

    private static final Pattern SCHEME_PREFIX = Pattern.compile("^https?://");

    private LlmRoutes() {
    }

    /**
     * 一条路由：字面量字段（保留源键序，不含 {@code getKey}）+ 密钥求值器。
     *
     * <p>{@code getKey} 之所以是 {@link Supplier} 而不是提前求值的字符串：Node 侧它就是惰性函数，
     * 宿主可以在运行期改 env（例如轮换密钥），提前求值会把首次装载的值焊死。
     */
    public record Route(ObjectNode fields, Supplier<String> getKey) {

        /** {@code route.getKey() || null}：空串按未配置处理（JS 假值）。 */
        public String key() {
            String value = getKey == null ? null : getKey.get();
            return value == null || value.isEmpty() ? null : value;
        }

        public String field(String name) {
            return JsonValues.jsText(fields.get(name));
        }
    }

    /**
     * 构建完整路由表。
     *
     * @param env     环境变量（密钥与 {@code LLM_*} / {@code SILICONFLOW_EMBEDDING_MODEL} /
     *                {@code QWEN_EMBEDDING_*}）
     */
    public static Map<String, Route> routes(Map<String, String> env) {
        Map<String, String> environment = env == null ? Map.of() : env;
        Map<String, Route> table = new LinkedHashMap<>();

        for (String model : new String[]{"deepseek-chat", "deepseek-v4-pro", "deepseek-v4-flash"}) {
            table.put(model, chatRoute("api.deepseek.com", "/v1/chat/completions", model,
                    () -> environment.get("DEEPSEEK_KEY"), "deepseek"));
        }
        for (String name : new String[]{"qwen-plus", "qwen-vl"}) {
            // 这两条源字面量里没有 model 键 —— getLLMRoute 因此回落 r.model || pref
            ObjectNode fields = Json.obj();
            fields.put("host", "dashscope.aliyuncs.com");
            fields.put("path", "/compatible-mode/v1/chat/completions");
            fields.put("provider", "qwen");
            table.put(name, new Route(fields, () -> environment.get("QWEN_KEY")));
        }
        table.put("kimi-vl", chatRoute("api.moonshot.cn", "/v1/chat/completions", "kimi-k2.6",
                () -> environment.get("KIMI_KEY"), "kimi"));
        table.put("kimi-latest", chatRoute("api.moonshot.cn", "/v1/chat/completions", "kimi-latest",
                () -> environment.get("KIMI_KEY"), "kimi"));
        // GLM（订阅制）— 注意 glm-coding 必须用 coding 专属端点，通用端点会扣账户余额
        table.put("glm-coding", chatRoute("open.bigmodel.cn",
                "/api/coding/paas/v4/chat/completions", "GLM-4.6",
                () -> environment.get("GLM_KEY"), "glm"));
        table.put("glm-4.6", chatRoute("open.bigmodel.cn", "/api/paas/v4/chat/completions", "GLM-4.6",
                () -> environment.get("GLM_KEY"), "glm"));
        table.put("glm-5.2", chatRoute("open.bigmodel.cn", "/api/paas/v4/chat/completions", "glm-5.2",
                () -> environment.get("GLM_KEY"), "glm"));

        for (String volcano : new String[]{"doubao-pro-32k", "doubao-pro-128k", "doubao-lite-32k"}) {
            table.put(volcano, chatRoute(
                    "st8tp3ajl0df3n8b8l8qu.apigateway-cn-beijing.volceapi.com",
                    "/v1/chat/completions", volcano, () -> environment.get("VOLCANO_KEY"), "volcano"));
        }

        // ── embedding 四条：与 core/embedding 侧共用同一份解析逻辑 ──
        Map<String, EmbeddingRoute> embedding = EmbeddingRoutes.routes(environment);
        table.put(EmbeddingRoutes.TEXT_EMBEDDING_V4, embeddingEntry(EmbeddingRoutes.TEXT_EMBEDDING_V4,
                embedding.get(EmbeddingRoutes.TEXT_EMBEDDING_V4)));
        table.put(EmbeddingRoutes.QWEN_EMBEDDING, embeddingEntry(EmbeddingRoutes.QWEN_EMBEDDING,
                embedding.get(EmbeddingRoutes.QWEN_EMBEDDING)));
        table.put(EmbeddingRoutes.QWEN_EMBEDDING_FLASH, embeddingEntry(EmbeddingRoutes.QWEN_EMBEDDING_FLASH,
                embedding.get(EmbeddingRoutes.QWEN_EMBEDDING_FLASH)));
        table.put(EmbeddingRoutes.SILICONFLOW, embeddingEntry(EmbeddingRoutes.SILICONFLOW,
                embedding.get(EmbeddingRoutes.SILICONFLOW)));

        // ── 自定义 OpenAI 兼容网关（LLM_ENDPOINT / LLM_MODEL / LLM_KEY 三项齐备时生效）──
        String customModel = orEmpty(environment.get("LLM_MODEL"));
        Route custom = customGatewayRoute(environment, customModel);
        if (custom != null) {
            table.put(customModel, custom);
        }
        return reorderBuiltins(table);
    }

    /**
     * 把四条 embedding 路由挪回它们在 Node 字面量里的位置。
     *
     * <p>{@code EmbeddingRoutes.routes()} 是批次 2C-2a 就有的实现，它只产出 embedding 四条；
     * 这里复用它是为了不写第二份 {@code QWEN_EMBEDDING_*} / {@code SILICONFLOW_*} 解析，
     * 代价是要按 {@code API_ROUTES} 的原始键序重排一次（Node 的顺序是
     * chat 十条 → embedding 四条，中间还夹着 volcano 三条）。
     */
    private static Map<String, Route> reorderBuiltins(Map<String, Route> table) {
        String[] order = {
                "deepseek-chat", "deepseek-v4-pro", "deepseek-v4-flash", "qwen-plus", "qwen-vl",
                "kimi-vl", "kimi-latest", "glm-coding", "glm-4.6", "glm-5.2",
                EmbeddingRoutes.TEXT_EMBEDDING_V4, EmbeddingRoutes.QWEN_EMBEDDING,
                EmbeddingRoutes.QWEN_EMBEDDING_FLASH,
                "doubao-pro-32k", "doubao-pro-128k", "doubao-lite-32k",
                EmbeddingRoutes.SILICONFLOW,
        };
        Map<String, Route> ordered = new LinkedHashMap<>();
        for (String name : order) {
            Route route = table.remove(name);
            if (route != null) {
                ordered.put(name, route);
            }
        }
        ordered.putAll(table);
        return ordered;
    }

    private static Route chatRoute(String host, String path, String model,
                                   Supplier<String> getKey, String provider) {
        ObjectNode fields = Json.obj();
        fields.put("host", host);
        fields.put("path", path);
        fields.put("model", model);
        fields.put("provider", provider);
        return new Route(fields, getKey);
    }

    /**
     * embedding 条目的字面量键序：{@code host, path, model, provider, [apiStyle], dim,
     * [dimensions], batchSize}。
     *
     * <p>{@code apiStyle} 只有 {@code qwen3.7-text-embedding} 那条有（其余走 compatible-mode，
     * 源字面量里没写这个键）；{@code dimensions} 只有 qwen3-embedding 系列有——固定维度的模型
     * （如 {@code BAAI/bge-m3}）传 dimensions 会被 SiliconFlow 拒 400 {@code code 20015}。
     */
    private static Route embeddingEntry(String key, EmbeddingRoute route) {
        ObjectNode fields = Json.obj();
        fields.put("host", route.host());
        fields.put("path", route.path());
        fields.put("model", route.model());
        fields.put("provider", route.provider());
        if (route.apiStyle() != null) {
            fields.put("apiStyle", route.apiStyle());
        }
        Json.putNumber(fields, "dim", route.dim());
        if (route.dimensions() != null) {
            Json.putNumber(fields, "dimensions", route.dimensions());
        }
        Json.putNumber(fields, "batchSize", route.batchSize());
        return new Route(fields, () -> route.apiKey());
    }


    /**
     * 自定义网关条目；{@code LLM_MODEL} / {@code LLM_KEY} / {@code LLM_ENDPOINT} 三者齐备才注册。
     *
     * <p>{@code path} 是 {@code pathname.replace(/\\/+$/, '') + '/chat/completions'}：端点写
     * {@code /v1} 或 {@code /v1///} 都归一到 {@code /v1/chat/completions}，写裸域名则得到
     * {@code /chat/completions}。URL 解析失败静默跳过（配置写错不该让整个路由表起不来）。
     */
    static Route customGatewayRoute(Map<String, String> environment, String customModel) {
        if (customModel.isEmpty() || orEmpty(environment.get("LLM_KEY")).isEmpty()) {
            return null;
        }
        String endpoint = environment.get("LLM_ENDPOINT");
        if (endpoint == null || endpoint.isEmpty()) {
            return null;
        }
        JsUrl parsed = JsUrl.parse(endpoint);
        if (parsed == null) {
            return null;
        }
        String trimmed = parsed.pathname().replaceAll("/+$", "");
        ObjectNode fields = Json.obj();
        fields.put("host", parsed.hostname());
        fields.put("path", trimmed + "/chat/completions");
        fields.put("model", customModel);
        fields.put("provider", "custom");
        return new Route(fields, () -> environment.get("LLM_KEY"));
    }

    /** {@code DEFAULT_CHAT_MODEL}：自定义网关优先，否则 DeepSeek V4 Pro。 */
    public static String defaultChatModel(Map<String, Route> table, Map<String, String> env) {
        String customModel = orEmpty(env == null ? null : env.get("LLM_MODEL"));
        return !customModel.isEmpty() && table.containsKey(customModel) ? customModel : FALLBACK_CHAT_MODEL;
    }

    /**
     * {@code getLLMRoute()} 的四级优先级。
     *
     * <ol>
     *   <li>{@code LLM_MODEL} 命中路由表且该条有 key → 自定义网关；</li>
     *   <li>{@code deepseek-chat}；</li>
     *   <li>{@code qwen-plus}；都没有 → null（调用方抛 {@code LLM_UNAVAILABLE}）。</li>
     * </ol>
     *
     * <p>{@code route.apiKey} 非空是关键：建图 / 抽取链路靠它判断"有没有模型"，缺失会静默降级。
     */
    public static LlmRoute getLlmRoute(Map<String, String> env) {
        Map<String, String> environment = env == null ? Map.of() : env;
        Map<String, Route> table = routes(environment);
        String preferred = orEmpty(environment.get("LLM_MODEL"));
        if (!preferred.isEmpty()) {
            Route route = table.get(preferred);
            if (route != null && route.key() != null) {
                return toLlmRoute(route, route.field("model").isEmpty() ? preferred : route.field("model"));
            }
        }
        Route fallback = table.get(DEEPSEEK_CHAT);
        String model = DEEPSEEK_CHAT;
        if (fallback == null || fallback.key() == null) {
            fallback = table.get(QWEN_PLUS);
            model = QWEN_PLUS;
        }
        if (fallback == null || fallback.key() == null) {
            return null;
        }
        return toLlmRoute(fallback, model);
    }

    private static LlmRoute toLlmRoute(Route route, String model) {
        return new LlmRoute(SCHEME_PREFIX.matcher(route.field("host")).replaceFirst(""),
                route.field("path"), route.key(), model, route.field("provider"));
    }


    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }
}
