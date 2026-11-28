package com.graphbuilder.core.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.graphbuilder.core.embedding.EmbeddingRoutes;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 路由注册表（{@code config/api-keys.js}）的可观测契约：键序、缺省键、{@code getKey} 求值。
 *
 * <p>来历：原来是 {@code llm/offline/LlmRoutesGoldenTest}（H 段）按 golden 语料逐字对拍。
 * 离线信封模块删除时那份语料与装置一并删除，这里用显式断言保住<b>公网路由表</b>那部分——
 * 它是「有没有配模型」的唯一事实来源，键序变了前端下拉与 {@code DEFAULT_CHAT_MODEL}
 * 会跟着变，所以顺序、缺省键、以及自定义网关「缺一即静默跳过」都必须钉住。
 */
class LlmRoutesTest {

    /** Node {@code API_ROUTES} 字面量里 17 条内置路由的顺序（{@code reorderBuiltins} 的结果）。 */
    private static final String[] BUILTIN_ORDER = {
            "deepseek-chat", "deepseek-v4-pro", "deepseek-v4-flash", "qwen-plus", "qwen-vl",
            "kimi-vl", "kimi-latest", "glm-coding", "glm-4.6", "glm-5.2",
            EmbeddingRoutes.TEXT_EMBEDDING_V4, EmbeddingRoutes.QWEN_EMBEDDING,
            EmbeddingRoutes.QWEN_EMBEDDING_FLASH,
            "doubao-pro-32k", "doubao-pro-128k", "doubao-lite-32k",
            EmbeddingRoutes.SILICONFLOW,
    };

