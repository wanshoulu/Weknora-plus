package com.graphbuilder.core.quality;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static com.graphbuilder.core.quality.GraphAuditGolden.assertSegment;
import static com.graphbuilder.core.quality.GraphAuditGolden.chain;
import static com.graphbuilder.core.quality.GraphAuditGolden.edge;
import static com.graphbuilder.core.quality.GraphAuditGolden.leaf;
import static com.graphbuilder.core.quality.GraphAuditGolden.linesStartingWith;
import static com.graphbuilder.core.quality.GraphAuditGolden.makeDoc;
import static com.graphbuilder.core.quality.GraphAuditGolden.minimalTemplate;
import static com.graphbuilder.core.quality.GraphAuditGolden.node;
import static com.graphbuilder.core.quality.GraphAuditGolden.nodes;
import static com.graphbuilder.core.quality.GraphAuditGolden.plainDoc;
import static com.graphbuilder.core.quality.GraphAuditGolden.promptRecord;
import static com.graphbuilder.core.quality.GraphAuditGolden.props;
import static com.graphbuilder.core.quality.GraphAuditGolden.template;
import static com.graphbuilder.core.quality.GraphAuditGolden.wideDoc;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * E/F/G 三段对拍：{@code auditPreambleLines} + {@code auditFocusLines}（14 例）、
 * {@code nodeLines}（19 例）、{@code buildAuditPrompt}（13 例），共 46 例。
 *
 * <p>prompt 是这一批里<b>唯一会直接改变模型行为</b>的产物，所以小图整段逐字对拍
 * （golden 存全文），只有超限图（1001 节点 / 1001 边）改成「行数 + 头 20 行 + 尾 5 行」——
 * 正文是逐条重复的节点行与边行，整段入库会让 golden 涨到 MB 级，而组装逻辑已由小图钉死。
 *
 * <p>三段各自钉的重点：
 * <ul>
 *   <li><b>E 段</b>：判定依据四节（schema / 领域语义 / 业务规则 / 确定性发现）的回落链——
 *       {@code assetRules} 缺 {@code rules} 键、缺 {@code entityTypes} 键、整个为 null/undefined
 *       都要落到「（无）」而不是崩；{@code desc} 为空但有 {@code examples} 的条目<b>整条不输出</b>
 *       （{@code noDescEntities}）；{@code template} 为 null 则当场崩（{@code nullTemplate}）；</li>
 *   <li><b>F 段</b>：{@code degree} 相对<b>传入的边集</b>计算（分批审查传批内边，于是 degree 是批内度数），
 *       {@code children} 回落只对容器类型生效且只数 {@code has_child}/{@code is_child_of} 的 source，
 *       悬挂边不计入度数；</li>
 *   <li><b>G 段</b>：{@code nodeCap}/{@code edgeCap} 的<b>边界</b>——恰好 1000 条边全量列出且不带任何
 *       「未纳入」提示，1001 条才切示例并显式声明盲区（采样必须可见，否则模型会把局部结论当全图结论）。</li>
 * </ul>
 */
@DisplayName("质检 prompt：判定依据四节 / 节点摘要行 / 整段组装与超限声明")
class AuditPromptTest {

    private static final String PREAMBLE = "preamble";
    private static final String LINES = "lines";
    private static final String PROMPT = "prompt";

    @AfterAll
    static void guardSections() {
        GraphAuditGolden.assertSectionSize(PREAMBLE);
        GraphAuditGolden.assertSectionSize(LINES);
        GraphAuditGolden.assertSectionSize(PROMPT);
        GraphAuditGolden.assertSectionCovered(PREAMBLE, LINES, PROMPT);
    }

    private static List<JsonNode> list(JsonNode... items) {
        List<JsonNode> result = new ArrayList<>();
        for (JsonNode item : items) {
            result.add(item);
        }
        return result;
    }

