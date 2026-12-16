package com.graphbuilder.core.quality;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

import static com.graphbuilder.core.quality.QualityToolsGolden.array;
import static com.graphbuilder.core.quality.QualityToolsGolden.bareNode;
import static com.graphbuilder.core.quality.QualityToolsGolden.doc;
import static com.graphbuilder.core.quality.QualityToolsGolden.node;
import static com.graphbuilder.core.quality.QualityToolsGolden.nodes;
import static com.graphbuilder.core.quality.QualityToolsGolden.props;
import static com.graphbuilder.core.quality.QualityToolsGolden.template;
import static com.graphbuilder.core.quality.QualityToolsGolden.value;

/**
 * {@code collectFillGaps} + {@code buildFillPrompt} 对拍：C 段 34 例、D 段 15 例（外加同样 15 条
 * 行数守卫），全部取自 {@code parity/dump-qualitytools.js}。
 *
 * <p>C 段钉的是「哪些字段算缺口」与「{@code current} 怎么 stringify」；D 段钉的是
 * <b>整段 prompt 逐字</b>——模型对措辞敏感，改一个字都可能让取证质量漂移，所以这里不做
 * 「包含关系」这种松断言，直接全文比对。
 *
 * <p>三处容易写错的地方：
 * <ul>
 *   <li><b>双层循环都带 {@code gaps.length < limit}</b>，所以 {@code cap} 截断会发生在节点中途
 *       （{@code capStopsMidNode}：5 个缺口来自前两个节点，第二个节点只贡献了前两个必填字段）；</li>
 *   <li>{@code cap || 40} 里 {@code 0} 是假值，会<b>回落到 40</b>；负数是真值，等价于「一个都不收」；</li>
 *   <li>{@code current} 走 {@code String(value)}：{@code [1,2]} → {@code "1,2"}、
 *       {@code {a:1}} → {@code "[object Object]"}、{@code []} → {@code ""}。</li>
 * </ul>
 *
 * <p>{@code nullNodeInList} 按台账 #104 的手法<b>双向登记</b>：Node 的
 * {@code fieldsByType[n.type]} 遇到 {@code nodes} 里的 {@code null} 会抛 TypeError，
 * golden 如实记下 V8 原文；Java 侧按「跳过该节点」处理。
 */
@DisplayName("缺口收集与填充 prompt：cap 截断 / 必填判定 / current 口径 / prompt 全文")
class GraphQualityToolsGapsTest {

    private static final String GAPS = "gaps";
    private static final String PROMPT = "prompt";
    private static final String LINE_COUNTS = "promptLineCounts";

    private static void matchesGaps(String name, JsonNode document, JsonNode templateNode, int cap) {
        QualityToolsGolden.assertSegment(GAPS, name,
                Json.stringify(GraphQualityTools.collectFillGaps(document, templateNode, cap)));
    }

    private static void matchesGaps(String name, JsonNode document, JsonNode templateNode) {
        matchesGaps(name, document, templateNode, 0);
    }

    private static void matchesGaps(String name, JsonNode document) {
        matchesGaps(name, document, template(), 0);
    }

    private static String prompt(ArrayNode gaps, JsonNode templateNode, JsonNode sourceText) {
        return GraphQualityTools.buildFillPrompt(gaps, templateNode, sourceText);
    }

    /** 同时钉 prompt 全文与它的行数（golden 的 D 段与 promptLineCounts 段）。 */
    private static void matchesPrompt(String name, ArrayNode gaps, JsonNode templateNode, JsonNode sourceText) {
        String text = prompt(gaps, templateNode, sourceText);
        QualityToolsGolden.assertSegment(PROMPT, name, Json.quote(text));
        QualityToolsGolden.assertSegment(LINE_COUNTS, name,
                Json.stringify(value(text.split("\n", -1).length)));
    }

    /** {@code gapsOf(document, template)}：D 段的缺口一律由 C 段同一个函数产出，不另造。 */
    private static ArrayNode gapsOf(JsonNode document, JsonNode templateNode) {
        return GraphQualityTools.collectFillGaps(document, templateNode, 0);
    }

