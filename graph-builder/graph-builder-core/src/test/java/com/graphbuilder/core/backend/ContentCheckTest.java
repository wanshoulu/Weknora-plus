package com.graphbuilder.core.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 内容比对行为测试（{@code content-check.js}）。
 *
 * <p>与 golden 对拍的分工：golden 逐字节校验「产物」，本类校验「行为」——
 * 期望怎么构建、偏差怎么计数、失败文案长什么样。夹具与 Node 侧
 * {@code tests/graph-content-check.test.js} 一一对应，改一边必须同步改另一边。
 *
 * <p>⚠ Node 的 {@code buildExpectedContent} 把场景/文本装在 {@code Map} 里，
 * 而 {@code JSON.stringify(new Map(…))} 恒为 <code>{}</code>；Java 侧走
 * {@link ContentCheck.ExpectedContent} 的 {@code scenes()} / {@code texts()} 旁路取真身，
 * {@code json()} 里那两个键必须是空对象。
 */
@DisplayName("内容比对：buildExpectedContent / compare* / buildActualContent")
class ContentCheckTest {

    private static final JsonNode TREE = Json.read("""
            {
              "leafRows": [{ "cypherId": "g1:leaf:10001", "title": "余额查询" }],
              "treeRows": [
                { "cypherId": "g1:node:n-root", "type": "ROOT", "name": "手机银行" },
                { "cypherId": "g1:node:n-cat", "type": "CATEGORY", "name": "帐户" }
              ]
            }
            """);

    /** 同一场景的两条素材：Scene.title 只应贡献一个期望标题。 */
    private static final JsonNode VECTOR_ROWS = Json.read("""
            [
              { "textId": "g1:st:10001:0:alias:0", "text": "卡里还有多少钱", "sceneId": "g1:scene:10001:0",
                "sceneType": "查询", "sceneIndex": 0, "leafRef": "g1:leaf:10001", "leafTitle": "余额查询" },
              { "textId": "g1:st:10001:0:alias:1", "text": "查余额", "sceneId": "g1:scene:10001:0",
                "sceneType": "查询", "sceneIndex": 0, "leafRef": "g1:leaf:10001", "leafTitle": "余额查询" }
            ]
            """);

    /** {@code leaf_key} 只有 Neo4j 写，由 sceneRows 补进期望。 */
    private static final JsonNode SCENE_ROWS = Json.read("""
            [{ "sceneId": "g1:scene:10001:0", "leafKey": "10001" }]
            """);

    private static final JsonNode SCENE_FIELDS = Json.read("""
            ["scene_type", "scene_index", "leaf_ref", "leaf_key"]
            """);

    /** 服务器回读的原始集合（{@code readServerBaseline} 的 {@code raw}）。 */
    private static final JsonNode RAW = Json.read("""
            {
              "vertices": [
                { "id": "g1:node:n-root", "title": "手机银行" },
                { "id": "g1:node:n-cat", "title": "帐户" },
                { "id": "g1:leaf:10001", "title": "余额查询" }
              ],
              "scenes": [{
                "id": "g1:scene:10001:0", "title": "余额查询", "scene_type": "查询",
                "scene_index": 0, "leaf_ref": "g1:leaf:10001", "leaf_key": "10001"
              }],
              "sceneTexts": [
                { "id": "g1:st:10001:0:alias:0", "text": "卡里还有多少钱" },
                { "id": "g1:st:10001:0:alias:1", "text": "查余额" }
              ],
              "edges": [{ "label": "HAS_SCENE", "OUT": { "id": "g1:leaf:10001" }, "IN": { "id": "g1:scene:10001:0" } }]
            }
            """);

    private static ContentCheck.ExpectedContent expectedContent() {
        return ContentCheck.buildExpectedContent(TREE, VECTOR_ROWS, SCENE_ROWS);
    }

    private static ObjectNode options() {
        ObjectNode options = Json.obj();
        options.set("sceneFields", SCENE_FIELDS.deepCopy());
        return options;
    }

