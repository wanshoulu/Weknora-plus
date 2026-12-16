package com.graphbuilder.core.deploy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.deploy.GraphDeployDiff.MaterialKey;
import com.graphbuilder.core.deploy.GraphDeployDiff.Options;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 部署差异计算。用例与 Node 侧 {@code tests/graph-deploy-diff.test.js} 一一对应，
 * 期望值取自该文件的实测结果——增量同步一旦算错就是「库里残留两份同一业务节点」，
 * 因此这里把口径（业务键、噪声字段、pk+text 双重比对、id 漂移）全部钉死。
 */
class GraphDeployDiffTest {

    @Test
    @DisplayName("NOISE_KEYS 与 Node 侧逐项一致")
    void noiseKeysMatchNode() {
        assertThat(GraphDeployDiff.NOISE_KEYS).containsExactly(
                "generatedAt", "exportedAt", "builtAt", "provenance", "confidence", "review_status", "_inferred");
    }

    @Test
    @DisplayName("canonicalize：键顺序不同产出相同串，数组顺序仍然敏感")
    void canonicalizeSortsKeysButKeepsArrayOrder() {
        assertThat(GraphDeployDiff.canonicalize(Json.read("{\"b\":1,\"a\":2,\"c\":[3,4]}")))
                .isEqualTo(GraphDeployDiff.canonicalize(Json.read("{\"c\":[3,4],\"a\":2,\"b\":1}")))
                .isEqualTo("{\"a\":2,\"b\":1,\"c\":[3,4]}");
        assertThat(GraphDeployDiff.canonicalize(Json.read("[1,2]")))
                .isNotEqualTo(GraphDeployDiff.canonicalize(Json.read("[2,1]")));
    }

    @Test
    @DisplayName("canonicalize：整值浮点按 JS 写法输出，1.0 与 1 同串")
    void canonicalizeNormalizesNumbersLikeJsonStringify() {
        assertThat(GraphDeployDiff.canonicalize(Json.read("{\"level\":1.0}")))
                .isEqualTo(GraphDeployDiff.canonicalize(Json.read("{\"level\":1}")))
                .isEqualTo("{\"level\":1}");
        assertThat(GraphDeployDiff.canonicalize(Json.read("{\"ratio\":1.5}"))).isEqualTo("{\"ratio\":1.5}");
    }

    @Test
    @DisplayName("semanticKey：generatedAt 等噪声字段变化不算差异，真实内容变化仍算")
    void semanticKeyIgnoresNoiseOnly() {
        JsonNode before = Json.read("{\"properties\":{\"title\":\"x\"},"
                + "\"provenance\":{\"generatedAt\":\"2026-01-01T00:00:00Z\",\"source\":\"tabular\"}}");
        JsonNode after = Json.read("{\"properties\":{\"title\":\"x\"},"
                + "\"provenance\":{\"generatedAt\":\"2026-11-11T11:11:11Z\",\"source\":\"tabular\"}}");
        assertThat(GraphDeployDiff.semanticKey(before, List.of()))
                .isEqualTo(GraphDeployDiff.semanticKey(after, List.of()))
                .isEqualTo("{\"properties\":{\"title\":\"x\"}}");

        JsonNode changed = Json.read("{\"properties\":{\"title\":\"y\"},\"provenance\":{\"source\":\"tabular\"}}");
        assertThat(GraphDeployDiff.semanticKey(before, List.of()))
                .isNotEqualTo(GraphDeployDiff.semanticKey(changed, List.of()));
    }

    @Test
    @DisplayName("semanticKey：'' / [] / {} 视作不存在，但 null 是真实值")
    void semanticKeyNormalizesEmptyContainersOnly() {
        assertThat(GraphDeployDiff.semanticKey(Json.read("{\"a\":\"\",\"b\":[],\"c\":{},\"d\":{\"x\":\"\"}}"), List.of()))
                .isEqualTo("{}");
        // JS 侧只跳过 ''、空数组、空对象三条；null 保留，否则「显式清空属性」会被漏判
        assertThat(GraphDeployDiff.semanticKey(Json.read("{\"a\":null}"), List.of()))
                .isEqualTo("{\"a\":null}")
                .isNotEqualTo(GraphDeployDiff.semanticKey(Json.read("{}"), List.of()));
    }

