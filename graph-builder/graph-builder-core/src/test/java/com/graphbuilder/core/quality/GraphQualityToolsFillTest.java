package com.graphbuilder.core.quality;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static com.graphbuilder.core.quality.QualityToolsGolden.array;
import static com.graphbuilder.core.quality.QualityToolsGolden.bareNode;
import static com.graphbuilder.core.quality.QualityToolsGolden.doc;
import static com.graphbuilder.core.quality.QualityToolsGolden.edge;
import static com.graphbuilder.core.quality.QualityToolsGolden.fill;
import static com.graphbuilder.core.quality.QualityToolsGolden.node;
import static com.graphbuilder.core.quality.QualityToolsGolden.nodes;
import static com.graphbuilder.core.quality.QualityToolsGolden.props;
import static com.graphbuilder.core.quality.QualityToolsGolden.value;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code parseFillResponse} + {@code applyFills} 对拍：E 段 34 例、F 段 46 例，
 * 全部取自 {@code parity/dump-qualitytools.js}。
 *
 * <p>E 段的立身之本是「四级容错的<b>顺序</b>」：剥围栏 → 整串解析 → 大括号切片 → 过滤非法项。
 * 整串解析必须<b>严格</b>（整串恰好是一个 JSON 值），否则 {@code brokenJsonBraceSlice}
 * 那一例会走错分支凭空多出 fills——Jackson 默认读完第一个值就停，
 * 而 JS 的 {@code JSON.parse} 会因为尾部还有字符而失败并触发切片兜底。
 *
 * <p>F 段钉的是「白名单」：节点必须存在、字段必须在模板里声明、当前值必须是占位、新值必须非空。
 * 五条拒绝理由<b>逐字</b>对齐 Node，前端直接把它显示给用户。另外三条容易漏的口径：
 * <ul>
 *   <li>副作用<b>累积</b>：同一 (nodeId, field) 的第二次填充撞上「已有非占位值」被拒；</li>
 *   <li>{@code applied[].nodeLabel} 取<b>写入之后</b>的标签，填 {@code name} 时标签会从 id 变成新值；</li>
 *   <li>数组值里的 {@code null} 元素经 {@code String(null)} 变成字面量 {@code "null"} 并<b>保留</b>
 *       （{@code filter(Boolean)} 只丢空串）。</li>
 * </ul>
 *
 * <p>{@code fillEntryNull} 按台账 #104 的手法<b>双向登记</b>：Node 踩 {@code fill.nodeId} 抛
 * TypeError，golden 记下 V8 原文；Java 侧跳过该条。
 */
@DisplayName("填充回包解析与白名单应用：容错顺序 / 五种拒绝理由 / 数组切分 / evidence 截断")
class GraphQualityToolsFillTest {

    private static final String PARSE = "parseFill";
    private static final String APPLY = "applyFills";

    private static void matchesParse(String name, String text) {
        QualityToolsGolden.assertSegment(PARSE, name,
                Json.stringify(GraphQualityTools.parseFillResponse(text)));
    }

    /** 与生成器的 {@code apply(name, document, fills, template)} 同构，含「入参未被改动」断言。 */
    private static void matchesApply(String name, JsonNode document, JsonNode fills, JsonNode templateNode) {
        String before = Json.stringify(document);
        ObjectNode result = GraphQualityTools.applyFills(document, fills, templateNode);
        ObjectNode record = Json.obj();
        record.set("document", result.get("document"));
        record.set("applied", result.get("applied"));
        record.set("rejected", result.get("rejected"));
        record.put("inputUnchanged", Json.stringify(document).equals(before));
        QualityToolsGolden.assertSegment(APPLY, name, Json.stringify(record));
    }

    private static void matchesApply(String name, JsonNode document, JsonNode fills) {
        matchesApply(name, document, fills, template());
    }

    private static ObjectNode template() {
        return QualityToolsGolden.template();
    }

