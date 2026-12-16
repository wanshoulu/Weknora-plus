package com.graphbuilder.core.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.http.HttpTransport;
import com.graphbuilder.core.http.HttpTransportException;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link RoutedLlmClient} 的公网 / 自定义网关契约。
 *
 * <p>来历：这一段原来由 {@code RoutedLlmClientGoldenTest}（I 段）按
 * {@code parity/offlinemodel-golden.json} 逐字对拍。离线信封模块整体删除时，那份语料与
 * 它的记录型装置（{@code OfflineModelGolden}）一起消失，于是这里改用<b>显式断言</b>把
 * 仍然有效的公网契约钉住。被删掉的信封用例（{@code callOfflineGoesThroughEnvelope} 等）
 * 不在本类恢复——它们测的是已经不存在的代码。
 *
 * <p>钉住的口径全部来自 {@code tools/llm-client.js} 的 {@code callLLMJson}：
 * 键序 {@code model, messages, temperature, max_tokens[, reasoning_effort]}、
 * {@code temperature} 恒 0.2、{@code max_tokens} 走 JS 真值判定、恒 {@code https:443}、
 * 四条错误出口的逐字文案。改动这些会让同一段 prompt 的产物与前端文案一起漂移。
 */
class RoutedLlmClientTest {

    private static final String CHAT_OK = "{\"choices\":[{\"message\":{\"content\":\"模型正文\"}}]}";
    private static final String PROMPT = "提示词";

    // ── 装置 ────────────────────────────────────────────────────────────────

    private static final class FakeTransport implements HttpTransport {

        private final List<Request> requests = new ArrayList<>();
        private HttpTransport.Result result = new HttpTransport.Result(200, CHAT_OK);
        private RuntimeException failure;

        void respond(int status, String body) {
            this.result = new HttpTransport.Result(status, body);
        }

        void failWith(RuntimeException error) {
            this.failure = error;
        }

        Request last() {
            return requests.get(requests.size() - 1);
        }

        @Override
        public Result exchange(Request request) {
            requests.add(request);
            if (failure != null) {
                throw failure;
            }
            return result;
        }
    }

