package com.graphbuilder.core.quality;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 扫描引擎：图谱层确定性检查、finding 指纹稳定性、豁免过滤、报告形状。
 * 与 Node 侧 {@code tests/quality-scan.test.js} 同源。
 */
class QualityScanTest {

    private static final String SELF_LOOP_DOCUMENT = """
            {"nodes":[{"id":"n1","type":"FUNC","properties":{}}],
             "edges":[{"id":"e1","type":"related","source":"n1","target":"n1"}]}
            """;

    private static final String DISCONNECTED_DOCUMENT = """
            {"nodes":[{"id":"r","type":"ROOT","properties":{}},{"id":"x","type":"FUNC","properties":{}}],
             "edges":[]}
            """;

    private static QualityScan.Result scan(String document) {
        return QualityScan.scan(QualityScan.Options.of(null, Json.read(document), null));
    }

    private static QualityScan.Result scan(String document, List<String> ignoreRuleIds,
                                           List<String> ignoreFindingIds) {
        return QualityScan.scan(new QualityScan.Options(null, Json.read(document), null, "unit-asset", null,
                "2026-11-06T10:00:00.000Z", "qs-fixed", "request", false, false,
                ignoreRuleIds, ignoreFindingIds, null));
    }

    private static List<String> names(JsonNode node) {
        List<String> keys = new java.util.ArrayList<>();
        node.fieldNames().forEachRemaining(keys::add);
        return keys;
    }

    @Test
    @DisplayName("自环边 → 一条 G02 error finding（图谱层、阻断）")
    void selfLoopProducesStructuralDefect() {
        QualityScan.Result result = scan(SELF_LOOP_DOCUMENT);

        assertThat(result.findings()).hasSize(1);
        QualityFinding finding = result.findings().get(0);
        assertThat(finding.ruleId()).isEqualTo("G02");
        assertThat(finding.code()).isEqualTo("GRAPH_STRUCTURAL_DEFECT");
        assertThat(finding.layer()).isEqualTo("graph");
        assertThat(finding.severity()).isEqualTo("error");
        assertThat(finding.blocking()).isTrue();
        assertThat(finding.origin()).isEqualTo("deterministic");
        assertThat(finding.message()).contains("自环");
        assertThat(result.errorCount()).isEqualTo(1);
        assertThat(result.warningCount()).isZero();
    }

    @Test
    @DisplayName("ROOT 不可达节点 → G02，文案与 Node 侧一致")
    void unreachableNodeProducesStructuralDefect() {
        QualityScan.Result result = scan(DISCONNECTED_DOCUMENT);

        assertThat(result.findings()).hasSize(1);
        assertThat(result.findings().get(0).message()).isEqualTo("从 ROOT 沿 has_child 无法到达该节点");
    }

    @Test
    @DisplayName("finding 指纹为 qf- + sha1 前 16 位，且同一文档多次扫描稳定")
    void fingerprintIsStableAndWellFormed() {
        String first = scan(SELF_LOOP_DOCUMENT).findings().get(0).id();
        String second = scan(SELF_LOOP_DOCUMENT).findings().get(0).id();

        assertThat(first).matches("^qf-[0-9a-f]{16}$");
        assertThat(first).isEqualTo(second);
    }

    @Test
    @DisplayName("报告体键序与 Node 侧一致，schema=1")
    void reportKeepsContractShape() {
        ObjectNode report = scan(SELF_LOOP_DOCUMENT).report();

        assertThat(report.get("schema").asInt()).isEqualTo(1);
        assertThat(names(report))
                .containsExactly("schema", "scanId", "assetId", "scope", "generatedAt", "sourceDigest",
                        "modelSource", "modelDerived", "pendingDigest", "semanticDigest", "incremental",
                        "layers", "summary", "findings", "metrics", "score", "ignores", "changes");
        assertThat(report.path("summary").path("findingCount").asInt()).isEqualTo(1);
        assertThat(report.path("summary").path("byRule").path("G02").asInt()).isEqualTo(1);
        assertThat(report.path("summary").path("byLayer").path("graph").asInt()).isEqualTo(1);
        assertThat(report.path("layers").path("source").path("skipped").booleanValue()).isTrue();
        assertThat(report.path("layers").path("graph").path("skipped").booleanValue()).isFalse();
        assertThat(report.path("metrics").path("nodeCount").asInt()).isEqualTo(1);
        assertThat(report.path("score").path("grade").asText()).isNotEmpty();
    }

    @Test
    @DisplayName("finding 序列化不含 values 键（JS 侧 undefined 会被 JSON.stringify 丢掉）")
    void findingJsonOmitsUndefinedValues() {
        ObjectNode json = (ObjectNode) scan(SELF_LOOP_DOCUMENT).report().path("findings").get(0);

        assertThat(json.has("values")).isFalse();
        assertThat(json.has("enhance")).isTrue();
        assertThat(names(json)).containsExactly("id", "ruleId", "code", "layer", "category",
                "severity", "engine", "subject", "origin", "blocking", "title", "message", "suggestion",
                "target", "enhance", "rescan");
    }

