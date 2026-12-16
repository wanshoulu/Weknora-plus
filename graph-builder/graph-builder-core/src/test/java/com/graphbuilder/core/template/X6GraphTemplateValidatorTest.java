package com.graphbuilder.core.template;

import com.fasterxml.jackson.databind.JsonNode;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * X6 模板校验器（第二关校验）。错误码与 path 表达式是前端契约，逐条钉死。
 * 与 Node 侧 {@code tests/x6-graph-template-validator.test.js} 同源。
 */
class X6GraphTemplateValidatorTest {

    private static final String TEMPLATE = """
            {
              "template_id": "unit-test-template",
              "template_version": "1.0.0",
              "name": "单元测试模板",
              "description": "覆盖必填/枚举/数值范围/唯一约束的最小合法模板",
              "origin": "custom",
              "parent_template_id": null,
              "node_types": [
                {
                  "type": "FUNC",
                  "label": "功能",
                  "style": {"color": "#531dab", "shape": "rect"},
                  "fields": [
                    {"key": "title", "label": "功能名", "type": "string", "required": true, "default": ""},
                    {"key": "level", "label": "层级", "type": "enum", "required": true, "default": "leaf",
                     "options": ["root", "leaf"]},
                    {"key": "weight", "label": "权重", "type": "number", "required": false, "default": 0,
                     "constraints": {"min": 0, "max": 10}},
                    {"key": "func_id", "label": "功能号", "type": "string", "required": false, "default": "",
                     "constraints": {"unique": true}}
                  ]
                }
              ],
              "edge_types": [
                {
                  "type": "HAS_CHILD",
                  "label": "包含",
                  "style": {"color": "#999999"},
                  "source_types": ["FUNC"],
                  "target_types": ["FUNC"],
                  "fields": []
                }
              ],
              "validation_rules": {
                "unique_node_ids": true,
                "unique_edge_ids": true,
                "no_orphan_edges": true,
                "allow_self_loop": false
              },
              "metadata": {"created_at": "2026-01-01", "updated_at": "2026-01-01"},
              "starter_graph": {"nodes": [], "edges": []}
            }
            """;

    private static JsonNode template() {
        return Json.read(TEMPLATE);
    }

    private static String graph(String nodes, String edges) {
        return "{\"nodes\":[" + nodes + "],\"edges\":[" + edges + "]}";
    }

    private static String func(String id, String title, String level) {
        return "{\"id\":\"" + id + "\",\"type\":\"FUNC\",\"properties\":{\"title\":\"" + title
                + "\",\"level\":\"" + level + "\"}}";
    }

    private static String edge(String id, String source, String target) {
        return "{\"id\":\"" + id + "\",\"type\":\"HAS_CHILD\",\"source\":\"" + source
                + "\",\"target\":\"" + target + "\",\"properties\":{}}";
    }

    private static ValidationReport validate(String nodes, String edges) {
        return X6GraphTemplateValidator.validateGraph(template(), Json.read(graph(nodes, edges)));
    }

    @Test
    @DisplayName("最小合法模板自身校验通过")
    void templateIsValid() {
        assertThat(X6GraphTemplateValidator.validateTemplate(template()).valid()).isTrue();
    }

    @Test
    @DisplayName("两节点一边的合法图零错误零警告")
    void validGraphPasses() {
        ValidationReport report = validate(func("n1", "余额查询", "root") + "," + func("n2", "转账", "leaf"),
                edge("e1", "n1", "n2"));

        assertThat(report.valid()).isTrue();
        assertThat(report.getErrors()).isEmpty();
        assertThat(report.getWarnings()).isEmpty();
    }

    @Test
    @DisplayName("必填字段缺失 → FIELD_REQUIRED，path 指到具体属性")
    void missingRequiredFieldIsReported() {
        ValidationReport report = validate(
                "{\"id\":\"n1\",\"type\":\"FUNC\",\"properties\":{\"level\":\"root\"}}", "");

        assertThat(report.valid()).isFalse();
        assertThat(report.getErrors()).anySatisfy(issue -> {
            assertThat(issue.code()).isEqualTo("FIELD_REQUIRED");
            assertThat(issue.path()).isEqualTo("graph.nodes[0].properties.title");
        });
    }

    @Test
    @DisplayName("序列化形状：X6 的问题恒带 path，模板不是对象时 path 是空串而非缺键")
    void issuesSerializeWithPath() {
        // Node 侧 add(report, 'TEMPLATE_INVALID', '模板必须是对象', '') 显式传空串，
        // JSON.stringify 会保留 "path":""——与骨架校验器「整个键都没有」是两种形状
        ValidationReport report = X6GraphTemplateValidator.validateGraph(Json.read("[]"), Json.read("[]"));

        assertThat(report.hasCode("TEMPLATE_INVALID")).isTrue();
        assertThat(Json.write(Json.mapper().valueToTree(report.getErrors().get(0))))
                .isEqualTo("{\"code\":\"TEMPLATE_INVALID\",\"message\":\"模板必须是对象\",\"path\":\"\"}");
    }

    @Test
    @DisplayName("枚举取值越界 → ENUM_VALUE_INVALID")
    void invalidEnumValueIsReported() {
        ValidationReport report = validate(func("n1", "余额查询", "unknown-level"), "");

        assertThat(report.hasCode("ENUM_VALUE_INVALID")).isTrue();
    }

    @Test
    @DisplayName("数值超出 constraints.min/max → FIELD_RANGE_INVALID")
    void numberOutOfRangeIsReported() {
        ValidationReport report = validate(
                "{\"id\":\"n1\",\"type\":\"FUNC\",\"properties\":{\"title\":\"余额查询\",\"level\":\"root\",\"weight\":42}}",
                "");

        assertThat(report.hasCode("FIELD_RANGE_INVALID")).isTrue();
    }