    /** 生成器 {@code base()} 的逐字段复刻：n1 缺 name、tags 是占位词；n2 缺 owner。 */
    private static ObjectNode base() {
        return doc(nodes(
                node("n1", "INTENT", props("name", "", "description", "说明", "tags", "待补充")),
                node("n2", "CAPABILITY", props("name", "能力甲", "owner", ""))),
                nodes(edge("e1", "n1", "n2")));
    }

    private static ArrayNode fills(JsonNode... items) {
        ArrayNode result = Json.arr();
        for (JsonNode item : items) {
            result.add(item);
        }
        return result;
    }

    @AfterAll
    static void guardSections() {
        QualityToolsGolden.assertSectionSize(PARSE);
        QualityToolsGolden.assertSectionSize(APPLY);
        QualityToolsGolden.assertSectionCovered(PARSE, APPLY);
    }

    // ── E. parseFillResponse ──

    @Test
    @DisplayName("空输入：null / undefined / 空串 / 纯空白一律回空数组")
    void emptyInputs() {
        matchesParse("nullText", null);
        matchesParse("undefinedText", null);
        matchesParse("emptyString", "");
        matchesParse("blankString", "   ");
    }

    @Test
    @DisplayName("围栏剥壳：```json 与裸 ``` 都认，但 ```JSON 不算语言标注（大小写敏感）")
    void fencedReplies() {
        matchesParse("plainObjectWithFills",
                "{\"fills\":[{\"nodeId\":\"n1\",\"field\":\"name\",\"value\":\"张三\",\"evidence\":\"材料\"}]}");
        matchesParse("fenceJson",
                "```json\n{\"fills\":[{\"nodeId\":\"n1\",\"field\":\"name\",\"value\":\"张三\"}]}\n```");
        matchesParse("fenceNoLang",
                "```\n{\"fills\":[{\"nodeId\":\"n1\",\"field\":\"name\",\"value\":\"张三\"}]}\n```");
        matchesParse("fenceUppercaseLang", "```JSON\n{\"fills\":[]}\n```");
        matchesParse("fenceWithSurroundingText",
                "好的，结果如下：\n```json\n{\"fills\":[{\"nodeId\":\"n1\",\"field\":\"name\",\"value\":\"张三\"}]}"
                        + "\n```\n以上。");
        matchesParse("twoFencesTakesFirst",
                "```json\n{\"fills\":[{\"nodeId\":\"n1\",\"field\":\"a\",\"value\":\"1\"}]}\n```\n"
                        + "```json\n{\"fills\":[{\"nodeId\":\"n2\",\"field\":\"b\",\"value\":\"2\"}]}\n```");
    }

    @Test
    @DisplayName("顶层数组与缺 fills 键：数组本身当 fills，没有 fills 键的对象回空")
    void shapesWithoutFillsKey() {
        matchesParse("bareTopLevelArray", "[{\"nodeId\":\"n1\",\"field\":\"name\",\"value\":\"张三\"}]");
        matchesParse("objectWithoutFillsKey", "{\"items\":[{\"nodeId\":\"n1\",\"field\":\"name\"}]}");
        matchesParse("fillsNotArray", "{\"fills\":\"nope\"}");
        matchesParse("fillsEmptyArray", "{\"fills\":[]}");
    }

    @Test
    @DisplayName("大括号切片兜底：前缀散文能救回来，尾部多一个 } 就救不回来")
    void braceSliceFallback() {
        matchesParse("prefixThenBraces", "答案：{\"fills\":[{\"nodeId\":\"n1\",\"field\":\"name\",\"value\":\"x\"}]} 完毕");
        matchesParse("brokenJsonBraceSlice",
                "{\"fills\":[{\"nodeId\":\"n1\",\"field\":\"name\",\"value\":\"x\"}]} 后面还有 } 干扰");
        matchesParse("noBracesAtAll", "这里没有 JSON");
        matchesParse("onlyOpenBrace", "{");
        matchesParse("onlyCloseBrace", "}");
        matchesParse("closeBeforeOpen", "}{");
    }