    /** {@code failures.join(',')}：上游用正则匹配，这里直接看整串更好定位。 */
    private static String failures(JsonNode result) {
        List<String> lines = new ArrayList<>();
        for (JsonNode failure : result.path("failures")) {
            lines.add(failure.asText());
        }
        return String.join(",", lines);
    }

    private static List<String> samples(JsonNode result) {
        List<String> lines = new ArrayList<>();
        for (JsonNode sample : result.path("samples")) {
            lines.add(sample.asText());
        }
        return lines;
    }

    @Test
    @DisplayName("buildExpectedContent：标题/场景字段/文本/ROOT id 期望")
    void buildsExpectedContent() {
        ContentCheck.ExpectedContent content = expectedContent();

        assertThat(Json.write(content.titles().path("node")))
                .isEqualTo("[\"余额查询\",\"手机银行\",\"帐户\"]");
        assertThat(Json.write(content.titles().path("scene"))).isEqualTo("[\"余额查询\"]");

        assertThat(content.scenes().size()).isEqualTo(1);
        assertThat(Json.write(content.scenes().get("g1:scene:10001:0")))
                .isEqualTo("{\"scene_type\":\"查询\",\"scene_index\":0,"
                        + "\"leaf_ref\":\"g1:leaf:10001\",\"leaf_key\":\"10001\"}");
        assertThat(content.texts().get("g1:st:10001:0:alias:0").asText()).isEqualTo("卡里还有多少钱");
        assertThat(Json.write(content.rootIds())).isEqualTo("[\"g1:node:n-root\"]");

        // 可序列化视图里 scenes / texts 必须是空对象（Node 的 Map 序列化不出来）
        assertThat(Json.write(content.json())).isEqualTo("""
                {"titles":{"node":["余额查询","手机银行","帐户"],"scene":["余额查询"]},\
                "scenes":{},"texts":{},"rootIds":["g1:node:n-root"]}""");
    }

    @Test
    @DisplayName("compareTitles：数量相同但值不同也能发现")
    void comparesTitles() {
        JsonNode expected = Json.read("""
                { "node": ["A", "B"], "scene": ["X"] }
                """);

        ObjectNode ok = ContentCheck.compareTitles(expected, Json.read("""
                { "node": ["A", "B"], "scene": ["X"] }
                """));
        assertThat(ok.get("ok").booleanValue()).isTrue();

        ObjectNode bad = ContentCheck.compareTitles(expected, Json.read("""
                { "node": ["A", "C"], "scene": ["X"] }
                """));
        assertThat(bad.get("ok").booleanValue()).isFalse();
        assertThat(bad.path("failures").get(0).asText()).contains("FunctionNode.title 不一致");
        assertThat(bad.path("failures").get(0).asText()).contains("缺失 \"B\"").contains("多出 \"C\"");
    }

