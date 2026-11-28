package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.server.web.Api;
import com.graphbuilder.server.web.GlobalExceptionHandler;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.ResponseEntity;

import java.io.IOException;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code POST /api/org-graph/document-triage} 路由面，逐场景对齐 {@code parity/dump-docparse.js}
 * F2 段在 Node 版 {@code routes/org-graph.js} 上实跑产出的 golden（18 个场景，全部 200/400/404）。
 *
 * <p>相关性评估由 {@link DocParseRoutes.StubLlm} 逐场景设定回包（与 dump 脚本换掉
 * {@code tools/llm-client.js} 的桩同构），因此除了响应体，这里还钉住<b>调用次数</b>与
 * <b>prompt/system/maxTokens</b>：「画像已必然 reject 时不烧 token」是一条成本纪律，
 * 光比响应体是看不出它有没有被破坏的。
 */
@DisplayName("文档分诊路由：POST /document-triage")
class DocumentTriageEndpointTest {

    private static final GlobalExceptionHandler HANDLER = new GlobalExceptionHandler();

    private static final String LLM_RELEVANT =
            "{\"relevant\": true, \"confidence\": 0.9, \"reasons\": \"主题一致\", \"content_types\": \"意图清单\"}";
    private static final String LLM_IRRELEVANT =
            "{\"relevant\": false, \"confidence\": 0.95, \"reasons\": \"是代码片段\", \"content_types\": \"代码\"}";
    private static final String LLM_LOW =
            "{\"relevant\": false, \"confidence\": 0.7, \"reasons\": \"主题偏离\", \"content_types\": \"产品介绍\"}";

    @TempDir
    Path dataDir;

    private DocParseRoutes.Harness harness;

    @BeforeEach
    void setUp() throws IOException {
        harness = DocParseRoutes.harness(dataDir);
    }

    // ── 校验与资产解析 ──

    @Test
    @DisplayName("缺 text / text 全空白 → 400；资产不存在 → 404（都在画像之前）")
    void validation() {
        llmDown();
        assertError("triageMissingText", () -> triage("asset-a", body().put("asset", "asset-a")));
        assertError("triageBlankText", () -> triage("asset-a", body().put("asset", "asset-a").put("text", "   \n ")));
        assertError("triageUnknownAsset",
                () -> triage("nope", body().put("asset", "nope").put("text", DocParseRoutes.triageText())));
        assertThat(harness.llm().calls).isEmpty();
    }

    // ── 资产来源 ──

    @Test
    @DisplayName("资产可来自 body、query 或注册表默认项，三条路的产物一致")
    void assetResolution() {
        llm(LLM_RELEVANT);
        assertOk("triagePlain", "asset-a", body().put("asset", "asset-a").put("text", DocParseRoutes.triageText()));
        assertOk("triageQueryAsset", "asset-a", body().put("text", DocParseRoutes.triageText()));
        assertOk("triageDefaultAsset", null, body().put("text", DocParseRoutes.triageText()));
    }

    // ── 结构匹配 ──

    @Test
    @DisplayName("sheets：正常两张表 / 坏形状（headers 非数组、rows 是字符串）/ 空数组")
    void sheetShapes() {
        llm(LLM_RELEVANT);
        ObjectNode withSheets = body().put("asset", "asset-a").put("text", DocParseRoutes.triageText());
        withSheets.set("sheets", DocParseRoutes.triageSheets());
        assertOk("triageWithSheets", "asset-a", withSheets);

        ObjectNode badShape = body().put("asset", "asset-a").put("text", DocParseRoutes.triageText());
        ArrayNode sheets = Json.arr();
        ObjectNode first = Json.obj();
        first.putNull("name");
        first.put("headers", "x");
        first.put("rows", "3");
        sheets.add(first);
        sheets.add(Json.obj());
        badShape.set("sheets", sheets);
        assertOk("triageSheetsBadShape", "asset-a", badShape);

        ObjectNode empty = body().put("asset", "asset-a").put("text", DocParseRoutes.triageText());
        empty.set("sheets", Json.arr());
        assertOk("triageSheetsEmpty", "asset-a", empty);
    }

    // ── 裁决 ──

    @Test
    @DisplayName("高置信无关硬拒 / 中置信降为 low_relevance / 模型不可用 fail-open 仍放行")
    void relevanceVerdicts() {
        llm(LLM_IRRELEVANT);
        assertOk("triageIrrelevant", "asset-a", plainBody());
        llm(LLM_LOW);
        assertOk("triageLowRelevance", "asset-a", plainBody());
        llmDown();
        assertOk("triageLlmDown", "asset-a", plainBody());
        assertThat(harness.llm().calls).hasSize(1);
    }

    @Test
    @DisplayName("画像必然 reject 时跳过 LLM：短文本与乱码文本都是零次调用、relevance 为 null")
    void doomedSkipsLlm() {
        llm(LLM_RELEVANT);
        assertOk("triageDoomedShort", "asset-a", body().put("asset", "asset-a").put("text", "短"));
        assertOk("triageDoomedGarbled", "asset-a",
                body().put("asset", "asset-a").put("text", "\uFFFD 乱码行\n".repeat(30)));
        assertThat(harness.llm().calls).isEmpty();
    }