    @Test
    @DisplayName("字面量回包：null 走切片兜底、数字/字符串/布尔既非数组也无 fills → 空")
    void literalReplies() {
        matchesParse("literalNull", "null");
        matchesParse("literalNumber", "123");
        matchesParse("literalString", "\"just a string\"");
        matchesParse("literalTrue", "true");
    }

    @Test
    @DisplayName("过滤非法项：缺 nodeId / 缺 field / nodeId 为空串或 0 都丢掉，多余键保留")
    void entryFiltering() {
        matchesParse("entryMissingNodeId", "{\"fills\":[{\"field\":\"name\",\"value\":\"x\"}]}");
        matchesParse("entryMissingField", "{\"fills\":[{\"nodeId\":\"n1\",\"value\":\"x\"}]}");
        matchesParse("entryEmptyNodeId", "{\"fills\":[{\"nodeId\":\"\",\"field\":\"name\",\"value\":\"x\"}]}");
        matchesParse("entryNullAndScalars",
                "{\"fills\":[null,\"str\",42,true,{\"nodeId\":\"n1\",\"field\":\"f\",\"value\":\"v\"}]}");
        matchesParse("entryNestedArray", "{\"fills\":[[{\"nodeId\":\"n1\",\"field\":\"f\"}]]}");
        matchesParse("keepsExtraKeys",
                "{\"fills\":[{\"nodeId\":\"n1\",\"field\":\"name\",\"value\":\"x\",\"evidence\":\"e\",\"surplus\":1}]}");
        matchesParse("numericNodeIdIsTruthy", "{\"fills\":[{\"nodeId\":1,\"field\":2,\"value\":\"x\"}]}");
        matchesParse("zeroNodeIdIsFalsy", "{\"fills\":[{\"nodeId\":0,\"field\":\"f\",\"value\":\"x\"}]}");
    }

    @Test
    @DisplayName("截断与转义：半截 JSON 回空，\\uXXXX 正常解码")
    void truncatedAndEscaped() {
        matchesParse("truncatedJson", "{\"fills\":[{\"nodeId\":\"n1\",\"field\":\"name\",\"val");
        matchesParse("unicodeEscapes", "{\"fills\":[{\"nodeId\":\"n1\",\"field\":\"name\",\"value\":\"\\u5f20\\u4e09\"}]}");
    }

    // ── F. applyFills ──

    @Test
    @DisplayName("空 fills 与坏形状：[] / 非数组 / null 都只产出文档浅拷贝")
    void emptyFills() {
        matchesApply("emptyFills", base(), Json.arr());
        matchesApply("fillsNotArray", base(), value("nope"));
        matchesApply("fillsNull", base(), NullNode.getInstance());
    }

    @Test
    @DisplayName("正常填充：单条与多条，applied 顺序跟 fills 而不是跟节点")
    void happyPaths() {
        matchesApply("happyString", base(),
                fills(fill("nodeId", "n1", "field", "name", "value", "张三", "evidence", "材料里写了张三")));
        matchesApply("happyTwoFills", base(), fills(
                fill("nodeId", "n1", "field", "name", "value", "张三", "evidence", "e1"),
                fill("nodeId", "n2", "field", "owner", "value", "李四", "evidence", "e2")));
        matchesApply("orderOfAppliedFollowsFills", base(), fills(
                fill("nodeId", "n2", "field", "owner", "value", "李四"),
                fill("nodeId", "n1", "field", "name", "value", "张三")));
    }

    @Test
    @DisplayName("副作用累积：同一 (节点, 字段) 的第二次填充被「已有非占位值」拒掉")
    void secondFillRejected() {
        matchesApply("sameFieldTwiceSecondRejected", base(), fills(
                fill("nodeId", "n1", "field", "name", "value", "张三"),
                fill("nodeId", "n1", "field", "name", "value", "李四")));
    }

