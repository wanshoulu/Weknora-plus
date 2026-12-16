package com.graphbuilder.core.quality;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static com.graphbuilder.core.quality.GraphAuditGolden.assertSegment;

/**
 * J/K 两段对拍：{@code mergeAuditFindings}（23 例）与 {@code parseAuditResponse}（37 例）。
 *
 * <p>这两个函数是「模型输出」与「用户看到的发现列表」之间<b>唯一的关口</b>，各有一条不能松的口径：
 * <ul>
 *   <li><b>合并</b>：severity 排序是<b>稳定</b>的（同级别保持 flatten 后的先后），未知/缺失 severity
 *       一律当 medium（rank 1）；去重是「同类别 + 节点重叠率 ≥ 0.5」，重叠率的分母取<b>较短</b>那组，
 *       且命中数<b>不去重</b>（{@code ['1','1']} 对 {@code ['1','1']} 会数到 2）；
 *       两组 {@code node_ids} 都空时退化成比 {@code issue} 前 40 字；
 *       {@code maxFindings} 传 0 与不传都回落 60（Node 的 {@code || 60}）；</li>
 *   <li><b>解析</b>：返回 {@code null} 表示「解析失败」，<b>绝不</b>等价于「无发现」——
 *       路由层据此把 {@code llm} 落成 {@code parse_error} 而不是 {@code ok}，
 *       否则模型输出被 maxTokens 截断时用户会以为图谱没问题。
 *       兜底链是：剥围栏（取<b>第一个</b>）→ 切最外层 {@code […]} → 严格 JSON.parse →
 *       失败则截到最后一个 {@code \}} 再闭数组 → 仍失败才 null。</li>
 * </ul>
 *
 * <p>K 段有三例的输入在 JS 里<b>不是字符串</b>（{@code 12345} / {@code {…}} / {@code [{…}]}），
 * Node 靠 {@code String(text || '')} 归一；Java 的签名只收 {@link String}，于是按
 * {@code String()} 的结果传等价字面量（{@code "12345"} / {@code "[object Object]"}）。
 */
@DisplayName("多批发现合并与模型输出解析：稳定排序 / 重叠去重 / 截断兜底 / null≠空")
class GraphAuditMergeParseTest {

    private static final String MERGE = "merge";
    private static final String PARSE = "parse";

    /** JS 里「值为 undefined 的键」：{@code JSON.stringify} 会把它整键丢掉。 */
    private static final Object ABSENT = new Object();

    @AfterAll
    static void guardSections() {
        GraphAuditGolden.assertSectionSize(MERGE);
        GraphAuditGolden.assertSectionSize(PARSE);
        GraphAuditGolden.assertSectionCovered(MERGE, PARSE);
    }

    // ── J. mergeAuditFindings ──

    /**
     * 生成器的 {@code f(o)} = {@code Object.assign(base, o)}：已存在的键<b>原位</b>替换，
     * 新键追加到末尾，值为 {@link #ABSENT} 的键在 {@code JSON.stringify} 下整键消失。
     */
    private static ObjectNode finding(Object... overrides) {
        ObjectNode base = Json.obj();
        base.put("severity", "low");
        base.put("category", "other");
        base.set("node_ids", Json.arr());
        base.set("edge_ids", Json.arr());
        base.put("issue", "i");
        base.put("suggestion", "s");
        for (int index = 0; index < overrides.length; index += 2) {
            String key = String.valueOf(overrides[index]);
            Object value = overrides[index + 1];
            if (value == ABSENT) {
                base.remove(key);
                continue;
            }
            base.set(key, GraphAuditGolden.value(value));
        }
        return base;
    }

    private static ArrayNode group(JsonNode... findings) {
        ArrayNode result = Json.arr();
        for (JsonNode item : findings) {
            result.add(item);
        }
        return result;
    }

    /** {@code node_ids} 字面量。 */
    private static ArrayNode ids(String... values) {
        return GraphAuditGolden.textArray(List.of(values));
    }

