package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SSE 流式审核端点（批次 3E-2）：{@code POST /api/org-graph/audit-stream}。
 *
 * <p>主体是 {@code parity/dump-auditstream.js} 在 Node 版 {@code routes/org-graph.js} 上实跑产出的
 * <b>41 例逐帧对拍</b>（golden 记的是 {@code res.write} 的原文，含 {@code data: } 前缀与
 * {@code \n\n} 帧尾），另加一批 golden 表达不出来的<b>关系型</b>断言：查询参数不被读取、
 * 两条 {@code warning} 的相对位置必须相反、两道「有没有这一帧」的门禁必须成对成立。
 *
 * <p>钉得最紧的五件事：
 * <ul>
 *   <li><b>状态码恒 200</b>：{@code res.writeHead} 在校验之前就发出去了，此后任何失败只能靠事件表达；</li>
 *   <li><b>帧序即契约</b>：小图的 {@code warning} 在解析失败分支排在 {@code merged} <b>之后</b>、
 *       在模型抛错分支排在 {@code merged} <b>之前</b>（Node 原文如此，前端两种次序都要能吃）；</li>
 *   <li><b>两道门禁</b>：{@code deterministic.length} 决定有没有 {@code findings(batch 0)}，
 *       {@code r.ok && r.findings.length} 决定空批推不推帧；</li>
 *   <li><b>抛错不等于错误事件</b>：资产/模板失败与大图悬挂边都是「已写出的帧之后直接断流」，
 *       客户端拿到 200 + SSE 头 + 半截 body，没有 {@code done}；</li>
 *   <li><b>请求体上限是 64MB 而不是 1MB</b>：这个端点不看 {@code LARGE_BODY_PATHS}，
 *       且把「超限」与「解析失败」一起吞成空对象。</li>
 * </ul>
 *
 * <p>golden 重算方式见 docs/03-parity-testing.md §3.24；台账 #297 记的是
 * 「对话建图移除、SSE 端点改到 {@code /api/org-graph/audit-stream}」这处路径变更。
 */
@DisplayName("SSE 流式审核：41 例逐帧对拍 + 帧序关系 + 两道门禁")
class AuditStreamEndpointTest {

    @TempDir
    Path dataDir;

    private AuditStreamRoutes.Harness harness;

    @BeforeEach
    void setUp() throws IOException {
        harness = AuditStreamRoutes.harness(dataDir);
    }

    @AfterAll
    static void guardCoverage() {
        AuditStreamRoutes.assertSectionSize();
        AuditStreamRoutes.assertCovered();
    }

    // ── 主体：41 例逐帧对拍 ──

    @Test
    @DisplayName("41 例逐帧对拍：状态码 / 响应头 / 帧字节 / 事件类型序 / 模型调用集合")
    void parityWithNodeGolden() {
        AuditStreamRoutes.assertSectionSize();
        List<String> names = AuditStreamRoutes.scenarioNames();
        assertThat(names).hasSize(AuditStreamRoutes.CASE_COUNTS.get("streams"));
        for (String name : names) {
            AuditStreamRoutes.assertScenario(harness, name);
        }
        AuditStreamRoutes.assertGoldenGuards();
    }

    @Test
    @DisplayName("路由口径：只认 POST /api/org-graph/audit-stream，GET / 末尾斜杠 / 多段 / 旧前缀都不命中")
    void dispatchMatchesExactPath() {
        AuditStreamRoutes.assertRouteGuards();
    }

    // ── 帧序与门禁：golden 表达不出来的关系型断言 ──