    private static Map<String, String> vars(String... pairs) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int index = 0; index < pairs.length; index += 2) {
            map.put(pairs[index], pairs[index + 1]);
        }
        return map;
    }

    private static List<String> keysOf(Map<String, LlmRoutes.Route> table) {
        List<String> keys = new ArrayList<>();
        table.keySet().forEach(keys::add);
        return keys;
    }

    private static JsonNode fieldsOf(Map<String, LlmRoutes.Route> table, String name) {
        return table.get(name).fields();
    }

    @Test
    @DisplayName("内置 17 条：数量与顺序都是契约，自定义网关排在最后")
    void builtinTableOrder() {
        Map<String, LlmRoutes.Route> table = LlmRoutes.routes(Map.of());
        assertThat(table).hasSize(LlmRoutes.BUILTIN_ROUTE_COUNT);
        assertThat(keysOf(table)).containsExactly(BUILTIN_ORDER);

        Map<String, LlmRoutes.Route> withGateway = LlmRoutes.routes(vars(
                "LLM_MODEL", "gw-model", "LLM_KEY", "golden-custom-key",
                "LLM_ENDPOINT", "https://gw.example.internal/v1"));
        assertThat(keysOf(withGateway)).hasSize(LlmRoutes.BUILTIN_ROUTE_COUNT + 1);
        assertThat(keysOf(withGateway).get(LlmRoutes.BUILTIN_ROUTE_COUNT)).isEqualTo("gw-model");
    }

    @Test
    @DisplayName("密钥缺失时路由照样注册，只是 key 为 null（服务能起，调用时才 503）")
    void routesRegisterWithoutKeys() {
        Map<String, LlmRoutes.Route> table = LlmRoutes.routes(Map.of());
        assertThat(table.containsKey("deepseek-chat")).isTrue();
        assertThat(table.get("deepseek-chat").key()).isNull();
        assertThat(LlmRoutes.routes(vars("DEEPSEEK_KEY", "golden-deepseek-key"))
                .get("deepseek-chat").key()).isEqualTo("golden-deepseek-key");
    }

    @Test
    @DisplayName("qwen-plus / qwen-vl 的源字面量没有 model 键（getLLMRoute 因此回落路由名）")
    void qwenEntriesHaveNoModelKey() {
        Map<String, LlmRoutes.Route> table = LlmRoutes.routes(Map.of());
        assertThat(fieldsOf(table, "qwen-plus").has("model")).isFalse();
        assertThat(fieldsOf(table, "qwen-vl").has("model")).isFalse();
        assertThat(fieldsOf(table, "deepseek-chat").get("model").asText()).isEqualTo("deepseek-chat");
        assertThat(LlmRoutes.getLlmRoute(vars("QWEN_KEY", "golden-qwen-key")).model())
                .isEqualTo("qwen-plus");
    }

    @Test
    @DisplayName("自定义网关：端点归一化——/v1/// 去掉尾斜杠、裸域名得到 /chat/completions")
    void customGatewayEndpointNormalization() {
        assertThat(fieldsOf(LlmRoutes.routes(vars("LLM_MODEL", "gw2",
                "LLM_KEY", "golden-custom-key",
                "LLM_ENDPOINT", "https://gw.example.internal/v1///")), "gw2").get("path").asText())
                .isEqualTo("/v1/chat/completions");
        assertThat(fieldsOf(LlmRoutes.routes(vars("LLM_MODEL", "gw3",
                "LLM_KEY", "golden-custom-key",
                "LLM_ENDPOINT", "https://gw.example.internal")), "gw3").get("path").asText())
                .isEqualTo("/chat/completions");
        assertThat(fieldsOf(LlmRoutes.routes(vars("LLM_MODEL", "gw4",
                "LLM_KEY", "golden-custom-key",
                "LLM_ENDPOINT", "https://gw.example.internal:8443/v1")), "gw4").get("host").asText())
                .isEqualTo("gw.example.internal");
    }

    @Test
    @DisplayName("三件套缺一即静默跳过（端点非法也算跳过），DEFAULT_CHAT_MODEL 回落 deepseek-v4-pro")
    void customGatewayIncomplete() {
        List<Map<String, String>> incomplete = List.of(
                vars("LLM_MODEL", "gw5", "LLM_ENDPOINT", "https://gw.example.internal/v1"),
                vars("LLM_MODEL", "gw6", "LLM_KEY", "golden-custom-key"),
                vars("LLM_MODEL", "gw7", "LLM_KEY", "golden-custom-key", "LLM_ENDPOINT", "not a url"),
                vars("LLM_MODEL", "", "LLM_KEY", "golden-custom-key",
                        "LLM_ENDPOINT", "https://gw.example.internal/v1"));
        for (Map<String, String> env : incomplete) {
            Map<String, LlmRoutes.Route> table = LlmRoutes.routes(env);
            assertThat(table).hasSize(LlmRoutes.BUILTIN_ROUTE_COUNT);
            assertThat(LlmRoutes.defaultChatModel(table, env)).isEqualTo(LlmRoutes.FALLBACK_CHAT_MODEL);
        }
        Map<String, LlmRoutes.Route> complete = LlmRoutes.routes(vars("LLM_MODEL", "gw8",
                "LLM_KEY", "golden-custom-key", "LLM_ENDPOINT", "https://gw.example.internal/v1"));
        assertThat(LlmRoutes.defaultChatModel(complete, vars("LLM_MODEL", "gw8"))).isEqualTo("gw8");
    }

    @Test
    @DisplayName("SiliconFlow：qwen3-embedding 系列才带 dimensions，固定维度模型必须丢掉它")
    void siliconflowDimensions() {
        assertThat(fieldsOf(LlmRoutes.routes(Map.of()), EmbeddingRoutes.SILICONFLOW)
                .has("dimensions")).isTrue();
        assertThat(fieldsOf(LlmRoutes.routes(Map.of()), EmbeddingRoutes.SILICONFLOW)
                .get("dimensions").asDouble()).isEqualTo(1024d);
        Map<String, LlmRoutes.Route> fixedDim = LlmRoutes.routes(
                vars("SILICONFLOW_EMBEDDING_MODEL", "BAAI/bge-m3"));
        assertThat(fieldsOf(fixedDim, EmbeddingRoutes.SILICONFLOW).has("dimensions")).isFalse();
        assertThat(fieldsOf(fixedDim, EmbeddingRoutes.SILICONFLOW).get("model").asText())
                .isEqualTo("BAAI/bge-m3");
    }

    @Test
    @DisplayName("私有 MaaS 端点拆成 origin + path?query；非法端点回落内置默认")
    void qwenEmbeddingEndpoint() {
        JsonNode split = fieldsOf(LlmRoutes.routes(vars(
                "QWEN_EMBEDDING_ENDPOINT", "https://maas.example.internal/api/v1/embed?x=1",
                "QWEN_EMBEDDING_MODEL", "golden-embed",
                "QWEN_EMBEDDING_API_STYLE", "openai")), EmbeddingRoutes.QWEN_EMBEDDING);
        assertThat(split.get("host").asText()).isEqualTo("https://maas.example.internal");
        assertThat(split.get("path").asText()).isEqualTo("/api/v1/embed?x=1");
        assertThat(split.get("model").asText()).isEqualTo("golden-embed");
        assertThat(split.get("apiStyle").asText()).isEqualTo("openai");

        JsonNode fallback = fieldsOf(LlmRoutes.routes(
                vars("QWEN_EMBEDDING_ENDPOINT", "nope")), EmbeddingRoutes.QWEN_EMBEDDING);
        assertThat(fallback.get("host").asText()).endsWith("maas.aliyuncs.com");
        assertThat(fallback.get("path").asText())
                .isEqualTo("/api/v1/services/embeddings/text-embedding/text-embedding");
        assertThat(fallback.get("apiStyle").asText()).isEqualTo("texts");
    }

    @Test
    @DisplayName("QWEN_EMBEDDING_API_KEY 缺失时回落 QWEN_KEY")
    void qwenEmbeddingKeyFallback() {
        assertThat(LlmRoutes.routes(vars("QWEN_KEY", "golden-qwen-key"))
                .get(EmbeddingRoutes.QWEN_EMBEDDING).key()).isEqualTo("golden-qwen-key");
        assertThat(LlmRoutes.routes(vars("QWEN_KEY", "golden-qwen-key",
                "QWEN_EMBEDDING_API_KEY", "golden-embed-key"))
                .get(EmbeddingRoutes.QWEN_EMBEDDING).key()).isEqualTo("golden-embed-key");
    }

    @Test
    @DisplayName("惰性 getKey：运行期轮换密钥后同一条路由立刻读到新值")
    void keySupplierIsLazy() {
        Map<String, String> env = vars("DEEPSEEK_KEY", "old-key");
        Map<String, LlmRoutes.Route> table = LlmRoutes.routes(env);
        assertThat(table.get("deepseek-chat").key()).isEqualTo("old-key");
        env.put("DEEPSEEK_KEY", "rotated-key");
        assertThat(table.get("deepseek-chat").key()).isEqualTo("rotated-key");
    }
}
