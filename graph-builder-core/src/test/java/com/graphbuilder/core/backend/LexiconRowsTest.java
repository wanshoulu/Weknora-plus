package com.graphbuilder.core.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.vector.LexiconGolden;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 词表行构建的单测（docs/07-milvus-keyword-recall.md §10.1 的 L1 ~ L6 / L15 / L16）。
 *
 * <p>输入一律走真实的 {@link TreeRows#buildSceneRows}：词表行的字段全部取自它的产物，
 * 手搓一份「理想行」会把两个类之间的口径漂移藏起来（{@code props.sd_description} 换源、
 * {@code title} 的 {@code properties.title || node.id} 回落、{@code string_list} 的 trim + 丢空串
 * 都是它的行为，不是本类的）。
 *
 * <p>比对分两种：<b>字段映射</b>逐字对 golden（{@code lexiconEntity} 段，键序即契约）；
 * <b>不变式</b>直接断言（不产出 {@code sd_intent_type}、重复元素不去重、词组不拆、幂等、按字节判长）。
 */
@DisplayName("词表行构建：字段映射 / leaf_ref 解析 / 空数组 / 超限报错 / 幂等")
class LexiconRowsTest {

    private static final String GRAPH_ID = DeployGolden.GRAPH_ID;

    private static final int DIM = LexiconRows.DEFAULT_PLACEHOLDER_DIM;

    @AfterAll
    static void allCasesCovered() {
        LexiconGolden.assertSectionCovered("lexiconEntity");
        LexiconGolden.flushDump();
    }

    // ── L1：字段映射与键序 ──

    @Test
    @DisplayName("L1：14 个键、键序即契约，值逐字来自 buildSceneRows 的产物")
    void mapsAllFourteenFields() {
        ObjectNode document = doc(DeployGolden.sceneNode("LEAF:scene1", null));
        JsonNode entity = firstEntity(document, GRAPH_ID);

        List<String> keys = new ArrayList<>();
        entity.fieldNames().forEachRemaining(keys::add);
        assertThat(keys).as("实体键序").containsExactlyElementsOf(LexiconRows.LEXICON_ENTITY_FIELDS);
        assertThat(entity.path("pk").asText())
                .isEqualTo(GraphIds.sceneNodeId(GRAPH_ID, "F001", 0));
        assertThat(entity.path("leaf_ref").asText())
                .isEqualTo(GraphIds.leafNodeId(GRAPH_ID, "F001"));
        assertThat(entity.path("scene_index").asInt()).isZero();
        assertThat(entity.path("title").asText()).isEqualTo("查询卡号");
        assertThat(entity.path("func_id").asText()).isEqualTo("F001");
        assertThat(entity.path("menu").asText()).isEqualTo("账户管理");
        assertThat(entity.path("desc").asText()).isEqualTo("查卡号");
        assertThat(entity.path("placeholder_vector")).hasSize(DIM);

        LexiconGolden.assertCase("lexiconEntity", "full", LexiconGolden.outcome(() -> firstEntity(document, GRAPH_ID)));
    }

    @Test
    @DisplayName("L1b：rp_* 重复元素不去重、不排序（U-12：保「与图库逐字相同」）")
    void keepsDuplicateElementsInOrder() {
        ObjectNode document = doc(node("LEAF:dup", scene("QUERY", "说明",
                new String[]{"查卡号", "查卡号", "卡号"}, new String[]{"卡号", "卡号"},
                new String[]{"卡号 查询"}, new String[]{})));
        JsonNode entity = firstEntity(document, GRAPH_ID);

        assertThat(JsonValues.stringList(entity.get("rp_aliases")))
                .containsExactly("查卡号", "查卡号", "卡号");
        assertThat(JsonValues.stringList(entity.get("rp_recall_terms")))
                .containsExactly("卡号", "卡号");
        LexiconGolden.assertCase("lexiconEntity", "duplicatesKept",
                LexiconGolden.outcome(() -> firstEntity(document, GRAPH_ID)));
    }

    @Test
    @DisplayName("L1c：menu 缺席写空串，且不产出已撤销的 sd_intent_type（U-20）")
    void writesEmptyMenuAndDropsIntentType() {
        ObjectNode document = doc(node("LEAF:nomenu", scene("DO", "转账说明",
                new String[]{"转账"}, new String[]{}, new String[]{}, new String[]{}),
                "menu", "", "func_id", ""));
        JsonNode entity = firstEntity(document, GRAPH_ID);

        assertThat(entity.path("menu").asText()).isEmpty();
        assertThat(entity.path("func_id").asText()).isEmpty();
        assertThat(entity.has("sd_intent_type"))
                .as("sd_intent_type 与 scene_type 逐字同值，已按 U-20 撤销")
                .isFalse();
        assertThat(entity.path("leaf_ref").asText())
                .as("func_id 为空 ⇒ leafKey 回落文档节点 id")
                .isEqualTo(GraphIds.leafNodeId(GRAPH_ID, "LEAF:nomenu"));
        LexiconGolden.assertCase("lexiconEntity", "emptyMenu",
                LexiconGolden.outcome(() -> firstEntity(document, GRAPH_ID)));
    }

    @Test
    @DisplayName("L1d：desc 取场景块的 sd_description，而不是节点级 description（v3.4 换源）")
    void takesDescriptionFromSceneBlock() {
        // 节点级 description 只在模板 declared 含 description 时才写（IdTreeMapper.java:664），
        // 而 sd_description 由 buildScene 无条件写 ⇒ 词表必须取后者，否则可能恒为空
        ObjectNode document = doc(node("LEAF:desc", scene("QUERY", "场景级说明",
                new String[]{}, new String[]{}, new String[]{}, new String[]{}),
                "description", "节点级说明"));
        JsonNode entity = firstEntity(document, GRAPH_ID);

        assertThat(entity.path("desc").asText()).isEqualTo("场景级说明");
        LexiconGolden.assertCase("lexiconEntity", "descFromSceneBlock",
                LexiconGolden.outcome(() -> firstEntity(document, GRAPH_ID)));
    }

    @Test
    @DisplayName("L1e：scene_type 是场景类型（QUERY/DO/…），不是文档节点类型（LEAF/CATEGORY/DOMAIN）")
    void sceneTypeComesFromSceneNotNode() {
        ObjectNode document = doc(node("LEAF:type", scene("CANCEL", "撤销说明",
                new String[]{}, new String[]{}, new String[]{}, new String[]{})));
        JsonNode entity = firstEntity(document, GRAPH_ID);

        assertThat(entity.path("scene_type").asText()).isEqualTo("CANCEL");
        assertThat(document.path("nodes").get(0).path("type").asText()).isEqualTo("LEAF");
        LexiconGolden.assertCase("lexiconEntity", "sceneTypeNotNodeType",
                LexiconGolden.outcome(() -> firstEntity(document, GRAPH_ID)));
    }

    @Test
    @DisplayName("L4：关键词组元素原样保留（含顿号 / 逗号 / 空格），拆分是检索侧的事")
    void keepsTermSetsUnsplit() {
        ObjectNode document = doc(node("LEAF:sets", scene("QUERY", "医保定点药店",
                new String[]{}, new String[]{},
                new String[]{"药店、定点", "医保 定点 药店", "定点,药店"}, new String[]{})));
        JsonNode entity = firstEntity(document, GRAPH_ID);

        assertThat(JsonValues.stringList(entity.get("rp_recall_term_sets")))
                .containsExactly("药店、定点", "医保 定点 药店", "定点,药店");
        LexiconGolden.assertCase("lexiconEntity", "termSetsNotSplit",
                LexiconGolden.outcome(() -> firstEntity(document, GRAPH_ID)));
    }

    // ── L2：leaf_ref 解析 ──

    @Test
    @DisplayName("L2：leaf_ref 走 cypherIdByDocId 命中值，缺席时回落 leafNodeId 拼接")
    void resolvesLeafRefBothWays() {
        ObjectNode document = doc(DeployGolden.sceneNode("LEAF:scene1", null));
        String mapped = GRAPH_ID + ":node:CATEGORY:mapped";
        Map<String, String> anchors = new LinkedHashMap<>();
        anchors.put("LEAF:scene1", mapped);

        JsonNode viaAnchor = LexiconRows.build(document, GRAPH_ID, rows(document), anchors, DIM).get(0);
        JsonNode viaFallback = LexiconRows.build(document, GRAPH_ID, rows(document), Map.of(), DIM).get(0);

        assertThat(viaAnchor.path("leaf_ref").asText()).isEqualTo(mapped);
        assertThat(viaFallback.path("leaf_ref").asText()).isEqualTo(GraphIds.leafNodeId(GRAPH_ID, "F001"));
        LexiconGolden.assertCase("lexiconEntity", "leafRefFromAnchors", LexiconGolden.outcome(() -> viaAnchor));
        LexiconGolden.assertCase("lexiconEntity", "leafRefFallback", LexiconGolden.outcome(() -> viaFallback));
    }

    // ── L3：缺席 → 空数组 ──

    @Test
    @DisplayName("L3：四个 rp_* 缺席 / 非数组 / 全空白都写 []（U-2：不设 nullable）")
    void writesEmptyArraysWhenAbsent() {
        // emptyValues 夹具：aliases=[]、recallTerms 全空白、recallTermSets 不是数组、negativeExamples=null
        ObjectNode document = doc(DeployGolden.sceneNode("LEAF:empty",
                DeployGolden.overrides("scenes", DeployGolden.scenesText("emptyValues"))));
        JsonNode entity = firstEntity(document, GRAPH_ID);

        for (String field : LexiconRows.LEXICON_ARRAY_FIELDS) {
            assertThat(entity.get(field)).as("%s 应是空数组而不是 null", field).isEmpty();
            assertThat(entity.get(field).isArray()).as("%s 的 JSON 类型", field).isTrue();
        }
        assertThat(entity.path("desc").asText()).isEmpty();
        LexiconGolden.assertCase("lexiconEntity", "emptyArrays",
                LexiconGolden.outcome(() -> firstEntity(document, GRAPH_ID)));
    }

    // ── L5 / L5b / L5c / L15 / L16：长度与容量校验 ──

    @Test
    @DisplayName("L15：长度判定按 UTF-8 字节而不是字符数（Milvus 2.6.0 实测口径）")
    void measuresLengthInUtf8Bytes() {
        assertThat(LexiconRows.utf8Length("字")).isEqualTo(3);
        assertThat(LexiconRows.utf8Length("abc")).isEqualTo(3);
        assertThat(LexiconRows.utf8Length("")).isZero();
        assertThat(LexiconRows.utf8Length("药店、定点")).isEqualTo(15);
        // 170 个汉字 = 510 字节：按字节能过 title 的 512，按字符数也过 —— 区分不了
        // 171 个汉字 = 513 字节：按字节能拒、按字符数（171）会放过 ⇒ 这一条才是真正的判据
        assertThat(LexiconRows.utf8Length("字".repeat(171))).isEqualTo(513);
    }

    @Test
    @DisplayName("L16：title 的字节边界 —— 170 汉字 / 512 ASCII 通过，171 汉字 / 513 ASCII 抛错")
    void enforcesTitleByteBoundary() {
        ObjectNode han170 = titledDoc("字".repeat(170));
        ObjectNode han171 = titledDoc("字".repeat(171));
        ObjectNode ascii512 = titledDoc("a".repeat(512));
        ObjectNode ascii513 = titledDoc("a".repeat(513));

        assertThat(LexiconGolden.outcome(() -> firstEntity(han170, GRAPH_ID)).has("result")).isTrue();
        assertThat(LexiconGolden.outcome(() -> firstEntity(ascii512, GRAPH_ID)).has("result")).isTrue();

        LexiconGolden.assertCase("lexiconEntity", "boundary170Han",
                LexiconGolden.outcome(() -> firstEntity(han170, GRAPH_ID)));
        LexiconGolden.assertCase("lexiconEntity", "boundary512Ascii",
                LexiconGolden.outcome(() -> firstEntity(ascii512, GRAPH_ID)));
        LexiconGolden.assertCase("lexiconEntity", "tooLong171Han",
                LexiconGolden.outcome(() -> firstEntity(han171, GRAPH_ID)));
        LexiconGolden.assertCase("lexiconEntity", "tooLong513Ascii",
                LexiconGolden.outcome(() -> firstEntity(ascii513, GRAPH_ID)));

        JsonNode error = LexiconGolden.outcome(() -> firstEntity(han171, GRAPH_ID)).get("error");
        assertThat(error.path("code").asText()).isEqualTo("MILVUS_LEXICON_VALUE_TOO_LONG");
        assertThat(error.path("name").asText()).isEqualTo("MilvusError");
        assertThat(error.path("message").asText())
                .as("文案同时给字符数与字节数，排查时两者都要看")
                .contains("字符=171").contains("字节=513").contains("上限=512").contains("field=title");
        assertThat(error.path("body").path("bytes").asInt()).isEqualTo(513);
        assertThat(error.path("body").path("pk").asText()).startsWith(GRAPH_ID + ":scene:");
    }

    @Test
    @DisplayName("L5：数组元素超长抛 MILVUS_LEXICON_VALUE_TOO_LONG，body 带 pk / field / chars / bytes / max")
    void rejectsOverlongArrayElement() {
        ObjectNode document = doc(node("LEAF:long", scene("QUERY", "说明",
                new String[]{"a".repeat(513)}, new String[]{}, new String[]{}, new String[]{})));
        LexiconGolden.assertCase("lexiconEntity", "arrayElementTooLong",
                LexiconGolden.outcome(() -> firstEntity(document, GRAPH_ID)));

        JsonNode error = LexiconGolden.outcome(() -> firstEntity(document, GRAPH_ID)).get("error");
        assertThat(error.path("code").asText()).isEqualTo("MILVUS_LEXICON_VALUE_TOO_LONG");
        assertThat(error.path("body").path("field").asText()).isEqualTo("rp_aliases");
        assertThat(error.path("body").path("max").asInt())
                .isEqualTo(LexiconRows.ARRAY_ELEMENT_MAX_LENGTH);
    }

    @Test
    @DisplayName("L5b：元素个数 > max_capacity 抛 MILVUS_LEXICON_ARRAY_TOO_LARGE（个数与字节无关）")
    void rejectsOversizedArray() {
        int oversized = LexiconRows.ARRAY_MAX_CAPACITY + 1;
        ObjectNode document = doc(node("LEAF:many", scene("QUERY", "说明",
                repeated("词", oversized), new String[]{}, new String[]{}, new String[]{})));
        LexiconGolden.assertCase("lexiconEntity", "tooManyElements",
                LexiconGolden.outcome(() -> firstEntity(document, GRAPH_ID)));

        JsonNode error = LexiconGolden.outcome(() -> firstEntity(document, GRAPH_ID)).get("error");
        assertThat(error.path("code").asText()).isEqualTo("MILVUS_LEXICON_ARRAY_TOO_LARGE");
        assertThat(error.path("body").path("size").asInt()).isEqualTo(oversized);
        assertThat(error.path("body").path("max").asInt()).isEqualTo(LexiconRows.ARRAY_MAX_CAPACITY);
    }

    @Test
    @DisplayName("L5c：个数恰好 max_capacity 通过（<=，不是 <）")
    void acceptsArrayAtCapacity() {
        ObjectNode document = doc(node("LEAF:cap", scene("QUERY", "说明",
                repeated("词", LexiconRows.ARRAY_MAX_CAPACITY), new String[]{}, new String[]{}, new String[]{})));
        JsonNode entity = firstEntity(document, GRAPH_ID);
        assertThat(entity.get("rp_aliases")).hasSize(LexiconRows.ARRAY_MAX_CAPACITY);
    }

    @Test
    @DisplayName("graph_id 超 128 字节抛错（pk 先过校验，错误落在 graph_id 上）")
    void rejectsOverlongGraphId() {
        String longGraphId = "g".repeat(129);
        ObjectNode document = doc(DeployGolden.sceneNode("LEAF:scene1", null));
        LexiconGolden.assertCase("lexiconEntity", "graphIdTooLong", LexiconGolden.outcome(() -> {
            ArrayNode entities = LexiconRows.build(document, longGraphId,
                    TreeRows.buildSceneRows(document, longGraphId).rows(), Map.of(), DIM);
            return entities.get(0);
        }));
        JsonNode error = LexiconGolden.outcome(() -> LexiconRows
                .build(document, longGraphId, TreeRows.buildSceneRows(document, longGraphId).rows(), Map.of(), DIM)
                .get(0)).get("error");
        assertThat(error.path("code").asText()).isEqualTo("MILVUS_LEXICON_VALUE_TOO_LONG");
        assertThat(error.path("body").path("field").asText()).isEqualTo("graph_id");
    }

    @Test
    @DisplayName("行缺少 sceneId 时报 MILVUS_ENTITY_INVALID（复用既有码，不静默丢行）")
    void rejectsRowWithoutSceneId() {
        ArrayNode rows = Json.arr();
        rows.add(Json.read("[1,2]"));
        ObjectNode document = doc(DeployGolden.sceneNode("LEAF:scene1", null));
        LexiconGolden.assertCase("lexiconEntity", "missingSceneId", LexiconGolden.outcome(() -> {
            ObjectNode row = Json.obj();
            row.put("title", "没有 sceneId");
            return LexiconRows.toEntity(GRAPH_ID, row, null, Map.of(), DIM);
        }));
        LexiconGolden.assertCase("lexiconEntity", "rowNotObject", LexiconGolden.outcome(() ->
                LexiconRows.build(document, GRAPH_ID, rows, Map.of(), DIM)));
    }

    // ── L6：幂等 ──

    @Test
    @DisplayName("L6：同一文档构建两次，pk 集合与实体逐字节相同（增量方案成立的唯一前提）")
    void buildsDeterministically() {
        ObjectNode document = doc(
                DeployGolden.sceneNode("LEAF:scene1", null),
                node("LEAF:other", scene("DO", "转账", new String[]{"转账"}, new String[]{"转"},
                        new String[]{"跨行、转账"}, new String[]{"查询"}), "func_id", "F002", "title", "跨行转账"));

        String first = Json.stringify(LexiconRows.build(document, GRAPH_ID, rows(document), Map.of(), DIM));
        String second = Json.stringify(LexiconRows.build(document, GRAPH_ID, rows(document), Map.of(), DIM));
        assertThat(first).isEqualTo(second);

        ArrayNode entities = LexiconRows.build(document, GRAPH_ID, rows(document), Map.of(), DIM);
        assertThat(entities).hasSize(2);
        assertThat(entities.get(0).path("pk").asText()).endsWith(":scene:F001:0");
        assertThat(entities.get(1).path("pk").asText()).endsWith(":scene:F002:0");
        assertThat(entities.get(1).path("scene_type").asText()).isEqualTo("DO");
        assertThat(JsonValues.stringList(entities.get(1).get("rp_recall_term_sets")))
                .containsExactly("跨行、转账");
    }

    @Test
    @DisplayName("多场景：scene_index 按承载节点内序号递增，pk 互不相同")
    void indexesMultipleScenesPerNode() {
        ObjectNode document = doc(DeployGolden.sceneNode("LEAF:multi",
                DeployGolden.overrides("scenes", DeployGolden.scenesText("multiScene"))));
        ArrayNode entities = LexiconRows.build(document, GRAPH_ID, rows(document), Map.of(), DIM);

        assertThat(entities).hasSize(3);
        List<Integer> indexes = new ArrayList<>();
        List<String> pks = new ArrayList<>();
        for (JsonNode entity : entities) {
            indexes.add(entity.path("scene_index").asInt());
            pks.add(entity.path("pk").asText());
        }
        assertThat(indexes).containsExactly(0, 1, 2);
        assertThat(pks).doesNotHaveDuplicates();
    }

    @Test
    @DisplayName("占位向量：维度可覆盖，值恒为全 0 常量（不需要 embedding，也不需要增量回填）")
    void buildsConstantPlaceholderVector() {
        ObjectNode document = doc(DeployGolden.sceneNode("LEAF:scene1", null));
        JsonNode entity = LexiconRows.build(document, GRAPH_ID, rows(document), Map.of(), 8).get(0);

        assertThat(entity.get("placeholder_vector")).hasSize(8);
        for (JsonNode value : entity.get("placeholder_vector")) {
            assertThat(value.asDouble()).isZero();
        }
        assertThat(Json.stringify(LexiconRows.placeholderVector(DIM))).isEqualTo("[0,0,0,0]");
        assertThat(Json.stringify(LexiconRows.placeholderVector(0)))
                .as("维度非法时兜底 1，绝不产出空数组（Milvus 会拒）")
                .isEqualTo("[0]");
    }

    @Test
    @DisplayName("常量自洽：三份字段名清单与 max_length 表互相对齐（改 schema 时防漏改）")
    void constantsStayAligned() {
        assertThat(LexiconRows.LEXICON_ENTITY_FIELDS).hasSize(14);
        assertThat(LexiconRows.LEXICON_SCHEMA_FIELDS).hasSize(13);
        assertThat(LexiconRows.LEXICON_FIELDS).hasSize(12);
        assertThat(LexiconRows.LEXICON_ENTITY_FIELDS.subList(0, 13))
                .containsExactlyElementsOf(LexiconRows.LEXICON_SCHEMA_FIELDS);
        assertThat(LexiconRows.LEXICON_ENTITY_FIELDS.get(13))
                .isEqualTo(LexiconRows.PLACEHOLDER_VECTOR_FIELD);
        assertThat(LexiconRows.LEXICON_FIELDS)
                .doesNotContain("graph_id", LexiconRows.PLACEHOLDER_VECTOR_FIELD);
        assertThat(LexiconRows.LEXICON_MAX_LENGTH).hasSize(8);
        assertThat(LexiconRows.LEXICON_MAX_LENGTH.keySet())
                .containsExactly("pk", "graph_id", "leaf_ref", "title", "func_id", "menu", "scene_type", "desc");
        assertThat(LexiconRows.LEXICON_ARRAY_FIELDS).hasSize(4);
    }

    // ── 夹具 ──

    private static ArrayNode rows(ObjectNode document) {
        return TreeRows.buildSceneRows(document, GRAPH_ID).rows();
    }

    private static JsonNode firstEntity(ObjectNode document, String graphId) {
        return LexiconRows.build(document, graphId, TreeRows.buildSceneRows(document, graphId).rows(),
                Map.of(), DIM).get(0);
    }

    private static ObjectNode doc(JsonNode... nodes) {
        ArrayNode list = Json.arr();
        for (JsonNode node : nodes) {
            list.add(node);
        }
        return DeployGolden.sceneDoc(list);
    }

    /** 承载场景的 LEAF 节点：{@code scenes} 用给定块，其余属性可成对覆盖。 */
    private static ObjectNode node(String id, JsonNode scene, String... overrides) {
        ObjectNode properties = DeployGolden.overrides("scenes", Json.write(scenes(scene)));
        for (int index = 0; index + 1 < overrides.length; index += 2) {
            properties.put(overrides[index], overrides[index + 1]);
        }
        return DeployGolden.sceneNode(id, properties);
    }

    private static ObjectNode titledDoc(String title) {
        return doc(node("LEAF:title", scene("QUERY", "说明", new String[]{}, new String[]{},
                new String[]{}, new String[]{}), "title", title));
    }

    private static ArrayNode scenes(JsonNode... items) {
        ArrayNode list = Json.arr();
        for (JsonNode item : items) {
            list.add(item);
        }
        return list;
    }

    /** 一个场景块，四个 {@code rp_*} 与 {@code semantic_definition.description} 都可控。 */
    private static ObjectNode scene(String sceneType, String description,
                                    String[] aliases, String[] terms, String[] termSets, String[] negatives) {
        ObjectNode semantic = Json.obj();
        semantic.put("description", description);
        ObjectNode retrieval = Json.obj();
        retrieval.set("aliases", strings(aliases));
        retrieval.set("recallTerms", strings(terms));
        retrieval.set("recallTermSets", strings(termSets));
        retrieval.set("negativeExamples", strings(negatives));
        ObjectNode block = Json.obj();
        block.put("scene_type", sceneType);
        block.set("semantic_definition", semantic);
        block.set("retrieval_profile", retrieval);
        return block;
    }

    private static ArrayNode strings(String[] values) {
        ArrayNode list = Json.arr();
        for (String value : values) {
            list.add(value);
        }
        return list;
    }

    private static String[] repeated(String unit, int count) {
        String[] values = new String[count];
        for (int index = 0; index < count; index++) {
            values[index] = unit + index;
        }
        return values;
    }
}