    @Test
    @DisplayName("小图：progress(0/1) → findings(batch 1) → merged → done，coverage 是 full")
    void smallGraphFrameShape() {
        List<String> frames = frames("smallOk");
        assertThat(frames).hasSize(4);
        assertThat(frames.get(0))
                .as("第一帧的字节原文（step 文案在 buildContentIndex 之后就推，此时规则其实还没跑）")
                .isEqualTo("data: {\"type\":\"progress\",\"current\":0,\"total\":1,"
                        + "\"step\":\"规则检查完成，启动语义审查…\"}\n\n");
        JsonNode findings = frameJson(frames.get(1));
        assertThat(findings.get("batch").asInt()).as("小图的批次号恒 1").isEqualTo(1);
        assertThat(keysOf(findings)).containsExactly("type", "deterministic", "semantic", "batch");

        JsonNode done = frameJson(frames.get(3));
        assertThat(keysOf(done)).containsExactly("type", "summary");
        assertThat(keysOf(done.get("summary")))
                .as("summary 六键的次序即契约")
                .containsExactly("nodes", "edges", "deterministic", "semantic", "batches", "coverage");
        assertThat(done.path("summary").path("coverage").asText()).isEqualTo("full");
        assertThat(done.path("summary").path("batches").asInt()).isEqualTo(1);
        // done.summary 的计数必须与 merged 帧里的数组长度自洽（前端两处都读）
        JsonNode merged = frameJson(frames.get(2));
        assertThat(done.path("summary").path("deterministic").asInt()).isEqualTo(merged.get("deterministic").size());
        assertThat(done.path("summary").path("semantic").asInt()).isEqualTo(merged.get("semantic").size());
        assertThat(done.path("summary").path("nodes").asInt())
                .as("小图用 document.nodes.length，不是 stats.nodes")
                .isEqualTo(4);
        assertThat(done.path("summary").path("edges").asInt()).isEqualTo(3);
    }

    @Test
    @DisplayName("两条 warning 的相对位置相反：解析失败在 merged 之后，模型抛错在 merged 之前")
    void warningPositionDiffersBetweenBranches() {
        assertThat(types("smallUnparseableReply"))
                .as("解析失败：findings/merged 照发，warning 补在后面")
                .containsExactly("progress", "findings", "merged", "warning", "done");
        assertThat(frameJson(frames("smallUnparseableReply").get(3)).get("message").asText())
                .isEqualTo("AI 语义输出解析失败，本次结果不含语义发现");

        assertThat(types("smallLlmThrows"))
                .as("模型抛错：没有 findings，warning 抢在 merged 之前")
                .containsExactly("progress", "warning", "merged", "done");
        assertThat(frameJson(frames("smallLlmThrows").get(1)).get("message").asText())
                .isEqualTo("LLM 不可用：boom");

        assertThat(types("smallEmptyFindings"))
                .as("模型说没问题（空数组）时不该有 warning —— 与「没解析出来」是两件事")
                .containsExactly("progress", "findings", "merged", "done");
    }

    @Test
    @DisplayName("模型抛错的文案走 (e && e.message) || e：message 为空串时拼出 Error")
    void llmFailureMessageFallsBackToErrorLiteral() {
        assertThat(frameJson(frames("smallLlmThrowsEmptyMessage").get(1)).get("message").asText())
                .isEqualTo("LLM 不可用：Error");
        assertThat(frameJson(frames("smallLlmUnavailable").get(1)).get("message").asText())
                .isEqualTo("LLM 不可用：未配置 LLM API Key");
        assertThat(AuditStreamService.jsErrorText(new RuntimeException("")))
                .as("空 message ⇒ String(new Error('')) 就是 Error")
                .isEqualTo("Error");
        assertThat(AuditStreamService.jsErrorText(new RuntimeException("boom"))).isEqualTo("boom");
    }

    @Test
    @DisplayName("batch 0 的门禁是 deterministic.length：有确定性发现才推，零发现时没有这一帧")
    void batchZeroGateIsDeterministicSize() {
        assertThat(batchNumbers("partitionedWideOk"))
                .as("wide(1001) 有 hub_node 等确定性发现 ⇒ 先推 batch 0")
                .startsWith(0);
        assertThat(batchNumbers("partitionedTreeNoDeterministic"))
                .as("tree(40,26) 确定性发现为空 ⇒ 没有 batch 0 那一帧")
                .doesNotContain(0)
                .isNotEmpty();
        assertThat(batchNumbers("partitionedEmptyBatchesNoFindings"))
                .as("onBatch 的门禁是 r.ok && r.findings.length ⇒ 空批不推帧")
                .containsExactly(0);
    }