    @Test
    @DisplayName("semanticKey：extraIgnore 生效（服务器还原占位符）")
    void semanticKeyHonoursExtraIgnore() {
        JsonNode before = Json.read("{\"properties\":{\"title\":\"x\",\"__restored\":true}}");
        JsonNode after = Json.read("{\"properties\":{\"title\":\"x\"}}");
        assertThat(GraphDeployDiff.semanticKey(before, List.of("__restored")))
                .isEqualTo(GraphDeployDiff.semanticKey(after, List.of("__restored")));
    }

    @Test
    @DisplayName("nodeKey：func_id 优先，缺省回落 docNodeId")
    void nodeKeyPrefersFuncId() {
        assertThat(GraphDeployDiff.nodeKey(Json.read("{\"id\":\"LEAF:aaa\",\"properties\":{\"func_id\":\"03000001\"}}")))
                .isEqualTo("03000001");
        assertThat(GraphDeployDiff.nodeKey(Json.read("{\"id\":\"ROOT:bbb\",\"properties\":{}}"))).isEqualTo("ROOT:bbb");
        assertThat(GraphDeployDiff.nodeKey(Json.read("{\"id\":\"ROOT:ccc\",\"properties\":{\"func_id\":\"  \"}}")))
                .isEqualTo("ROOT:ccc");
        assertThat(GraphDeployDiff.nodeKey(null)).isEmpty();
    }

    @Test
    @DisplayName("edgeKey：类型 + 端点，端点由调用方映射成业务键")
    void edgeKeyJoinsTypeAndMappedEndpoints() {
        JsonNode edge = Json.read("{\"type\":\"has_child\",\"source\":\"a\",\"target\":\"b\"}");
        assertThat(GraphDeployDiff.edgeKey(edge, id -> id)).isEqualTo("has_child|a|b");
        assertThat(GraphDeployDiff.edgeKey(edge, id -> "F-" + id)).isEqualTo("has_child|F-a|F-b");
    }

    @Test
    @DisplayName("materialKeys：同 (leafKey,sceneIndex,kind) 下按出现顺序编号")
    void materialKeysNumbersByOccurrence() {
        ArrayNode materials = arr(
                material("f1", 0, "alias", "a"),
                material("f1", 0, "alias", "b"),
                material("f1", 0, "recall_term_set", "c"));

        assertThat(keys(GraphDeployDiff.materialKeys(materials)))
                .containsExactly("f1:0:alias#0", "f1:0:alias#1", "f1:0:recall_term_set#0");
        assertThat(GraphDeployDiff.materialKeys(null)).isEmpty();
    }

    @Test
    @DisplayName("materialKeyFromTextId：从真实 pk 反解出的 key 必须能对上 diff 的 key")
    void materialKeyFromTextIdRoundTrips() {
        ArrayNode materials = arr(
                material("02000001", 0, "title_description", "t"),
                material("02000001", 0, "alias", "a"),
                material("02000001", 0, "alias", "b"));
        List<String> diffKeys = keys(GraphDeployDiff.materialKeys(materials));
        String graphId = "ccb-mobilebank-intent-graph-full-2";
        List<String> textIds = List.of(
                graphId + ":st:02000001:0:title_description:0",
                graphId + ":st:02000001:0:alias:0",
                graphId + ":st:02000001:0:alias:1");

        assertThat(textIds.stream().map(GraphDeployDiff::materialKeyFromTextId).toList()).isEqualTo(diffKeys);
    }

    @Test
    @DisplayName("materialKeyFromTextId：段数不足返回 null，调用方据此保守写入")
    void materialKeyFromTextIdRejectsMalformedIds() {
        assertThat(GraphDeployDiff.materialKeyFromTextId("bad:id")).isNull();
        assertThat(GraphDeployDiff.materialKeyFromTextId("")).isNull();
        assertThat(GraphDeployDiff.materialKeyFromTextId(null)).isNull();
    }