    @Test
    @DisplayName("模板外属性 → PROPERTY_NOT_IN_SCHEMA")
    void unknownPropertyIsReported() {
        ValidationReport report = validate(
                "{\"id\":\"n1\",\"type\":\"FUNC\",\"properties\":{\"title\":\"余额查询\",\"level\":\"root\",\"extra\":\"x\"}}",
                "");

        assertThat(report.hasCode("PROPERTY_NOT_IN_SCHEMA")).isTrue();
    }

    @Test
    @DisplayName("unique 约束冲突 → FIELD_UNIQUE_CONFLICT")
    void uniqueConstraintConflictIsReported() {
        String nodes = "{\"id\":\"n1\",\"type\":\"FUNC\",\"properties\":{\"title\":\"A\",\"level\":\"root\",\"func_id\":\"F1\"}},"
                + "{\"id\":\"n2\",\"type\":\"FUNC\",\"properties\":{\"title\":\"B\",\"level\":\"leaf\",\"func_id\":\"F1\"}}";

        assertThat(validate(nodes, edge("e1", "n1", "n2")).hasCode("FIELD_UNIQUE_CONFLICT")).isTrue();
    }

    @Test
    @DisplayName("未知节点类型 → NODE_TYPE_UNKNOWN")
    void unknownNodeTypeIsReported() {
        ValidationReport report = validate("{\"id\":\"n1\",\"type\":\"UNKNOWN\",\"properties\":{}}", "");

        assertThat(report.hasCode("NODE_TYPE_UNKNOWN")).isTrue();
    }

    @Test
    @DisplayName("自环边 → SELF_LOOP_NOT_ALLOWED（validation_rules.allow_self_loop=false）")
    void selfLoopIsRejected() {
        ValidationReport report = validate(func("n1", "余额查询", "root"), edge("e1", "n1", "n1"));

        assertThat(report.hasCode("SELF_LOOP_NOT_ALLOWED")).isTrue();
    }

    @Test
    @DisplayName("端点不存在 → ORPHAN_EDGE（validation_rules.no_orphan_edges=true）")
    void orphanEdgeIsRejected() {
        ValidationReport report = validate(func("n1", "余额查询", "root"), edge("e1", "n1", "missing"));

        assertThat(report.hasCode("ORPHAN_EDGE")).isTrue();
    }

    @Test
    @DisplayName("孤立节点只给 warning，不影响 valid")
    void isolatedNodeIsWarningOnly() {
        ValidationReport report = validate(func("n1", "余额查询", "root"), "");

        assertThat(report.valid()).isTrue();
        assertThat(report.getWarnings()).anySatisfy(issue ->
                assertThat(issue.code()).isEqualTo("ISOLATED_NODE"));
    }

    @Test
    @DisplayName("模板非法时 validateGraph 直接复用模板报告，不再校验图")
    void invalidTemplateShortCircuitsGraphValidation() {
        com.fasterxml.jackson.databind.node.ObjectNode broken = Json.readObject(TEMPLATE);
        broken.remove("description");

        ValidationReport report = X6GraphTemplateValidator.validateGraph(broken,
                Json.read(graph(func("n1", "余额查询", "root"), "")));

        assertThat(report.valid()).isFalse();
        assertThat(report.hasCode("TEMPLATE_DESCRIPTION_REQUIRED")).isTrue();
    }

    @Test
    @DisplayName("assertGraph 失败抛 GRAPH_VALIDATION_FAILED，并携带 validation 载荷")
    void assertGraphThrowsWithValidationPayload() {
        assertThatThrownBy(() -> X6GraphTemplateValidator.assertGraph(template(),
                Json.read(graph(func("n1", "余额查询", "nope"), ""))))
                .isInstanceOf(GraphBuilderException.class)
                .satisfies(error -> {
                    GraphBuilderException exception = (GraphBuilderException) error;
                    assertThat(exception.code()).isEqualTo("GRAPH_VALIDATION_FAILED");
                    assertThat(exception.validation().get("errors")).isNotEmpty();
                });
    }

    @Test
    @DisplayName("报告序列化键序为 valid / errors / warnings，问题项为 code / message / path")
    void reportSerializesInContractOrder() {
        ValidationReport report = validate(func("n1", "余额查询", "nope"), "");

        assertThat(Json.write(Json.mapper().valueToTree(report)))
                .startsWith("{\"valid\":false,\"errors\":[{\"code\":")
                .contains("\"message\":")
                .contains("\"path\":");
    }

    @Test
    @DisplayName("生产模板 intent-graph-v4 全量通过校验（真实 fixture，非手写最小模板）")
    void productionTemplateValidatesClean() {
        JsonNode template = Json.read(fixture("fixtures/template.intent.v4.json"));

        ValidationReport report = X6GraphTemplateValidator.validateTemplate(template);
        assertThat(report.valid()).isTrue();
        assertThat(Json.write(Json.mapper().valueToTree(report)))
                .isEqualTo("{\"valid\":true,\"errors\":[],\"warnings\":[]}");

        // 结构口径与 Node 的 listTemplateLibrary 输出一致：4 类节点 / 4 类关系
        assertThat(template.path("node_types")).hasSize(4);
        assertThat(template.path("edge_types")).hasSize(4);
        assertThat(X6GraphTemplateValidator.describeConsumption(template).path("node_types"))
                .hasSize(4);
    }

    private static String fixture(String resource) {
        try (var stream = X6GraphTemplateValidatorTest.class.getClassLoader().getResourceAsStream(resource)) {
            if (stream == null) {
                throw new IllegalStateException("缺少测试 fixture：" + resource);
            }
            return new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (java.io.IOException error) {
            throw new java.io.UncheckedIOException(error);
        }
    }
}
