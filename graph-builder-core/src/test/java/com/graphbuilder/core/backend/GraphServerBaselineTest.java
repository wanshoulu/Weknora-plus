package com.graphbuilder.core.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 服务器基线还原对拍（{@code parity/dump-deploy.js} 的 F 段）。
 *
 * <p>这一段是「以库为准的增量」的地基：还原口径错一点，diff 就会把整库判成「全改」，
 * 而部署照跑不误——所以三个还原函数逐个对着 Node 的实跑产物比原文。
 * 覆盖的形态都是实测踩过的：HugeGraph 的 {@code biz_id} vs Neo4j 的顶点 id 反推、
 * valueMap 的 {@code [[...]]} 数组、elementMap 的对象端点、SceneText 的 seq 数值排序。
 *
 * <p>Node 侧行为基准见 {@code tests/graph-server-baseline.test.js}。
 */
@DisplayName("服务器基线还原：graph-server-baseline")
class GraphServerBaselineTest {

    private static JsonNode vertex(int index) {
        return DeployGolden.serverVertices().get(index);
    }

    private static JsonNode text(String value) {
        return Json.mapper().getNodeFactory().textNode(value);
    }

    @Test
    @DisplayName("场景占位符与 Node 同字面量（比对时靠它忽略 scenes 字段）")
    void scenePlaceholder() {
        assertThat(GraphServerBaseline.SCENE_PLACEHOLDER)
                .isEqualTo(DeployGolden.root().path("baseline").path("scenePlaceholder").asText());
        assertThat(GraphServerBaseline.EDGE_PROPERTY_KEYS)
                .containsExactly("confusable_note", "similarity", "difference");
    }

    @Test
    @DisplayName("endpointId：对象取 .id、数组逐层下探、字符串原样（不 trim）、其余空串")
    void endpointIdShapes() {
        ObjectNode actual = Json.obj();
        actual.put("string", GraphServerBaseline.endpointId(text("g:node:A")));
        actual.put("object", GraphServerBaseline.endpointId(Json.read("""
                { "id": "g:leaf:01", "label": "FunctionNode" }
                """)));
        actual.put("objectIdNull", GraphServerBaseline.endpointId(Json.read("""
                { "id": null, "label": "x" }
                """)));
        actual.put("objectNoId", GraphServerBaseline.endpointId(Json.read("""
                { "label": "x" }
                """)));
        actual.put("array", GraphServerBaseline.endpointId(Json.read("""
                [{ "id": "g:leaf:02" }]
                """)));
        actual.put("nestedArray", GraphServerBaseline.endpointId(Json.read("""
                [["g:leaf:03"]]
                """)));
        actual.put("emptyArray", GraphServerBaseline.endpointId(Json.read("[]")));
        actual.put("nullValue", GraphServerBaseline.endpointId(NullNode.getInstance()));
        actual.put("undefinedValue", GraphServerBaseline.endpointId(null));
        actual.put("number", GraphServerBaseline.endpointId(Json.mapper().getNodeFactory().numberNode(42)));
        actual.put("emptyString", GraphServerBaseline.endpointId(text("")));
        assertThat(Json.write(actual)).isEqualTo(DeployGolden.segment("baseline", "endpointId"));
    }

    @Test
    @DisplayName("顶点还原：biz_id 优先，其次从顶点 id 反推，再退回 func_id")
    void nodeFromVertex() {
        ObjectNode actual = Json.obj();
        actual.set("hugegraph", GraphServerBaseline.nodeFromHugeGraphVertex(vertex(0), null));
        actual.set("valueMapArrays", GraphServerBaseline.nodeFromHugeGraphVertex(vertex(1), null));
        actual.set("neo4jLeaf", GraphServerBaseline.nodeFromHugeGraphVertex(vertex(2), null));
        actual.set("leafTailOnly", GraphServerBaseline.nodeFromHugeGraphVertex(vertex(3), null));
        actual.set("neo4jTree", GraphServerBaseline.nodeFromHugeGraphVertex(vertex(4), null));
        actual.set("weirdId", GraphServerBaseline.nodeFromHugeGraphVertex(vertex(5), null));
        actual.set("typeFallback", GraphServerBaseline.nodeFromHugeGraphVertex(vertex(6), null));
        actual.set("defaultType", GraphServerBaseline.nodeFromHugeGraphVertex(vertex(7), null));
        actual.set("withScene", GraphServerBaseline.nodeFromHugeGraphVertex(vertex(8),
                GraphServerBaseline.SCENE_PLACEHOLDER));
        actual.set("withSceneNull", GraphServerBaseline.nodeFromHugeGraphVertex(vertex(8), null));
        actual.set("nameFallback", GraphServerBaseline.nodeFromHugeGraphVertex(Json.read("""
                { "id": "g:leaf:n", "biz_id": "LEAF:n", "node_type": "LEAF", "name": "用 name" }
                """), null));
        actual.set("emptyRaw", GraphServerBaseline.nodeFromHugeGraphVertex(Json.obj(), null));
        assertThat(Json.write(actual)).isEqualTo(DeployGolden.segment("baseline", "nodeFromVertex"));
    }

