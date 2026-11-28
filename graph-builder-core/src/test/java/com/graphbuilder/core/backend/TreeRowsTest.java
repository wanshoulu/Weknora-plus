package com.graphbuilder.core.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 行构建的三段对拍（{@code parity/dump-deploy.js} 的 A / B / C 段）：树行、场景元数据行、向量行。
 *
 * <p>比的是 {@code JSON.stringify} 原文而不是逐字段断言：这三个函数的产物<b>键序即契约</b>
 * （两个图后端按同一份行写库，闭合校验按同一份行推期望值），键序变了 golden 就对不上。
 *
 * <p>Node 侧的行为基准见 {@code tests/graph-backend-rows.test.js}；本类覆盖的场景是它的超集
 * （补了模板边属性白名单、未纳管边类型、锚点回落、{@code toFixed(6)} 精度这几组）。
 */
@DisplayName("行构建：buildTreeRows / buildSceneRows / buildVectorRows*")
class TreeRowsTest {

    private static final String GRAPH_ID = DeployGolden.GRAPH_ID;

    private static final ObjectNode TEMPLATE = DeployGolden.template();

    private static ArrayNode array(JsonNode... items) {
        ArrayNode node = Json.arr();
        for (JsonNode item : items) {
            node.add(item);
        }
        return node;
    }

    /** 只有若干节点的文档（{@code edges} 为空）。 */
    private static ObjectNode doc(JsonNode... nodes) {
        return DeployGolden.sceneDoc(array(nodes));
    }

    /** 按 {@code scenes} 原文形态覆盖的场景节点；{@code raw} 为 null 表示不带该键。 */
    private static ObjectNode sceneNode(String id, String raw) {
        ObjectNode properties = raw == null ? Json.obj() : DeployGolden.overrides("scenes", raw);
        return DeployGolden.sceneNode(id, properties);
    }

    private static ObjectNode bareNode(String id, String type, String scenesRaw) {
        ObjectNode properties = Json.obj();
        if (scenesRaw != null) {
            properties.put("scenes", scenesRaw);
        }
        ObjectNode node = Json.obj();
        node.put("id", id);
        node.put("type", type);
        node.set("properties", properties);
        return node;
    }

    // ── A. buildTreeRows ──

    private void assertTreeRows(String name, JsonNode document, String graphId, JsonNode template) {
        assertThat(Json.write(TreeRows.buildTreeRows(document, graphId, template).toJson()))
                .as("treeRows.%s", name)
                .isEqualTo(DeployGolden.segment("treeRows", name));
    }

    @Test
    @DisplayName("确定性 id、层级计数、边跳过：有模板 / 无模板 / 短 graphId")
    void treeRowsBasics() {
        assertTreeRows("noTemplate", DeployGolden.treeDoc(), GRAPH_ID, null);
        assertTreeRows("withTemplate", DeployGolden.treeDoc(), GRAPH_ID, TEMPLATE);
        assertTreeRows("shortGraphId", DeployGolden.treeDoc(), "g1", TEMPLATE);
        assertTreeRows("nullTemplate", DeployGolden.treeDoc(), GRAPH_ID, null);
    }

    @Test
    @DisplayName("空文档 / 缺 nodes,edges / document 为 null 都不抛，各计数归零")
    void treeRowsDegenerateInput() {
        ObjectNode empty = Json.obj();
        empty.set("nodes", Json.arr());
        empty.set("edges", Json.arr());
        assertTreeRows("emptyDocument", empty, GRAPH_ID, TEMPLATE);
        assertTreeRows("missingArrays", Json.obj(), GRAPH_ID, TEMPLATE);
        assertTreeRows("nullDocument", null, GRAPH_ID, TEMPLATE);
    }

    @Test
    @DisplayName("未纳管边类型静默跳过：既不进任何行，也不产生跳过计数")
    void treeRowsUnknownEdgeTypes() {
        assertTreeRows("onlyUnknownEdges", Json.read("""
                {
                  "nodes": [
                    { "id": "a", "type": "LEAF", "properties": { "func_id": "1" } },
                    { "id": "b", "type": "LEAF", "properties": { "func_id": "2" } }
                  ],
                  "edges": [
                    { "source": "a", "target": "b", "type": "related_to" },
                    { "source": "a", "target": "b", "type": "whatever", "properties": { "confusable_note": "n" } }
                  ]
                }
                """), GRAPH_ID, TEMPLATE);
        assertTreeRows("unknownNodeType", Json.read("""
                { "nodes": [ { "id": "u1", "type": "WEIRD", "properties": { "title": "异形" } } ], "edges": [] }
                """), GRAPH_ID, TEMPLATE);
    }

