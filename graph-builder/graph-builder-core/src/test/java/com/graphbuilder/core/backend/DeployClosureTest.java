package com.graphbuilder.core.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 闭合校验对拍（{@code parity/dump-deploy.js} 的 E 段）：期望值推导 + 判定矩阵。
 *
 * <p>两套夹具与 dump 脚本一一对应：
 * <ul>
 *   <li><b>clean</b>：无跳过、无未纳管边类型 → 跑「闭合成功」与各单点失败（一次只坏一处）；</li>
 *   <li><b>messy</b>：{@link DeployGolden#treeDoc()}（有 edgeSkipped / relationSkipped /
 *       未纳管边）→ 跑 integrity 类失败与 warnings。</li>
 * </ul>
 *
 * <p>失败文案是<b>面向运维的中文串</b>，会原样进部署进度与审计日志，因此逐字比对整份产物
 * （含 {@code expected} / {@code actual} 回显，键序也在契约内）。
 *
 * <p>Node 侧行为基准见 {@code tests/graph-backend-closure.test.js}。
 */
@DisplayName("闭合校验：buildExpectedClosure / evaluateClosure")
class DeployClosureTest {

    private static final String GRAPH_ID = DeployGolden.GRAPH_ID;

    private static final ObjectNode TEMPLATE = DeployGolden.template();

    private static final String BOTH_STEPS = """
            { "vectors": true, "tree": true }
            """;

    // ── 夹具 ──

    private static TreeRows.TreeResult cleanTree() {
        return TreeRows.buildTreeRows(DeployGolden.cleanDoc(), GRAPH_ID, TEMPLATE);
    }

    private static JsonNode cleanVectorRows() {
        return TreeRows.buildVectorRowsWithAnchors(DeployGolden.cleanEmbedded(), GRAPH_ID,
                cleanTree().cypherIdByDocId());
    }

    private static TreeRows.TreeResult messyTree() {
        return TreeRows.buildTreeRows(DeployGolden.treeDoc(), GRAPH_ID, TEMPLATE);
    }

    private static JsonNode messyVectorRows() {
        return TreeRows.buildVectorRowsWithAnchors(DeployGolden.embedded(), GRAPH_ID,
                messyTree().cypherIdByDocId());
    }

    private static JsonNode sceneMeta() {
        ArrayNode nodes = Json.arr();
        nodes.add(DeployGolden.sceneNode());
        return TreeRows.buildSceneRows(DeployGolden.sceneDoc(nodes), GRAPH_ID).toJson();
    }

    private static JsonNode emptySceneMeta() {
        return TreeRows.buildSceneRows(DeployGolden.sceneDoc(Json.arr()), GRAPH_ID).toJson();
    }

    private static ObjectNode clean() {
        ObjectNode actual = Json.obj();
        actual.set("nodes", Json.read("""
                { "total": 3, "byType": { "ROOT": 1, "DOMAIN": 0, "CATEGORY": 1, "LEAF": 1 } }
                """));
        actual.set("vectors", Json.read("""
                { "sceneText": 3, "scene": 2, "hasScene": 2, "hasText": 3, "leafAnchors": 1 }
                """));
        actual.set("edges", Json.read("""
                { "hasChild": 2, "sameAs": 0, "confusableWith": 1 }
                """));
        actual.set("edgeProps", Json.read("""
                { "confusable_note": 1 }
                """));
        actual.put("orphans", 0);
        actual.set("references", Json.read("""
                { "missingLeafRefs": [], "emptyLeafRefs": [], "missingSceneRefs": [], "emptySceneRefs": [], "scenesWithoutText": [] }
                """));
        actual.set("vector", Json.read("""
                { "count": 3 }
                """));
        return actual;
    }

    /** messy 文档的实际值：刻意与期望处处不符，把各类失败文案一次性全打出来。 */
    private static ObjectNode messy() {
        ObjectNode actual = Json.obj();
        actual.set("nodes", Json.read("""
                { "total": 5, "byType": { "ROOT": 1, "DOMAIN": 2, "CATEGORY": 1, "LEAF": 1 } }
                """));
        actual.set("vectors", Json.read("""
                { "sceneText": 4, "scene": 2, "hasScene": 3, "hasText": 4, "leafAnchors": 1, "missingEmbedding": 2 }
                """));
        actual.set("edges", Json.read("""
                { "hasChild": 2, "sameAs": 0, "confusableWith": 2 }
                """));
        actual.set("edgeProps", Json.read("""
                { "confusable_note": 3 }
                """));
        actual.put("orphans", 2);
        actual.set("references", Json.read("""
                { "missingLeafRefs": ["a"], "emptyLeafRefs": 2, "missingSceneRefs": [], "emptySceneRefs": ["b", "c"], "scenesWithoutText": 1 }
                """));
        actual.set("vector", Json.read("""
                { "count": 4 }
                """));
        return actual;
    }

    /** 计数全对、只剩 integrity 三笔账没平的 messy 实际值。 */
    private static ObjectNode integrityOnly() {
        ObjectNode actual = clean();
        actual.set("nodes", Json.read("""
                { "total": 6, "byType": { "ROOT": 1, "DOMAIN": 1, "CATEGORY": 2, "LEAF": 2 } }
                """));
        actual.set("vectors", Json.read("""
                { "sceneText": 5, "scene": 3, "hasScene": 3, "hasText": 5, "leafAnchors": 2 }
                """));
        actual.set("edges", Json.read("""
                { "hasChild": 3, "sameAs": 1, "confusableWith": 1 }
                """));
        actual.set("vector", Json.read("""
                { "count": 5 }
                """));
        return actual;
    }

    private static ObjectNode with(ObjectNode base, String field, String valueJson) {
        ObjectNode copy = base.deepCopy();
        if (valueJson == null) {
            copy.remove(field);
        } else {
            copy.set(field, Json.read(valueJson));
        }
        return copy;
    }

    // ── 期望值推导 ──

    private void assertExpected(String name, JsonNode document, String steps, JsonNode tree,
                                JsonNode vectorRows, JsonNode embedded, JsonNode sceneMeta) {
        JsonNode stepsNode = steps == null ? null : Json.read(steps);
        assertThat(Json.write(DeployClosure.buildExpectedClosure(document, stepsNode, tree, vectorRows, embedded,
                sceneMeta).json()))
                .as("closure.%s", name)
                .isEqualTo(DeployGolden.segment("closure", name));
    }

    @Test
    @DisplayName("常量与零值计数：TREE_TYPES / DEPLOYED_EDGE_TYPES / zeroByType")
    void constants() {
        assertThat(Json.write(Json.mapper().valueToTree(DeployClosure.TREE_TYPES)))
                .isEqualTo(DeployGolden.segment("closure", "treeTypes"));
        assertThat(Json.write(Json.mapper().valueToTree(DeployClosure.DEPLOYED_EDGE_TYPES)))
                .isEqualTo(DeployGolden.segment("closure", "deployedEdgeTypes"));
        assertThat(Json.write(DeployClosure.zeroByType()))
                .isEqualTo(DeployGolden.segment("closure", "zeroByType"));
    }

    @Test
    @DisplayName("期望值：clean / messy / 只向量 / 只树 / 无树 / 无 embedded / 带场景元数据 / 空入参")
    void expectedShapes() {
        assertExpected("expectedClean", DeployGolden.cleanDoc(), BOTH_STEPS, cleanTree().toJson(),
                cleanVectorRows(), DeployGolden.cleanEmbedded(), null);
        assertExpected("expectedFull", DeployGolden.treeDoc(), BOTH_STEPS, messyTree().toJson(),
                messyVectorRows(), DeployGolden.embedded(), null);
        assertExpected("expectedDefaultSteps", DeployGolden.treeDoc(), null, messyTree().toJson(),
                messyVectorRows(), null, null);
        assertExpected("expectedVectorsOnly", DeployGolden.treeDoc(), """
                { "vectors": true, "tree": false }
                """, messyTree().toJson(), messyVectorRows(), DeployGolden.embedded(), null);
        assertExpected("expectedTreeOnly", DeployGolden.treeDoc(), """
                { "vectors": false, "tree": true }
                """, messyTree().toJson(), messyVectorRows(), DeployGolden.embedded(), null);
        // 无 tree：nodeTotal 取文档节点数，leafAnchors 取向量行里去重后的锚点数
        assertExpected("expectedNoTree", DeployGolden.treeDoc(), """
                { "vectors": true, "tree": false }
                """, null, messyVectorRows(), DeployGolden.embedded(), null);
        assertExpected("expectedNoEmbedded", DeployGolden.treeDoc(), BOTH_STEPS, messyTree().toJson(),
                messyVectorRows(), null, null);
        assertExpected("expectedWithSceneMeta", DeployGolden.cleanDoc(), """
                { "vectors": true, "tree": true, "sceneMeta": true }
                """, cleanTree().toJson(), cleanVectorRows(), DeployGolden.cleanEmbedded(), sceneMeta());
        assertExpected("expectedSceneMetaStepWithoutData", DeployGolden.treeDoc(), """
                { "vectors": true, "tree": true, "sceneMeta": true }
                """, messyTree().toJson(), messyVectorRows(), DeployGolden.embedded(), null);
        assertExpected("expectedNullArgs", null, null, null, null, null, null);
        assertExpected("expectedEmptyVectorRows", DeployGolden.treeDoc(), BOTH_STEPS, messyTree().toJson(),
                Json.arr(), Json.arr(), null);
    }

    /** {@code {scenes, fields}} 两键对象（键序即 golden 里 Object.assign 的顺序）。 */
    private static ObjectNode sceneMetaActual(int scenes, JsonNode fields) {
        ObjectNode node = Json.obj();
        node.put("scenes", scenes);
        node.set("fields", fields.deepCopy());
        return node;
    }

    // ── 判定 ──

    private void assertEvaluated(String name, DeployClosure.Expected expected, JsonNode actual, String steps) {
        JsonNode stepsNode = steps == null ? null : Json.read(steps);
        assertThat(Json.write(DeployClosure.evaluateClosure(stepsNode, expected, actual)))
                .as("closure.%s", name)
                .isEqualTo(DeployGolden.segment("closure", name));
    }

    private static DeployClosure.Expected cleanExpected() {
        return DeployClosure.buildExpectedClosure(DeployGolden.cleanDoc(), Json.read(BOTH_STEPS), cleanTree().toJson(),
                cleanVectorRows(), DeployGolden.cleanEmbedded(), null);
    }

    private static DeployClosure.Expected messyExpected() {
        return DeployClosure.buildExpectedClosure(DeployGolden.treeDoc(), Json.read(BOTH_STEPS), messyTree().toJson(),
                messyVectorRows(), DeployGolden.embedded(), null);
    }

    private static DeployClosure.Expected sceneMetaExpected(JsonNode sceneMeta) {
        return DeployClosure.buildExpectedClosure(DeployGolden.cleanDoc(), Json.read("""
                { "vectors": true, "tree": true, "sceneMeta": true }
                """), cleanTree().toJson(), cleanVectorRows(), DeployGolden.cleanEmbedded(), sceneMeta);
    }

    @Test
    @DisplayName("成功路径与入参回落：actual 为空 / 为 null / steps 缺省时都不抛")
    void evaluationHappyPath() {
        DeployClosure.Expected expected = cleanExpected();
        assertEvaluated("evaluateOk", expected, clean(), null);
        assertEvaluated("evaluateStepsFromExpected", expected, clean(), null);
        assertEvaluated("evaluateExplicitSteps", expected, clean(), BOTH_STEPS);
        assertEvaluated("evaluateEmptyActual", expected, Json.obj(), null);
        assertEvaluated("evaluateActualNull", expected, null, null);
    }

    @Test
    @DisplayName("计数类失败：节点总数 / 分类型 / 三类边 / 孤儿 / 边属性")
    void evaluationCountFailures() {
        DeployClosure.Expected expected = cleanExpected();
        assertEvaluated("evaluateNodeTotal", expected, with(clean(), "nodes", """
                { "total": 2, "byType": { "ROOT": 1, "DOMAIN": 0, "CATEGORY": 1, "LEAF": 1 } }
                """), null);
        assertEvaluated("evaluateByType", expected, with(clean(), "nodes", """
                { "total": 3, "byType": { "ROOT": 1, "DOMAIN": 1, "CATEGORY": 1, "LEAF": 0 } }
                """), null);
        assertEvaluated("evaluateMissingNodes", expected, with(clean(), "nodes", null), null);
        assertEvaluated("evaluateEdges", expected, with(clean(), "edges", """
                { "hasChild": 1, "sameAs": 1, "confusableWith": 1 }
                """), null);
        assertEvaluated("evaluateOrphans", expected, with(clean(), "orphans", "3"), null);
        assertEvaluated("evaluateEdgePropsMissing", expected, with(clean(), "edgeProps", "{}"), null);
        assertEvaluated("evaluateEdgePropsExtra", expected, with(clean(), "edgeProps", """
                { "confusable_note": 2, "weight": 1 }
                """), null);
    }

    @Test
    @DisplayName("向量类失败：四项计数、leafAnchors 只在少时报、缺向量、引用完整性、向量库总数")
    void evaluationVectorFailures() {
        DeployClosure.Expected expected = cleanExpected();
        assertEvaluated("evaluateVectors", expected, with(clean(), "vectors", """
                { "sceneText": 2, "scene": 1, "hasScene": 1, "hasText": 2, "leafAnchors": 1 }
                """), null);
        assertEvaluated("evaluateLeafAnchorsAbove", expected, with(clean(), "vectors", """
                { "sceneText": 3, "scene": 2, "hasScene": 2, "hasText": 3, "leafAnchors": 9 }
                """), null);
        assertEvaluated("evaluateLeafAnchorsBelow", expected, with(clean(), "vectors", """
                { "sceneText": 3, "scene": 2, "hasScene": 2, "hasText": 3, "leafAnchors": 0 }
                """), null);
        assertEvaluated("evaluateLeafAnchorsUndefined", expected, with(clean(), "vectors", """
                { "sceneText": 3, "scene": 2, "hasScene": 2, "hasText": 3 }
                """), null);
        assertEvaluated("evaluateMissingEmbedding", expected, with(clean(), "vectors", """
                { "sceneText": 3, "scene": 2, "hasScene": 2, "hasText": 3, "leafAnchors": 1, "missingEmbedding": 2 }
                """), null);
        // references：数组取 length、数字原样，非零即失败
        assertEvaluated("evaluateReferencesArrays", expected, with(clean(), "references", """
                { "missingLeafRefs": ["a"], "emptyLeafRefs": 2, "missingSceneRefs": [], "emptySceneRefs": ["b", "c"], "scenesWithoutText": 1 }
                """), null);
        assertEvaluated("evaluateReferencesZero", expected, with(clean(), "references", """
                { "missingLeafRefs": 0, "emptyLeafRefs": [], "missingSceneRefs": [], "emptySceneRefs": 0, "scenesWithoutText": [] }
                """), null);
        assertEvaluated("evaluateVectorCount", expected, with(clean(), "vector", """
                { "count": 2 }
                """), null);
        assertEvaluated("evaluateVectorNull", expected, with(clean(), "vector", "null"), null);
    }

    @Test
    @DisplayName("步骤裁剪：只树 / 只向量时另一侧的计数完全不参与判定")
    void evaluationStepScoping() {
        DeployClosure.Expected expected = cleanExpected();
        ObjectNode treeOnly = clean();
        treeOnly.remove("vectors");
        treeOnly.remove("references");
        treeOnly.remove("vector");
        assertEvaluated("evaluateTreeOnlySteps", expected, treeOnly, """
                { "vectors": false, "tree": true }
                """);
        ObjectNode vectorsOnly = clean();
        vectorsOnly.remove("nodes");
        vectorsOnly.remove("edges");
        vectorsOnly.remove("edgeProps");
        vectorsOnly.remove("orphans");
        assertEvaluated("evaluateVectorsOnlySteps", expected, vectorsOnly, """
                { "vectors": true, "tree": false }
                """);
    }

    @Test
    @DisplayName("场景元数据：期望 scenes > 0 才比场景数，字段计数逐个比")
    void evaluationSceneMeta() {
        JsonNode sceneMeta = sceneMeta();
        DeployClosure.Expected expected = sceneMetaExpected(sceneMeta);
        ObjectNode ok = clean();
        ok.set("sceneMeta", sceneMetaActual(1, sceneMeta.path("fields")));
        assertEvaluated("evaluateSceneMetaOk", expected, ok, null);
        ObjectNode wrongScenes = ok.deepCopy();
        ((ObjectNode) wrongScenes.get("sceneMeta")).put("scenes", 0);
        assertEvaluated("evaluateSceneMetaScenes", expected, wrongScenes, null);
        ObjectNode wrongFields = ok.deepCopy();
        ObjectNode zeroed = Json.obj();
        sceneMeta.path("fields").fieldNames().forEachRemaining(key -> zeroed.put(key, 0));
        wrongFields.set("sceneMeta", sceneMetaActual(1, zeroed));
        assertEvaluated("evaluateSceneMetaFields", expected, wrongFields, null);
        assertEvaluated("evaluateSceneMetaMissing", expected, clean(), null);

        // 文档无场景元数据：scenes 期望为 0 时不比场景数，只比字段计数
        JsonNode empty = emptySceneMeta();
        DeployClosure.Expected zeroExpected = sceneMetaExpected(empty);
        ObjectNode zeroActual = clean();
        zeroActual.set("sceneMeta", sceneMetaActual(7, empty.path("fields")));
        assertEvaluated("evaluateSceneMetaZeroScenes", zeroExpected, zeroActual, null);
    }

    @Test
    @DisplayName("integrity 与 warnings：跳过计数必然拉红，未纳管边类型只出告警")
    void evaluationIntegrity() {
        DeployClosure.Expected expected = messyExpected();
        assertEvaluated("evaluateMessyAll", expected, messy(), null);
        assertEvaluated("evaluateMessyIntegrityOnly", expected, integrityOnly(), null);
        assertEvaluated("evaluateWarnings", expected, clean(), null);
    }
}
