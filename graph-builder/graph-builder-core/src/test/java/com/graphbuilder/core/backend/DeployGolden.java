package com.graphbuilder.core.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批次 2C-1 的对拍夹具：装载 {@code parity/dump-deploy.js} 在 Node 版实现上实跑产出的 golden，
 * 并提供与之<b>逐一对应</b>的输入夹具（图文档、素材、服务器读回行）。
 *
 * <p>做成 public 是因为这一段 golden 横跨两个包：{@code backend}（TreeRows / DeployClosure /
 * GraphServerBaseline）与 {@code source}（SceneMaterials）。四组测试必须喂<b>同一份</b>输入，
 * 否则「素材收集 → 向量行 → 闭合期望」这条链路上的偏差会被各自的夹具差异掩盖掉
 * （{@code collectSceneMaterials} 与 {@code buildSceneRows} 的 leafKey 口径就是靠共用夹具钉住的）。
 *
 * <p>输入夹具一律用内联 JSON 文本而不是逐个 {@code put}：dump 脚本里写的是 JS 对象字面量，
 * 逐字段翻译成 Java 构造语句时最容易漏键、错序，而 JSON 文本与 JS 字面量是一一对应的。
 *
 * <p>golden 重算方式见 docs/03-parity-testing.md §3.10。
 */
public final class DeployGolden {

    public static final String FIXED_NOW = "2026-11-08T09:10:11.123Z";

    private static final String RESOURCE = "/parity/deploy-golden.json";

    /** dump 脚本里所有 id 断言共用的 graphId（带斜杠，顺带钉住「id 不做转义」这一点）。 */
    public static final String GRAPH_ID = "org/custom/asset-a/org-graph-v3";

    private static JsonNode golden;

    private DeployGolden() {
    }