    private static String lines(List<String> values) {
        return Json.stringify(GraphAuditGolden.textArray(values));
    }

    // ── E. auditPreambleLines / auditFocusLines ──

    /** 生成器里的 {@code twoFindings}：一高一低两条，钉第四节「确定性检查已发现」的渲染。 */
    private static ArrayNode twoFindings() {
        return GraphAuditGolden.array(
                finding("high", "duplicate_description", "描述跨功能重复", "每个功能唯一"),
                finding("low", "alias_length", "说法长度越界", "裁剪"));
    }

    private static ObjectNode finding(String severity, String category, String issue, String suggestion) {
        ObjectNode result = Json.obj();
        result.put("severity", severity);
        result.put("category", category);
        result.set("node_ids", Json.arr());
        result.set("edge_ids", Json.arr());
        result.put("issue", issue);
        result.put("suggestion", suggestion);
        return result;
    }

    private static void preamble(String name, JsonNode tpl, JsonNode assetRules, JsonNode findings) {
        assertSegment(PREAMBLE, name, lines(AuditPrompt.auditPreambleLines(tpl, assetRules, findings)));
    }

    @Test
    @DisplayName("完整判定依据：有/无确定性发现两态，第四节以「- [severity] category」渲染")
    void preambleFull() {
        ObjectNode assetRules = GraphAuditGolden.assetRulesFull();
        preamble("fullWithFindings", template(), assetRules, twoFindings());
        preamble("fullNoFindings", template(), assetRules, Json.arr());
    }

    @Test
    @DisplayName("assetRules 缺键与缺失：rules / entityTypes 各自回落「（无）」，null 与 undefined 同解")
    void preambleFallbacks() {
        ObjectNode full = GraphAuditGolden.assetRulesFull();
        ObjectNode emptyRules = Json.obj();
        emptyRules.set("entityTypes", full.get("entityTypes").deepCopy());
        emptyRules.set("relationTypes", full.get("relationTypes").deepCopy());
        emptyRules.set("rules", Json.arr());
        preamble("emptyRules", template(), emptyRules, Json.arr());

        preamble("nullAssetRules", template(), null, Json.arr());
        // JS 的 undefined 与 null 在 (assetRules && assetRules.rules) 上同解
        preamble("undefinedAssetRules", template(), null, Json.arr());

        ObjectNode rulesWithoutKey = Json.obj();
        rulesWithoutKey.set("entityTypes", full.get("entityTypes").deepCopy());
        preamble("rulesWithoutKey", template(), rulesWithoutKey, Json.arr());
    }

    @Test
    @DisplayName("领域语义说明：desc 为空的条目整条不输出，有 desc 才附带「（例：…）」")
    void preambleDomainSemantics() {
        ObjectNode noDesc = Json.obj();
        ObjectNode noDescEntities = Json.obj();
        noDescEntities.set("ROOT", Json.obj());
        noDescEntities.set("DOMAIN", Json.obj().put("desc", "").put("examples", "有例无述"));
        noDesc.set("entityTypes", noDescEntities);
        ObjectNode noDescRelations = Json.obj();
        noDescRelations.set("has_child", Json.obj().put("example", "有例无述"));
        noDesc.set("relationTypes", noDescRelations);
        noDesc.set("rules", GraphAuditGolden.array("规则甲"));
        preamble("noDescEntities", template(), noDesc, Json.arr());

        ObjectNode withExamples = Json.obj();
        ObjectNode entities = Json.obj();
        entities.set("ROOT", Json.obj().put("desc", "根节点").put("examples", "总行、集团"));
        withExamples.set("entityTypes", entities);
        ObjectNode relations = Json.obj();
        relations.set("has_child", Json.obj().put("desc", "父子挂接").put("example", "ROOT → DOMAIN"));
        withExamples.set("relationTypes", relations);
        withExamples.set("rules", GraphAuditGolden.array("规则甲", "规则乙"));
        preamble("withExamples", template(), withExamples, Json.arr());
    }