    @Test
    @DisplayName("ID 树识别：列对 + 行数 ≥2 才追加 idTree；reject 时不追加；suggest_tabular 下理由插到首位")
    void idTreeDetection() {
        llm(LLM_RELEVANT);
        assertOk("triageIdTreeSheet", "asset-a",
                idTreeBody("功能树", 5, "功能ID", "功能名称", "上级功能ID"));
        assertOk("triageIdTreeTooFewRows", "asset-a",
                idTreeBody("功能树", 1, "功能ID", "功能名称", "上级功能ID"));
        assertOk("triageIdTreeOnReject", "asset-a",
                idTreeBody("功能树", 5, "功能ID", "功能名称", "上级功能ID").put("text", "短"));
        assertOk("triageIdTreeBeatsTabular", "asset-a",
                idTreeBody("功能树", 9, "功能ID", "功能名称", "上级功能ID", "业务功能说明/描述"));
    }

    // ── 断言助手 ──

    private static ObjectNode body() {
        return Json.obj();
    }

    private static ObjectNode plainBody() {
        return body().put("asset", "asset-a").put("text", DocParseRoutes.triageText());
    }

    private static ObjectNode idTreeBody(String sheetName, int rows, String... headers) {
        ObjectNode body = plainBody();
        ObjectNode sheet = Json.obj();
        sheet.put("name", sheetName);
        sheet.set("headers", DocParseRoutes.headerList(headers));
        sheet.put("rows", rows);
        ArrayNode sheets = Json.arr();
        sheets.add(sheet);
        body.set("sheets", sheets);
        return body;
    }

    private void llm(String reply) {
        harness.llm().reset(false, reply);
    }

    private void llmDown() {
        harness.llm().reset(true, null);
    }

    private ObjectNode triage(String assetId, ObjectNode body) {
        return Api.ok(harness.documents().documentTriage(harness.asset(assetId), body));
    }

    private void assertOk(String scenario, String assetId, ObjectNode body) {
        harness.llm().calls.clear();
        ObjectNode envelope = triage(assetId, body);
        ArrayNode keys = Json.arr();
        envelope.fieldNames().forEachRemaining(keys::add);
        assertThat(Json.write(keys)).as("%s envelopeKeys", scenario)
                .isEqualTo(DocParseRoutes.goldenEnvelopeKeys(scenario));
        assertThat(EnhanceRoutes.normalized(envelope.get("data"))).as("golden.routes.%s.data", scenario)
                .isEqualTo(DocParseRoutes.goldenData(scenario));
        assertThat(DocParseRoutes.goldenStatus(scenario)).isEqualTo(200);

        assertThat(harness.llm().calls).as("%s llmCalls", scenario)
                .hasSize(DocParseRoutes.goldenLlmCalls(scenario));
        if (!harness.llm().calls.isEmpty()) {
            DocParseRoutes.StubLlm.Call call = harness.llm().calls.get(0);
            assertThat(call.maxTokens()).as("%s maxTokens", scenario).isEqualTo(300);
            assertThat(call.system()).as("%s system", scenario).isEqualTo("你是语料分诊专家，输出严格 JSON，不输出任何解释。");
            assertThat(call.prompt()).as("%s prompt", scenario).startsWith("判断下面这份文档语料与目标图谱模板的主题相关性。");
        }
    }

    private void assertError(String scenario, ThrowingCallable call) {
        harness.llm().calls.clear();
        assertThatThrownBy(call).isInstanceOfSatisfying(Exception.class, error -> {
            ResponseEntity<ObjectNode> response = render(error);
            assertThat(response.getStatusCode().value()).as("%s status", scenario)
                    .isEqualTo(DocParseRoutes.goldenStatus(scenario));
            ObjectNode envelope = response.getBody();
            ArrayNode keys = Json.arr();
            envelope.fieldNames().forEachRemaining(keys::add);
            assertThat(Json.write(keys)).as("%s envelopeKeys", scenario)
                    .isEqualTo(DocParseRoutes.goldenEnvelopeKeys(scenario));
            assertThat(EnhanceRoutes.normalized(envelope.get("error"))).as("golden.routes.%s.error", scenario)
                    .isEqualTo(DocParseRoutes.goldenError(scenario));
            assertThat(harness.llm().calls).as("%s llmCalls", scenario)
                    .hasSize(DocParseRoutes.goldenLlmCalls(scenario));
        });
    }

    private static ResponseEntity<ObjectNode> render(Exception error) {
        if (error instanceof GraphBuilderException domain) {
            return HANDLER.onGraphBuilderError(domain);
        }
        if (error instanceof IllegalArgumentException argument) {
            return HANDLER.onIllegalArgument(argument);
        }
        return HANDLER.onUnexpected(error);
    }
}