    @Test
    @DisplayName("大图：coverage 是 batched，summary 取 stats 而不是 document.length")
    void batchedGraphUsesStats() {
        List<String> frames = frames("partitionedTreeNoDeterministic");
        JsonNode done = frameJson(frames.get(frames.size() - 1));
        assertThat(done.path("summary").path("coverage").asText()).isEqualTo("batched");
        assertThat(done.path("summary").path("nodes").asInt()).isEqualTo(1081);
        assertThat(done.path("summary").path("edges").asInt()).isEqualTo(1080);
        assertThat(done.path("summary").path("batches").asInt()).isEqualTo(4);
        assertThat(types("partitionedTreeNoDeterministic"))
                .as("progress 三元组的次序：0/1 起手 → 0/4 分批 → 1..4/4 → 4/4 汇总")
                .startsWith("progress", "progress");
    }

    @Test
    @DisplayName("大图 warning 的两种形态：有失败批次逐批列原因，只有汇总挂了就退化成三态串")
    void batchWarningHasTwoShapes() {
        assertThat(warningOf("partitionedBatchTwoFails"))
                .isEqualTo("部分批次审查失败：第2批(第二批挂了)，结果仅含成功批次");
        assertThat(warningOf("partitionedLlmUnavailable"))
                .isEqualTo("部分批次审查失败：第1批(未配置 LLM API Key)、第2批(未配置 LLM API Key)、"
                        + "第3批(未配置 LLM API Key)、第4批(未配置 LLM API Key)，结果仅含成功批次");
        assertThat(warningOf("partitionedGlobalParseError"))
                .as("一批都没失败（只有跨批汇总那一路解析不出来）⇒ 用（llm 三态）形态")
                .isEqualTo("部分批次审查失败（partial），结果仅含成功批次");
        assertThat(warningOf("partitionedAllBatchesFail"))
                .isEqualTo("部分批次审查失败：第1批(一次就死)、第2批(一次就死)、"
                        + "第3批(一次就死)、第4批(一次就死)，结果仅含成功批次");
        assertThat(warningOf("partitionedWideOk")).as("全成功时不该有 warning").isNull();
    }

    // ── 抛错不等于错误事件 ──

    @Test
    @DisplayName("资产/模板失败 ⇒ 200 + SSE 头 + 零帧：resolveAsset 与 loadTemplate 都在 try 之外")
    void assetAndTemplateFailuresYieldZeroFrames() {
        for (String name : List.of("unknownAssetZeroFrames", "templateMissingZeroFrames",
                "templateCorruptZeroFrames", "assetNotStringZeroFrames")) {
            AuditStreamRoutes.Outcome outcome = AuditStreamRoutes.call(harness, name);
            assertThat(outcome.status()).as("%s 的状态码", name).isEqualTo(200);
            assertThat(outcome.headers()).as("%s 的响应头（头已经发出去了）", name)
                    .isEqualTo("{\"Content-Type\":\"text/event-stream; charset=utf-8\","
                            + "\"Cache-Control\":\"no-cache\",\"Connection\":\"keep-alive\"}");
            assertThat(outcome.frames()).as("%s 不该有任何帧", name).isEmpty();
        }
    }

    @Test
    @DisplayName("缺 document ⇒ 唯一一个 error 帧（校验顺序是 document 优先，与 /audit 相反）")
    void missingDocumentYieldsSingleErrorFrame() {
        for (String name : List.of("missingDocument", "nodesNotArray", "documentNull", "emptyBodyObject",
                "malformedRawBody", "whitespaceRawBody", "emptyRawBody", "bodyIsArray", "bodyIsScalar",
                "documentIsString", "documentIsNumber")) {
            List<String> frames = frames(name);
            assertThat(frames).as("%s 应只有一个 error 帧", name).hasSize(1);
            JsonNode event = frameJson(frames.get(0));
            assertThat(keysOf(event)).as("%s 的 error 帧只有两键", name).containsExactly("type", "message");
            assertThat(event.get("type").asText()).isEqualTo("error");
            assertThat(event.get("message").asText()).isEqualTo("缺少图谱文档");
        }
    }