    @Test
    @DisplayName("diffDocuments：空基线视为全部新增")
    void emptyBaselineMeansEverythingAdded() {
        ObjectNode diff = GraphDeployDiff.diffDocuments(
                null, doc(arr(node("1"), node("2")), null), Options.none());

        JsonNode nodes = diff.path("summary").path("nodes");
        assertThat(nodes.path("added").asInt()).isEqualTo(2);
        assertThat(nodes.path("changed").asInt()).isZero();
        assertThat(nodes.path("removed").asInt()).isZero();
        assertThat(nodes.path("total").asInt()).isEqualTo(2);
    }

    @Test
    @DisplayName("diffDocuments：同一份文档全部 unchanged，changeRate 序列化为 0 而非 0.0")
    void identicalDocumentIsFullyUnchanged() {
        ObjectNode document = doc(arr(node("1"), node("2")), arr(edge("has_child", "LEAF:1", "LEAF:2")));
        ObjectNode diff = GraphDeployDiff.diffDocuments(document, document.deepCopy(), Options.none());

        JsonNode nodes = diff.path("summary").path("nodes");
        assertThat(nodes.path("unchanged").asInt()).isEqualTo(2);
        assertThat(nodes.path("changed").asInt()).isZero();
        assertThat(diff.path("summary").path("edges").path("unchanged").asInt()).isEqualTo(1);
        // JS 的 JSON.stringify(0) 是 "0"；写成 "0.0" 会让预演响应与 Node 版逐字节不一致
        assertThat(Json.write(nodes)).contains("\"changeRate\":0,").doesNotContain("\"changeRate\":0.0");
        assertThat(Json.write(diff.path("summary").path("vectors"))).contains("\"changeRate\":0}");
    }