    @Test
    @DisplayName("边还原：端点换成业务键、只读回三项属性、端点缺失给 null")
    void edgeFromServerRows() {
        Map<String, String> idToDocId = DeployGolden.idToDocId();
        Map<String, String> idToNodeKey = DeployGolden.idToNodeKey();
        ArrayNode actual = Json.arr();
        for (JsonNode raw : DeployGolden.serverEdges()) {
            ObjectNode edge = GraphServerBaseline.edgeFromHugeGraph(raw, idToDocId, idToNodeKey);
            actual.add(edge == null ? NullNode.getInstance() : edge);
        }
        assertThat(Json.write(actual)).isEqualTo(DeployGolden.segment("baseline", "edgeFrom"));

        // 两张映射表都空时，端点原样透出（Node 的 keyOf 三级回落最后一级就是 vid）
        ArrayNode unmapped = Json.arr();
        for (JsonNode raw : DeployGolden.serverEdges()) {
            ObjectNode edge = GraphServerBaseline.edgeFromHugeGraph(raw, Map.of(), Map.of());
            unmapped.add(edge == null ? NullNode.getInstance() : edge);
        }
        assertThat(Json.write(unmapped)).isEqualTo(DeployGolden.segment("baseline", "edgeFromEmptyMaps"));
    }

    @Test
    @DisplayName("整图还原：场景占位、结构边过滤、素材按 seq 数值排序、leafKey 回落")
    void documentFromServer() {
        assertThat(Json.write(GraphServerBaseline.documentFromHugeGraph(DeployGolden.serverInput())))
                .isEqualTo(DeployGolden.segment("baseline", "documentFrom"));
        assertThat(Json.write(GraphServerBaseline.documentFromHugeGraph(Json.obj())))
                .isEqualTo(DeployGolden.segment("baseline", "documentFromEmpty"));
        assertThat(Json.write(GraphServerBaseline.documentFromHugeGraph(null)))
                .isEqualTo(DeployGolden.segment("baseline", "documentFromNoArgs"));
    }

    @Test
    @DisplayName("leafKey 回落：func_id 查不到时，顶点 id 尾段是纯数字才算功能号")
    void documentFromLeafKeyFallback() {
        ObjectNode input = Json.obj();
        input.set("vertices", Json.read("""
                [{ "id": "g:leaf:03000009", "biz_id": "LEAF:hash", "node_type": "LEAF" }]
                """));
        input.set("edges", Json.arr());
        input.set("scenes", Json.arr());
        input.set("sceneTexts", Json.read("""
                [{ "id": "g:st:x:0:alias:0", "leaf_ref": "g:leaf:03000009", "scene_ref": "", "text_kind": "alias", "text": "尾段是数字" }]
                """));
        assertThat(Json.write(GraphServerBaseline.documentFromHugeGraph(input)))
                .isEqualTo(DeployGolden.segment("baseline", "documentFromLeafKeyFallback"));
    }

    @Test
    @DisplayName("标量归一：str / arr / num 的三条口径（数组拆包、非有限值归零）")
    void scalarNormalization() {
        assertThat(GraphServerBaseline.str(text("  甲  "))).isEqualTo("甲");
        assertThat(GraphServerBaseline.str(Json.read("[\"  乙  \"]"))).isEqualTo("乙");
        assertThat(GraphServerBaseline.str(Json.read("[]"))).isEmpty();
        assertThat(GraphServerBaseline.str(Json.mapper().getNodeFactory().numberNode(7))).isEmpty();
        assertThat(GraphServerBaseline.str(null)).isEmpty();

        assertThat(Json.write(GraphServerBaseline.arr(Json.read("[[\"甲\", \"乙\"]]"))))
                .isEqualTo("[\"甲\",\"乙\"]");
        assertThat(Json.write(GraphServerBaseline.arr(Json.read("[\"甲\", 3, null]"))))
                .isEqualTo("[\"甲\",\"3\",\"null\"]");
        assertThat(Json.write(GraphServerBaseline.arr(text("不是数组")))).isEqualTo("[]");

        assertThat(GraphServerBaseline.num(Json.read("[\"3\"]"))).isEqualTo(3d);
        assertThat(GraphServerBaseline.num(Json.read("[\"x\"]"))).isZero();
        assertThat(GraphServerBaseline.num(Json.read("[]"))).isZero();
        assertThat(GraphServerBaseline.num(null)).isZero();
    }
}