    @Test
    @DisplayName("中途抛错 ⇒ 已写出的帧之后直接断流：没有 merged，也没有 done")
    void thrownErrorsAbortMidStream() {
        assertThat(types("edgesNotArrayStillAudits"))
                .as("edges 是真值非数组 ⇒ deterministicAudit 抛 edges.forEach is not a function")
                .containsExactly("progress");
        assertThat(types("partitionedDanglingEdgeStopsAfterFindings"))
                .as("悬挂边 ⇒ partitionGraph 抛 TypeError，batch 0 那一帧已经写出去了")
                .containsExactly("progress", "findings");
    }

    @Test
    @DisplayName("nodes 是空数组仍然照审：真值判定用 Array.isArray，不是 length")
    void emptyNodesArrayStillAudits() {
        assertThat(types("nodesEmptyArrayStillAudits"))
                .containsExactly("progress", "findings", "merged", "done");
        assertThat(types("edgesMissingDefaultsToEmpty"))
                .as("缺 edges 键 ⇒ (document.edges || []) 兜住")
                .containsExactly("progress", "findings", "merged", "done");
    }

    // ── 不进逻辑的输入 ──

    @Test
    @DisplayName("查询参数不被读取：?asset=asset-b（无模板）仍走 body 里的默认资产并成功")
    void queryAssetIsIgnored() {
        List<String> frames = frames("queryAssetIgnored");
        assertThat(frames).isNotEmpty();
        assertThat(frames).as("应与「完全不传 asset」逐字相同").isEqualTo(frames("defaultAssetWhenOmitted"));
        assertThat(AuditStreamRoutes.scenario("queryAssetIgnored").get("url").asText()).contains("?asset=asset-b");
    }

    @Test
    @DisplayName("asset 的三种假值回落默认资产，但纯空白不回落（Node 的 resolveAsset 不 trim）")
    void assetFalsyValuesFallBackToDefault() {
        List<String> expected = frames("defaultAssetWhenOmitted");
        assertThat(frames("emptyAssetStringUsesDefault")).isEqualTo(expected);
        assertThat(frames("nullAssetUsesDefault")).isEqualTo(expected);
    }

    /**
     * 台账 #213 <b>已收口</b>：{@code AssetRegistryStore.resolve} 早先会 {@code trim}，
     * 而 Node 的 {@code resolveAsset} 不 trim（只有 {@code undefined} / {@code null} / {@code ''}
     * 三种值回落默认资产）⇒ {@code asset:"   "} 在 Node 那边查不到 ⇒ 404 ⇒ 冒到外层
     * {@code .catch} ⇒ <b>零帧</b>；Java 曾把它 trim 成空串回落 asset-a ⇒ <b>正常 4 帧</b>，
     * 也就是「调用方拿到别的资产的结果」。共享的 {@code resolve} 去掉 trim 之后两侧对齐，
     * 这条从<b>特征测试</b>升级为<b>对齐看门狗</b>：谁再把 trim 加回去，这条会红。
     */
    @Test
    @DisplayName("台账 #213 已收口：asset 是纯空白串时与 Node 一样 404 ⇒ 零帧（不再回落默认资产）")
    void blankAssetStringIsNotFoundLikeNode() {
        ObjectNode body = Json.readObject(AuditStreamRoutes.scenario("smallOk").get("requestBody").asText());
        body.put("asset", "   ");
        AuditStreamRoutes.Outcome outcome = AuditStreamRoutes.callWithBody(harness, Json.stringify(body), "smallOk");
        assertThat(outcome.status()).as("SSE 头已经发出去了，状态码恒 200").isEqualTo(200);
        assertThat(outcome.frames())
                .as("resolveAsset 抛 404 → 外层 catch 只 res.end() ⇒ 零帧空 body")
                .isEmpty();
        assertThat(AuditStreamRoutes.eventTypesOf(frames("unknownAssetZeroFrames")))
                .as("对照 golden：Node 侧查不到资产同样是零帧")
                .isEmpty();
    }

    @Test
    @DisplayName("请求体上限是 handleAuditStream 自带的 64MB：1.1MB 的正文照样收，不折成 413")
    void bodyOverDefaultLimitIsAccepted() {
        JsonNode scenario = AuditStreamRoutes.scenario("bodyOverOneMegabyteStillAccepted");
        assertThat(scenario.get("requestBodyBytes").asInt())
                .as("正文越过 1MB 默认上限")
                .isGreaterThan(1024 * 1024);
        AuditStreamRoutes.Outcome outcome = AuditStreamRoutes.call(harness, "bodyOverOneMegabyteStillAccepted");
        assertThat(outcome.status()).isEqualTo(200);
        assertThat(AuditStreamRoutes.eventTypesOf(outcome.frames()))
                .containsExactly("progress", "findings", "merged", "done");
    }