    @Test
    @DisplayName("模板形态：空模板 / node_types 为 null / 极简模板各走一遍回落；null 模板当场崩")
    void preambleTemplateShapes() {
        ObjectNode assetRules = GraphAuditGolden.assetRulesFull();
        preamble("bareTemplate", Json.obj(), assetRules, Json.arr());
        ObjectNode withoutTypes = Json.obj();
        withoutTypes.putNull("node_types");
        withoutTypes.putNull("edge_types");
        preamble("templateWithoutTypes", withoutTypes, assetRules, Json.arr());
        preamble("minimalTemplate", minimalTemplate(), assetRules, Json.arr());

        assertThatThrownBy(() -> AuditPrompt.auditPreambleLines(null, assetRules, Json.arr()))
                .as("Node 直接解引用 template.node_types 抛 TypeError，Java 同样抛")
                .isInstanceOf(NullPointerException.class);
        // E 段的生成器没走 settle，抛错原样留在 __throws 键里（其余段是 throws）
        JsonNode recorded = Json.read(GraphAuditGolden.segment(PREAMBLE, "nullTemplate"));
        assertThat(recorded.path("__throws").path("name").asText()).isEqualTo("TypeError");
        GraphAuditGolden.markCovered(PREAMBLE, "nullTemplate");
    }

    @Test
    @DisplayName("auditFocusLines 是纯静态常量：整段与行数都对拍")
    void focusLines() {
        List<String> focus = AuditPrompt.auditFocusLines();
        assertSegment(PREAMBLE, "focusLines", lines(focus));
        assertSegment(PREAMBLE, "focusLineCount", Json.stringify(GraphAuditGolden.value(focus.size())));
    }

    // ── F. nodeLines ──

    /** F 段共用的内容文档：一个「描述 + 3 条说法 + 2 条负例」的叶子，一个空内容叶子。 */
    private static ObjectNode contentDoc() {
        return makeDoc(
                leaf("01000201").title("财富全景")
                        .description("提供按账户维度的总资产及各项资产持有情况视图，覆盖活期、定期、基金与理财产品的汇总展示")
                        .aliases("查下我的资产总览情况", "看看我到底有多少钱", "第三条说法不进入样例")
                        .negatives("查天气怎么样", "买东西"),
                leaf("01000202").title("无内容叶子"));
    }

    private static void nodeLines(String name, List<JsonNode> nodeItems, List<JsonNode> edgeItems,
                                  GraphAudit.ContentIndex index) {
        assertSegment(LINES, name, lines(AuditPrompt.nodeLines(nodeItems, edgeItems, index)));
    }

    @Test
    @DisplayName("内容摘要三段：desc 取前 48 字、utt 取前 2 条各 16 字、neg 只给条数")
    void nodeLinesWithContent() {
        ObjectNode document = contentDoc();
        GraphAudit.ContentIndex index = GraphAudit.buildContentIndex(document);
        List<JsonNode> docNodes = GraphAudit.nodesOf(document);
        List<JsonNode> docEdges = GraphAudit.edgesOf(document);
        nodeLines("withContent", docNodes, docEdges, index);
        // JS 的 if (contentIndex) 对 undefined 与 null 同解：都退化成只输出结构信息
        nodeLines("noContentIndex", docNodes, docEdges, null);
        nodeLines("nullContentIndex", docNodes, docEdges, null);
        nodeLines("childrenNotUsedWhenMetaPresent", docNodes, docEdges, index);
        // degree 相对**传入的边集**：只传一条边时其余节点度数归零
        nodeLines("degreeRelativeToOneEdge", docNodes, list(docEdges.get(0)), index);
        nodeLines("degreeRelativeToNoEdges", docNodes, list(), index);
    }