    /** 允许 null 值的 env 表（{@code Map.of} 不收 null，而「值为 null」正是「没配这个键」）。 */
    private static Map<String, String> vars(String... pairs) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int index = 0; index < pairs.length; index += 2) {
            map.put(pairs[index], pairs[index + 1]);
        }
        return map;
    }

    private static final Map<String, String> NO_KEYS = vars(
            "DEEPSEEK_KEY", null, "QWEN_KEY", null, "KIMI_KEY", null, "GLM_KEY", null,
            "VOLCANO_KEY", null, "SILICONFLOW_KEY", null, "QWEN_EMBEDDING_API_KEY", null,
            "QWEN_EMBEDDING_ENDPOINT", null, "QWEN_EMBEDDING_MODEL", null,
            "QWEN_EMBEDDING_API_STYLE", null, "SILICONFLOW_EMBEDDING_MODEL", null,
            "INTENT_EMBEDDING_ROUTE", null, "LLM_MODEL", null, "LLM_KEY", null,
            "LLM_ENDPOINT", null, "LLM_REASONING_EFFORT", null);

    private static RoutedLlmClient client(Map<String, String> env, FakeTransport transport) {
        return new RoutedLlmClient(env, transport);
    }

    private static JsonNode bodyOf(FakeTransport transport) {
        return Json.read(transport.last().body());
    }

    private static List<String> fieldOrder(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    // ── 路由选择 ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("一个密钥都没配：route() 为 null，调用时抛 503 LLM_UNAVAILABLE（文案透到前端）")
    void missingEveryKeyFailsLoudly() {
        FakeTransport transport = new FakeTransport();
        RoutedLlmClient routed = client(NO_KEYS, transport);
        assertThat(routed.available()).isFalse();
        assertThat(routed.route()).isNull();
        assertThatThrownBy(() -> routed.chat(PROMPT))
                .isInstanceOfSatisfying(GraphBuilderException.class, failure -> {
                    assertThat(failure.code()).isEqualTo("LLM_UNAVAILABLE");
                    assertThat(failure.statusCode()).isEqualTo(503);
                    assertThat(failure.getMessage()).isEqualTo("未配置 LLM API Key");
                });
        assertThat(transport.requests).isEmpty();
    }

    @Test
    @DisplayName("deepseek-chat 优先；缺 DeepSeek key 时回落 qwen-plus（该条源字面量没有 model 键）")
    void publicPreferenceChain() {
        Map<String, String> deepseek = vars("DEEPSEEK_KEY", "golden-deepseek-key");
        assertThat(client(deepseek, new FakeTransport()).route())
                .extracting(LlmRoute::host, LlmRoute::path, LlmRoute::model, LlmRoute::provider)
                .containsExactly("api.deepseek.com", "/v1/chat/completions", "deepseek-chat", "deepseek");

        Map<String, String> qwenOnly = new LinkedHashMap<>(NO_KEYS);
        qwenOnly.put("QWEN_KEY", "golden-qwen-key");
        assertThat(client(qwenOnly, new FakeTransport()).route())
                .extracting(LlmRoute::host, LlmRoute::path, LlmRoute::model, LlmRoute::provider)
                .containsExactly("dashscope.aliyuncs.com", "/compatible-mode/v1/chat/completions",
                        "qwen-plus", "qwen");
    }

    @Test
    @DisplayName("自定义网关三件套齐备才优先；缺任一项继续下探公网表")
    void customGatewayNeedsAllThree() {
        Map<String, String> gateway = vars("LLM_MODEL", "gw-model",
                "LLM_KEY", "golden-custom-key", "LLM_ENDPOINT", "https://gw.example.internal/v1");
        assertThat(client(gateway, new FakeTransport()).route())
                .extracting(LlmRoute::host, LlmRoute::path, LlmRoute::model, LlmRoute::provider)
                .containsExactly("gw.example.internal", "/v1/chat/completions", "gw-model", "custom");

        Map<String, String> withoutKey = new LinkedHashMap<>(NO_KEYS);
        withoutKey.put("LLM_MODEL", "gw-model");
        withoutKey.put("LLM_ENDPOINT", "https://gw.example.internal/v1");
        withoutKey.put("DEEPSEEK_KEY", "golden-deepseek-key");
        assertThat(client(withoutKey, new FakeTransport()).route().provider()).isEqualTo("deepseek");
    }

    // ── 请求形状 ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("请求体键序与恒定采样：model, messages, temperature, max_tokens；temperature 不读调用方")
    void payloadShapeAndSampling() {
        FakeTransport transport = new FakeTransport();
        client(vars("DEEPSEEK_KEY", "golden-deepseek-key"), transport)
                .chat(PROMPT, "自定义 system", new LlmClient.Options(4096, 0.9d, 5_000L));

        JsonNode body = bodyOf(transport);
        assertThat(fieldOrder(body)).containsExactly("model", "messages", "temperature", "max_tokens");
        assertThat(body.get("model").asText()).isEqualTo("deepseek-chat");
        assertThat(body.get("temperature").asDouble()).isEqualTo(0.2d);
        assertThat(body.get("max_tokens").asInt()).isEqualTo(4096);
        assertThat(body.path("messages").get(0).path("role").asText()).isEqualTo("system");
        assertThat(body.path("messages").get(0).path("content").asText()).isEqualTo("自定义 system");
        assertThat(body.path("messages").get(1).path("role").asText()).isEqualTo("user");
        assertThat(body.path("messages").get(1).path("content").asText()).isEqualTo(PROMPT);

        HttpTransport.Request request = transport.last();
        assertThat(request.url()).isEqualTo("https://api.deepseek.com:443/v1/chat/completions");
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.headers().get("Content-Type")).isEqualTo("application/json");
        assertThat(request.headers().get("Authorization")).isEqualTo("Bearer golden-deepseek-key");
        assertThat(request.headers().get("Content-Length"))
                .isEqualTo(String.valueOf(request.body().getBytes(StandardCharsets.UTF_8).length));
        assertThat(request.timeoutMillis()).isEqualTo(5_000L);
    }

    @Test
    @DisplayName("system 为空串时回落默认提示词；max_tokens=0 走 JS 真值判定回落 8192")
    void defaultsApply() {
        FakeTransport transport = new FakeTransport();
        client(vars("DEEPSEEK_KEY", "golden-deepseek-key"), transport)
                .chat(PROMPT, "", new LlmClient.Options(0, 0d, 0L));

        JsonNode body = bodyOf(transport);
        assertThat(body.get("max_tokens").asInt()).isEqualTo(LlmClient.DEFAULT_MAX_TOKENS);
        assertThat(body.path("messages").get(0).path("content").asText())
                .isEqualTo(LlmClient.DEFAULT_SYSTEM_PROMPT);
        assertThat(transport.last().timeoutMillis()).isEqualTo(LlmClient.DEFAULT_TIMEOUT_MILLIS);
    }

    @Test
    @DisplayName("reasoning_effort 只在 provider=custom 出现，默认 low，off 表示整个键不下发")
    void reasoningEffortOnlyForCustomGateway() {
        FakeTransport publicChain = new FakeTransport();
        client(vars("DEEPSEEK_KEY", "golden-deepseek-key"), publicChain).chat(PROMPT);
        assertThat(bodyOf(publicChain).has("reasoning_effort")).isFalse();

        Map<String, String> gateway = vars("LLM_MODEL", "gw-model",
                "LLM_KEY", "golden-custom-key", "LLM_ENDPOINT", "https://gw.example.internal/v1");
        FakeTransport custom = new FakeTransport();
        client(gateway, custom).chat(PROMPT);
        JsonNode customBody = bodyOf(custom);
        assertThat(fieldOrder(customBody))
                .containsExactly("model", "messages", "temperature", "max_tokens", "reasoning_effort");
        assertThat(customBody.get("reasoning_effort").asText()).isEqualTo("low");

        FakeTransport off = new FakeTransport();
        Map<String, String> effortOff = new LinkedHashMap<>(gateway);
        effortOff.put("LLM_REASONING_EFFORT", "off");
        client(effortOff, off).chat(PROMPT);
        assertThat(bodyOf(off).has("reasoning_effort")).isFalse();
    }

    // ── 错误出口（四条文案 + 一处刻意偏离）──────────────────────────────────

    @Test
    @DisplayName("非 200：文案「LLM 返回 <status>: <前 200 字>」")
    void non200KeepsNodeMessage() {
        FakeTransport transport = new FakeTransport();
        transport.respond(500, "上游炸了");
        assertThatThrownBy(() -> client(vars("DEEPSEEK_KEY", "k"), transport).chat(PROMPT))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("LLM 返回 500: 上游炸了");

        FakeTransport longBody = new FakeTransport();
        longBody.respond(502, "x".repeat(300));
        assertThatThrownBy(() -> client(vars("DEEPSEEK_KEY", "k"), longBody).chat(PROMPT))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("LLM 返回 502: " + "x".repeat(200));
    }

    @Test
    @DisplayName("超时抛「LLM 超时」；非超时的传输失败原样上抛")
    void timeoutAndNetworkFailures() {
        FakeTransport timeout = new FakeTransport();
        timeout.failWith(new HttpTransportException("socket hang up", true));
        assertThatThrownBy(() -> client(vars("DEEPSEEK_KEY", "k"), timeout).chat(PROMPT))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("LLM 超时");

        FakeTransport refused = new FakeTransport();
        refused.failWith(new HttpTransportException("connect ECONNREFUSED", false));
        assertThatThrownBy(() -> client(vars("DEEPSEEK_KEY", "k"), refused).chat(PROMPT))
                .isInstanceOf(HttpTransportException.class)
                .hasMessage("connect ECONNREFUSED");
    }

    @Test
    @DisplayName("200 + 空体 / 200 + 非法 JSON 都必须抛，不能静默变成空正文")
    void unparsableBodyThrows() {
        FakeTransport empty = new FakeTransport();
        empty.respond(200, "");
        assertThatThrownBy(() -> client(vars("DEEPSEEK_KEY", "k"), empty).chat(PROMPT))
                .isInstanceOf(RuntimeException.class);

        FakeTransport broken = new FakeTransport();
        broken.respond(200, "{not json}");
        assertThatThrownBy(() -> client(vars("DEEPSEEK_KEY", "k"), broken).chat(PROMPT))
                .isInstanceOf(RuntimeException.class);
    }

    @Test
    @DisplayName("200 + 合法 JSON 但没有 choices：返回空串（台账 #104 登记的刻意偏离）")
    void missingChoicesIsDeliberateDeviation() {
        FakeTransport transport = new FakeTransport();
        transport.respond(200, "{}");
        assertThat(client(vars("DEEPSEEK_KEY", "k"), transport).chat(PROMPT)).isEmpty();
    }
}