    @Test
    @DisplayName("recipe 重建：四种配方的文档形状与 Node 逐字节一致（字节数由 golden 钉住）")
    void recipesRebuildByteIdenticalBodies() {
        for (String name : AuditStreamRoutes.scenarioNames()) {
            JsonNode recipe = AuditStreamRoutes.scenario(name).get("recipe");
            if (recipe != null && !recipe.isNull()) {
                assertThat(AuditStreamRoutes.requestBody(AuditStreamRoutes.scenario(name)))
                        .as("%s 的请求体", name)
                        .isNotEmpty();
            }
        }
        assertThat(AuditStreamRoutes.wideDoc(2, 2, false).get("edges").get(0).toString())
                .as("wide 的边不带 properties 键（Node 原文是对象字面量）")
                .isEqualTo("{\"id\":\"e0\",\"type\":\"has_child\",\"source\":\"a\",\"target\":\"b1\"}");
        assertThat(AuditStreamRoutes.treeDoc(1, 1).get("edges").get(0).toString())
                .as("edge() 助手的边带 properties:{}")
                .isEqualTo("{\"id\":\"er0\",\"type\":\"has_child\",\"source\":\"ROOT:r\","
                        + "\"target\":\"DOMAIN:d0\",\"properties\":{}}");
        assertThat(AuditStreamRoutes.chainDoc(3).get("nodes").size()).isEqualTo(3);
        assertThat(AuditStreamRoutes.padDoc(5).get("nodes").get(1).get("properties").get("description").asText())
                .isEqualTo("xxxxx");
    }

    // ── jsLength 的四支（done.summary 的取值口径）──

    @Test
    @DisplayName("jsLength：假值→0、数组→元素数、字符串→码元数、其它真值→undefined（丢掉整个键）")
    void jsLengthMirrorsJsLengthOperator() {
        assertThat(AuditStreamService.jsLength(Json.read("null"))).isZero();
        assertThat(AuditStreamService.jsLength(Json.read("0"))).isZero();
        assertThat(AuditStreamService.jsLength(Json.read("\"\""))).isZero();
        assertThat(AuditStreamService.jsLength(Json.read("[1,2,3]"))).isEqualTo(3);
        assertThat(AuditStreamService.jsLength(Json.read("\"abc\""))).isEqualTo(3);
        assertThat(AuditStreamService.jsLength(Json.read("{}")))
                .as("真值非数组 ⇒ JS 那边是 undefined，JSON.stringify 会丢掉这个键")
                .isNull();
    }

    // ── 助手 ──

    private List<String> frames(String name) {
        return AuditStreamRoutes.call(harness, name).frames();
    }

    private List<String> types(String name) {
        return AuditStreamRoutes.eventTypesOf(frames(name));
    }

    private List<Integer> batchNumbers(String name) {
        List<Integer> batches = new ArrayList<>();
        for (String frame : frames(name)) {
            JsonNode event = frameJson(frame);
            if ("findings".equals(event.path("type").asText())) {
                batches.add(event.get("batch").asInt());
            }
        }
        return batches;
    }

    private String warningOf(String name) {
        for (String frame : frames(name)) {
            JsonNode event = frameJson(frame);
            if ("warning".equals(event.path("type").asText())) {
                return event.get("message").asText();
            }
        }
        return null;
    }

    private static JsonNode frameJson(String frame) {
        assertThat(frame).as("每帧都应是 data: <json> 加一个空行").startsWith("data: ").endsWith("\n\n");
        return Json.parseStrict(frame.substring("data: ".length(), frame.length() - 2));
    }

    private static List<String> keysOf(JsonNode node) {
        List<String> keys = new ArrayList<>();
        Iterator<String> iterator = node.fieldNames();
        while (iterator.hasNext()) {
            keys.add(iterator.next());
        }
        return keys;
    }
}
