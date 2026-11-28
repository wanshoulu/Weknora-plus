package com.graphbuilder.core.extract;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.function.LongSupplier;

/**
 * K 段：出站调用（16 例）——{@code _callLLM} 的逐字移植 {@link RoutedExtractorLlm}。
 *
 * <p>这一段钉的是 {@code _callLLM} 与 {@code tools/llm-client.js} 的 {@code callLLMJson}
 * <b>不是一回事</b>：Java 侧已经有 {@code RoutedLlmClient}（{@code callLLMJson} 的移植），
 * 如果把抽取链路接到它上面，下面六条会同时漂——而它们全都观察不到「调用成功了」，
 * 只会在产物上表现为「某一块莫名失败」或「网关签名对不上」：
 * <ul>
 *   <li><b>路由来源</b>：构造注入的 {@code this.llmRoute}，不是每次从 env 重算
 *       （{@code publicPayloadAndContent} 的 URL / Authorization 全由 {@code opts.llmRoute} 推导）；</li>
 *   <li><b>payload 键序</b> {@code model, messages, max_tokens, temperature}
 *       （{@code customProvider*} 三例把 {@code reasoning_effort} 追加在<b>最后</b>）；</li>
 *   <li><b>{@code route.model || 'deepseek-chat'}</b> 回落（{@code modelFallsBackToDeepseekChat}）；</li>
 *   <li><b>状态码文案不带 {@code model} 字段</b>：非 200 一律抛
 *       {@code LLM 返回 <status>: <body 前 200 字>}（{@code httpStatusIsNotChecked}，
 *       用例名沿用 Node 的历史命名），{@code callLLMJson} 文案相同但额外挂 {@code model}；</li>
 *   <li><b>system 为假值时整条 system 消息不下发</b>（{@code systemPromptOmittedWhen*} 两例，
 *       区分 {@code undefined} 与 {@code ''}）——{@code callLLMJson} 会回落默认系统提示；</li>
 *   <li><b>超时文案</b> {@code LLM 请求超时（300s）}（{@code timeoutDestroysWithMessage}），
 *       {@code Content-Length} 是 {@code Buffer.byteLength} 的字节数而不是字符数。</li>
 * </ul>
 *
 * <p>⚠ 统一日志改造后这一段自己也打日志（{@code 分块抽取 LLM 请求 / 调用完成 / 调用失败 /
 * 响应解析失败 / 网络请求失败}），模块名与 {@code GraphExtractor} 同为 {@code graph-extractor}，
 * 所以 {@code assertCase} 要把 {@link RoutedExtractorLlm} 的 error 级日志桥进
 * {@code run.logs()}，并注入固定时钟让 {@code durationMs} 与 golden 的 {@code 0} 对上。
 *
 * <p>另外三条是「失败长什么样」：{@code content} 缺失 ⇒ resolve <b>undefined</b>
 * （{@code missingContentResolvesUndefined}，golden 记成 {@code "__undefined__"}，
 * 调用方随后对它调 {@code .match()} 抛 TypeError，见 L 段
 * {@code undefinedLlmContentFailsBatch}）；回包坏了 ⇒ {@code SyntaxError}
 * （{@code malformedBodyRejects} / {@code emptyBodyRejects}，文案按 #166 口径折成
 * {@code <syntax>}）；传输错误 ⇒ 原样透传 message（{@code transportErrorPropagates}）。
 *
 * <p>原本还有两条离线（内网信封）支路用例：{@code isOfflineChat()} 命中就短路，只下发
 * {@code messages} 与 {@code {maxTokens: 8192, temperature: 0.2, timeout: 300000}}（<b>无 topP</b>），
 * 现随离线模块整体删除，K 段语料里的 {@code offline} 记录面也一并去掉；私有化部署改由
 * 装配层注入的 {@code GraphExtractor.LlmCall} Bean 承接（见 {@code GraphExtractorEngineFactory}），
 * 本类只是那个接缝的内置默认实现。
 */