    private static ArrayNode intentNodes(int count) {
        ArrayNode result = Json.arr();
        for (int index = 0; index < count; index += 1) {
            result.add(node("n" + index, "INTENT", props()));
        }
        return result;
    }

    /** D 段两条手造缺口用的模板：只有 {@code INTENT}，字段 {@code a}（必填）与 {@code b}（可选）。 */
    private static ObjectNode optionalFieldTemplate() {
        return props("node_types", array(
                props("type", "INTENT", "fields", array(
                        props("key", "a", "required", true),
                        props("key", "b")))));
    }

    private static ArrayNode handBuiltGap(String nodeType, String current) {
        return array(props(
                "nodeId", "n1", "nodeType", nodeType, "nodeLabel", "张三",
                "field", "name", "fieldLabel", "名称", "fieldType", "string", "current", current));
    }

    @AfterAll
    static void guardSections() {
        QualityToolsGolden.assertSectionSize(GAPS);
        QualityToolsGolden.assertSectionSize(PROMPT);
        QualityToolsGolden.assertSectionSize(LINE_COUNTS);
        QualityToolsGolden.assertSectionCovered(GAPS, PROMPT, LINE_COUNTS);
    }

    // ── C. collectFillGaps ──

    @Test
    @DisplayName("空文档与坏形状：document 为 null / nodes 不是数组都回空清单，不抛")
    void emptyAndMalformed() {
        matchesGaps("emptyDocument", doc(nodes(), null));
        matchesGaps("nullDocument", NullNode.getInstance(), template());
        matchesGaps("nodesNotArray", props("nodes", value("nope")));
    }

    @Test
    @DisplayName("模板缺位：template 为 null 或没有 node_types 时字段表为空，收不到任何缺口")
    void templateAbsent() {
        matchesGaps("noTemplate",
                doc(nodes(node("n1", "INTENT", props("name", "", "description", "", "tags", ""))), null), null);
        matchesGaps("templateWithoutNodeTypes",
                doc(nodes(node("n1", "INTENT", props("name", "")))), props("node_types", null));
    }

    @Test
    @DisplayName("必填判定：只有 required 字段进清单，可选字段即使为空也不收")
    void requiredOnly() {
        matchesGaps("allFilled", doc(nodes(node("n1", "INTENT",
                props("name", "张三", "description", "说明", "tags", "a")))));
        matchesGaps("requiredEmpty", doc(nodes(node("n1", "INTENT",
                props("name", "", "description", "说明", "tags", "a")))));
        matchesGaps("requiredMissingKey", doc(nodes(node("n1", "INTENT",
                props("description", "说明", "tags", "a")))));
        matchesGaps("requiredPlaceholder", doc(nodes(node("n1", "INTENT",
                props("name", "待补充", "description", "TBD", "tags", "todo")))));
        matchesGaps("optionalNotCollected", doc(nodes(node("n1", "INTENT",
                props("name", "张三", "description", "说明", "tags", "a", "keywords", array())))));
    }

    @Test
    @DisplayName("字段元数据回落：缺 label 用 key、缺 type 用 string")
    void fieldMetadataFallback() {
        matchesGaps("fieldWithoutLabelFallsBackToKey",
                doc(nodes(node("n1", "CAPABILITY", props("name", "", "owner", "x")))));
        matchesGaps("zeroFieldTypeTemplate", doc(nodes(node("n1", "PLAIN", props()))));
    }

    @Test
    @DisplayName("值形态：0 与 false 不是占位，空数组是，非空数组不是")
    void valueShapes() {
        matchesGaps("zeroIsNotPlaceholder", doc(nodes(node("n1", "INTENT",
                props("name", 0, "description", "说明", "tags", "a")))));
        matchesGaps("falseIsNotPlaceholder", doc(nodes(node("n1", "INTENT",
                props("name", false, "description", "说明", "tags", "a")))));
        matchesGaps("emptyArrayIsPlaceholder", doc(nodes(node("n1", "INTENT",
                props("name", "x", "description", array(), "tags", "a")))));
        matchesGaps("nonEmptyArrayIsNot", doc(nodes(node("n1", "INTENT",
                props("name", "x", "description", array("a"), "tags", "a")))));
    }