    @Test
    @DisplayName("白名单四道门：节点不存在 / 字段未声明 / 字段属于别的类型 / 字段已有值")
    void whitelistRejections() {
        matchesApply("nodeMissing", base(), fills(fill("nodeId", "nope", "field", "name", "value", "x")));
        matchesApply("nodeIdEmpty", base(), fills(fill("nodeId", "", "field", "name", "value", "x")));
        matchesApply("fieldNotInTemplate", base(), fills(fill("nodeId", "n1", "field", "ghost", "value", "x")));
        matchesApply("fieldBelongsToOtherType", base(), fills(fill("nodeId", "n1", "field", "owner", "value", "x")));
        matchesApply("fieldAlreadyFilled", base(),
                fills(fill("nodeId", "n1", "field", "description", "value", "x")));
        matchesApply("nullTemplateRejectsEverything", base(),
                fills(fill("nodeId", "n1", "field", "name", "value", "张三")), NullNode.getInstance());
    }

    @Test
    @DisplayName("空值与占位值：null / undefined / 空白 / 仍是占位词，两种拒绝文案不同")
    void emptyAndPlaceholderValues() {
        matchesApply("valueNull", base(), fills(fill("nodeId", "n1", "field", "name", "value", null)));
        matchesApply("valueUndefined", base(), fills(fill("nodeId", "n1", "field", "name")));
        matchesApply("valueBlank", base(), fills(fill("nodeId", "n1", "field", "name", "value", "   ")));
        matchesApply("valueStillPlaceholder", base(),
                fills(fill("nodeId", "n1", "field", "name", "value", "TODO")));
        matchesApply("valuePlaceholderChinese", base(),
                fills(fill("nodeId", "n1", "field", "name", "value", "待补充")));
    }

    @Test
    @DisplayName("标量值：数字与布尔走 String()，字符串两端 trim")
    void scalarValues() {
        matchesApply("valueNumber", base(), fills(fill("nodeId", "n1", "field", "name", "value", 42)));
        matchesApply("valueBoolean", base(), fills(fill("nodeId", "n1", "field", "name", "value", true)));
        matchesApply("valueTrimmed", base(), fills(fill("nodeId", "n1", "field", "name", "value", "  张三  ")));
    }

    @Test
    @DisplayName("数组型字段（multi_enum / tags）：按换行与中英文分号切分，空项丢弃")
    void multiValueSplitting() {
        matchesApply("multiEnumSplitByNewline", base(),
                fills(fill("nodeId", "n1", "field", "tags", "value", "甲\n乙\n\n丙")));
        matchesApply("multiEnumSplitByFullwidthSemi", base(),
                fills(fill("nodeId", "n1", "field", "tags", "value", "甲；乙；丙")));
        matchesApply("multiEnumSplitByAsciiSemi", base(),
                fills(fill("nodeId", "n1", "field", "tags", "value", "甲;乙")));
        matchesApply("multiEnumSplitMixed", base(),
                fills(fill("nodeId", "n1", "field", "tags", "value", "甲\n；乙;丙")));
        matchesApply("multiEnumEmptyEntriesDropped", base(),
                fills(fill("nodeId", "n1", "field", "tags", "value", " ； ； ")));
        matchesApply("optionalMultiEnumField",
                doc(nodes(node("n1", "INTENT",
                        props("name", "x", "description", "y", "tags", "z", "keywords", "")))),
                fills(fill("nodeId", "n1", "field", "keywords", "value", "a\nb")));
        matchesApply("plainStringFieldNotSplit", base(),
                fills(fill("nodeId", "n1", "field", "name", "value", "甲\n乙")));
    }

    @Test
    @DisplayName("数组值：逐项 String() + trim + 丢空串，于是 null 元素变成字面量 \"null\"")
    void arrayValues() {
        matchesApply("arrayValue", base(),
                fills(fill("nodeId", "n1", "field", "tags", "value", array("甲", "乙"))));
        matchesApply("arrayValueTrimmedAndFiltered", base(), fills(
                fill("nodeId", "n1", "field", "tags", "value", array(" 甲 ", "", null, "乙"))));
        matchesApply("arrayValueAllBlank", base(),
                fills(fill("nodeId", "n1", "field", "tags", "value", array("", "  "))));
        matchesApply("arrayValueOnStringField", base(),
                fills(fill("nodeId", "n1", "field", "name", "value", array("甲", "乙"))));
        matchesApply("arrayValueNumbers", base(),
                fills(fill("nodeId", "n1", "field", "tags", "value", array(1, 2))));
    }