    @Test
    @DisplayName("compareSceneFields：字段值/缺失场景分别计数，leaf_key 不在期望时不比较")
    void comparesSceneFields() {
        JsonNode expected = Json.read("""
                {
                  "s1": { "scene_type": "查询", "scene_index": 0, "leaf_ref": "leaf:1" },
                  "s2": { "scene_type": "办理", "scene_index": 1, "leaf_ref": "leaf:2", "leaf_key": "2" }
                }
                """);
        JsonNode actual = Json.read("""
                [
                  { "id": "s1", "scene_type": "查询", "scene_index": 0, "leaf_ref": "leaf:1" },
                  { "id": "s2", "scene_type": "查询", "scene_index": 1, "leaf_ref": "leaf:2", "leaf_key": "2" }
                ]
                """);

        ObjectNode result = ContentCheck.compareSceneFields(expected, actual, SCENE_FIELDS);
        assertThat(result.get("ok").booleanValue()).isFalse();
        assertThat(result.path("fields").path("scene_type").path("mismatch").asInt()).isEqualTo(1);
        assertThat(result.path("fields").path("scene_type").path("missing").asInt()).isZero();
        assertThat(failures(result)).contains("Scene.scene_type 不一致=1");

        // 只给一条实际场景：s2 整条不存在 → 计入 missing 而不是 mismatch
        ArrayNode onlyFirst = Json.arr();
        onlyFirst.add(actual.get(0));
        ObjectNode missing = ContentCheck.compareSceneFields(expected, onlyFirst, Json.read("""
                ["scene_type"]
                """));
        assertThat(missing.path("fields").path("scene_type").path("missing").asInt()).isEqualTo(1);
        assertThat(failures(missing)).contains("含缺失场景 1");

        // s1 没有 leaf_key 期望，不应因为实际缺 leaf_key 而报错
        ObjectNode noLeafKey = ContentCheck.compareSceneFields(Json.read("""
                { "s1": { "scene_type": "查询" } }
                """), Json.read("""
                [{ "id": "s1", "scene_type": "查询" }]
                """), Json.read("""
                ["scene_type", "leaf_key"]
                """));
        assertThat(noLeafKey.get("ok").booleanValue()).isTrue();
        assertThat(failures(noLeafKey)).isEmpty();
    }

    @Test
    @DisplayName("compareTexts：文本变更/缺失/多余都计入")
    void comparesTexts() {
        ObjectNode result = ContentCheck.compareTexts(Json.read("""
                { "t1": "原文", "t2": "第二条" }
                """), Json.read("""
                [
                  { "id": "t1", "text": "改过的文本" },
                  { "id": "t3", "text": "多余" }
                ]
                """));

        assertThat(result.get("ok").booleanValue()).isFalse();
        assertThat(result.path("mismatch").asInt()).isEqualTo(1);
        assertThat(result.path("missing").asInt()).isEqualTo(1);
        assertThat(result.path("extra").asInt()).isEqualTo(1);
        assertThat(result.path("failures").get(0).asText()).contains("SceneText.text 不一致=1");
        // 缺失文本的样例用「(不存在)」占位，不是空串
        assertThat(Json.write(result.path("samples"))).contains("(不存在)");
    }

    @Test
    @DisplayName("contentMode：默认 fail，warn/skip 可显式配置")
    void resolvesContentMode() {
        assertThat(ContentCheck.contentMode(Map.of())).isEqualTo("fail");
        assertThat(ContentCheck.contentMode(null)).isEqualTo("fail");
        assertThat(ContentCheck.contentMode(env("CLOSURE_CONTENT_STRICT", "fail"))).isEqualTo("fail");
        assertThat(ContentCheck.contentMode(env("CLOSURE_CONTENT_STRICT", "skip"))).isEqualTo("skip");
        assertThat(ContentCheck.contentMode(env("CLOSURE_CONTENT_STRICT", "warn"))).isEqualTo("warn");
        assertThat(ContentCheck.contentMode(env("CLOSURE_CONTENT_STRICT", "other"))).isEqualTo("fail");
    }

    @Test
    @DisplayName("buildActualContent：顶点/场景/文本归一为与期望同口径")
    void buildsActualContent() {
        ObjectNode actual = ContentCheck.buildActualContent(RAW);

        assertThat(Json.write(actual.path("titles").path("node")))
                .isEqualTo("[\"手机银行\",\"帐户\",\"余额查询\"]");
        assertThat(Json.write(actual.path("titles").path("scene"))).isEqualTo("[\"余额查询\"]");
        assertThat(Json.write(actual.path("sceneFields").get(0)))
                .isEqualTo("{\"id\":\"g1:scene:10001:0\",\"scene_type\":\"查询\",\"scene_index\":0,"
                        + "\"leaf_ref\":\"g1:leaf:10001\",\"leaf_key\":\"10001\"}");
        assertThat(Json.write(actual.path("texts"))).isEqualTo("""
                [{"id":"g1:st:10001:0:alias:0","text":"卡里还有多少钱"},\
                {"id":"g1:st:10001:0:alias:1","text":"查余额"}]""");

        // 兼容 Neo4j readGraphState 的 nodes 字段名
        ObjectNode onlyNodes = Json.obj();
        onlyNodes.set("nodes", RAW.get("vertices"));
        assertThat(Json.write(ContentCheck.buildActualContent(onlyNodes).path("titles").path("node")))
                .isEqualTo(Json.write(actual.path("titles").path("node")));
    }