    @Test
    @DisplayName("端点缺失：has_child 计 edgeSkipped，横切关系按类型计 relationSkipped，互不污染")
    void treeRowsMissingEndpoints() {
        assertTreeRows("bothEndpointsMissing", Json.read("""
                {
                  "nodes": [ { "id": "a", "type": "LEAF", "properties": { "func_id": "1" } } ],
                  "edges": [
                    { "source": "x", "target": "a", "type": "has_child" },
                    { "source": "a", "target": "y", "type": "has_child" },
                    { "source": "x", "target": "a", "type": "same_as" },
                    { "source": "a", "target": "y", "type": "confusable_with" }
                  ]
                }
                """), GRAPH_ID, TEMPLATE);
    }

    @Test
    @DisplayName("边属性白名单：same_as 恒定裸奔，confusable_with 按模板裁剪并逐键计数")
    void treeRowsEdgeProperties() {
        assertTreeRows("sameAsNeverCarriesProps", Json.read("""
                {
                  "nodes": [
                    { "id": "a", "type": "LEAF", "properties": { "func_id": "1" } },
                    { "id": "b", "type": "LEAF", "properties": { "func_id": "2" } }
                  ],
                  "edges": [{ "source": "a", "target": "b", "type": "same_as", "properties": { "relation_category": "semantic", "weight": 2, "scene": "#x" } }]
                }
                """), GRAPH_ID, TEMPLATE);
        assertTreeRows("confusablePropsAllValid", Json.read("""
                {
                  "nodes": [
                    { "id": "a", "type": "LEAF", "properties": { "func_id": "1" } },
                    { "id": "b", "type": "LEAF", "properties": { "func_id": "2" } }
                  ],
                  "edges": [{ "source": "a", "target": "b", "type": "confusable_with", "properties": { "relation_category": "semantic", "confusable_note": "口径不同", "status": "active", "weight": 2, "scene": "#x", "evidence": "来源", "condition": "前提", "owner": "张三", "version": "v1" } }]
                }
                """), GRAPH_ID, TEMPLATE);
        assertTreeRows("confusablePropFiltering", Json.read("""
                {
                  "nodes": [
                    { "id": "a", "type": "LEAF", "properties": { "func_id": "1" } },
                    { "id": "b", "type": "LEAF", "properties": { "func_id": "2" } }
                  ],
                  "edges": [{ "source": "a", "target": "b", "type": "confusable_with", "properties": { "confusable_note": "", "similarity": 0.5, "difference": null, "relation_category": "not-an-option", "evidence": [] } }]
                }
                """), GRAPH_ID, TEMPLATE);
        assertTreeRows("repeatedRelationEdges", Json.read("""
                {
                  "nodes": [
                    { "id": "a", "type": "LEAF", "properties": { "func_id": "1" } },
                    { "id": "b", "type": "LEAF", "properties": { "func_id": "2" } }
                  ],
                  "edges": [
                    { "source": "a", "target": "b", "type": "confusable_with", "properties": { "confusable_note": "一" } },
                    { "source": "b", "target": "a", "type": "confusable_with", "properties": { "confusable_note": "二", "similarity": 0.3 } }
                  ]
                }
                """), GRAPH_ID, TEMPLATE);
    }