    @Test
    @DisplayName("children 回落只对容器类型生效（AGGREGATE_INTENT/ROOT/DOMAIN/CATEGORY）")
    void nodeLinesChildrenFallback() {
        nodeLines("childrenFallbackDomain",
                list(node("d", "DOMAIN", props("title", "域")), node("l1", "LEAF", props("title", "叶一")),
                        node("l2", "LEAF", props("title", "叶二"))),
                list(edge("e1", "d", "l1"), edge("e2", "d", "l2")), null);
        nodeLines("childrenFallbackAggregate",
                list(node("g", "AGGREGATE_INTENT", props("title", "聚合"))), list(), null);
        nodeLines("childrenFallbackCategory", list(node("c", "CATEGORY", props("title", "分类"))), list(), null);
        nodeLines("childrenFallbackRoot", list(node("r", "ROOT", props("title", "根"))), list(), null);
        nodeLines("childrenFallbackUnknownType", list(node("u", "SLOT", props("title", "槽"))), list(), null);
    }

    @Test
    @DisplayName("name 取 properties.name || properties.title；properties 键缺失也不崩")
    void nodeLinesName() {
        nodeLines("nameFromTitle", list(node("t", "LEAF", props("title", "只有标题"))), list(), null);
        nodeLines("nameFromNameWins",
                list(node("t", "LEAF", props("name", "有名", "title", "有标题"))), list(), null);
        nodeLines("nameEmpty", list(node("t", "LEAF", Json.obj())), list(), null);
        ObjectNode noProperties = Json.obj();
        noProperties.put("id", "t");
        noProperties.put("type", "LEAF");
        nodeLines("noPropertiesKey", list(noProperties), list(), null);
    }

    @Test
    @DisplayName("childCount 只数层级边的 source；悬挂边不计入 degree；纯数字 id 走 V8 键序")
    void nodeLinesDegrees() {
        nodeLines("childrenOnlyCountsHierarchyEdges",
                list(node("d", "DOMAIN", props("title", "域")), node("l1", "LEAF", props("title", "叶一")),
                        node("s", "SLOT", props("title", "槽"))),
                list(edge("e1", "d", "l1"), edge("e2", "d", "s", "uses_slot"), edge("e3", "l1", "d", "is_child_of")),
                null);
        nodeLines("danglingEdgeIgnoredInDegree",
                list(node("a", "LEAF", props("title", "甲"))), list(edge("e1", "a", "ghost")), null);
        nodeLines("numericNodeIds",
                list(node("10", "LEAF", props("title", "十")), node("2", "LEAF", props("title", "二")),
                        node("zz", "LEAF", props("title", "末"))),
                list(edge("e1", "10", "2"), edge("e2", "2", "zz")), null);
        nodeLines("emptyInputs", list(), list(), null);
    }

    // ── G. buildAuditPrompt ──

    /** G 段共用的小图：两个有描述有说法的叶子，规模远在 nodeCap/edgeCap 之内。 */
    private static ObjectNode smallDoc() {
        return makeDoc(
                leaf("01000301").title("财富全景").description("提供按账户维度的总资产视图")
                        .aliases("查下我的资产", "看看我有多少钱"),
                leaf("01000302").title("交易明细").description("展示近三个月的账户交易流水")
                        .aliases("查交易明细", "最近的收支"));
    }

    private static String build(JsonNode document, JsonNode tpl, JsonNode findings, JsonNode assetRules) {
        return build(document, tpl, findings, assetRules, null);
    }

    private static String build(JsonNode document, JsonNode tpl, JsonNode findings, JsonNode assetRules,
                                AuditPrompt.PromptOptions options) {
        return AuditPrompt.buildAuditPrompt(document, tpl, findings, assetRules, options);
    }