    @Test
    @DisplayName("规则级豁免：finding 被移出活动清单，计入 ignoredByRule")
    void ruleIgnoreFiltersFindings() {
        QualityScan.Result result = scan(SELF_LOOP_DOCUMENT, List.of("G02"), List.of());

        assertThat(result.findings()).isEmpty();
        assertThat(result.report().path("summary").path("ignoredCount").asInt()).isEqualTo(1);
        assertThat(result.report().path("summary").path("ignoredByRule").path("G02").asInt()).isEqualTo(1);
        assertThat(result.report().path("summary").path("findingIgnoredCount").asInt()).isZero();
        assertThat(result.report().path("ignores").path("ruleIds")).hasSize(1);
    }

    @Test
    @DisplayName("finding 级豁免：按指纹命中，失配的指纹进 staleFindingIds")
    void findingIgnoreFiltersSingleFinding() {
        String findingId = scan(SELF_LOOP_DOCUMENT).findings().get(0).id();

        QualityScan.Result hit = scan(SELF_LOOP_DOCUMENT, List.of(), List.of(findingId));
        assertThat(hit.findings()).isEmpty();
        assertThat(hit.report().path("summary").path("findingIgnoredCount").asInt()).isEqualTo(1);
        assertThat(hit.report().path("ignores").path("staleFindingIds")).isEmpty();

        QualityScan.Result miss = scan(SELF_LOOP_DOCUMENT, List.of(), List.of("qf-0000000000000000"));
        assertThat(miss.findings()).hasSize(1);
        assertThat(miss.report().path("ignores").path("staleFindingIds")).hasSize(1);
    }

    @Test
    @DisplayName("没有源模型也没有文档时：两层都 skipped、score 为 null，但不抛异常")
    void emptyScanProducesSkippedLayers() {
        QualityScan.Result result = QualityScan.scan(QualityScan.Options.of(null, null, null));

        assertThat(result.findings()).isEmpty();
        assertThat(result.report().path("layers").path("source").path("skipped").booleanValue()).isTrue();
        assertThat(result.report().path("layers").path("graph").path("skipped").booleanValue()).isTrue();
        assertThat(result.report().path("layers").path("source").path("reason").asText())
                .isEqualTo("NO_SOURCE_MODEL");
        assertThat(result.report().get("score").isNull()).isTrue();
        assertThat(result.report().get("metrics").isNull()).isTrue();
        assertThat(result.report().path("modelSource").asText()).isEqualTo("none");
    }

    @Test
    @DisplayName("filterReport：按 severity / ruleId / layer 过滤并重算 summary")
    void filterReportNarrowsFindings() {
        ObjectNode report = scan(SELF_LOOP_DOCUMENT).report();

        assertThat(QualityScan.filterReport(report, List.of("error"), null, null)
                .path("findings")).hasSize(1);
        assertThat(QualityScan.filterReport(report, List.of("warning"), null, null)
                .path("findings")).isEmpty();
        assertThat(QualityScan.filterReport(report, null, List.of("G01"), null)
                .path("findings")).isEmpty();
        assertThat(QualityScan.filterReport(report, null, null, List.of("graph"))
                .path("findings")).hasSize(1);
        // 没有任何过滤条件时原样返回，不产生副本
        assertThat(QualityScan.filterReport(report, null, null, null)).isSameAs(report);
    }

    @Test
    @DisplayName("扫描结果按 层级 → 严重度 → ruleId → id 排序")
    void findingsAreSortedDeterministically() {
        JsonNode document = Json.read("""
                {"nodes":[{"id":"r","type":"ROOT","properties":{}},{"id":"x","type":"FUNC","properties":{}}],
                 "edges":[{"id":"e1","type":"related","source":"x","target":"x"}]}
                """);

        List<QualityFinding> findings = QualityScan
                .scan(QualityScan.Options.of(null, document, null)).findings();

        assertThat(findings).hasSize(2);
        assertThat(findings).allSatisfy(finding -> assertThat(finding.ruleId()).isEqualTo("G02"));
        assertThat(findings.get(0).id()).isLessThan(findings.get(1).id());
    }

    @Test
    @DisplayName("模板存在时 G01 会带上模板校验错误（取前 50 条）")
    void templateErrorsBecomeG01Findings() {
        JsonNode template = Json.read("""
                {
                  "template_id": "unit-test-template", "template_version": "1.0.0",
                  "name": "单元测试模板", "description": "用于扫描测试",
                  "origin": "custom", "parent_template_id": null,
                  "node_types": [{"type": "FUNC", "label": "功能",
                    "style": {"color": "#531dab", "shape": "rect"},
                    "fields": [{"key": "title", "label": "功能名", "type": "string",
                                "required": true, "default": ""}]}],
                  "edge_types": [],
                  "validation_rules": {"unique_node_ids": true, "unique_edge_ids": true,
                                       "no_orphan_edges": true, "allow_self_loop": false},
                  "metadata": {"created_at": "2026-01-01", "updated_at": "2026-01-01"},
                  "starter_graph": {"nodes": [], "edges": []}
                }
                """);
        JsonNode document = Json.read("{\"nodes\":[{\"id\":\"n1\",\"type\":\"FUNC\",\"properties\":{}}],\"edges\":[]}");

        QualityScan.Result result = QualityScan.scan(QualityScan.Options.of(null, document, template));

        assertThat(result.findings())
                .anySatisfy(finding -> {
                    assertThat(finding.ruleId()).isEqualTo("G01");
                    assertThat(finding.message()).contains("FIELD_REQUIRED");
                });
    }
}
