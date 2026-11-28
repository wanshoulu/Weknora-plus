package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.llm.LlmClient;
import com.graphbuilder.core.quality.GraphQualityTools;
import com.graphbuilder.server.service.QualityToolsRoutes.Harness;
import com.graphbuilder.server.service.QualityToolsRoutes.StubLlm;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code POST /api/org-graph/fill-gaps} 的响应契约，逐场景对齐
 * {@code parity/dump-qualitytools.js} H 段在 Node 版真实路由上的实跑输出（20 个场景）。
 *
 * <p>模型侧用 {@link StubLlm} 顶替：路由面要验的是 {@code /fill-gaps} 自己的编排
 * （校验顺序、告警、无缺口时不调模型、回包解析与白名单），而 {@code getLLMRoute} 的四级优先级
 * 已由批次 3A 的 {@code LlmRoutesGoldenTest} / {@code RoutedLlmClientGoldenTest} 覆盖。
 * 每次调用的 <b>prompt 全文</b>都与 golden 逐字比对——它是 core 侧
 * {@code GraphQualityToolsGapsTest} 钉住的同一段文本，于是「路由拼 prompt」与「prompt 本身」
 * 两头都跑不掉。
 *
 * <p>四条编排口径各有专门场景：
 * <ul>
 *   <li>校验顺序 document → asset → template → LLM 路由，于是 {@code fillDocumentCheckedBeforeAsset}
 *       是 400、{@code fillLlmUnavailableTemplateMissingFirst} 是 500 而不是 503；</li>
 *   <li>模板缺失/损坏这里<b>不吞</b>（与 {@code /resolve-entities} 相反）→ 500，文案含模板绝对路径
 *       （两侧都擦成 {@code <work>/data/...} 后逐字比对）；</li>
 *   <li><b>无缺口时压根不调模型</b>，但「模型未配置」的判定在缺口计算之前，
 *       于是 {@code fillLlmUnavailableNoGapsStillFails} 仍然是 503；</li>
 *   <li>模型抛错<b>原样向上传播</b>（不 fail-open）：填充是写路径，静默降级会让用户以为补全成功了。</li>
 * </ul>
 */
@DisplayName("缺口填充路由：POST /fill-gaps 的 20 个场景 + 模型契约")
class FillGapsEndpointTest {

    /** 生成器里那份「三填两拒」的回包：两个幽灵项分别撞「节点不存在」与「字段未声明」。 */
    private static final String FIVE_FILLS = "{\"fills\":["
            + "{\"nodeId\":\"n1\",\"field\":\"name\",\"value\":\"张三\",\"evidence\":\"材料第一段写了张三负责余额查询\"},"
            + "{\"nodeId\":\"n1\",\"field\":\"description\",\"value\":\"查询账户余额\",\"evidence\":\"余额查询\"},"
            + "{\"nodeId\":\"n2\",\"field\":\"owner\",\"value\":\"李四\",\"evidence\":\"李四维护能力乙\"},"
            + "{\"nodeId\":\"nope\",\"field\":\"name\",\"value\":\"幽灵\"},"
            + "{\"nodeId\":\"n1\",\"field\":\"ghost\",\"value\":\"不在模板里\"}]}";

    private static final String EMPTY_FILLS = "{\"fills\":[]}";
    private static final String FENCED_REPLY =
            "```json\n{\"fills\":[{\"nodeId\":\"n1\",\"field\":\"name\",\"value\":\"围栏里的张三\",\"evidence\":\"e\"}]}\n```";
    private static final String PROSE_REPLY = "模型这一轮什么都没说";

    /** 模型抛错时 Node 侧带上的 {@code code} / {@code statusCode}，路由原样投影出去。 */
    private static final String LLM_ERROR_MESSAGE = "LLM 返回 502: bad gateway";

    @TempDir
    Path dataDir;

    private Harness harness;

    @BeforeEach
    void setUp() throws IOException {
        harness = QualityToolsRoutes.harness(dataDir);
    }

    /** 与生成器逐场景切换 {@code fake.reply / fake.error / fake.route} 的那串赋值一一对应。 */
    private void applyStub(String name) {
        StubLlm llm = harness.llm();
        llm.noRoute(false);
        llm.error = null;
        llm.reply(EMPTY_FILLS);
        switch (name) {
            case "fillOk", "fillUnknownTypeWarningWithGaps", "fillWithoutSourceText",
                    "fillSourceTextNumber", "fillQueryAsset" -> llm.reply(FIVE_FILLS);
            case "fillFencedReply" -> llm.reply(FENCED_REPLY);
            case "fillUnparseableReply" -> llm.reply(PROSE_REPLY);
            case "fillLlmThrows" -> llm.failWith(
                    new GraphBuilderException("LLM_UNAVAILABLE", LLM_ERROR_MESSAGE, 503));
            case "fillLlmUnavailable", "fillLlmUnavailableNoGapsStillFails",
                    "fillLlmUnavailableTemplateMissingFirst" -> llm.noRoute(true);
            default -> {
                // 其余场景走不到模型（校验失败或无缺口），回包内容无关紧要
            }
        }
    }