    @Test
    @DisplayName("leafRows 的 title 与 props.name 同源；LEAF 用 leafNodeId、其余用 treeNodeId")
    void treeRowsIdShapes() {
        TreeRows.TreeResult tree = TreeRows.buildTreeRows(DeployGolden.treeDoc(), GRAPH_ID, TEMPLATE);
        JsonNode leafRow = tree.leafRows().get(0);
        assertThat(leafRow.path("cypherId").asText()).isEqualTo(GRAPH_ID + ":leaf:10002");
        assertThat(leafRow.path("title").asText()).isEqualTo("余额查询");
        assertThat(leafRow.path("name").asText()).isEqualTo("余额查询");
        assertThat(leafRow.path("docId").asText()).isEqualTo("n-leaf");
        // 无 func_id 的 LEAF：leafKey 回落到文档节点 id
        assertThat(tree.leafRows().get(1).path("cypherId").asText())
                .isEqualTo(GRAPH_ID + ":leaf:LEAF:nofunc");
        assertThat(tree.cypherIdByDocId()).containsEntry("n-cat", GRAPH_ID + ":node:n-cat");
    }

    // ── B. buildSceneRows ──

    private void assertSceneRows(String name, JsonNode document, String graphId) {
        assertThat(Json.write(TreeRows.buildSceneRows(document, graphId).toJson()))
                .as("sceneRows.%s", name)
                .isEqualTo(DeployGolden.segment("sceneRows", name));
    }

    @Test
    @DisplayName("字段白名单本身：三块、键序即输出序（新增字段必须登记，否则计入 unknown）")
    void sceneMetaSections() {
        assertThat(Json.write(TreeRows.sectionsJson()))
                .isEqualTo(DeployGolden.segment("sceneRows", "sections"));
        assertThat(TreeRows.SCENE_META_SECTIONS.keySet())
                .containsExactly("semantic_definition", "retrieval_profile", "execution_binding");
        assertThat(TreeRows.SCENE_META_SCENE_TYPES).containsExactlyInAnyOrder("LEAF", "CATEGORY", "DOMAIN");
    }

    @Test
    @DisplayName("三块全覆盖：空白值不写、false 照写、字符串列表逐项 trim 并滤空")
    void sceneRowsValueNormalization() {
        assertSceneRows("full", doc(DeployGolden.sceneNode()), GRAPH_ID);
        assertSceneRows("emptyValues", doc(sceneNode(null, DeployGolden.scenesText("emptyValues"))), GRAPH_ID);
        assertSceneRows("booleanTrue", doc(sceneNode(null, DeployGolden.scenesText("booleanTrue"))), GRAPH_ID);
        assertSceneRows("multiScene", doc(sceneNode(null, DeployGolden.scenesText("multiScene"))), GRAPH_ID);
    }

    @Test
    @DisplayName("未纳管字段进 unknown（部署时告警，防静默丢字段）")
    void sceneRowsUnknownKeys() {
        assertSceneRows("unknownKeys", doc(sceneNode(null, DeployGolden.scenesText("unknownKeys"))), GRAPH_ID);
    }

    @Test
    @DisplayName("缺 scene_type / 场景为 null / 只有空白 scene_type：整条跳过但仍占住 sceneIndex")
    void sceneRowsSkippedScenes() {
        assertSceneRows("missingSceneType", doc(sceneNode(null, DeployGolden.scenesText("missingSceneType"))),
                GRAPH_ID);
    }

    @Test
    @DisplayName("scenes 属性形态：非法 JSON / 非字符串 / 非数组 / 前导空白 / 缺键")
    void sceneRowsRawShapes() {
        assertSceneRows("brokenJson", doc(sceneNode(null, "[broken")), GRAPH_ID);
        ObjectNode notAString = DeployGolden.sceneNode();
        ((ObjectNode) notAString.get("properties")).set("scenes", DeployGolden.sceneFixture("full"));
        assertSceneRows("notAString", doc(notAString), GRAPH_ID);
        assertSceneRows("jsonObject", doc(sceneNode(null, "{\"scene_type\":\"QUERY\"}")), GRAPH_ID);
        assertSceneRows("leadingSpace", doc(sceneNode(null, "  " + DeployGolden.scenesText("full"))), GRAPH_ID);
        // golden 里是 { scenes: undefined }：Object.assign 会把键覆盖成 undefined，等价于不带该键
        ObjectNode noScenes = DeployGolden.sceneNode();
        ((ObjectNode) noScenes.get("properties")).remove("scenes");
        assertSceneRows("noScenesKey", doc(noScenes), GRAPH_ID);
    }