    @Test
    @DisplayName("current 的 String() 口径：数组展开成逗号串、对象成 [object Object]、null 成空串")
    void currentStringification() {
        matchesGaps("currentStringifiesArray", doc(nodes(node("n1", "INTENT",
                props("name", "x", "description", array(1, 2), "tags", "a")))));
        matchesGaps("currentStringifiesNumber", doc(nodes(node("n1", "INTENT",
                props("name", "x", "description", 42, "tags", "a")))));
        matchesGaps("currentStringifiesObject", doc(nodes(node("n1", "INTENT",
                props("name", "x", "description", props("a", 1), "tags", "a")))));
        matchesGaps("currentNullBecomesEmpty", doc(nodes(node("n1", "INTENT",
                props("name", "x", "description", null, "tags", "a")))));
    }

    @Test
    @DisplayName("节点缺件：没有 properties / 没有 type 都收不到缺口（字段表查不到）")
    void incompleteNodes() {
        matchesGaps("nodeWithoutProperties", doc(nodes(bareNode("n1", "INTENT"))));
        matchesGaps("nodeWithoutType", doc(nodes(props("id", "n1", "properties", props("name", "")))));
        matchesGaps("unknownNodeType", doc(nodes(node("n1", "LEAF_INTENT", props("name", "")))));
    }

    @Test
    @DisplayName("nodeLabel 的四级真值回落：name → title → goal → id")
    void labelFallbackChain() {
        matchesGaps("labelFallsBackThroughTitle", doc(nodes(node("n1", "INTENT",
                props("name", "", "title", "标题优先", "description", "", "tags", "")))));
        matchesGaps("labelFallsBackToGoal", doc(nodes(node("n1", "INTENT",
                props("name", "", "goal", "目标兜底", "description", "", "tags", "")))));
        matchesGaps("labelFallsBackToId", doc(nodes(node("n1", "INTENT",
                props("description", "", "tags", "")))));
    }

    @Test
    @DisplayName("顺序：字段序跟模板、节点序跟文档，都不排序")
    void ordering() {
        matchesGaps("fieldOrderFollowsTemplate", doc(nodes(node("n1", "INTENT", props()))));
        matchesGaps("nodeOrderPreserved", doc(nodes(
                node("n2", "CAPABILITY", props()),
                node("n1", "INTENT", props()))));
    }

    @Test
    @DisplayName("cap 截断：默认 40、0 回落到 40、负数一个不收、截断落在节点中途")
    void capBehaviour() {
        matchesGaps("defaultCapIsForty", doc(intentNodes(30), null));
        matchesGaps("capStopsMidNode", doc(intentNodes(30), null), template(), 5);
        matchesGaps("capZeroFallsBackToDefault", doc(nodes(node("n1", "INTENT", props()))), template(), 0);
        matchesGaps("capNegative", doc(nodes(node("n1", "INTENT", props()))), template(), -1);
        matchesGaps("capOne", doc(nodes(
                node("n1", "INTENT", props()),
                node("n2", "INTENT", props()))), template(), 1);
    }

    @Test
    @DisplayName("nodes 里的 null：Node 抛 TypeError（golden 记下原文），Java 跳过该节点")
    void nullNodeTolerated() {
        JsonNode thrown = QualityToolsGolden.thrown(GAPS, "nullNodeInList");
        assertThatNameAndMessage(thrown, "Cannot read properties of null (reading 'type')");

        ArrayNode withoutNull = GraphQualityTools.collectFillGaps(
                doc(nodes(node("n1", "INTENT", props("name", ""))), null), template(), 0);
        ArrayNode withNull = GraphQualityTools.collectFillGaps(
                doc(nodes(NullNode.getInstance(), node("n1", "INTENT", props("name", ""))), null),
                template(), 0);
        assertThat(Json.stringify(withNull))
                .as("Java 跳过 null 节点后，缺口清单应与「只有 n1」时完全一致")
                .isEqualTo(Json.stringify(withoutNull));
        assertThat(withNull).hasSize(3);
    }