    private static void merge(String name, List<ArrayNode> groups, Integer maxFindings) {
        assertSegment(MERGE, name, Json.stringify(GraphAudit.mergeAuditFindings(groups, maxFindings)));
    }

    /** 70 条互不重复的发现：钉截断与 {@code maxFindings} 的三种回落。 */
    private static List<ArrayNode> seventy() {
        ArrayNode many = Json.arr();
        for (int index = 0; index < 70; index += 1) {
            many.add(finding("issue", "编号" + String.format("%03d", index) + "的问题描述"));
        }
        return List.of(many);
    }

    @Test
    @DisplayName("入参的各种「空」：空表 / null / undefined / 组里混 null / 组内混 falsy 元素")
    void emptyInputs() {
        merge("emptyGroups", List.of(), null);
        merge("nullGroups", null, null);
        // JS 的 undefined 与 null 在 (groups || []) 上同解
        merge("undefinedGroups", null, null);
        merge("nullGroupSkipped", Arrays.asList(null, group(finding("issue", "甲")), null), null);
        merge("nullFindingSkipped", List.of(
                group(NullNode.getInstance(), finding("issue", "甲"),
                        GraphAuditGolden.value(false), GraphAuditGolden.value(0),
                        GraphAuditGolden.value("")),
                group()), null);
    }

    @Test
    @DisplayName("severity 排序：high → medium → low，同级别稳定；未知/缺失 severity 当 medium")
    void severityOrder() {
        merge("severityOrderHighFirst", List.of(
                group(finding("severity", "low", "issue", "低")),
                group(finding("severity", "high", "issue", "高")),
                group(finding("severity", "medium", "issue", "中"))), null);
        merge("stableWithinSeverity", List.of(
                group(finding("severity", "medium", "issue", "中一"),
                        finding("severity", "medium", "issue", "中二")),
                group(finding("severity", "medium", "issue", "中三"))), null);
        merge("unknownSeverityRanksAsMedium", List.of(
                group(finding("severity", "low", "issue", "低")),
                group(finding("severity", "bogus", "issue", "怪")),
                group(finding("severity", "high", "issue", "高"))), null);
        merge("missingSeverityRanksAsMedium", List.of(
                group(finding("severity", ABSENT, "issue", "缺")),
                group(finding("severity", "low", "issue", "低"))), null);
    }

    @Test
    @DisplayName("去重：重叠率 ≥0.5 判重、分母取较短一组、命中数不去重、类别不同不去重")
    void dedup() {
        merge("dedupAtOverlapHalf", List.of(
                group(finding("category", "c", "node_ids", ids("1", "2"), "issue", "先")),
                group(finding("category", "c", "node_ids", ids("2", "3"), "issue", "后"))), null);
        merge("keptBelowOverlapHalf", List.of(
                group(finding("category", "c", "node_ids", ids("1", "2", "3"), "issue", "先")),
                group(finding("category", "c", "node_ids", ids("3", "4", "5"), "issue", "后"))), null);
        merge("overlapUsesMinLength", List.of(
                group(finding("category", "c", "node_ids", ids("1", "2", "3"), "issue", "先")),
                group(finding("category", "c", "node_ids", ids("1"), "issue", "后"))), null);
        merge("overlapCountsRepeatedHits", List.of(
                group(finding("category", "c", "node_ids", ids("1", "1"), "issue", "先")),
                group(finding("category", "c", "node_ids", ids("1", "1"), "issue", "后"))), null);
        merge("differentCategoryNotDeduped", List.of(
                group(finding("category", "semantic_overlap", "node_ids", ids("a"), "issue", "x")),
                group(finding("category", "coverage_gap", "node_ids", ids("a"), "issue", "y"))), null);
    }