    @Test
    @DisplayName("承载类型只有 LEAF/CATEGORY/DOMAIN；ROOT 上的场景一律不读")
    void sceneRowsNodeTypes() {
        assertSceneRows("rootNode", doc(bareNode("R1", "ROOT", DeployGolden.scenesText("full"))), GRAPH_ID);
        // C1 带 func_id（leafKey 用功能号），D1 不带（leafKey 回落到文档节点 id）
        ObjectNode category = bareNode("C1", "CATEGORY", DeployGolden.scenesText("booleanTrue"));
        ((ObjectNode) category.get("properties")).put("func_id", "F6");
        assertSceneRows("categoryAndDomain", doc(
                category,
                bareNode("D1", "DOMAIN", DeployGolden.scenesText("booleanTrue"))), GRAPH_ID);
    }

    @Test
    @DisplayName("无 func_id 时 leafKey 回落到文档节点 id；多节点的 fields 是全局累加")
    void sceneRowsLeafKeyAndAccumulation() {
        assertSceneRows("noFuncId", doc(DeployGolden.sceneNode(null, DeployGolden.overrides("func_id", "   "))),
                GRAPH_ID);
        assertSceneRows("mixedNodes", doc(
                DeployGolden.sceneNode(),
                DeployGolden.sceneNode("LEAF:scene2",
                        DeployGolden.overrides("func_id", "F002", "scenes", DeployGolden.scenesText("booleanTrue"))),
                bareNode("R1", "ROOT", DeployGolden.scenesText("full"))), GRAPH_ID);
    }

    @Test
    @DisplayName("空文档 / null 文档：fields 仍按白名单铺满 0（闭合校验要逐字段比）")
    void sceneRowsDegenerateInput() {
        assertSceneRows("emptyDocument", doc(), GRAPH_ID);
        assertSceneRows("nullDocument", null, GRAPH_ID);
        assertSceneRows("shortGraphId", doc(DeployGolden.sceneNode()), "g1");
    }

    @Test
    @DisplayName("normalizeSceneMetaValue 的三条口径：string / string_list / boolean，其余一律无效")
    void normalizeSceneMetaValue() {
        assertThat(TreeRows.normalizeSceneMetaValue("string", text("  甲  "))).isEqualTo(text("甲"));
        assertThat(TreeRows.normalizeSceneMetaValue("string", text("   "))).isNull();
        assertThat(TreeRows.normalizeSceneMetaValue("string", Json.mapper().getNodeFactory().numberNode(7))).isNull();
        assertThat(TreeRows.normalizeSceneMetaValue("string_list", Json.read("[\" 甲 \", \"\", 3]")))
                .isEqualTo(Json.read("[\"甲\"]"));
        assertThat(TreeRows.normalizeSceneMetaValue("string_list", Json.read("[]"))).isNull();
        assertThat(TreeRows.normalizeSceneMetaValue("string_list", text("不是数组"))).isNull();
        assertThat(TreeRows.normalizeSceneMetaValue("boolean",
                Json.mapper().getNodeFactory().booleanNode(false)))
                .isEqualTo(Json.mapper().getNodeFactory().booleanNode(false));
        assertThat(TreeRows.normalizeSceneMetaValue("boolean", text("false"))).isNull();
        assertThat(TreeRows.normalizeSceneMetaValue("whatever", text("x"))).isNull();
    }

    // ── C. buildVectorRows / buildVectorRowsWithAnchors ──

    private static TreeRows.TreeResult tree() {
        return TreeRows.buildTreeRows(DeployGolden.treeDoc(), GRAPH_ID, TEMPLATE);
    }

    @Test
    @DisplayName("旧通道：按 leafKey 拼 id、seq 递增、embedding 截断 6 位")
    void vectorRowsLegacy() {
        assertThat(Json.write(TreeRows.buildVectorRows(DeployGolden.embedded(), GRAPH_ID)))
                .isEqualTo(DeployGolden.segment("vectorRows", "legacy"));
        assertThat(Json.write(TreeRows.buildVectorRows(Json.arr(), GRAPH_ID)))
                .isEqualTo(DeployGolden.segment("vectorRows", "emptyLegacy"));
    }

