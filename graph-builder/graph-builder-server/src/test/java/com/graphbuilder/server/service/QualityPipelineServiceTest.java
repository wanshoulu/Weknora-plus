package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.model.GraphDigests;
import com.graphbuilder.core.quality.QualityIgnores;
import com.graphbuilder.core.quality.QualityScan;
import com.graphbuilder.core.quality.QualityScanCache;
import com.graphbuilder.core.source.SourceModel;
import com.graphbuilder.server.config.GraphBuilderProperties;
import com.graphbuilder.server.store.AssetDefinition;
import com.graphbuilder.server.store.AssetStore;
import com.graphbuilder.server.store.DataPaths;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 发布门禁与质检上下文，与 Node 侧 {@code tests/release-gate-quality.test.js} 同源。
 *
 * <p>门禁三件事必须与 Node 逐字段一致，因为前端「发布被拦截」弹框直接渲染这些结构：
 * <ul>
 *   <li>{@code blockers[].code / count / topRules / message}——{@code topRules[].rule} 是
 *       「ruleId + 空格 + 标题」而不是裸 ruleId，按条数倒序、最多 5 条；</li>
 *   <li>{@code quality}——与 {@code /quality/scan} 同源的摘要 + 评分，键序
 *       {@code scanId, generatedAt, errorCount, warningCount, infoCount, topErrors, modelSource, score}；
 *       Node 侧读的是 {@code report.summary.ruleCounts}（恒 undefined，被 JSON.stringify 丢弃），
 *       所以这里**不能**多出该键；</li>
 *   <li>源模型解析顺序 {@code request → draft → staged}——暂存源表只在摘要对得上时收编。</li>
 * </ul>
 *
 * <p>所有期望值取自 Node 版实现在同一组夹具上的实跑输出（{@code routes/org-graph.js}
 * 的 {@code buildReleaseGate / qualityScanGate}），生成方式见 docs/03-parity-testing.md §3。
 */
@DisplayName("发布门禁：质检阻断 / 豁免 / 源模型上下文")
class QualityPipelineServiceTest {

    private static final String GATED_ASSET = "gate-fixture";
    private static final String BARE_ASSET = "bare-fixture";

    /** 源表夹具 A / B 的规范摘要（Node: {@code source-model.normalize(…)}.canonicalDigest）。 */
    private static final String MODEL_A_DIGEST =
            "sha256:f9bd91bea9ac5f1d6dad6c661e2884a1383339dc09ac6e42438d7d4e95ea97f1";
    private static final String MODEL_B_DIGEST =
            "sha256:769c7d8ae6e138600e1c2a7c2f5098a21fc0588a156501fad8904fbe8ff808f2";
    /** 单 ROOT 节点夹具文档的内容摘要（Node: {@code draftContentDigest(doc)}）。 */
    private static final String SNAPSHOT_CONTENT_DIGEST =
            "sha256:8159ea4f9da779874534d87d5150773aa045a592e8f7e50fa10bbbc4f3a7bd62";

    @TempDir
    Path dataDir;

    private DataPaths paths;
    private AssetStore assetStore;
    private QualityPipelineService quality;
    private AssetDefinition gated;
    private AssetDefinition bare;

    @BeforeEach
    void setUp() throws IOException {
        GraphBuilderProperties properties = new GraphBuilderProperties();
        properties.setDataDir(dataDir);
        paths = new DataPaths(properties);
        assetStore = new AssetStore(paths, properties);
        QualityScanCache.clear();
        quality = new QualityPipelineService(assetStore, null);
        // 带真实生产模板的资产：G01 模板 schema 校验会参与门禁
        gated = asset(GATED_ASSET);
        Files.createDirectories(gated.storageDir().resolve("drafts"));
        Files.writeString(gated.templatePath(), templateFixture(), StandardCharsets.UTF_8);
        // 无模板资产：Node 侧「模板不可用时按裸树质检」，用于隔离源模型上下文的验证
        bare = asset(BARE_ASSET);
        Files.createDirectories(bare.storageDir().resolve("drafts"));
    }