    @Test
    @DisplayName("两组 node_ids 都空时退化比 issue 前 40 字；多出来的键原样保留")
    void emptyNodeIdsAndExtraKeys() {
        merge("emptyNodeIdsDifferentIssuesKept", List.of(
                group(finding("category", "c", "issue", "甲")),
                group(finding("category", "c", "issue", "乙"))), null);
        merge("emptyNodeIdsSameIssuePrefixDeduped", List.of(
                group(finding("category", "c", "issue", "同一段前缀")),
                group(finding("category", "c", "issue", "同一段前缀"))), null);
        String sameForty = "前四十个字符完全相同的一段问题描述文案甲甲甲甲甲甲甲甲甲甲甲甲甲甲甲甲甲甲甲甲甲甲甲甲";
        merge("issuePrefixComparedAtFortyChars", List.of(
                group(finding("category", "c", "issue", sameForty)),
                group(finding("category", "c", "issue", sameForty + "尾部不同"))), null);
        // node_ids: undefined → stringify 丢键；bonus 是模型多给的字段，合并层不许吃掉
        merge("extraKeysSurvive", List.of(
                group(finding("issue", "甲", "bonus", 1, "node_ids", ABSENT))), null);
    }

    @Test
    @DisplayName("maxFindings：截断、传 0 与不传都回落 60、比输入大时不补空")
    void maxFindings() {
        merge("maxFindingsTruncate", seventy(), 5);
        merge("maxFindingsZeroFallsBackToSixty", seventy(), 0);
        merge("maxFindingsUndefinedFallsBackToSixty", seventy(), null);
        merge("maxFindingsLargerThanInput", seventy(), 500);
        assertSegment(MERGE, "seventyInputCount", Json.stringify(GraphAuditGolden.value(70)));
    }

    // ── K. parseAuditResponse ──

    /** {@code JSON.stringify(parseAuditResponse(text))}：null 落成字符串 {@code "null"}。 */
    private static void parse(String name, String text) {
        ArrayNode parsed = GraphAudit.parseAuditResponse(text);
        assertSegment(PARSE, name, Json.stringify(parsed == null ? NullNode.getInstance() : parsed));
    }

    private static final String ONE =
            "[{\"severity\":\"high\",\"category\":\"duplicate_nodes\",\"node_ids\":[\"a\",\"b\"],"
                    + "\"edge_ids\":[],\"issue\":\"问题\",\"suggestion\":\"建议\"}]";

    @Test
    @DisplayName("正常输入：裸数组 / 三种围栏 / 前后夹带解释性文字")
    void wellFormed() {
        parse("plainArray", ONE);
        parse("fencedWithJsonKeyword", "```json\n" + ONE + "\n```");
        parse("fencedWithoutKeyword", "```\n" + ONE + "\n```");
        parse("fencedNoNewlines", "```json" + ONE + "```");
        parse("leadingAndTrailingProse", "好的，审查结论如下：\n" + ONE + "\n以上就是全部发现。");
        parse("emptyArray", "[]");
    }

    @Test
    @DisplayName("非字符串输入按 String() 归一；空串与纯空白返回 null 而不是空数组")
    void nonStringAndBlank() {
        parse("emptyString", "");
        parse("whitespaceOnly", "   \n\t ");
        // JS 的 null 与 undefined 都被 String(text || '') 折成空串
        parse("nullValue", null);
        parse("undefinedValue", null);
        // Node 传的是数字 12345 / 对象 / 数组，String() 之后分别是下面三个字面量
        parse("numberValue", "12345");
        parse("objectValue", "[object Object]");
        parse("arrayValue", "[object Object]");
    }

    @Test
    @DisplayName("不是数组就 null：整段非 JSON、顶层对象")
    void notAnArray() {
        parse("notJsonAtAll", "这不是 JSON");
        parse("topLevelObject", "{\"severity\":\"high\",\"issue\":\"不是数组\"}");
    }