    private void run(String name) {
        applyStub(name);
        QualityToolsRoutes.assertScenario(harness, name);
    }

    @Test
    @DisplayName("正常填充：五条回包三填两拒，响应五键同序、stats 三个计数对得上")
    void happyPath() {
        run("fillOk");
    }

    @Test
    @DisplayName("无缺口直接回原文档且不调模型；模板外类型只出告警不算缺口")
    void noGapsShortCircuit() {
        run("fillNoGaps");
        run("fillNoGapsUnknownTypeWarning");
        run("fillUnknownTypeWarningWithGaps");
    }

    @Test
    @DisplayName("sourceText 缺位/是数字都不影响编排；asset 也可只从查询参数来")
    void sourceTextAndAssetSources() {
        run("fillWithoutSourceText");
        run("fillSourceTextNumber");
        run("fillQueryAsset");
    }

    @Test
    @DisplayName("回包容错在路由面同样生效：围栏剥壳、散文回包解析不出 → 0 填充 0 拒绝")
    void replyTolerance() {
        run("fillFencedReply");
        run("fillUnparseableReply");
        run("fillEmptyFills");
    }

    @Test
    @DisplayName("模型抛错原样投影：code / message / 503 都来自被抛出的那个错误")
    void llmErrorPropagates() {
        run("fillLlmThrows");
    }

    @Test
    @DisplayName("400 与顺序：document 缺失/非数组先于 asset 解析，文案不带「（图文档）」后缀")
    void documentValidation() {
        run("fillMissingDocument");
        run("fillNodesNotArray");
        run("fillDocumentCheckedBeforeAsset");
        run("fillUnknownAsset");
    }

    @Test
    @DisplayName("模板不可用不吞：缺失与损坏都 500，文案含擦成 <work>/data 的模板绝对路径")
    void templateUnavailableFails() {
        run("fillTemplateMissing");
        run("fillTemplateCorrupt");
    }

    @Test
    @DisplayName("模型未配置 → 503，且这一步排在模板加载之后、缺口计算之前")
    void llmUnavailable() {
        run("fillLlmUnavailable");
        run("fillLlmUnavailableNoGapsStillFails");
        run("fillLlmUnavailableTemplateMissingFirst");
    }

    @Test
    @DisplayName("模型契约汇总：20 个场景一共只调 9 次，system 只有一种，opts 两侧都是「全默认」")
    void llmContractAcrossScenarios() {
        int totalCalls = 0;
        Set<String> systems = new LinkedHashSet<>();
        Set<LlmClient.Options> options = new LinkedHashSet<>();
        for (String name : QualityToolsRoutes.scenarioNames()) {
            if (!name.startsWith("fill")) {
                continue;
            }
            applyStub(name);
            QualityToolsRoutes.call(harness, name);
            totalCalls += harness.llm().calls.size();
            for (StubLlm.Call call : harness.llm().calls) {
                systems.add(call.system());
                options.add(call.options());
            }
        }

        JsonNode root = QualityToolsRoutes.root();
        assertThat(totalCalls)
                .as("golden.llmCallCount：只有真正有缺口的场景才会触发模型")
                .isEqualTo((int) Json.read(root.get("llmCallCount").asText()).asDouble());
        assertThat(Json.stringify(textArray(List.copyOf(systems))))
                .as("golden.llmSystems：system 提示词只有一种，且逐字相同")
                .isEqualTo(root.get("llmSystems").asText());
        assertThat(GraphQualityTools.FILL_SYSTEM_PROMPT)
                .as("Java 侧的 system 常量与 golden 记下的那一句逐字相同")
                .isEqualTo(Json.read(root.get("llmSystems").asText()).get(0).asText());

        // 双向登记：golden 记的是 Node 的 undefined（callLLMJson 不传第三参 → 折成 null），
        // Java 记的是 Options.defaults()；两者指的是同一件事（8192 / 0.2 / 300s）。
        assertThat(root.get("llmOpts").asText()).as("Node 侧未传 opts").isEqualTo("[\"null\"]");
        assertThat(options).as("Java 侧一律用全默认值").containsExactly(LlmClient.Options.defaults());
    }

    private static JsonNode textArray(List<String> values) {
        var array = Json.arr();
        values.forEach(array::add);
        return array;
    }

    @AfterAll
    static void guardSection() {
        QualityToolsRoutes.assertSectionSize();
        QualityToolsRoutes.assertPrefixCovered("fill", 20);
    }
}