    private static JsonNode loadGolden() {
        if (golden == null) {
            try (InputStream stream = DeployGolden.class.getResourceAsStream(RESOURCE)) {
                assertThat(stream)
                        .as("%s 应由 parity/dump-deploy.js 生成并提交到 test resources", RESOURCE)
                        .isNotNull();
                golden = Json.mapper().readTree(stream);
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }
        return golden;
    }

    public static JsonNode root() {
        return loadGolden();
    }

    /** 取一段 golden 的紧凑原文（golden 里存的就是 {@code JSON.stringify} 的结果）。 */
    public static String segment(String group, String name) {
        JsonNode node = loadGolden().path(group).path(name);
        assertThat(node.isTextual()).as("golden.%s.%s 应是字符串", group, name).isTrue();
        return node.asText();
    }

    /** 模板夹具：与 dump 脚本读的是同一个文件（{@code edge_types} 决定边属性白名单）。 */
    public static ObjectNode template() {
        try (InputStream stream = DeployGolden.class.getResourceAsStream("/fixtures/template.intent.v4.json")) {
            assertThat(stream).as("fixtures/template.intent.v4.json 应存在于 test resources").isNotNull();
            return (ObjectNode) Json.mapper().readTree(stream);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    // ── A/C/E 段共用：树文档与素材 ──

    /**
     * 「messy」树文档：六种节点形态（含 properties 缺失、navigation_terms 非数组、无 func_id 的 LEAF）
     * 与十种边形态（层级边、端点缺失、两类横切关系、未纳管类型）。
     */
    public static ObjectNode treeDoc() {
        return (ObjectNode) Json.read("""
                {
                  "nodes": [
                    { "id": "n-root", "type": "ROOT", "properties": { "title": " 手机银行 ", "node_role": "root" } },
                    { "id": "n-domain", "type": "DOMAIN", "properties": { "title": "账户域", "func_id": "10000", "menu": "账户", "scope_in": ["个人", "企业"], "navigation_terms": "不是数组", "description": " 域说明 " } },
                    { "id": "n-cat", "type": "CATEGORY", "properties": { "title": "帐户", "func_id": "10001", "menu": "帐户", "scope_in": ["个人"], "navigation_terms": ["账户"], "description": "帐户功能" } },
                    { "id": "n-leaf", "type": "LEAF", "properties": { "title": "余额查询", "func_id": "10002", "menu": "帐户/余额" } },
                    { "id": "LEAF:nofunc", "type": "LEAF", "properties": { "title": "无功能号" } },
                    { "id": "n-bare", "type": "CATEGORY" }
                  ],
                  "edges": [
                    { "id": "e1", "source": "n-root", "target": "n-domain", "type": "has_child" },
                    { "id": "e2", "source": "n-domain", "target": "n-cat", "type": "has_child" },
                    { "id": "e3", "source": "n-cat", "target": "n-leaf", "type": "has_child" },
                    { "id": "e4", "source": "n-root", "target": "missing", "type": "has_child" },
                    { "id": "e5", "source": "n-leaf", "target": "n-cat", "type": "same_as" },
                    { "id": "e6", "source": "n-cat", "target": "n-missing", "type": "same_as" },
                    { "id": "e7", "source": "n-leaf", "target": "n-cat", "type": "confusable_with", "properties": { "confusable_note": "口径不同", "similarity": 0.8, "difference": "余额 vs 明细", "not_declared": "x" } },
                    { "id": "e8", "source": "n-leaf", "target": "n-missing", "type": "confusable_with" },
                    { "id": "e9", "source": "n-leaf", "target": "n-cat", "type": "related_to" },
                    { "id": "e10", "source": "n-leaf", "target": "n-cat", "type": "depends_on", "properties": { "confusable_note": "y" } }
                  ]
                }
                """);
    }

    /** 「clean」树文档：无跳过、无未纳管边类型，专门驱动闭合校验的成功路径。 */
    public static ObjectNode cleanDoc() {
        return (ObjectNode) Json.read("""
                {
                  "nodes": [
                    { "id": "c-root", "type": "ROOT", "properties": { "title": "手机银行" } },
                    { "id": "c-cat", "type": "CATEGORY", "properties": { "title": "帐户", "func_id": "10001" } },
                    { "id": "c-leaf", "type": "LEAF", "properties": { "title": "余额查询", "func_id": "10002" } }
                  ],
                  "edges": [
                    { "source": "c-root", "target": "c-cat", "type": "has_child" },
                    { "source": "c-cat", "target": "c-leaf", "type": "has_child" },
                    { "source": "c-leaf", "target": "c-cat", "type": "confusable_with", "properties": { "confusable_note": "口径不同" } }
                  ]
                }
                """);
    }

    /** 五条已向量化素材：同 key 连号、跨锚点、以及映射里没有的 leafId（回落分支）。 */
    public static JsonNode embedded() {
        return Json.read("""
                [
                  { "leafId": "n-leaf", "leafKey": "10002", "leafTitle": "余额查询", "funcId": "10002", "menu": "帐户/余额", "sceneIndex": 0, "sceneType": "查询", "kind": "alias", "text": "卡里还有多少钱", "embedding": [0.123456789, 1] },
                  { "leafId": "n-leaf", "leafKey": "10002", "leafTitle": "余额查询", "funcId": "10002", "menu": "帐户/余额", "sceneIndex": 0, "sceneType": "查询", "kind": "alias", "text": "查余额", "embedding": [0.2, 0.3] },
                  { "leafId": "n-leaf", "leafKey": "10002", "leafTitle": "余额查询", "funcId": "10002", "menu": "帐户/余额", "sceneIndex": 0, "sceneType": "description", "text": "查询账户余额", "embedding": [0.4, 0.5] },
                  { "leafId": "n-cat", "leafKey": "10001", "leafTitle": "帐户", "funcId": "10001", "menu": "帐户", "sceneIndex": 3, "sceneType": "办理", "kind": "alias", "text": "账户总览", "embedding": [0.6, 0.7] },
                  { "leafId": "n-unknown", "leafKey": "99999", "leafTitle": "未知", "funcId": "99999", "menu": "", "sceneIndex": 1, "sceneType": "查询", "kind": "alias", "text": "回落锚点", "embedding": [-0.0000004, 123456.7891] }
                ]
                """);
    }

    /** clean 文档配套的三条素材（两个锚点、两个场景）。 */
    public static JsonNode cleanEmbedded() {
        return Json.read("""
                [
                  { "leafId": "c-leaf", "leafKey": "10002", "leafTitle": "余额查询", "funcId": "10002", "menu": "", "sceneIndex": 0, "sceneType": "查询", "kind": "alias", "text": "卡里还有多少钱", "embedding": [0.1, 0.2] },
                  { "leafId": "c-leaf", "leafKey": "10002", "leafTitle": "余额查询", "funcId": "10002", "menu": "", "sceneIndex": 0, "sceneType": "查询", "kind": "alias", "text": "查余额", "embedding": [0.3, 0.4] },
                  { "leafId": "c-cat", "leafKey": "10001", "leafTitle": "帐户", "funcId": "10001", "menu": "", "sceneIndex": 1, "sceneType": "办理", "kind": "alias", "text": "账户总览", "embedding": [0.5, 0.6] }
                ]
                """);
    }

    // ── B/D 段共用：场景块 ──

    /**
     * 场景 JSON 块（{@code properties.scenes} 的原文形态）。
     *
     * <p>JS 字面量里的 {@code readiness: undefined} 在 JSON 文本里直接省略——
     * {@code JSON.stringify} 本来也会丢掉它，两侧解析结果一致。
     *
     * @param kind {@code full} / {@code emptyValues} / {@code booleanTrue} / {@code unknownKeys}
     *             / {@code missingSceneType} / {@code multiScene}
     */
    public static JsonNode sceneFixture(String kind) {
        return switch (kind) {
            case "full" -> Json.read("""
                    [{
                      "scene_type": "  QUERY  ",
                      "semantic_definition": { "intentType": "query", "userGoal": " 查询卡号 ", "description": "查卡号" },
                      "retrieval_profile": {
                        "aliases": [" 查卡号 ", "", "卡号是多少"],
                        "recallTerms": ["卡号"],
                        "recallTermSets": ["查卡号", "  "],
                        "negativeExamples": ["查余额"]
                      },
                      "execution_binding": {
                        "executionMode": "api", "readiness": "ready", "routeType": "direct",
                        "requiresConfirmation": false, "navigationPath": "账户>卡号",
                        "apiOrWorkflowId": "API-1", "apiOrWorkflowParams": "{\\"a\\":1}"
                      }
                    }]
                    """);
            case "emptyValues" -> Json.read("""
                    [{
                      "scene_type": "DO",
                      "semantic_definition": { "intentType": "   ", "userGoal": "", "description": null },
                      "retrieval_profile": { "aliases": [], "recallTerms": ["  ", ""], "recallTermSets": "不是数组", "negativeExamples": null },
                      "execution_binding": { "executionMode": "", "requiresConfirmation": "false" }
                    }]
                    """);
            case "booleanTrue" -> Json.read("""
                    [{ "scene_type": "ASK", "execution_binding": { "requiresConfirmation": true } }]
                    """);
            case "unknownKeys" -> Json.read("""
                    [{
                      "scene_type": "QUERY",
                      "semantic_definition": { "intentType": "query", "brandNewField": "x" },
                      "retrieval_profile": { "aliases": ["a"], "anotherNew": 1 }
                    }]
                    """);
            case "missingSceneType" -> Json.read("""
                    [
                      { "semantic_definition": { "userGoal": "没有 scene_type" } },
                      null,
                      { "scene_type": "  " }
                    ]
                    """);
            case "multiScene" -> Json.read("""
                    [
                      { "scene_type": "QUERY", "semantic_definition": { "userGoal": "第一条" } },
                      { "scene_type": "DO", "semantic_definition": { "userGoal": "第二条" } },
                      { "scene_type": "ASK", "semantic_definition": { "userGoal": "第三条" } }
                    ]
                    """);
            default -> throw new IllegalArgumentException("未知场景夹具：" + kind);
        };
    }

    /** 场景块序列化后的原文（{@code properties.scenes} 是字符串，不是数组）。 */
    public static String scenesText(String kind) {
        return Json.write(sceneFixture(kind));
    }

    /**
     * 承载场景的 LEAF 节点。
     *
     * @param id                 文档节点 id，null 用 {@code LEAF:scene1}
     * @param propertyOverrides  属性覆盖（与 JS 的 {@code Object.assign} 同效：已有键原位改值）
     */
    public static ObjectNode sceneNode(String id, ObjectNode propertyOverrides) {
        ObjectNode properties = Json.obj();
        properties.put("title", "查询卡号");
        properties.put("func_id", "F001");
        properties.put("menu", "账户管理");
        properties.put("scenes", scenesText("full"));
        if (propertyOverrides != null) {
            properties.setAll(propertyOverrides);
        }
        ObjectNode node = Json.obj();
        node.put("id", id == null ? "LEAF:scene1" : id);
        node.put("type", "LEAF");
        node.set("properties", properties);
        return node;
    }

    public static ObjectNode sceneNode() {
        return sceneNode(null, null);
    }

    /** {@code {nodes, edges:[]}}：场景类用例只关心节点。 */
    public static ObjectNode sceneDoc(JsonNode nodes) {
        ObjectNode document = Json.obj();
        document.set("nodes", nodes);
        document.set("edges", Json.arr());
        return document;
    }

    /** 属性覆盖的简写。 */
    public static ObjectNode overrides(String... keyValues) {
        ObjectNode node = Json.obj();
        for (int index = 0; index + 1 < keyValues.length; index += 2) {
            node.put(keyValues[index], keyValues[index + 1]);
        }
        return node;
    }

    // ── F 段：服务器读回的扁平行 ──

    /** 九种顶点形态：biz_id / 顶点 id 反推 / valueMap 数组 / 类型回落 / 场景占位。 */
    public static JsonNode serverVertices() {
        return Json.read("""
                [
                  { "id": "g:leaf:03000001", "biz_id": "LEAF:a33ed6ac4e", "node_type": "LEAF", "func_id": "03000001", "title": "账户财富全景", "node_role": "leaf", "menu": "账户总览>财富全景", "scope_in": ["手机银行"], "navigation_terms": [], "description": "描述" },
                  { "id": "g:node:DOMAIN:8d204fac92", "biz_id": "DOMAIN:8d204fac92", "node_type": "DOMAIN", "func_id": "10000", "name": "账户域", "scope_in": [["手机银行", "网银"]], "navigation_terms": [["账户"]] },
                  { "id": "g:leaf:03000002", "node_type": "LEAF", "func_id": "03000002", "title": "余额查询" },
                  { "id": "g:leaf:tailonly", "node_type": "LEAF", "title": "仅尾段" },
                  { "id": "g:node:CATEGORY:2b6fbe3326", "node_type": "CATEGORY", "func_id": "10001", "title": "帐户" },
                  { "id": "weird-vertex", "type": "LEAF", "title": "异形顶点" },
                  { "id": "g:leaf:fallback", "type": "CATEGORY", "func_id": "77" },
                  { "id": "g:leaf:defaulttype", "func_id": "88" },
                  { "id": "g:leaf:withscene", "biz_id": "LEAF:withscene", "node_type": "LEAF", "func_id": "55", "title": "有场景" }
                ]
                """);
    }

    /** 十种边形态：对象端点 / 字符串端点 / valueMap 数组端点 / 端点缺失 / label 与 type 两种键名。 */
    public static JsonNode serverEdges() {
        return Json.read("""
                [
                  { "label": "HAS_CHILD", "OUT": { "id": "g:node:DOMAIN:8d204fac92" }, "IN": { "id": "g:node:CATEGORY:2b6fbe3326" } },
                  { "label": "HAS_CHILD", "OUT": { "id": "g:node:CATEGORY:2b6fbe3326" }, "IN": { "id": "g:leaf:03000001" } },
                  { "label": "SAME_AS", "outV": "g:leaf:03000001", "inV": "g:leaf:03000002" },
                  { "type": "CONFUSABLE_WITH", "out": "g:leaf:03000002", "in": "g:leaf:03000001", "confusable_note": " 口径不同 ", "similarity": "", "difference": "余额 vs 明细" },
                  { "label": "HAS_SCENE", "OUT": { "id": "g:leaf:withscene" }, "IN": { "id": "g:scene:55:0" } },
                  { "label": "HAS_TEXT", "OUT": { "id": "g:scene:55:0" }, "IN": { "id": "g:st:55:0:alias:0" } },
                  { "label": "HAS_CHILD", "OUT": { "id": "g:leaf:03000001" } },
                  { "label": "HAS_CHILD", "IN": { "id": "g:leaf:03000001" } },
                  { "OUT": { "id": "g:leaf:03000001" }, "IN": { "id": "g:leaf:03000002" } },
                  { "label": "HAS_CHILD", "OUT": [{ "id": "g:leaf:fallback" }], "IN": [{ "id": "g:leaf:defaulttype" }] }
                ]
                """);
    }

    public static JsonNode serverScenes() {
        return Json.read("""
                [
                  { "id": "g:scene:55:0", "scene_type": "QUERY", "scene_index": 0, "leaf_ref": "g:leaf:withscene" },
                  { "biz_id": "g:scene:55:1", "scene_type": ["DO"], "scene_index": ["x"], "leaf_ref": ["g:leaf:withscene"] },
                  { "scene_type": "ASK", "scene_index": 2, "leaf_ref": "g:leaf:withscene" }
                ]
                """);
    }

    /**
     * SceneText 行：故意乱序，且 seq 跨越「字符串序与数值序分界」（{@code :10:} vs {@code :2:}）——
     * 按字符串排会让整组错位，Node 源码注释里记着实测误判 11030 条「同 pk 改文案」的事故。
     */
    public static JsonNode serverSceneTexts() {
        return Json.read("""
                [
                  { "id": "g:st:55:0:alias:10", "leaf_ref": "g:leaf:withscene", "scene_ref": "g:scene:55:0", "text_kind": "alias", "text": "第十条别名", "title": "有场景" },
                  { "id": "g:st:55:0:alias:2", "leaf_ref": "g:leaf:withscene", "scene_ref": "g:scene:55:0", "text_kind": "alias", "text": "第二条别名" },
                  { "id": "g:st:55:0:alias:0", "leaf_ref": "g:leaf:withscene", "scene_ref": "g:scene:55:0", "text_kind": "alias", "text": "第一条别名" },
                  { "id": "g:st:55:0:title_description:0", "leaf_ref": "g:leaf:withscene", "scene_ref": "g:scene:55:0", "text_kind": "title_description", "text": "查卡号：卡号是多少" },
                  { "id": "g:st:55:1:alias:0", "leaf_ref": "", "scene_ref": "g:scene:55:1", "text": "无 leaf_ref" },
                  { "id": "g:st:99:0:alias:0", "leaf_ref": "g:leaf:03000001", "scene_ref": "g:scene:nope", "text_kind": "alias", "text": "孤立素材", "biz_id": "LEAF:x" },
                  { "id": "g:st:tail:0:alias:0", "leaf_ref": "g:node:CATEGORY:2b6fbe3326", "scene_ref": "g:scene:55:0", "text_kind": "recall_term_set", "text": "尾段非数字" },
                  { "id": "g:st:55:0:alias:nan", "leaf_ref": "g:leaf:withscene", "scene_ref": "g:scene:55:0", "text_kind": "alias", "text": "seq 非数字" }
                ]
                """);
    }

    /** {@code documentFromHugeGraph} 的完整入参。 */
    public static ObjectNode serverInput() {
        ObjectNode input = Json.obj();
        input.set("vertices", serverVertices());
        input.set("edges", serverEdges());
        input.set("scenes", serverScenes());
        input.set("sceneTexts", serverSceneTexts());
        return input;
    }

    /**
     * dump 脚本为 {@code edgeFromHugeGraph} 准备的两张映射表：先用
     * {@link GraphServerBaseline#nodeFromHugeGraphVertex} 还原每个顶点，再按同一段逻辑建索引。
     */
    public static Map<String, String> idToDocId() {
        Map<String, String> map = new LinkedHashMap<>();
        for (JsonNode vertex : serverVertices()) {
            ObjectNode node = GraphServerBaseline.nodeFromHugeGraphVertex(vertex, null);
            map.put(vertexId(vertex), node.path("id").asText(""));
        }
        return map;
    }

    public static Map<String, String> idToNodeKey() {
        Map<String, String> map = new LinkedHashMap<>();
        for (JsonNode vertex : serverVertices()) {
            ObjectNode node = GraphServerBaseline.nodeFromHugeGraphVertex(vertex, null);
            String funcId = node.path("properties").path("func_id").asText("");
            map.put(vertexId(vertex), funcId.isEmpty() ? node.path("id").asText("") : funcId);
        }
        return map;
    }

    private static String vertexId(JsonNode vertex) {
        JsonNode id = vertex.get("id");
        return JsonValues.truthy(id) ? JsonValues.jsString(id) : "";
    }
}