    @Test
    @DisplayName("锚点通道：Map 与对象两种入参等价，映射缺失时回落 leafNodeId")
    void vectorRowsWithAnchors() {
        TreeRows.TreeResult tree = tree();
        assertThat(Json.write(TreeRows.buildVectorRowsWithAnchors(DeployGolden.embedded(), GRAPH_ID,
                tree.cypherIdByDocId())))
                .isEqualTo(DeployGolden.segment("vectorRows", "withAnchorsMap"));
        assertThat(Json.write(TreeRows.buildVectorRowsWithAnchors(DeployGolden.embedded(), GRAPH_ID,
                tree.toJson().get("cypherIdByDocId"))))
                .isEqualTo(DeployGolden.segment("vectorRows", "withAnchorsObject"));
        assertThat(Json.write(TreeRows.buildVectorRowsWithAnchors(DeployGolden.embedded(), GRAPH_ID, Json.obj())))
                .isEqualTo(DeployGolden.segment("vectorRows", "withAnchorsEmpty"));
        assertThat(Json.write(TreeRows.buildVectorRowsWithAnchors(DeployGolden.embedded(), GRAPH_ID,
                (Map<String, String>) null)))
                .isEqualTo(DeployGolden.segment("vectorRows", "withAnchorsNull"));
        assertThat(Json.write(TreeRows.buildVectorRowsWithAnchors(DeployGolden.embedded(), GRAPH_ID,
                Map.of("n-leaf", "custom:leaf:10002"))))
                .isEqualTo(DeployGolden.segment("vectorRows", "withAnchorsPartial"));
        assertThat(Json.write(TreeRows.buildVectorRowsWithAnchors(Json.arr(), GRAPH_ID, tree.cypherIdByDocId())))
                .isEqualTo(DeployGolden.segment("vectorRows", "emptyAnchors"));
    }

    @Test
    @DisplayName("seq 的计数键是 leafKey:sceneIndex:kind，与锚点无关（跨锚点也连续编号）")
    void vectorRowsSeqAcrossAnchors() {
        JsonNode embedded = Json.read("""
                [
                  { "leafId": "a", "leafKey": "K", "leafTitle": "t", "funcId": "K", "menu": "", "sceneIndex": 0, "sceneType": "Q", "kind": "alias", "text": "1", "embedding": [0] },
                  { "leafId": "b", "leafKey": "K", "leafTitle": "t", "funcId": "K", "menu": "", "sceneIndex": 0, "sceneType": "Q", "kind": "alias", "text": "2", "embedding": [0] },
                  { "leafId": "b", "leafKey": "K", "leafTitle": "t", "funcId": "K", "menu": "", "sceneIndex": 1, "sceneType": "Q", "kind": "alias", "text": "3", "embedding": [0] }
                ]
                """);
        assertThat(Json.write(TreeRows.buildVectorRowsWithAnchors(embedded, GRAPH_ID,
                Map.of("a", "anchor:a", "b", "anchor:b"))))
                .isEqualTo(DeployGolden.segment("vectorRows", "seqAcrossAnchors"));
    }

    @Test
    @DisplayName("embedding 精度：Number(Number(v).toFixed(6))，整值与 -0 都按 JSON.stringify 口径")
    void vectorRowsPrecision() {
        JsonNode embedded = Json.read("""
                [{ "leafId": "n", "leafKey": "K", "leafTitle": "t", "funcId": "K", "menu": "", "sceneIndex": 0, "sceneType": "Q", "kind": "alias", "text": "x", "embedding": [0.1234565, 0.1234575, -0.0000005, 1e-9, 3, -2.5, 123456.7891234] }]
                """);
        assertThat(Json.write(TreeRows.buildVectorRows(embedded, GRAPH_ID)))
                .isEqualTo(DeployGolden.segment("vectorRows", "precision"));
    }

    @Test
    @DisplayName("素材缺 embedding 数组时省略该字段（增量未重算行复用库内旧向量）")
    void vectorRowsOmitMissingEmbedding() {
        JsonNode rows = TreeRows.buildVectorRows(Json.read("""
                [{ "leafKey": "K", "sceneIndex": 0, "kind": "alias" }]
                """), GRAPH_ID);
        assertThat(rows.get(0).has("embedding")).isFalse();
        assertThat(rows.get(0).get("textId").asText()).isNotEmpty();
    }

    private static JsonNode text(String value) {
        return Json.mapper().getNodeFactory().textNode(value);
    }
}