    @Test
    @DisplayName("发布门禁：质检 error 产生 QUALITY_SCAN_ERROR 阻断项并附扫描摘要与评分")
    void releaseGateBlocksOnQualityErrors() {
        ObjectNode gate = quality.buildReleaseGate(gated, duplicateIdDocument());

        assertThat(gate.get("passed").asBoolean()).isFalse();
        assertThat(keys(gate)).containsExactly("passed", "checkedAt", "blockers", "warnings", "quality");
        assertThat(Instant.parse(gate.get("checkedAt").asText()).toEpochMilli()).isPositive();
        assertThat(gate.get("warnings")).isEmpty();

        ArrayNode blockers = (ArrayNode) gate.get("blockers");
        assertThat(codes(blockers)).containsExactly(
                "QUALITY_SCAN_ERROR", "ASSET_VALIDATION_FAILED", "TEMPLATE_VALIDATION_FAILED");
        assertThat(counts(blockers)).containsExactly(5, 1, 5);

        ObjectNode blocker = (ObjectNode) blockers.get(0);
        assertThat(keys(blocker)).containsExactly("code", "severity", "count", "topRules", "message", "action");
        assertThat(blocker.get("severity").asText()).isEqualTo("blocker");
        assertThat(blocker.get("action").asText()).isEqualTo("quality");
        // topRules[].rule 是「ruleId + 空格 + 标题」，前端直接显示这串
        assertThat(Json.write(blocker.get("topRules")))
                .isEqualTo("[{\"rule\":\"G01 模板 schema 校验未通过\",\"count\":5}]");
        assertThat(blocker.get("message").asText())
                .isEqualTo("质检发现 5 条 error（G01 模板 schema 校验未通过×5）");
        assertThat(Json.write(blockers.get(1)))
                .isEqualTo("{\"code\":\"ASSET_VALIDATION_FAILED\",\"severity\":\"blocker\",\"count\":1,"
                        + "\"message\":\"资产校验未通过（1 项）\",\"action\":\"quality\"}");
        assertThat(blockers.get(2).get("message").asText()).isEqualTo("模板校验未通过（5 项）");

        ObjectNode summary = (ObjectNode) gate.get("quality");
        assertThat(keys(summary)).containsExactly("scanId", "generatedAt", "errorCount", "warningCount",
                "infoCount", "topErrors", "modelSource", "score");
        assertThat(summary.get("scanId").asText()).startsWith("qs-");
        assertThat(summary.get("errorCount").asInt()).isEqualTo(5);
        assertThat(summary.get("warningCount").asInt()).isZero();
        assertThat(summary.get("infoCount").asInt()).isZero();
        assertThat(summary.get("modelSource").asText()).isEqualTo("none");
        assertThat(Json.write(summary.get("topErrors")))
                .isEqualTo("[{\"rule\":\"G01 模板 schema 校验未通过\",\"count\":5}]");

        JsonNode score = summary.get("score");
        assertThat(score.get("overall").asInt()).isEqualTo(8);
        assertThat(score.get("grade").asText()).isIn("A", "B", "C", "D", "F");
        assertThat(score.get("blocking").asBoolean()).isTrue();
        assertThat(score.get("rulesVersion").asText()).isNotEmpty();
        assertThat(score.get("dimensions")).hasSize(4);
        assertThat(Json.write(score.get("metrics"))).isEqualTo("{\"nodeCount\":2,\"edgeCount\":0,"
                + "\"components\":1,\"largestRatio\":0.5,\"edgeNodeRatio\":0,\"orphanRatio\":1}");
        assertThat(Json.write(score.get("skipped"))).isEqualTo("[\"source\"]");
    }