    private static void assertThatNameAndMessage(JsonNode thrown, String message) {
        assertThat(thrown.path("name").asText()).as("golden 记下的 Node 错误类型").isEqualTo("TypeError");
        assertThat(thrown.path("message").asText()).as("golden 记下的 V8 原文").isEqualTo(message);
    }

    // ── D. buildFillPrompt ──

    @Test
    @DisplayName("空缺口也要出完整骨架：schema 段为空、缺口计数为 0")
    void emptyGapsPrompt() {
        matchesPrompt("emptyGaps", Json.arr(), template(), value("来源材料"));
        matchesPrompt("emptyGapsNoSource", Json.arr(), template(), value(""));
    }

    @Test
    @DisplayName("schema 段去重：同一 nodeType 出多个缺口也只写一行")
    void schemaDeduplication() {
        matchesPrompt("singleGap",
                gapsOf(doc(nodes(node("n1", "INTENT",
                        props("name", "", "description", "说明", "tags", "a"))), null), template()),
                template(), value("张三负责余额查询。"));
        matchesPrompt("twoTypesMentionedOnce",
                gapsOf(doc(nodes(
                        node("n1", "INTENT", props()),
                        node("n2", "INTENT", props()),
                        node("c1", "CAPABILITY", props())), null), template()),
                template(), value("材料"));
    }

    @Test
    @DisplayName("模板缺位：template 为 null 或查不到该 nodeType 时 schema 段写空字段列表")
    void promptWithoutTemplate() {
        matchesPrompt("nullTemplate", handBuiltGap("INTENT", ""), null, value("材料"));
        matchesPrompt("templateMissingType", handBuiltGap("GHOST", ""), template(), value("材料"));
    }

    @Test
    @DisplayName("sourceText 走 String(x || '')：null / undefined / 数字都归一，空值给空行")
    void sourceTextCoercion() {
        ArrayNode gaps = gapsOf(doc(nodes(node("n1", "INTENT", props("name", ""))), null), template());
        matchesPrompt("nullSourceText", gaps, template(), NullNode.getInstance());
        matchesPrompt("undefinedSourceText", gaps, template(), null);
        matchesPrompt("numericSourceText", gaps, template(), value(12345));
    }

    @Test
    @DisplayName("来源材料按 UTF-16 码元截到 30000：30005 字被截、30000 字原样")
    void sourceTextTruncation() {
        ArrayNode gaps = gapsOf(doc(nodes(node("n1", "INTENT", props("name", ""))), null), template());
        matchesPrompt("sourceTruncatedAt30000", gaps, template(), value("材".repeat(30005)));
        matchesPrompt("sourceExactly30000", gaps, template(), value("材".repeat(30000)));
        matchesPrompt("sourceWithNewlinesAndQuotes", gaps, template(),
                value("第一行\n第二行 \"引号\" \\ 反斜杠"));
    }

    @Test
    @DisplayName("当前值走 JSON.stringify：引号与换行要转义；可选字段在 schema 段标「可选」")
    void currentValueAndOptionalMarker() {
        matchesPrompt("currentValueIsJsonStringified", handBuiltGap("INTENT", "含\"引号\"与\n换行"),
                template(), value("材料"));
        ObjectNode altTemplate = optionalFieldTemplate();
        matchesPrompt("optionalFieldShowsKexuan",
                gapsOf(doc(nodes(node("n1", "INTENT", props())), null), altTemplate),
                altTemplate, value("材料"));
    }

    @Test
    @DisplayName("长清单：12 个节点 36 个缺口的 prompt 全文与行数")
    void longPrompt() {
        matchesPrompt("promptLength", gapsOf(doc(intentNodes(12), null), template()),
                template(), value("材料"));
    }
}