    @Test
    @DisplayName("小图整段逐字一致；传 contentIndex 时节点行多出内容摘要")
    void smallPrompt() {
        ObjectNode document = smallDoc();
        ArrayNode findings = GraphAudit.deterministicAudit(document, template());
        ObjectNode assetRules = GraphAuditGolden.assetRulesFull();
        assertSegment(PROMPT, "smallFull", promptRecord(build(document, template(), findings, assetRules)));
        assertSegment(PROMPT, "smallWithContentIndex", promptRecord(build(document, template(), findings,
                assetRules, AuditPrompt.PromptOptions.withContentIndex(GraphAudit.buildContentIndex(document)))));
        assertSegment(PROMPT, "deterministicSectionCarriesFindings", GraphAuditGolden.linesStartingWith(
                build(document, template(), findings, assetRules), "- ["));
    }

    @Test
    @DisplayName("规则与模板的最小形态：assetRules 只有空 rules、模板是空对象")
    void minimalPrompt() {
        ObjectNode oneRoot = plainDoc(nodes(node("a", "ROOT", props("title", "根"))));
        ObjectNode onlyRules = Json.obj();
        onlyRules.set("rules", Json.arr());
        assertSegment(PROMPT, "emptyFindingsNoRules",
                promptRecord(build(oneRoot, template(), Json.arr(), onlyRules)));
        assertSegment(PROMPT, "bareTemplate", promptRecord(build(oneRoot, Json.obj(), Json.arr(), null)));
        assertSegment(PROMPT, "emptyDocument",
                promptRecord(build(plainDoc(nodes()), template(), Json.arr(), GraphAuditGolden.assetRulesFull())));
    }

    @Test
    @DisplayName("超限：节点 1001 / 边 1001 各自切示例并显式声明盲区；恰好 1000 条边全量列出")
    void overCapPrompts() {
        ObjectNode assetRules = GraphAuditGolden.assetRulesFull();
        ObjectNode overNodes = chain(GraphAudit.NODE_CAP + 1);
        String overNodePrompt = build(overNodes, template(), Json.arr(), assetRules);
        assertSegment(PROMPT, "overNodeCap", promptRecord(overNodePrompt));
        assertSegment(PROMPT, "overNodeCapNotice", linesStartingWith(overNodePrompt, "（注意：节点超过"));

        ObjectNode overEdges = wideDoc(GraphAudit.EDGE_CAP + 1);
        String overEdgePrompt = build(overEdges, template(), Json.arr(), assetRules);
        assertSegment(PROMPT, "overEdgeCap", promptRecord(overEdgePrompt));
        assertSegment(PROMPT, "overEdgeCapHeader", linesStartingWith(overEdgePrompt, "边（按类型分组"));

        assertSegment(PROMPT, "atEdgeCapFullListing",
                promptRecord(build(wideDoc(GraphAudit.EDGE_CAP), template(), Json.arr(), assetRules)));
    }

    @Test
    @DisplayName("边类型是纯数字串时，byType 的键序走 V8 的「数组索引键优先」")
    void numericEdgeTypeOrder() {
        assertSegment(PROMPT, "numericEdgeTypeOrder", promptRecord(build(plainDoc(
                nodes(node("a", "ROOT", props("title", "根")), node("b", "DOMAIN", props("title", "域"))),
                GraphAuditGolden.array(edge("e1", "a", "b", "has_child"), edge("e2", "a", "b", "10"),
                        edge("e3", "a", "b", "2"), edge("e4", "a", "b", "zz"))),
                template(), Json.arr(), GraphAuditGolden.assetRulesFull())));
    }

    @Test
    @DisplayName("null 文档：Node 先读 document.nodes 抛 TypeError，Java 同样抛（双向登记）")
    void nullDocument() {
        assertThatThrownBy(() -> build(null, template(), Json.arr(), GraphAuditGolden.assetRulesFull()))
                .isInstanceOf(NullPointerException.class);
        assertThat(GraphAuditGolden.thrown(PROMPT, "nullDocument").path("name").asText())
                .isEqualTo("TypeError");
    }
}