    @Test
    @DisplayName("发布门禁：逐条豁免全部 error 后不再产生质检阻断，评分回升")
    void findingIgnoresClearQualityBlocker() {
        ObjectNode document = duplicateIdDocument();
        assertThat(codes((ArrayNode) quality.buildReleaseGate(gated, document).get("blockers")))
                .contains("QUALITY_SCAN_ERROR");

        QualityScan.Result scan = quality.scan(gated, document, null, "none", null);
        List<ObjectNode> errors = findingsWithSeverity(scan.report(), "error");
        assertThat(errors).hasSize(5);
        for (ObjectNode finding : errors) {
            ObjectNode input = Json.obj();
            input.put("findingId", finding.get("id").asText());
            input.put("ruleId", finding.get("ruleId").asText());
            input.put("reason", "门禁单条豁免测试");
            input.put("operator", "测试");
            QualityIgnores.addFindingIgnore(gated.storageDir(), input);
        }
        assertThat(QualityIgnores.activeFindingIds(gated.storageDir(), Instant.now())).hasSize(5);

        ObjectNode gate = quality.buildReleaseGate(gated, duplicateIdDocument());

        assertThat(codes((ArrayNode) gate.get("blockers")))
                .containsExactly("ASSET_VALIDATION_FAILED", "TEMPLATE_VALIDATION_FAILED")
                .doesNotContain("QUALITY_SCAN_ERROR");
        ObjectNode summary = (ObjectNode) gate.get("quality");
        assertThat(summary.get("errorCount").asInt()).isZero();
        assertThat(summary.get("topErrors")).isEmpty();
        // 豁免只去掉阻断，不改结构层事实：模板/骨架两关仍然拦着
        assertThat(gate.get("passed").asBoolean()).isFalse();
        assertThat(summary.path("score").get("overall").asInt()).isEqualTo(67);
        assertThat(summary.path("score").get("grade").asText()).isEqualTo("C");
        assertThat(summary.path("score").get("blocking").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("发布门禁：无节点文档跳过质检门禁（quality 为 null，不算阻断）")
    void emptyDocumentSkipsQualityGate() {
        ObjectNode empty = Json.obj();
        empty.put("document_id", "empty");
        empty.set("nodes", Json.arr());
        empty.set("edges", Json.arr());

        assertThat(quality.qualityScanGate(gated, empty, null)).isNull();

        ObjectNode gate = quality.buildReleaseGate(gated, empty);
        assertThat(gate.get("passed").asBoolean()).isTrue();
        assertThat(gate.get("blockers")).isEmpty();
        assertThat(gate.get("quality").isNull()).isTrue();

        // 连 nodes 键都没有：同样按「不参与质检」处理，而不是抛错
        ObjectNode noNodes = Json.obj();
        noNodes.put("document_id", "empty");
        assertThat(quality.qualityScanGate(gated, noNodes, null)).isNull();
        assertThat(quality.qualityScanGate(gated, null, null)).isNull();
    }

    @Test
    @DisplayName("源模型上下文：草稿源表已推进时按草稿源表复核快照，报 G02 摘要漂移")
    void draftSourceModelIsUsedAndReportsDigestDrift() throws IOException {
        writeDraftSourceModel(sourceModel("功能1（新）"));

        ObjectNode gate = quality.qualityScanGate(bare, snapshotBoundTo(MODEL_A_DIGEST), null);

        ObjectNode summary = (ObjectNode) gate.get("summary");
        assertThat(summary.get("modelSource").asText()).isEqualTo("draft");
        assertThat(summary.get("errorCount").asInt()).isEqualTo(1);
        assertThat(Json.write(summary.get("topErrors")))
                .isEqualTo("[{\"rule\":\"G02 图谱结构缺陷\",\"count\":1}]");
        assertThat(gate.path("blocker").get("message").asText())
                .isEqualTo("质检发现 1 条 error（G02 图谱结构缺陷×1）");
        assertThat(gate.path("score").get("overall").asInt()).isEqualTo(58);
        assertThat(gate.path("score").get("grade").asText()).isEqualTo("D");
        assertThat(gate.path("score").get("blocking").asBoolean()).isTrue();
        assertThat(Json.write(gate.path("score").get("skipped"))).isEqualTo("[]");
    }

    @Test
    @DisplayName("审批门禁：请求自带源表快照 + skipDigestCheck，不因草稿已推进而误判漂移")
    void approvalGateUsesRequestSnapshotModel() throws IOException {
        writeDraftSourceModel(sourceModel("功能1（新）"));
        ObjectNode requestModel = SourceModel.normalize(sourceModel("功能1"));
        assertThat(requestModel.get("canonicalDigest").asText()).isEqualTo(MODEL_A_DIGEST);

        // 不跳过校验：快照绑定的是 B 的摘要而自带模型是 A → 仍如实报漂移
        ObjectNode strict = quality.qualityScanGate(bare, snapshotBoundTo(MODEL_B_DIGEST), requestModel, false);
        assertThat(strict.path("summary").get("modelSource").asText()).isEqualTo("request");
        assertThat(strict.path("summary").get("errorCount").asInt()).isEqualTo(1);
        assertThat(strict.path("blocker").get("code").asText()).isEqualTo("QUALITY_SCAN_ERROR");
        assertThat(strict.path("score").get("overall").asInt()).isEqualTo(58);

        // 审批通过路径（decidePublishRequest 传 true）：快照与自带源表配对，不做自证式摘要比对
        ObjectNode relaxed = quality.qualityScanGate(bare, snapshotBoundTo(MODEL_B_DIGEST), requestModel, true);
        assertThat(relaxed.get("blocker").isNull()).isTrue();
        assertThat(relaxed.get("warning").isNull()).isTrue();
        assertThat(relaxed.path("summary").get("modelSource").asText()).isEqualTo("request");
        assertThat(relaxed.path("summary").get("errorCount").asInt()).isZero();
        assertThat(relaxed.path("summary").get("topErrors")).isEmpty();
        assertThat(relaxed.path("score").get("overall").asInt()).isEqualTo(93);
        assertThat(relaxed.path("score").get("grade").asText()).isEqualTo("A");
        assertThat(relaxed.path("score").get("blocking").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("源模型上下文：暂存源表只在绑定摘要对得上时收编（否则残留暂存表会误报漂移）")
    void stagedSourceModelIsAdoptedOnlyWhenBoundDigestMatches() throws IOException {
        ObjectNode bound = snapshotBoundTo(MODEL_A_DIGEST);
        writeStagedSourceModel(sourceModel("功能1"), "");

        ObjectNode gate = quality.qualityScanGate(bare, bound, null);
        assertThat(gate.path("summary").get("modelSource").asText()).isEqualTo("staged");
        assertThat(gate.path("summary").get("errorCount").asInt()).isZero();
        assertThat(gate.get("blocker").isNull()).isTrue();
        assertThat(gate.path("score").get("overall").asInt()).isEqualTo(93);

        // 上一次自动建图残留的暂存表（摘要对不上）不得收编：按「无源表」处理，源表层不计分
        writeStagedSourceModel(sourceModel("功能1（新）"), "");
        ObjectNode stale = quality.qualityScanGate(bare, snapshotBoundTo(MODEL_A_DIGEST), null);
        assertThat(stale.path("summary").get("modelSource").asText()).isEqualTo("none");
        assertThat(stale.get("blocker").isNull()).isTrue();
        assertThat(stale.path("score").get("overall").asInt()).isEqualTo(88);
        assertThat(stale.path("score").get("grade").asText()).isEqualTo("B");
        assertThat(Json.write(stale.path("score").get("skipped"))).isEqualTo("[\"source\"]");
    }

    @Test
    @DisplayName("源模型上下文：文档未绑定摘要时按内容摘要匹配暂存源表")
    void stagedSourceModelIsAdoptedWhenContentDigestMatches() throws IOException {
        ObjectNode unbound = snapshotBoundTo(null);
        assertThat(GraphDigests.draftContentDigest(unbound)).isEqualTo(SNAPSHOT_CONTENT_DIGEST);
        writeStagedSourceModel(sourceModel("功能1"), SNAPSHOT_CONTENT_DIGEST);

        ObjectNode gate = quality.qualityScanGate(bare, unbound, null);
        assertThat(gate.path("summary").get("modelSource").asText()).isEqualTo("staged");
        assertThat(gate.path("summary").get("errorCount").asInt()).isZero();
        assertThat(gate.path("score").get("overall").asInt()).isEqualTo(93);

        // 内容摘要对不上 → 不收编
        writeStagedSourceModel(sourceModel("功能1"), "sha256:other");
        assertThat(quality.qualityScanGate(bare, snapshotBoundTo(null), null)
                .path("summary").get("modelSource").asText()).isEqualTo("none");
    }

    @Test
    @DisplayName("源模型上下文：三处都没有源表时 modelSource=none 且源表层不计分")
    void missingSourceModelSkipsSourceLayer() {
        ObjectNode gate = quality.qualityScanGate(bare, snapshotBoundTo(MODEL_A_DIGEST), null);

        assertThat(gate.path("summary").get("modelSource").asText()).isEqualTo("none");
        assertThat(gate.path("summary").get("errorCount").asInt()).isZero();
        assertThat(gate.get("blocker").isNull()).isTrue();
        assertThat(gate.path("score").get("overall").asInt()).isEqualTo(88);
        assertThat(gate.path("score").get("grade").asText()).isEqualTo("B");
        assertThat(gate.path("score").get("blocking").asBoolean()).isFalse();
        assertThat(gate.path("score").get("dimensions")).hasSize(4);
        assertThat(Json.write(gate.path("score").get("skipped"))).isEqualTo("[\"source\"]");
        assertThat(Json.write(gate.path("score").get("metrics"))).isEqualTo("{\"nodeCount\":1,\"edgeCount\":0,"
                + "\"components\":1,\"largestRatio\":1,\"edgeNodeRatio\":0,\"orphanRatio\":1}");
    }

    @Test
    @DisplayName("质检上下文解析结果对外可见（/quality/scan 用它标注源表来源）")
    void resolveContextExposesModelSource() throws IOException {
        // 无源表但有文档 → 按文档反推（Node: allowDerived !== false，缺省即开启）
        QualityContext derived = quality.resolveContext(bare, snapshotBoundTo(null), null);
        assertThat(derived.modelSource()).isEqualTo("derived");
        assertThat(derived.model()).isNotNull();
        assertThat(derived.modelDerived()).isTrue();
        // 发布门禁显式关掉反推：反推出来的源表做摘要比对是自证式的，必然误报 G02
        assertThat(quality.resolveContext(bare, snapshotBoundTo(null), null, false).modelSource())
                .isEqualTo("none");
        assertThat(quality.resolveContext(bare, snapshotBoundTo(null), null, false).model()).isNull();
        assertThat(quality.resolveContext(bare, snapshotBoundTo(null), sourceModel("功能1")).modelSource())
                .isEqualTo("request");
        writeDraftSourceModel(sourceModel("功能1"));
        assertThat(quality.resolveContext(bare, snapshotBoundTo(MODEL_A_DIGEST), null).modelSource())
                .isEqualTo("draft");
        assertThat(quality.resolveContext(bare, snapshotBoundTo(MODEL_A_DIGEST), null).model()).isNotNull();
        assertThat(quality.resolveContext(bare, snapshotBoundTo(MODEL_A_DIGEST), null).modelDerived()).isFalse();
    }

    // ── 夹具 ──

    /** 重复 node id 的文档：G01 模板 schema 校验必报 5 条 error（Node 夹具同形）。 */
    private static ObjectNode duplicateIdDocument() {
        ObjectNode document = Json.obj();
        document.put("document_id", "gate-fixture-doc");
        document.put("document_version", "1.0.0");
        ArrayNode nodes = Json.arr();
        nodes.add(node("dup-node", "ROOT", "手机银行", "00000"));
        nodes.add(node("dup-node", "LEAF", "余额查询", "10001"));
        document.set("nodes", nodes);
        document.set("edges", Json.arr());
        return document;
    }

    private static ObjectNode node(String id, String type, String title, String funcId) {
        ObjectNode node = Json.obj();
        node.put("id", id);
        node.put("type", type);
        ObjectNode properties = Json.obj();
        properties.put("title", title);
        properties.put("func_id", funcId);
        node.set("properties", properties);
        return node;
    }

    /** 单 ROOT 节点快照；{@code boundDigest} 为 null 时不写 metadata。 */
    private static ObjectNode snapshotBoundTo(String boundDigest) {
        ObjectNode document = Json.obj();
        document.put("document_id", "t");
        ArrayNode nodes = Json.arr();
        ObjectNode node = Json.obj();
        node.put("id", "n1");
        node.put("type", "ROOT");
        ObjectNode properties = Json.obj();
        properties.put("title", "根");
        node.set("properties", properties);
        nodes.add(node);
        document.set("nodes", nodes);
        document.set("edges", Json.arr());
        if (boundDigest != null) {
            ObjectNode metadata = Json.obj();
            metadata.put("sourceDigest", boundDigest);
            document.set("metadata", metadata);
        }
        return document;
    }

    private static ObjectNode sourceModel(String name) {
        ObjectNode model = Json.obj();
        model.put("schema", 1);
        model.set("columns", Json.obj());
        ObjectNode row = Json.obj();
        row.put("funcId", "f1");
        row.put("name", name);
        row.put("parentId", "");
        row.put("rowStatus", "valid");
        ArrayNode rows = Json.arr();
        rows.add(row);
        model.set("rows", rows);
        ArrayNode headers = Json.arr();
        headers.add("功能ID");
        model.set("headers", headers);
        return model;
    }

    private void writeDraftSourceModel(ObjectNode model) throws IOException {
        Files.createDirectories(paths.assetStorageDir(BARE_ASSET).resolve("drafts"));
        Files.writeString(paths.draftSourceModel(BARE_ASSET),
                Json.writePretty(SourceModel.normalize(model)), StandardCharsets.UTF_8);
    }

    private void writeStagedSourceModel(ObjectNode model, String documentDigest) throws IOException {
        ObjectNode staged = Json.obj();
        staged.put("documentDigest", documentDigest);
        staged.put("stagedAt", "2026-01-01T00:00:00.000Z");
        staged.set("model", SourceModel.normalize(model));
        Files.createDirectories(paths.assetStorageDir(BARE_ASSET).resolve("drafts"));
        Files.writeString(paths.stagedSourceModel(BARE_ASSET), Json.writePretty(staged), StandardCharsets.UTF_8);
    }

    private AssetDefinition asset(String assetId) {
        ObjectNode record = Json.obj();
        record.put("assetId", assetId);
        record.put("name", assetId);
        return new AssetDefinition(assetId, assetId, "", "2026-01-01T00:00:00.000Z",
                paths.assetStorageDir(assetId), paths.manifest(assetId), paths.draft(assetId),
                paths.assetTemplate(assetId), record);
    }

    private static String templateFixture() throws IOException {
        try (InputStream stream = QualityPipelineServiceTest.class
                .getResourceAsStream("/fixtures/template.intent.v4.json")) {
            assertThat(stream).as("模板 fixture 应在测试 classpath 上").isNotNull();
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static List<ObjectNode> findingsWithSeverity(JsonNode report, String severity) {
        List<ObjectNode> matches = new ArrayList<>();
        for (JsonNode finding : report.path("findings")) {
            if (severity.equals(finding.path("severity").asText())) {
                matches.add((ObjectNode) finding);
            }
        }
        return matches;
    }

    private static List<String> codes(ArrayNode blockers) {
        List<String> values = new ArrayList<>();
        blockers.forEach(blocker -> values.add(blocker.get("code").asText()));
        return values;
    }

    private static List<Integer> counts(ArrayNode blockers) {
        List<Integer> values = new ArrayList<>();
        blockers.forEach(blocker -> values.add(blocker.get("count").asInt()));
        return values;
    }

    private static List<String> keys(JsonNode node) {
        List<String> names = new ArrayList<>();
        Iterator<String> iterator = node.fieldNames();
        iterator.forEachRemaining(names::add);
        return names;
    }
}