    @Test
    @DisplayName("compareHasSceneAnchors：Scene.leaf_ref 必须与 HAS_SCENE 的 OUT 端点一致")
    void comparesHasSceneAnchors() {
        JsonNode edges = Json.read("""
                [{ "label": "HAS_SCENE", "OUT": { "id": "leaf:1" }, "IN": { "id": "s1" } }]
                """);

        ObjectNode ok = ContentCheck.compareHasSceneAnchors(Json.read("""
                [{ "id": "s1", "leaf_ref": "leaf:1" }]
                """), edges);
        assertThat(ok.get("ok").booleanValue()).isTrue();

        ObjectNode mismatch = ContentCheck.compareHasSceneAnchors(Json.read("""
                [{ "id": "s1", "leaf_ref": "leaf:2" }]
                """), edges);
        assertThat(mismatch.get("ok").booleanValue()).isFalse();
        assertThat(mismatch.path("mismatch").asInt()).isEqualTo(1);
        assertThat(failures(mismatch)).contains("HAS_SCENE 端点不一致=1");

        ObjectNode missing = ContentCheck.compareHasSceneAnchors(Json.read("""
                [{ "id": "s1", "leaf_ref": "leaf:1" }]
                """), Json.arr());
        assertThat(missing.path("missing").asInt()).isEqualTo(1);
        assertThat(failures(missing)).contains("HAS_SCENE 边缺失=1");
    }

    @Test
    @DisplayName("compareContent：聚合标题/场景字段/文本/端点差异并给出样例")
    void comparesContent() {
        ContentCheck.ExpectedContent expected = expectedContent();

        ObjectNode same = ContentCheck.compareContent(expected, RAW, options());
        assertThat(same.get("ok").booleanValue()).as(failures(same)).isTrue();

        ObjectNode drifted = RAW.deepCopy();
        ObjectNode driftedScene = (ObjectNode) drifted.get("scenes").get(0);
        driftedScene.put("title", "旧标题");
        driftedScene.put("scene_type", "办理");
        ((ObjectNode) drifted.get("sceneTexts").get(0)).put("text", "改过的文本");
        ((ArrayNode) drifted.get("edges")).removeAll();

        ObjectNode bad = ContentCheck.compareContent(expected, drifted, options());
        assertThat(bad.get("ok").booleanValue()).isFalse();
        assertThat(failures(bad))
                .contains("Scene.title 不一致")
                .contains("Scene.scene_type 不一致=1")
                .contains("SceneText.text 不一致=1")
                .contains("HAS_SCENE 边缺失=1");
        assertThat(String.join(",", samples(bad)))
                .contains("Scene.scene_type 样例")
                .contains("SceneText 样例");
    }

    @Test
    @DisplayName("compareContent：期望为 null 时三段早退，不把库内文本判成多余")
    void comparesContentWithoutExpected() {
        ObjectNode result = ContentCheck.compareContent(null, RAW, options());
        assertThat(result.get("ok").booleanValue()).as(failures(result)).isTrue();
        assertThat(failures(result)).isEmpty();
        // 早退分支的 fields 是空对象（不是「每字段 0/0」），texts 的 extra 是 0
        assertThat(Json.write(result.path("scenes").path("fields"))).isEqualTo("{}");
        assertThat(result.path("texts").path("extra").asInt()).isZero();
    }

    private static Map<String, String> env(String key, String value) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put(key, value);
        return env;
    }
}
