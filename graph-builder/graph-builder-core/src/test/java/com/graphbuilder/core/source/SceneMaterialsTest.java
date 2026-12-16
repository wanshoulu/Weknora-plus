package com.graphbuilder.core.source;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.backend.DeployGolden;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 场景素材收集对拍（{@code parity/dump-deploy.js} 的 D 段）。
 *
 * <p>素材是向量库的唯一输入，两类素材的<b>产出顺序</b>直接决定 SceneText 的 seq，
 * 进而决定 pk；顺序错了就是「同 pk 改文案」，闭合校验看不出来（数量对得上）。
 * 因此这里比的是整份产物的 {@code JSON.stringify} 原文。
 *
 * <p>Node 侧行为基准见 {@code tests/scene-text-exporter.test.js}。
 */
@DisplayName("场景素材收集：collectSceneMaterials")
class SceneMaterialsTest {

    private static ArrayNode array(JsonNode... items) {
        ArrayNode node = Json.arr();
        for (JsonNode item : items) {
            node.add(item);
        }
        return node;
    }

    private static ObjectNode doc(JsonNode... nodes) {
        return DeployGolden.sceneDoc(array(nodes));
    }

    private static void assertMaterials(String name, JsonNode document) {
        assertThat(Json.write(SceneMaterials.collectSceneMaterials(document)))
                .as("materials.%s", name)
                .isEqualTo(DeployGolden.segment("materials", name));
    }

    /** golden 里该用例产出的 kind 列表（用于钉住「某一类素材不再产出」这种减法）。 */
    private static List<String> kinds(String name) {
        List<String> kinds = new ArrayList<>();
        Json.read(DeployGolden.segment("materials", name)).path("materials")
                .forEach(material -> kinds.add(material.path("kind").asText()));
        return kinds;
    }

    @Test
    @DisplayName("承载节点类型与 SCENE_META_SECTIONS 同口径（LEAF/CATEGORY/DOMAIN）")
    void sceneNodeTypes() {
        assertThat(SceneMaterials.SCENE_NODE_TYPES).containsExactlyInAnyOrder("LEAF", "CATEGORY", "DOMAIN");
    }

    @Test
    @DisplayName("两类素材：标题+描述合并为一条（全角冒号）、别名；召回词组不参与向量化")
    void threeKinds() {
        assertMaterials("full", doc(DeployGolden.sceneNode()));
        assertMaterials("threeKinds", doc(DeployGolden.sceneNode(null, DeployGolden.overrides("scenes",
                Json.write(Json.read("""
                        [{
                          "scene_type": "QUERY",
                          "semantic_definition": { "userGoal": "查询卡号", "description": "查卡号" },
                          "retrieval_profile": { "aliases": ["查卡号", "卡号是多少"], "recallTerms": ["卡号"], "recallTermSets": ["查卡号"], "negativeExamples": ["查余额"] }
                        }]
                        """))))));
        // 召回词组不再产向量素材（字段仍留在场景元数据里供词法通道使用）
        assertThat(kinds("threeKinds")).doesNotContain("recall_term_set");
    }

    @Test
    @DisplayName("合并降级：仅标题 / 仅描述各自成条（不带分隔符），两者皆无则整条跳过")
    void mergeFallback() {
        assertMaterials("mergeFallback", doc(DeployGolden.sceneNode("LEAF:f2", DeployGolden.overrides(
                "func_id", "F2",
                "scenes", Json.write(Json.read("""
                        [
                          { "scene_type": "QUERY", "semantic_definition": { "userGoal": "查询卡号" } },
                          { "scene_type": "DO", "semantic_definition": { "description": "办理销户" } },
                          { "scene_type": "ASK", "semantic_definition": { "userGoal": "", "description": "  " } }
                        ]
                        """))))));
    }

    @Test
    @DisplayName("recallTerms 与 recallTermSets 都不产素材——两个字段名极易混，一起钉住")
    void recallTermsIgnored() {
        assertMaterials("recallTermsIgnored", doc(DeployGolden.sceneNode("LEAF:rt", DeployGolden.overrides(
                "func_id", "F3",
                "scenes", Json.write(Json.read("""
                        [{ "scene_type": "QUERY", "retrieval_profile": { "recallTerms": ["甲", "乙"], "recallTermSets": ["丙"] } }]
                        """))))));
    }

    @Test
    @DisplayName("跳过分支：非承载类型 / scenes 非法 JSON / 无 scenes 键，都不计入 stats.leaves")
    void skipBranches() {
        assertMaterials("skipBranches", doc(
                bare("C1", "CATEGORY", DeployGolden.overrides("func_id", "F6", "scenes", Json.write(Json.read("""
                        [{ "scene_type": "QUERY", "semantic_definition": { "userGoal": "账户总览" } }]
                        """)))),
                DeployGolden.sceneNode("LEAF:bad", DeployGolden.overrides("func_id", "F5", "scenes", "[broken")),
                bare("D1", "DOMAIN", Json.obj()),
                bare("R1", "ROOT", DeployGolden.overrides("scenes", Json.write(Json.read("""
                        [{ "scene_type": "QUERY", "semantic_definition": { "userGoal": "不读" } }]
                        """))))));
    }

    @Test
    @DisplayName("缺 scene_type / 场景为 null / 纯空白 scene_type：不计 scenes、不产素材")
    void missingSceneType() {
        assertMaterials("missingSceneType", doc(DeployGolden.sceneNode("LEAF:ms", DeployGolden.overrides(
                "func_id", "F7",
                "scenes", Json.write(Json.read("""
                        [
                          { "semantic_definition": { "userGoal": "无类型" } },
                          null,
                          { "scene_type": " ", "semantic_definition": { "userGoal": "空白类型" } }
                        ]
                        """))))));
    }

    @Test
    @DisplayName("无 func_id / 无 title：leafKey 与 leafTitle 回落到文档节点 id")
    void fallbackKeys() {
        ObjectNode properties = Json.obj();
        properties.put("scenes", Json.write(Json.read("""
                [{ "scene_type": "QUERY", "semantic_definition": { "userGoal": "回落" } }]
                """)));
        assertMaterials("fallbackKeys", doc(bare("LEAF:fb", "LEAF", properties)));
    }

    @Test
    @DisplayName("别名里的空白项被过滤；非数组一律当空")
    void blankListItems() {
        assertMaterials("blankListItems", doc(DeployGolden.sceneNode("LEAF:bl", DeployGolden.overrides(
                "func_id", "F8",
                "scenes", Json.write(Json.read("""
                        [{ "scene_type": "QUERY", "retrieval_profile": { "aliases": ["  ", "甲", ""], "recallTermSets": "不是数组" } }]
                        """))))));
    }

    @Test
    @DisplayName("空文档 / null 文档：stats 全零；多场景按数组序编号")
    void degenerateAndMultiScene() {
        assertMaterials("emptyDocument", doc());
        assertMaterials("nullDocument", null);
        assertMaterials("multiScene", doc(DeployGolden.sceneNode("LEAF:multi", DeployGolden.overrides(
                "func_id", "F9", "scenes", DeployGolden.scenesText("multiScene")))));
    }

    /** 裸节点：{@code {id, type, properties}} 三键，properties 直接给定。 */
    private static ObjectNode bare(String id, String type, ObjectNode properties) {
        ObjectNode node = Json.obj();
        node.put("id", id);
        node.put("type", type);
        node.set("properties", properties);
        return node;
    }
}
