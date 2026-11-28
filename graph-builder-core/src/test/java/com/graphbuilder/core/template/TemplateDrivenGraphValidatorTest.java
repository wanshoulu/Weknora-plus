package com.graphbuilder.core.template;

import com.fasterxml.jackson.databind.JsonNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 骨架校验（第一关）：只管结构，不管字段级约束（那是 X6 校验器的职责）。 */
class TemplateDrivenGraphValidatorTest {

    private static final JsonNode TEMPLATE = Json.read("""
            {
              "node_types": [{"type": "FUNC"}, {"type": "ROOT"}],
              "edge_types": [{"type": "HAS_CHILD"}],
              "validation_rules": {"allow_self_loop": false}
            }
            """);

    private static ValidationReport validate(String document) {
        return TemplateDrivenGraphValidator.validate(Json.read(document), TEMPLATE);
    }

    @Test
    @DisplayName("合法骨架通过")
    void validDocumentPasses() {
        ValidationReport report = validate("""
                {"nodes":[{"id":"n1","type":"ROOT","properties":{}},{"id":"n2","type":"FUNC","properties":{}}],
                 "edges":[{"id":"e1","type":"HAS_CHILD","source":"n1","target":"n2"}]}
                """);

        assertThat(report.valid()).isTrue();
        assertThat(report.getWarnings()).isEmpty();
    }

    @Test
    @DisplayName("文档不是对象 → GEN_DOC_NOT_OBJECT")
    void nonObjectDocumentIsRejected() {
        assertThat(TemplateDrivenGraphValidator.validate(Json.read("[]"), TEMPLATE).hasCode("GEN_DOC_NOT_OBJECT"))
                .isTrue();
    }

    @Test
    @DisplayName("nodes/edges 不是数组 → GEN_NODES_EDGES_ARRAY")
    void nonArrayChildrenAreRejected() {
        assertThat(validate("{\"nodes\":{},\"edges\":[]}").hasCode("GEN_NODES_EDGES_ARRAY")).isTrue();
    }

    @Test
    @DisplayName("节点缺 id/type → GEN_NODE_INVALID；未知类型 → GEN_NODE_UNKNOWN_TYPE")
    void nodeShapeIsChecked() {
        assertThat(validate("{\"nodes\":[{\"type\":\"FUNC\"}],\"edges\":[]}").hasCode("GEN_NODE_INVALID")).isTrue();
        assertThat(validate("{\"nodes\":[{\"id\":\"n1\",\"type\":\"NOPE\"}],\"edges\":[]}")
                .hasCode("GEN_NODE_UNKNOWN_TYPE")).isTrue();
    }

    @Test
    @DisplayName("节点 id 重复 → GEN_NODE_ID_DUP")
    void duplicateNodeIdIsRejected() {
        assertThat(validate("""
                {"nodes":[{"id":"n1","type":"FUNC"},{"id":"n1","type":"FUNC"}],"edges":[]}
                """).hasCode("GEN_NODE_ID_DUP")).isTrue();
    }

    @Test
    @DisplayName("properties 不是对象 → GEN_NODE_PROPERTIES_INVALID")
    void invalidPropertiesTypeIsRejected() {
        assertThat(validate("{\"nodes\":[{\"id\":\"n1\",\"type\":\"FUNC\",\"properties\":[]}],\"edges\":[]}")
                .hasCode("GEN_NODE_PROPERTIES_INVALID")).isTrue();
    }

    @Test
    @DisplayName("边缺字段 → GEN_EDGE_INVALID；未知类型 → GEN_EDGE_UNKNOWN_TYPE；重复 id → GEN_EDGE_ID_DUP")
    void edgeShapeIsChecked() {
        assertThat(validate("{\"nodes\":[],\"edges\":[{\"id\":\"e1\"}]}").hasCode("GEN_EDGE_INVALID")).isTrue();
        assertThat(validate("""
                {"nodes":[{"id":"n1","type":"FUNC"},{"id":"n2","type":"FUNC"}],
                 "edges":[{"id":"e1","type":"NOPE","source":"n1","target":"n2"}]}
                """).hasCode("GEN_EDGE_UNKNOWN_TYPE")).isTrue();
        assertThat(validate("""
                {"nodes":[{"id":"n1","type":"FUNC"},{"id":"n2","type":"FUNC"}],
                 "edges":[{"id":"e1","type":"HAS_CHILD","source":"n1","target":"n2"},
                          {"id":"e1","type":"HAS_CHILD","source":"n2","target":"n1"}]}
                """).hasCode("GEN_EDGE_ID_DUP")).isTrue();
    }

    @Test
    @DisplayName("自环边 → GEN_EDGE_SELF_LOOP；端点缺失 → GEN_EDGE_ENDPOINT_MISSING")
    void edgeTopologyIsChecked() {
        assertThat(validate("""
                {"nodes":[{"id":"n1","type":"FUNC"}],
                 "edges":[{"id":"e1","type":"HAS_CHILD","source":"n1","target":"n1"}]}
                """).hasCode("GEN_EDGE_SELF_LOOP")).isTrue();
        assertThat(validate("""
                {"nodes":[{"id":"n1","type":"FUNC"}],
                 "edges":[{"id":"e1","type":"HAS_CHILD","source":"n1","target":"ghost"}]}
                """).hasCode("GEN_EDGE_ENDPOINT_MISSING")).isTrue();
    }

    @Test
    @DisplayName("序列化形状：GEN_* 问题只有 {code,message}，Node 的这个校验器不产出 path 键")
    void issuesSerializeWithoutPath() {
        ValidationReport report = validate("""
                {"nodes":[{"id":"n1","type":"NOPE"}],
                 "edges":[{"id":"e1","type":"HAS_CHILD","source":"n1","target":"ghost"}]}
                """);

        // 定位信息已经写在 message 前缀里（nodes[0] / edges[0]），因此不需要 path；
        // 带 path 的是第二关 X6GraphTemplateValidator，前端按形状区分两关来源
        assertThat(Json.write(Json.mapper().valueToTree(report))).isEqualTo(
                "{\"valid\":false,\"errors\":["
                        + "{\"code\":\"GEN_NODE_UNKNOWN_TYPE\",\"message\":\"nodes[0]: 未知节点类型 NOPE\"},"
                        + "{\"code\":\"GEN_EDGE_ENDPOINT_MISSING\",\"message\":\"edges[0]: 端点不存在 n1 → ghost\"}],"
                        + "\"warnings\":[]}");

        // 告警同口径
        assertThat(Json.write(Json.mapper().valueToTree(validate("{\"nodes\":[],\"edges\":[]}")))).isEqualTo(
                "{\"valid\":true,\"errors\":[],\"warnings\":"
                        + "[{\"code\":\"GEN_WARN_EMPTY_GRAPH\",\"message\":\"图谱为空（0 节点）\"}]}");
    }

    @Test
    @DisplayName("空图只给 warning（GEN_WARN_EMPTY_GRAPH），不阻断")
    void emptyGraphWarnsOnly() {
        ValidationReport report = validate("{\"nodes\":[],\"edges\":[]}");

        assertThat(report.valid()).isTrue();
        assertThat(report.getWarnings()).anySatisfy(issue ->
                assertThat(issue.code()).isEqualTo("GEN_WARN_EMPTY_GRAPH"));
    }
}