    @Test
    @DisplayName("diffDocuments：只有 generatedAt 变化时判定为未变")
    void timestampOnlyChangeIsUnchanged() {
        ObjectNode diff = GraphDeployDiff.diffDocuments(
                doc(arr(node("1", null, provenance("old"))), null),
                doc(arr(node("1", null, provenance("new"))), null),
                Options.none());

        assertThat(diff.path("summary").path("nodes").path("changed").asInt()).isZero();
        assertThat(diff.path("summary").path("nodes").path("unchanged").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("diffDocuments：属性变化计入 changed，目标缺失的节点计入 removed")
    void propertyChangeAndRemoval() {
        ObjectNode changed = GraphDeployDiff.diffDocuments(
                doc(arr(node("1", props("description", "old"))), null),
                doc(arr(node("1", props("description", "new"))), null),
                Options.none());
        assertThat(changed.path("summary").path("nodes").path("changed").asInt()).isEqualTo(1);
        assertThat(texts(changed.path("nodes").path("changed"))).containsExactly("1");

        ObjectNode removed = GraphDeployDiff.diffDocuments(
                doc(arr(node("1"), node("2")), null),
                doc(arr(node("2")), null),
                Options.none());
        assertThat(texts(removed.path("nodes").path("removed"))).containsExactly("1");
        assertThat(removed.path("summary").path("nodes").path("unchanged").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("diffDocuments：changeRate 仅作展示，不影响 diff 结果本身")
    void changeRateIsDisplayOnly() {
        ObjectNode diff = GraphDeployDiff.diffDocuments(
                doc(arr(node("1"), node("2")), null),
                doc(arr(node("1", props("description", "new")), node("2")), null),
                Options.none());

        assertThat(diff.path("summary").path("nodes").path("changeRate").asDouble()).isEqualTo(0.5);
        assertThat(diff.path("summary").path("nodes").path("changed").asInt()).isEqualTo(1);
        assertThat(diff.path("summary").path("nodes").path("unchanged").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("diffDocuments：边按 类型+源+目标 判定增删，端点统一映射成业务键")
    void edgesAreMatchedByBusinessKey() {
        ObjectNode added = GraphDeployDiff.diffDocuments(
                doc(null, arr(edge("has_child", "a", "b"))),
                doc(null, arr(edge("has_child", "a", "b"), edge("has_child", "a", "c"))),
                Options.none());
        assertThat(added.path("summary").path("edges").path("added").asInt()).isEqualTo(1);
        assertThat(added.path("summary").path("edges").path("unchanged").asInt()).isEqualTo(1);

        // docNodeId 在两版之间换了（哈希不可还原的后端），但 func_id 没变：边必须仍判为 unchanged
        ObjectNode base = doc(
                arr(rawNode("n-root", "F0"), rawNode("n-leaf", "F1")),
                arr(edge("has_child", "n-root", "n-leaf")));
        ObjectNode target = doc(
                arr(rawNode("x-root", "F0"), rawNode("x-leaf", "F1")),
                arr(edge("has_child", "x-root", "x-leaf")));
        ObjectNode remapped = GraphDeployDiff.diffDocuments(base, target, Options.none());
        assertThat(texts(remapped.path("edges").path("unchanged"))).containsExactly("has_child|F0|F1");
        assertThat(remapped.path("summary").path("edges").path("added").asInt()).isZero();
        assertThat(remapped.path("summary").path("edges").path("removed").asInt()).isZero();
    }

    @Test
    @DisplayName("diffDocuments：向量同 pk 改文案必须计入 changed（pk 不含 text）")
    void vectorTextChangeIsDetected() {
        ObjectNode diff = GraphDeployDiff.diffDocuments(
                doc(arr(node("1")), null),
                doc(arr(node("1")), null),
                new Options(arr(material("1", 0, "alias", "旧文案")),
                        arr(material("1", 0, "alias", "新文案")), null, null, List.of()));

        JsonNode vectors = diff.path("summary").path("vectors");
        assertThat(vectors.path("changed").asInt()).isEqualTo(1);
        assertThat(vectors.path("added").asInt()).isZero();
        assertThat(vectors.path("needEmbedding").asInt()).isEqualTo(1);
        assertThat(vectors.path("changeRate").asDouble()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("diffDocuments：向量完全一致时 needEmbedding 为 0，新增/删除按 pk 判定")
    void vectorAddRemoveAndReuse() {
        ArrayNode same = arr(material("1", 0, "alias", "a"), material("1", 0, "alias", "b"));
        ObjectNode reused = GraphDeployDiff.diffDocuments(
                doc(arr(node("1")), null), doc(arr(node("1")), null),
                new Options(same, same, null, null, List.of()));
        assertThat(reused.path("summary").path("vectors").path("needEmbedding").asInt()).isZero();
        assertThat(reused.path("summary").path("vectors").path("changeRate").asDouble()).isZero();
        assertThat(reused.path("summary").path("vectors").path("unchanged").asInt()).isEqualTo(2);

        ObjectNode moved = GraphDeployDiff.diffDocuments(
                doc(arr(node("1")), null), doc(arr(node("1")), null),
                new Options(arr(material("1", 0, "alias", "a")),
                        arr(material("1", 0, "alias", "a"), material("2", 0, "alias", "c")), null, null, List.of()));
        assertThat(texts(moved.path("vectors").path("added"))).containsExactly("2:0:alias#0");
        assertThat(moved.path("summary").path("vectors").path("total").asInt()).isEqualTo(2);

        ObjectNode dropped = GraphDeployDiff.diffDocuments(
                doc(arr(node("1")), null), doc(arr(node("1")), null),
                new Options(same, arr(material("1", 0, "alias", "a")), null, null, List.of()));
        assertThat(texts(dropped.path("vectors").path("removed"))).containsExactly("1:0:alias#1");
    }

    @Test
    @DisplayName("keyByCypher：未传映射时标记 unavailable，后端据此保守全写")
    void keyByCypherUnavailableWithoutMapping() {
        ObjectNode diff = GraphDeployDiff.diffDocuments(
                doc(null, null), doc(null, arr(edge("has_child", "A:1", "B:2"))), Options.none());

        JsonNode keyByCypher = diff.path("edges").path("keyByCypher");
        assertThat(keyByCypher.path("available").asBoolean()).isFalse();
        assertThat(texts(keyByCypher.path("added"))).isEmpty();
        assertThat(texts(diff.path("edges").path("added"))).containsExactly("has_child|A:1|B:2");
    }

    @Test
    @DisplayName("keyByCypher：传入映射后产出顶点 id 口径的键，文档口径保持不变")
    void keyByCypherTranslatesEndpoints() {
        Map<String, String> mapping = cypher("A:1", "g:node:A:1", "B:2", "g:node:B:2");
        ObjectNode diff = GraphDeployDiff.diffDocuments(
                doc(null, null),
                doc(null, arr(edge("has_child", "A:1", "B:2"), edge("same_as", "A:1", "B:2"))),
                new Options(null, null, mapping, null, List.of()));

        JsonNode keyByCypher = diff.path("edges").path("keyByCypher");
        assertThat(keyByCypher.path("available").asBoolean()).isTrue();
        assertThat(texts(keyByCypher.path("added")))
                .containsExactly("has_child|g:node:A:1|g:node:B:2", "same_as|g:node:A:1|g:node:B:2");
        assertThat(texts(diff.path("edges").path("added")))
                .containsExactly("has_child|A:1|B:2", "same_as|A:1|B:2");
    }

    @Test
    @DisplayName("keyByCypher：端点映射不到时该边不被收录（由调用方保守处理）")
    void keyByCypherSkipsUnmappableEndpoints() {
        ObjectNode diff = GraphDeployDiff.diffDocuments(
                doc(null, null),
                doc(null, arr(edge("has_child", "A:1", "UNKNOWN"))),
                new Options(null, null, cypher("A:1", "g:node:A:1"), null, List.of()));

        assertThat(texts(diff.path("edges").path("keyByCypher").path("added"))).isEmpty();
        assertThat(texts(diff.path("edges").path("added"))).hasSize(1);
    }

    @Test
    @DisplayName("keyByCypher：removed 边从基线文档取，供删除使用")
    void keyByCypherTakesRemovedFromBaseline() {
        ObjectNode diff = GraphDeployDiff.diffDocuments(
                doc(null, arr(edge("has_child", "A:1", "B:2"))),
                doc(null, null),
                new Options(null, null, cypher("A:1", "g:a", "B:2", "g:b"), null, List.of()));

        assertThat(texts(diff.path("edges").path("removed"))).hasSize(1);
        assertThat(texts(diff.path("edges").path("keyByCypher").path("removed")))
                .containsExactly("has_child|g:a|g:b");
    }

    // ── 服务器基线（端点已是业务键）+ 节点跨层级移动 ──

    @Test
    @DisplayName("keyByCypher：服务器还原基线的 removed 边必须能用基线映射翻译（否则旧边永远删不掉）")
    void keyByCypherTranslatesServerBaselineRemovedEdges() {
        // 服务器还原形态：端点直接是业务键，且基线 docId 与目标 docId 不同
        ObjectNode base = doc(
                arr(typedNode("CATEGORY:old", "CATEGORY", "F001", "老分类"),
                        typedNode("LEAF:child", "LEAF", "F002", "子功能")),
                arr(edge("has_child", "F001", "F002")));
        // 目标：F001 变成 LEAF（跨层级移动），父子关系被移除
        ObjectNode target = doc(
                arr(typedNode("LEAF:new", "LEAF", "F001", "老分类"),
                        typedNode("LEAF:child", "LEAF", "F002", "子功能")),
                null);

        ObjectNode diff = GraphDeployDiff.diffDocuments(base, target, new Options(null, null,
                cypher("LEAF:new", "g:leaf:F001", "LEAF:child", "g:leaf:F002"),
                cypher("CATEGORY:old", "g:node:CATEGORY:old", "LEAF:child", "g:leaf:F002"),
                List.of()));

        assertThat(texts(diff.path("edges").path("removed"))).containsExactly("has_child|F001|F002");
        // 基线边要先用业务键找回基线顶点 id，再翻译
        assertThat(texts(diff.path("edges").path("keyByCypher").path("removed")))
                .containsExactly("has_child|g:node:CATEGORY:old|g:leaf:F002");
        // 同一次移动必须识别出顶点 id 漂移（旧点会被删、必须重建新边）
        assertThat(diff.path("summary").path("nodes").path("idDrifted").asInt()).isEqualTo(1);
        assertThat(diff.path("nodeIdDrift").get(0).path("oldId").asText()).isEqualTo("g:node:CATEGORY:old");
        assertThat(diff.path("nodeIdDrift").get(0).path("newId").asText()).isEqualTo("g:leaf:F001");
    }

    @Test
    @DisplayName("keyByCypher：业务键未变但顶点 id 漂移时，边仍判为 unchanged（后端必须全量重写边）")
    void unchangedEdgeWithDriftedEndpointStillNeedsRewrite() {
        ObjectNode base = doc(
                arr(typedNode("CATEGORY:old", "CATEGORY", "F001", null),
                        typedNode("LEAF:child", "LEAF", "F002", null)),
                arr(edge("has_child", "F001", "F002")));
        ObjectNode target = doc(
                arr(typedNode("LEAF:new", "LEAF", "F001", null),
                        typedNode("LEAF:child", "LEAF", "F002", null)),
                arr(edge("has_child", "LEAF:new", "LEAF:child")));

        ObjectNode diff = GraphDeployDiff.diffDocuments(base, target, new Options(null, null,
                cypher("LEAF:new", "g:leaf:F001", "LEAF:child", "g:leaf:F002"),
                cypher("CATEGORY:old", "g:node:CATEGORY:old", "LEAF:child", "g:leaf:F002"),
                List.of()));

        // 业务键（F001→F002）没变，所以既不在 added 也不在 removed：
        // 这正是「只重写 diff 边」会漏写新顶点父边的原因，后端据此改为全量重写。
        assertThat(diff.path("summary").path("edges").path("added").asInt()).isZero();
        assertThat(diff.path("summary").path("edges").path("removed").asInt()).isZero();
        assertThat(diff.path("summary").path("edges").path("unchanged").asInt()).isEqualTo(1);
        assertThat(diff.path("summary").path("nodes").path("idDrifted").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("nodeIdDrift：业务键未变但顶点 id 变化时必须被识别出来")
    void detectsNodeIdDrift() {
        ObjectNode diff = GraphDeployDiff.diffDocuments(
                doc(arr(node("A"), node("B")), null),
                doc(arr(node("A"), node("B")), null),
                new Options(null, null,
                        cypher("LEAF:A", "g:leaf:A", "LEAF:B", "g:leaf:B"),
                        cypher("LEAF:A", "g:node:CATEGORY:x", "LEAF:B", "g:leaf:B"),
                        List.of()));

        assertThat(diff.path("summary").path("nodes").path("idDrifted").asInt()).isEqualTo(1);
        JsonNode drift = diff.path("nodeIdDrift").get(0);
        assertThat(diff.path("nodeIdDrift")).hasSize(1);
        assertThat(drift.path("key").asText()).isEqualTo("A");
        assertThat(drift.path("oldId").asText()).isEqualTo("g:node:CATEGORY:x");
        assertThat(drift.path("newId").asText()).isEqualTo("g:leaf:A");
        // 键序与 Node 侧一致：key, oldId, newId
        assertThat(Json.write(drift)).isEqualTo("{\"key\":\"A\",\"oldId\":\"g:node:CATEGORY:x\",\"newId\":\"g:leaf:A\"}");
    }

    @Test
    @DisplayName("nodeIdDrift：目标映射缺失时 newId 为 null，旧 id 仍要删（幂等）")
    void keepsDriftCandidateWhenNewIdUnknown() {
        ObjectNode diff = GraphDeployDiff.diffDocuments(
                doc(arr(node("A")), null),
                doc(arr(node("A")), null),
                new Options(null, null, Map.of(), cypher("LEAF:A", "g:node:CATEGORY:x"), List.of()));

        assertThat(diff.path("summary").path("nodes").path("idDrifted").asInt()).isEqualTo(1);
        assertThat(diff.path("nodeIdDrift").get(0).path("newId").isNull()).isTrue();
    }

    @Test
    @DisplayName("nodeIdDrift：id 未变时不得误报，缺基线映射时不做判断")
    void noDriftFalsePositives() {
        Map<String, String> same = cypher("LEAF:A", "g:leaf:A");
        ObjectNode stable = GraphDeployDiff.diffDocuments(
                doc(arr(node("A")), null), doc(arr(node("A")), null),
                new Options(null, null, same, same, List.of()));
        assertThat(stable.path("summary").path("nodes").path("idDrifted").asInt()).isZero();
        assertThat(stable.path("nodeIdDrift")).isEmpty();

        ObjectNode unknown = GraphDeployDiff.diffDocuments(
                doc(arr(node("A")), null), doc(arr(node("A")), null),
                new Options(null, null, same, null, List.of()));
        assertThat(unknown.path("summary").path("nodes").path("idDrifted").asInt()).isZero();
    }

    @Test
    @DisplayName("nodeIdDrift：idDriftRate 提供风险比例，供 UI 提示")
    void reportsDriftRate() {
        ObjectNode diff = GraphDeployDiff.diffDocuments(
                doc(arr(node("A"), node("B"), node("C"), node("D")), null),
                doc(arr(node("A"), node("B"), node("C"), node("D")), null),
                new Options(null, null,
                        cypher("LEAF:A", "g:a2", "LEAF:B", "g:b", "LEAF:C", "g:c", "LEAF:D", "g:d"),
                        cypher("LEAF:A", "g:a1", "LEAF:B", "g:b", "LEAF:C", "g:c", "LEAF:D", "g:d"),
                        List.of()));

        assertThat(diff.path("summary").path("nodes").path("idDrifted").asInt()).isEqualTo(1);
        assertThat(diff.path("summary").path("nodes").path("idDriftRate").asDouble()).isEqualTo(0.25);
    }

    @Test
    @DisplayName("describeImpact：完全一致时给出明确的无需同步提示")
    void describesNoOpSync() {
        ArrayNode materials = arr(material("1", 0, "alias", "a"));
        ObjectNode diff = GraphDeployDiff.diffDocuments(
                doc(arr(node("1")), null), doc(arr(node("1")), null),
                new Options(materials, materials, null, null, List.of()));

        List<String> lines = GraphDeployDiff.describeImpact(diff.path("summary"));
        assertThat(lines).hasSize(1);
        assertThat(lines.get(0)).isEqualTo("与已部署版本完全一致，无需同步");
    }

    @Test
    @DisplayName("describeImpact：向量零变更时提示可复用，有变更时给出重算比例")
    void describesVectorCost() {
        ArrayNode materials = arr(material("1", 0, "alias", "a"));
        ObjectNode reused = GraphDeployDiff.diffDocuments(
                doc(arr(node("1", props("description", "x"))), null),
                doc(arr(node("1", props("description", "y"))), null),
                new Options(materials, materials, null, null, List.of()));
        List<String> reusedLines = GraphDeployDiff.describeImpact(reused.path("summary"));
        assertThat(reusedLines).containsExactly(
                "节点：新增 0 · 变更 1 · 删除 0（共 1）",
                "向量：新增 0 · 改文案 0 · 改元数据 0 · 删除 0（共 1）",
                "向量全部可复用，无需调用 embedding");

        ObjectNode recompute = GraphDeployDiff.diffDocuments(
                doc(arr(node("1")), null), doc(arr(node("1")), null),
                new Options(arr(material("1", 0, "alias", "旧")), arr(material("1", 0, "alias", "新")),
                        null, null, List.of()));
        assertThat(GraphDeployDiff.describeImpact(recompute.path("summary")))
                .contains("需重新向量化 1 条（占 100.0%）");
    }

    @Test
    @DisplayName("describeImpact：有漂移时必须明确告警，不能静默")
    void warnsAboutDriftEvenWithoutContentChange() {
        ObjectNode diff = GraphDeployDiff.diffDocuments(
                doc(arr(node("A")), null), doc(arr(node("A")), null),
                new Options(null, null, cypher("LEAF:A", "g:leaf:A"),
                        cypher("LEAF:A", "g:node:CATEGORY:x"), List.of()));

        List<String> lines = GraphDeployDiff.describeImpact(diff.path("summary"));
        // 内容零变更 + 顶点 id 漂移：early-return 也必须把风险说出来
        assertThat(lines).hasSize(1);
        assertThat(lines.get(0)).contains("顶点 id 漂移").contains("占 100.0%").contains("全量");
    }

    // ── 构造工具 ──────────────────────────────────────────────────────────────

    private static ObjectNode node(String funcId) {
        return node(funcId, null, null);
    }

    private static ObjectNode node(String funcId, ObjectNode properties) {
        return node(funcId, properties, null);
    }

    private static ObjectNode node(String funcId, ObjectNode properties, ObjectNode extra) {
        ObjectNode node = rawNode("LEAF:" + funcId, funcId);
        ((ObjectNode) node.get("properties")).put("title", "t-" + funcId);
        if (properties != null) {
            ((ObjectNode) node.get("properties")).setAll(properties);
        }
        if (extra != null) {
            node.setAll(extra);
        }
        return node;
    }

    /** 指定 docNodeId / type / func_id / title 的裸节点（跨层级移动用例需要非 LEAF 类型）。 */
    private static ObjectNode typedNode(String id, String type, String funcId, String title) {
        ObjectNode node = Json.obj();
        node.put("id", id);
        node.put("type", type);
        ObjectNode properties = Json.obj();
        properties.put("func_id", funcId);
        if (title != null) {
            properties.put("title", title);
        }
        node.set("properties", properties);
        return node;
    }

    private static ObjectNode rawNode(String id, String funcId) {
        ObjectNode node = Json.obj();
        node.put("id", id);
        node.put("type", "LEAF");
        ObjectNode properties = Json.obj();
        if (funcId != null) {
            properties.put("func_id", funcId);
        }
        node.set("properties", properties);
        return node;
    }

    private static ObjectNode edge(String type, String source, String target) {
        ObjectNode edge = Json.obj();
        edge.put("type", type);
        edge.put("source", source);
        edge.put("target", target);
        return edge;
    }

    private static ObjectNode material(String leafKey, int sceneIndex, String kind, String text) {
        ObjectNode material = Json.obj();
        material.put("leafKey", leafKey);
        material.put("sceneIndex", sceneIndex);
        material.put("kind", kind);
        material.put("text", text);
        return material;
    }

    private static ObjectNode props(String key, String value) {
        ObjectNode properties = Json.obj();
        properties.put(key, value);
        return properties;
    }

    private static ObjectNode provenance(String generatedAt) {
        ObjectNode provenance = Json.obj();
        provenance.put("generatedAt", generatedAt);
        ObjectNode wrapper = Json.obj();
        wrapper.set("provenance", provenance);
        return wrapper;
    }

    private static ObjectNode doc(ArrayNode nodes, ArrayNode edges) {
        ObjectNode document = Json.obj();
        document.set("nodes", nodes == null ? Json.arr() : nodes);
        document.set("edges", edges == null ? Json.arr() : edges);
        return document;
    }

    private static ArrayNode arr(JsonNode... items) {
        ArrayNode array = Json.arr();
        for (JsonNode item : items) {
            array.add(item);
        }
        return array;
    }

    private static Map<String, String> cypher(String... pairs) {
        Map<String, String> mapping = new LinkedHashMap<>();
        for (int index = 0; index < pairs.length; index += 2) {
            mapping.put(pairs[index], pairs[index + 1]);
        }
        return mapping;
    }

    private static List<String> keys(List<MaterialKey> materials) {
        return materials.stream().map(MaterialKey::key).toList();
    }

    private static List<String> texts(JsonNode array) {
        List<String> values = new ArrayList<>();
        if (array != null && array.isArray()) {
            array.forEach(item -> values.add(item.asText()));
        }
        return values;
    }
}