@DisplayName("GraphExtractor K 段：_callLLM 的 16 个用例")
class GraphExtractorLlmCallTest {

    private static final String SECTION = "llmCall";

    @AfterAll
    static void guard() {
        GraphExtractorGolden.assertSectionSize(SECTION);
        GraphExtractorGolden.assertSectionCovered(SECTION);
    }

    /**
     * 解释器：按 {@code args} 装好两个假件（脚本化传输 / env），
     * 再按 {@code opts.llmRoute} 造 {@link RoutedExtractorLlm} 调一次。
     *
     * <p>本段<b>不经过 {@code GraphExtractor}</b>（{@code _callLLM} 不读 schema），
     * 但仍走 {@code runAsync} 拿 {@code logs} / {@code sleeps} 两个收集器——
     * {@code logs} 收 {@link RoutedExtractorLlm} 自己的 error 级日志，
     * {@code sleeps} 恒空（本段不重试），断言入口与 L–Q 段同形。
     */
    private void assertCase(String name) {
        ObjectNode args = GraphExtractorGolden.args(SECTION, name);
        ArrayNode https = Json.arr();
        GraphExtractorGolden.AsyncRun run = GraphExtractorGolden.runAsync(SECTION, name, null);
        LongSupplier fixedClock = () -> GraphExtractorGolden.FIXED_EPOCH_MILLIS;
        RoutedExtractorLlm llm = new RoutedExtractorLlm(
                GraphExtractorGolden.options(SECTION, name).get("llmRoute"),
                GraphExtractorNetwork.env(args.get("env")),
                new GraphExtractorNetwork.ScriptedTransport(args.get("https"), https),
                run.logs()::add,
                fixedClock);
        String prompt = args.path("prompt").isTextual() ? args.path("prompt").asText() : null;
        String system = GraphExtractorNetwork.truthy(args.get("systemOmitted")) || !args.has("system")
                ? null
                : args.get("system").asText();
        if (GraphExtractorGolden.record(SECTION, name).has("throws")) {
            GraphExtractorGolden.assertThrowsAsync(SECTION, name, run, () -> llm.call(prompt, system));
            return;
        }
        String content = llm.call(prompt, system);
        ObjectNode state = Json.obj();
        state.put("out", content == null ? GraphExtractorNetwork.UNDEFINED : content);
        state.set("https", https);
        GraphExtractorGolden.assertAsyncResult(SECTION, name, state, run);
    }

    @Test
    @DisplayName("门禁与公网 payload：缺路由 / 缺 apiKey 必抛，键序 model,messages,max_tokens,temperature")
    void routeGateAndPublicPayload() {
        List.of("rejectsWithoutRoute", "rejectsWithoutApiKey", "publicPayloadAndContent",
                "modelFallsBackToDeepseekChat", "httpStatusIsNotChecked", "missingContentResolvesUndefined")
                .forEach(this::assertCase);
    }

    @Test
    @DisplayName("自定义网关的 reasoning_effort：默认 low、认 env、off 省略字段、非 custom 路由不认 env")
    void reasoningEffort() {
        List.of("customProviderAddsReasoningEffortLow", "customProviderHonoursEnvEffort",
                "customProviderEffortOffOmitsField", "plainRouteIgnoresEnvEffort")
                .forEach(this::assertCase);
    }

    @Test
    @DisplayName("system 为假值时整条 system 消息不下发（undefined 与空串同口径）")
    void systemPromptOmitted() {
        List.of("systemPromptOmittedWhenUndefined", "systemPromptOmittedWhenEmptyString")
                .forEach(this::assertCase);
    }

    @Test
    @DisplayName("失败形状：回包坏了是 SyntaxError，超时是固定文案，传输错误原样透传")
    void failures() {
        List.of("malformedBodyRejects", "emptyBodyRejects", "timeoutDestroysWithMessage",
                "transportErrorPropagates").forEach(this::assertCase);
    }
}