    @Test
    @DisplayName("evidence 按 UTF-16 码元截到 200，缺失/null/数字都走 String(x || '')")
    void evidenceHandling() {
        matchesApply("evidenceTruncatedAt200", base(), fills(
                fill("nodeId", "n1", "field", "name", "value", "张三", "evidence", "e".repeat(250))));
        matchesApply("evidenceMissing", base(), fills(fill("nodeId", "n1", "field", "name", "value", "张三")));
        matchesApply("evidenceNull", base(),
                fills(fill("nodeId", "n1", "field", "name", "value", "张三", "evidence", null)));
        matchesApply("evidenceNumber", base(),
                fills(fill("nodeId", "n1", "field", "name", "value", "张三", "evidence", 42)));
    }

    @Test
    @DisplayName("before 的 String() 口径：null 记空串，空数组记空串")
    void beforeValue() {
        matchesApply("beforeIsNull",
                doc(nodes(node("n1", "INTENT", props("name", null, "description", "y", "tags", "z")))),
                fills(fill("nodeId", "n1", "field", "name", "value", "张三")));
        matchesApply("beforeIsArray",
                doc(nodes(node("n1", "INTENT", props("name", "x", "description", array(), "tags", "z")))),
                fills(fill("nodeId", "n1", "field", "description", "value", "补上了")));
    }

    @Test
    @DisplayName("形状保真：文档/节点的多余键与键序原样保留，edges 不动，重复 id 后者胜")
    void shapeFidelity() {
        matchesApply("documentExtraKeysPreserved",
                doc(nodes(node("n1", "INTENT", props("name", ""))), Json.arr(),
                        "metadata", props("status", "draft"), "positions", array(1)),
                fills(fill("nodeId", "n1", "field", "name", "value", "张三")));
        matchesApply("nodeExtraKeysPreserved",
                doc(nodes(node("n1", "INTENT", props("name", ""),
                        "position", props("x", 1), "review_status", "pending"))),
                fills(fill("nodeId", "n1", "field", "name", "value", "张三")));
        matchesApply("edgesUntouched", base(), fills(fill("nodeId", "n1", "field", "name", "value", "张三")));
        matchesApply("duplicateNodeIdsLastWins", doc(nodes(
                node("n1", "INTENT", props("name", "第一个", "description", "y", "tags", "z")),
                node("n1", "INTENT", props("name", "", "description", "y", "tags", "z")))),
                fills(fill("nodeId", "n1", "field", "name", "value", "张三")));
        matchesApply("nodeWithoutProperties", doc(nodes(bareNode("n1", "INTENT"))),
                fills(fill("nodeId", "n1", "field", "name", "value", "张三")));
    }

    @Test
    @DisplayName("fills 里的 null：Node 抛 TypeError（golden 记下原文），Java 跳过该条")
    void nullFillEntryTolerated() {
        JsonNode thrown = QualityToolsGolden.thrown(APPLY, "fillEntryNull");
        assertThat(thrown.path("name").asText()).as("golden 记下的 Node 错误类型").isEqualTo("TypeError");
        assertThat(thrown.path("message").asText()).as("golden 记下的 V8 原文")
                .isEqualTo("Cannot read properties of null (reading 'nodeId')");

        ArrayNode withNull = Json.arr();
        withNull.addNull();
        ObjectNode result = GraphQualityTools.applyFills(base(), withNull, template());
        assertThat(result.get("applied")).as("Java 跳过 null 项后没有任何填充").isEmpty();
        assertThat(result.get("rejected")).as("跳过的项也不该进 rejected").isEmpty();
    }

    @Test
    @DisplayName("fills 里的标量：'nope'.nodeId 是 undefined → 归一成空 id → 节点不存在")
    void scalarFillEntry() {
        matchesApply("fillEntryScalar", base(), fills(value("nope")));
    }
}