    @Test
    @DisplayName("截断兜底：切到最后一个完整对象再闭数组；连 } 都没有才 null")
    void truncated() {
        parse("truncatedAfterFirstObject",
                "[{\"severity\":\"low\",\"category\":\"other\",\"issue\":\"i\",\"suggestion\":\"s\"},"
                        + "{\"severity\":\"hi");
        parse("truncatedInsideString", "[{\"issue\":\"abc");
        parse("truncatedNoClosingBrace", "[{\"issue\":");
        parse("trailingCommaRecoveredByFallback", "[{\"issue\":\"i\",\"suggestion\":\"s\"},]");
    }

    @Test
    @DisplayName("括号切片取最外层：前后混入的 ] 与 [ 不干扰；字符串里的括号也不算边界")
    void bracketSlice() {
        parse("bracketSlicePicksOutermost", "x]y" + ONE + "z[w");
        parse("nestedArrayInString", "[{\"issue\":\"含 ] 与 [ 的描述\",\"suggestion\":\"s\"}]");
        parse("twoFencesTakesFirst", "```json\n[{\"issue\":\"第一条\"}]\n```\n```json\n[{\"issue\":\"第二条\"}]\n```");
    }

    @Test
    @DisplayName("上限 15 条，且过滤掉非对象与「issue/suggestion 都为假」的条目")
    void capAndFilter() {
        ArrayNode thirty = Json.arr();
        for (int index = 0; index < 30; index += 1) {
            ObjectNode item = Json.obj();
            item.put("severity", "low");
            item.put("category", "other");
            item.put("issue", "i" + index);
            item.put("suggestion", "s");
            thirty.add(item);
        }
        parse("capFifteen", Json.stringify(thirty));
        parse("filtersNonObjects", "[null,1,\"x\",true,[],{\"issue\":\"保留\"}]");
        parse("filtersMissingIssueAndSuggestion",
                "[{\"severity\":\"high\"},{\"issue\":\"只有问题\"},{\"suggestion\":\"只有建议\"},{\"category\":\"x\"}]");
        parse("issueOnlyFalsyKeptBySuggestion", "[{\"issue\":\"\",\"suggestion\":\"有建议\"}]");
        parse("issueAndSuggestionBothFalsyFiltered", "[{\"issue\":0,\"suggestion\":false}]");
    }

    @Test
    @DisplayName("六字段清洗：severity/category 回落、id 列表 String() 化、issue 强制转字符串、键序恒定")
    void fieldNormalization() {
        parse("severityInvalidFallsBackMedium", "[{\"severity\":\"critical\",\"issue\":\"i\",\"suggestion\":\"s\"}]");
        parse("severityMissingFallsBackMedium", "[{\"issue\":\"i\",\"suggestion\":\"s\"}]");
        parse("categoryMissingFallsBackOther", "[{\"severity\":\"low\",\"issue\":\"i\",\"suggestion\":\"s\"}]");
        parse("categoryFalsyFallsBackOther", "[{\"severity\":\"low\",\"category\":\"\",\"issue\":\"i\",\"suggestion\":\"s\"}]");
        parse("nodeIdsNotArrayBecomesEmpty", "[{\"issue\":\"i\",\"node_ids\":\"a\",\"edge_ids\":7}]");
        parse("nodeIdsMappedToString",
                "[{\"issue\":\"i\",\"node_ids\":[1,true,null,{\"k\":1},[\"x\"]],\"edge_ids\":[2]}]");
        parse("issueCoercedToString", "[{\"issue\":12345,\"suggestion\":{\"a\":1}}]");
        parse("fieldKeyOrder",
                "[{\"suggestion\":\"s\",\"issue\":\"i\",\"edge_ids\":[],\"node_ids\":[],\"category\":\"c\","
                        + "\"severity\":\"high\"}]");
        parse("unicodeEscapes", "[{\"issue\":\"\\u4e2d\\u6587\",\"suggestion\":\"s\"}]");
        parse("singleQuotesRejected", "[{'issue':'i'}]");
    }
}
