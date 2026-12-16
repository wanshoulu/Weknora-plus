package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.JsObjectKeys;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.vectorqa.VectorQaRunParams.RunParams;
import com.graphbuilder.core.vectorqa.VectorQaTextChecks.MissingRow;
import com.graphbuilder.core.vectorqa.VectorQaTextChecks.PlaceholderRow;
import com.graphbuilder.core.vectorqa.VectorQaTextChecks.Result;
import com.graphbuilder.core.vectorqa.VectorQaTextChecks.ThinRow;
import com.graphbuilder.core.vectorqa.VectorQaTexts.IdRecord;
import com.graphbuilder.core.vectorqa.VectorQaTexts.Placeholder;
import com.graphbuilder.core.vectorqa.VectorQaTexts.TextItem;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static com.graphbuilder.core.vectorqa.VectorQaGolden.args;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.assertCase;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * I 段：{@code textchecks} 的 57 例 —— {@code tools/vector-qa/checks.js} 的 {@code textChecks}
 * （:900–:976）与它唯一的私有依赖 {@code PLACEHOLDER_RE}（:27）。
 * 逐条口径见 {@link VectorQaTextChecks} 的类注释。
 *
 * <p>这一段是 §6.4「文本体检」面板的全部数据源：字段缺失（v0.2 D1）、占位 / 过短 / 同名（D2）、
 * 条数分布（Q1）、含 XX 占位符（Q4）。它<b>不碰数据集</b>，但它是
 * <b>台账 #236 第一次落在用户数据上</b>的地方——{@code summary.fieldMissing} 的键是<b>表格列名</b>、
 * {@code summary.textCountByKind} 的键是 {@code config.fields[].kind}，而叫 {@code 0} / {@code 10} /
 * {@code 2024} 的列在电子表格里毫不稀奇 ⇒ JS 会把这类整数样键提到最前并按<b>数值</b>升序排，
 * Jackson 的 {@code ObjectNode} 却一律保插入序。Java 侧为此新增 {@link JsObjectKeys}，
 * 语料里 {@code fieldMissingSummaryKeyOrderIntegerLikeColumns} 与
 * {@code histogramByKindIntegerLikeKindReordered} 两例专门钉它。
 *
 * <p><b>入参口径</b>：用例的 {@code args} 里只有<b>原始</b> {@code config} 与 {@code raw}，
 * 两侧各自现场归一（{@link VectorQaConfig#normalize} 与
 * {@link VectorQaRunParams#normalizeRunParams}，分别由 D 段 68 例与 G0-② 56 例钉死）⇒
 * 「{@code thinFields} 缺省 = 所有 {@code !asQuery} 的列」「{@code minTextLength} 缺省 8、
 * 越界<b>回落</b> 8 而不是夹取」这两条是<b>顺带</b>被钉住的。
 *
 * <p><b>产物口径</b>：Java 侧走的是<b>真 API 形状</b>（{@link Result#toJson()}），
 * 再由 {@link #project} 折成 golden 的投影 ⇒ 一次对拍同时钉住「值」与「{@code toJson()} 的键序」，
 * 键序写错会直接在 {@code topKeys} / {@code summaryKeys} / {@code *RowKeys} 上炸。
 *
 * <p>另含 {@value #JAVA_ONLY} 个 <b>Java-only 断言</b>：{@code short} 是 Java 保留字
 * ⇒ 组件名 {@code shortRows} 但 JSON 键必须是 {@code short}、{@code placeholderXX} 的两个大写 X、
 * {@link JsObjectKeys#isArrayIndex} 的穷举边界表（含 {@code 2^32-1} 这个<b>刻意排除</b>的值）、
 * {@code summary.thin.fields} 与 {@code params.thinFields()} 是<b>同一个 List 实例</b>、
 * 两张直方图的迭代序即产物序、{@code PLACEHOLDER_PATTERN} 的字符类穷举、
 * 三处 {@code || 兜底}（{@code name} / {@code fieldCounts} / {@code placeholders}）与纯函数性、
 * 以及 {@code records} 为 {@code null} 时必须<b>抛</b>（与 Node 的 TypeError 同侧）。
 */
@DisplayName("vector-qa 文本体检 I 段：textChecks / PLACEHOLDER_RE"
        + "（57 例 + 8 个 Java-only 断言）")
class VectorQaTextChecksTest {

    private static final String SECTION = "textchecks";

    private static final int JAVA_ONLY = 8;

    /** I1 字段缺失：12 条。 */
    private static final List<String> FIELD_MISSING_CASES = List.of(
            "textChecksNoRecords", "fieldMissingAllColumnsPresent", "fieldMissingColumnKeyAbsent",
            "fieldMissingZeroCountIsMissing", "fieldMissingNullFieldCounts",
            "fieldMissingOtherTextsIsTotalNotOther", "fieldMissingNameFalsyBecomesEmpty",
            "fieldMissingOrderIsFieldMajor", "fieldMissingSummaryKeyOrderIntegerLikeColumns",
            "fieldMissingDuplicateColumnRowsDoubled", "fieldMissingWithContentOnlyWhenTextsExist",
            "fieldMissingCountsEveryRecordIndependently");

    /** I2 薄弱文本：23 条。 */
    private static final List<String> THIN_CASES = List.of(
            "thinDefaultFieldsAreNonQueryColumns", "thinExplicitFieldsFollowConfigOrder",
            "thinNonArrayFallsBackToDefault", "thinPlaceholderRowShape",
            "thinPlaceholderUnknownColumnKindEmpty", "thinPlaceholdersBeforeTextsWithinRecord",
            "thinNullPlaceholdersTreatedAsEmpty", "thinSameAsName", "thinSameAsNameBeatsShort",
            "thinNameFalsyFallsThroughToShort", "thinShortReasonLabel", "thinShortLabelFollowsMinTextLength",
            "thinShortUsesStrictLessThan", "thinMinTextLengthZeroDisablesShort",
            "thinMinTextLengthOutOfRangeFallsBack", "thinFirstMatchingColumnInTextFieldsOrder",
            "thinFirstMatchingColumnIsNotConfigOrder", "thinNoMatchingColumnSkipped",
            "thinEmptyFieldsArraySkipped", "thinUtf16LengthCountsSurrogatePairAsTwo",
            "thinLongTextNotThin", "thinSummaryCountsByReason", "thinSummaryFieldsEchoedVerbatim");

    /** I3 XX 占位符：11 条。 */
    private static final List<String> PLACEHOLDER_CASES = List.of(
            "placeholderUpperXxMatches", "placeholderFourCharacterFormsAllMatch",
            "placeholderSingleCharacterDoesNotMatch", "placeholderThreeOrMoreMatches",
            "placeholderUnanchoredMatchesInsideText", "placeholderNonConsecutiveDoesNotMatch",
            "placeholderUsesFirstKindNotKindsArray", "placeholderSummaryDedupesTextsAndIds",
            "placeholderNameFalsyBecomesEmpty", "placeholderScanIgnoresThinFields",
            "placeholderRowKeyOrder");

    /** I4 两张条数直方图：8 条。 */
    private static final List<String> HISTOGRAM_CASES = List.of(
            "histogramNumericKeysAscending", "histogramZeroTextsKey",
            "histogramByKindFollowsConfigOrderDeduped", "histogramByKindUsesKindsArray",
            "histogramByKindIntegerLikeKindReordered", "histogramByKindCountsTextsNotRecords",
            "histogramByKindIgnoresUnknownKinds", "histogramBothEmptyWhenNoRecords");

    /** I5 形状与综合：3 条。 */
    private static final List<String> SHAPE_CASES = List.of(
            "shapeTopLevelAndSummaryKeyOrder", "shapeRowKeyOrdersForThreeTables", "realisticMixedCorpus");

    /** Java-only 断言用的三列配置（与生成器的 {@code TC_CONFIG} 逐字相同）。 */
    private static final String CONFIG_JSON = "{\"fields\":["
            + "{\"column\":\"问题\",\"kind\":\"query\",\"separators\":[\"；\"],\"inLibrary\":false,\"asQuery\":true},"
            + "{\"column\":\"答案\",\"kind\":\"answer\",\"separators\":[],\"inLibrary\":true,\"asQuery\":false},"
            + "{\"column\":\"备注\",\"kind\":\"note\",\"separators\":[],\"inLibrary\":true,\"asQuery\":false}]}";

    @AfterAll
    static void guard() {
        VectorQaGolden.assertSectionSize(SECTION);
        VectorQaGolden.assertSectionCovered(SECTION);
    }

    // ── 入参还原 ──

    private static List<String> strings(JsonNode node) {
        List<String> out = new ArrayList<>();
        if (node != null) {
            node.forEach(item -> out.add(item.asText()));
        }
        return out;
    }

    /**
     * golden 的记录规格 → {@link IdRecord}。
     *
     * <p>三处 {@code null} 刻意保留成 {@code null}（不折成空表 / 空串）：Node 的
     * {@code rec.name || ''} / {@code rec.fieldCounts || {}} / {@code rec.placeholders || []}
     * 三道兜底正是要被钉住的东西，Java 侧提前兜掉就等于没测。
     */
    private static List<IdRecord> records(JsonNode node) {
        List<IdRecord> out = new ArrayList<>();
        if (node == null) {
            return out;
        }
        for (JsonNode item : node) {
            List<TextItem> texts = new ArrayList<>();
            for (JsonNode text : item.path("texts")) {
                texts.add(new TextItem(text.path("text").asText(), text.path("kind").asText(),
                        strings(text.get("kinds")), strings(text.get("fields"))));
            }
            Map<String, Integer> fieldCounts = null;
            JsonNode counts = item.get("fieldCounts");
            if (counts != null && !counts.isNull()) {
                fieldCounts = new LinkedHashMap<>();
                Map<String, Integer> target = fieldCounts;
                counts.fields().forEachRemaining(entry -> target.put(entry.getKey(), entry.getValue().asInt()));
            }
            List<Placeholder> placeholders = null;
            JsonNode placeholderNode = item.get("placeholders");
            if (placeholderNode != null && !placeholderNode.isNull()) {
                placeholders = new ArrayList<>();
                for (JsonNode placeholder : placeholderNode) {
                    placeholders.add(new Placeholder(placeholder.path("column").asText(),
                            placeholder.path("value").asText()));
                }
            }
            JsonNode nameNode = item.get("name");
            out.add(new IdRecord(item.path("id").asText(),
                    nameNode == null || nameNode.isNull() ? null : nameNode.asText(),
                    item.path("rowNumber").asInt(), texts, fieldCounts, placeholders));
        }
        return out;
    }

    private static Result run(String name) {
        JsonNode caseArgs = args(SECTION, name);
        VectorQaConfig config = VectorQaConfig.normalize(caseArgs.get("config"));
        RunParams params = VectorQaRunParams
                .normalizeRunParams(caseArgs.get("raw"), config, "check").params();
        return VectorQaTextChecks.textChecks(records(caseArgs.get("records")), config, params);
    }

    // ── 产物投影：与生成器的 encodeTextChecks 逐键对应 ──

    private static ArrayNode keys(ObjectNode node) {
        ArrayNode array = Json.arr();
        node.fieldNames().forEachRemaining(array::add);
        return array;
    }

    /** 直方图 → {@code [[键, 值], …]}：键是<b>数字</b>⇒ JS 一律升序，迭代序即产物序。 */
    private static ArrayNode pairs(JsonNode node) {
        ArrayNode array = Json.arr();
        node.fields().forEachRemaining(entry -> {
            ArrayNode pair = array.addArray();
            pair.add(entry.getKey());
            pair.add(entry.getValue().asInt());
        });
        return array;
    }

    /**
     * 把真 API 形状折成 golden 的投影。
     *
     * <p>⚠ 三处对象产物一律记成<b>有序数组</b>（{@code Object.entries} 的顺序就是 JS 的
     * own-property 顺序）：JSON 对象本身装不下「键序」这件事，而键序在这里<b>就是</b>契约
     * （前端按名取字段 + 表格按序渲染）。五组 {@code *Keys} 则把键序<b>显式</b>再钉一遍，
     * 这样即便投影数组被谁改成排序过的，也还有一道闸。
     */
    private static ObjectNode project(ObjectNode json) {
        ObjectNode summary = (ObjectNode) json.get("summary");
        ObjectNode fieldMissingSummary = (ObjectNode) summary.get("fieldMissing");
        ObjectNode out = Json.obj();
        out.set("topKeys", keys(json));
        out.set("summaryKeys", keys(summary));
        out.set("missingCountKeys", fieldMissingSummary.size() == 0 ? Json.arr()
                : keys((ObjectNode) fieldMissingSummary.fields().next().getValue()));
        out.set("fieldMissingSummaryKeys", keys(fieldMissingSummary));
        ArrayNode summaryPairs = out.putArray("fieldMissingSummary");
        fieldMissingSummary.fields().forEachRemaining(entry -> {
            ArrayNode pair = summaryPairs.addArray();
            pair.add(entry.getKey());
            pair.add(entry.getValue().get("missing").asInt());
            pair.add(entry.getValue().get("missingWithContent").asInt());
        });
        out.set("thinSummaryKeys", keys((ObjectNode) summary.get("thin")));
        out.set("thinSummary", summary.get("thin").deepCopy());
        out.set("placeholderXxKeys", keys((ObjectNode) summary.get("placeholderXX")));
        out.set("placeholderXx", summary.get("placeholderXX").deepCopy());
        out.set("textCountHistogram", pairs(summary.get("textCountHistogram")));
        ObjectNode byKind = (ObjectNode) summary.get("textCountByKind");
        out.set("textCountByKindKeys", keys(byKind));
        ArrayNode byKindPairs = out.putArray("textCountByKind");
        byKind.fields().forEachRemaining(entry -> {
            ArrayNode pair = byKindPairs.addArray();
            pair.add(entry.getKey());
            pair.add(pairs(entry.getValue()));
        });
        ArrayNode fieldMissing = (ArrayNode) json.get("fieldMissing");
        out.set("fieldMissingRowKeys", fieldMissing.size() == 0 ? Json.arr()
                : keys((ObjectNode) fieldMissing.get(0)));
        out.set("fieldMissing", fieldMissing.deepCopy());
        ArrayNode thin = (ArrayNode) json.get("thin");
        out.set("thinRowKeys", thin.size() == 0 ? Json.arr() : keys((ObjectNode) thin.get(0)));
        out.set("thin", thin.deepCopy());
        ArrayNode placeholder = (ArrayNode) json.get("placeholder");
        out.set("placeholderRowKeys", placeholder.size() == 0 ? Json.arr()
                : keys((ObjectNode) placeholder.get(0)));
        out.set("placeholder", placeholder.deepCopy());
        return out;
    }

    // ── I1 字段缺失 ──

    @Test
    @DisplayName("I1 字段缺失：真值判据 / otherTexts 名不副实 / 行序字段优先 / 列名吃整数样键序")
    void fieldMissingScansColumnsOutermost() {
        for (String name : FIELD_MISSING_CASES) {
            assertCase(SECTION, name, project(run(name).toJson()));
        }
    }

    // ── I2 薄弱文本 ──

    @Test
    @DisplayName("I2 薄弱文本：占位词无条件入表且排在文本前 / same_as_name 压过 short / "
            + "col 取 t.fields 的第一个命中列 / 长度数 UTF-16 码元")
    void thinScansPlaceholdersThenTexts() {
        for (String name : THIN_CASES) {
            assertCase(SECTION, name, project(run(name).toJson()));
        }
    }

    // ── I3 XX 占位符 ──

    @Test
    @DisplayName("I3 XX 占位符：四个字符任意混排、{2,} 无上界、无锚点、不带列过滤 / "
            + "三个计数是三种口径")
    void placeholderScansEveryText() {
        for (String name : PLACEHOLDER_CASES) {
            assertCase(SECTION, name, project(run(name).toJson()));
        }
    }

    // ── I4 两张条数直方图 ──

    @Test
    @DisplayName("I4 直方图：数字键一律升序 / byKind 的键集恒等于 config 的类型集 / "
            + "计数判据是 t.kinds 而不是 t.kind")
    void histogramsFollowJsKeyOrder() {
        for (String name : HISTOGRAM_CASES) {
            assertCase(SECTION, name, project(run(name).toJson()));
        }
    }

    // ── I5 形状与综合 ──

    @Test
    @DisplayName("I5 形状：五组键序一次钉死 / 三张明细表的行键序各不相同 / 一处综合语料")
    void shapesAreTheContract() {
        for (String name : SHAPE_CASES) {
            assertCase(SECTION, name, project(run(name).toJson()));
        }
    }

    // ── Java-only ──

    @Test
    @DisplayName("Java-only：short 是保留字 ⇒ 组件名 shortRows 但 JSON 键必须是 short；"
            + "placeholderXX 是两个大写 X")
    void jsonShapesAreApiShapes() {
        VectorQaTextChecks.ThinSummary thin =
                new VectorQaTextChecks.ThinSummary(4, 1, 1, 2, List.of("答案", "备注"), 8);
        List<String> thinKeys = new ArrayList<>();
        thin.toJson().fieldNames().forEachRemaining(thinKeys::add);
        assertThat(thinKeys).containsExactly("count", "placeholder", "sameAsName", "short",
                "fields", "minTextLength");

        VectorQaTextChecks.PlaceholderSummary placeholderXx =
                new VectorQaTextChecks.PlaceholderSummary(3, 1, 2);
        List<String> xxKeys = new ArrayList<>();
        placeholderXx.toJson().fieldNames().forEachRemaining(xxKeys::add);
        assertThat(xxKeys).containsExactly("rows", "texts", "ids");

        VectorQaTextChecks.Summary summary = new VectorQaTextChecks.Summary(
                new LinkedHashMap<>(), thin, placeholderXx, new LinkedHashMap<>(), new LinkedHashMap<>());
        Result result = new Result(summary, List.of(), List.of(), List.of());
        List<String> summaryKeys = new ArrayList<>();
        summary.toJson().fieldNames().forEachRemaining(summaryKeys::add);
        assertThat(summaryKeys).containsExactly("fieldMissing", "thin", "placeholderXX",
                "textCountHistogram", "textCountByKind");
        List<String> topKeys = new ArrayList<>();
        result.toJson().fieldNames().forEachRemaining(topKeys::add);
        assertThat(topKeys).containsExactly("summary", "fieldMissing", "thin", "placeholder");

        List<String> missingRowKeys = new ArrayList<>();
        new MissingRow("答案", "answer", "A", "甲", 2).toJson().fieldNames()
                .forEachRemaining(missingRowKeys::add);
        assertThat(missingRowKeys).containsExactly("column", "kind", "id", "name", "otherTexts");
        List<String> thinRowKeys = new ArrayList<>();
        new ThinRow("A", "甲", "答案", "answer", "短", "short", "少于 8 字").toJson().fieldNames()
                .forEachRemaining(thinRowKeys::add);
        assertThat(thinRowKeys).containsExactly("id", "name", "column", "kind", "text",
                "reason", "reasonLabel");
        List<String> placeholderRowKeys = new ArrayList<>();
        new PlaceholderRow("A", "甲", "answer", "XX").toJson().fieldNames()
                .forEachRemaining(placeholderRowKeys::add);
        assertThat(placeholderRowKeys).containsExactly("id", "name", "kind", "text");
        List<String> countKeys = new ArrayList<>();
        new VectorQaTextChecks.MissingCount(2, 1).toJson().fieldNames().forEachRemaining(countKeys::add);
        assertThat(countKeys).containsExactly("missing", "missingWithContent");
    }

    @Test
    @DisplayName("Java-only：isArrayIndex 的边界穷举——2^32-1 被规范**刻意排除**，"
            + "前导零 / 小数 / 负号 / 空格 / 超长一律不是")
    void arrayIndexRuleIsExact() {
        assertThat(JsObjectKeys.isArrayIndex("0")).isTrue();
        assertThat(JsObjectKeys.isArrayIndex("10")).isTrue();
        assertThat(JsObjectKeys.isArrayIndex("2024")).isTrue();
        assertThat(JsObjectKeys.isArrayIndex("4294967294")).as("2^32 - 2 是最后一个数组索引").isTrue();
        assertThat(JsObjectKeys.isArrayIndex("4294967295")).as("2^32 - 1 被规范刻意排除").isFalse();
        assertThat(JsObjectKeys.isArrayIndex("4294967296")).isFalse();
        assertThat(JsObjectKeys.isArrayIndex("01")).as("前导零 ⇒ ToString(ToUint32) 往返不上").isFalse();
        assertThat(JsObjectKeys.isArrayIndex("1.0")).isFalse();
        assertThat(JsObjectKeys.isArrayIndex("-1")).isFalse();
        assertThat(JsObjectKeys.isArrayIndex("+1")).isFalse();
        assertThat(JsObjectKeys.isArrayIndex(" 1")).isFalse();
        assertThat(JsObjectKeys.isArrayIndex("1 ")).isFalse();
        assertThat(JsObjectKeys.isArrayIndex("")).isFalse();
        assertThat(JsObjectKeys.isArrayIndex(null)).isFalse();
        assertThat(JsObjectKeys.isArrayIndex("备注")).isFalse();
        assertThat(JsObjectKeys.isArrayIndex("1e2")).isFalse();
        assertThat(JsObjectKeys.isArrayIndex("99999999999999999999")).as("超过 10 位直接否").isFalse();
        assertThat(JsObjectKeys.isArrayIndex("\uFF10")).as("全角 0 不是数字键").isFalse();
    }

    @Test
    @DisplayName("Java-only：order() 把整数样键提到最前按数值升序、其余保插入序、顺带去重")
    void jsKeyOrderSortsIndicesAndDedupes() {
        assertThat(JsObjectKeys.order(List.of("备注", "2024", "答案", "0", "10")))
                .containsExactly("0", "10", "2024", "备注", "答案");
        assertThat(JsObjectKeys.order(List.of("备注", "2024", "答案", "0", "10", "备注")))
                .as("重复键只出一次（一个键只能有一个属性）")
                .containsExactly("0", "10", "2024", "备注", "答案");
        assertThat(JsObjectKeys.order(List.of("b", "a", "c"))).as("没有整数样键 ⇒ 纯插入序")
                .containsExactly("b", "a", "c");
        assertThat(JsObjectKeys.order(List.<String>of())).isEmpty();
        assertThat(JsObjectKeys.order((List<String>) null)).as("null 当空表").isEmpty();

        Map<String, String> source = new LinkedHashMap<>();
        source.put("备注", "note");
        source.put("0", "zero");
        source.put("答案", "answer");
        Map<String, String> ordered = JsObjectKeys.order(source);
        assertThat(ordered).isInstanceOf(LinkedHashMap.class);
        assertThat(ordered.keySet()).containsExactly("0", "备注", "答案");
        assertThat(ordered.get("0")).as("值按引用搬过去").isSameAs("zero");
        assertThat(JsObjectKeys.order((Map<String, String>) null)).isEmpty();
    }

    @Test
    @DisplayName("Java-only：summary.thin.fields 与 params.thinFields() 是**同一个 List 实例**"
            + "（Node 侧直接放数组引用 ⇒ 顺序是 pick 过后的 config 序）")
    void thinSummaryFieldsIsTheSameListInstance() {
        VectorQaConfig config = VectorQaConfig.normalize(Json.read(CONFIG_JSON));
        RunParams params = VectorQaRunParams.normalizeRunParams(null, config, "check").params();
        Result result = VectorQaTextChecks.textChecks(List.of(), config, params);
        assertThat(result.summary().thin().fields()).isSameAs(params.thinFields());
        assertThat(params.thinFields()).as("缺省 = 所有 !asQuery 的列，config 序")
                .containsExactly("答案", "备注");
        assertThat(params.minTextLength()).as("缺省 8").isEqualTo(8);
        assertThat(result.summary().thin().minTextLength()).isEqualTo(8);
        assertThat(VectorQaTextChecks.shortLabel(params.minTextLength())).isEqualTo("少于 8 字");
        assertThat(VectorQaTextChecks.shortLabel(0)).isEqualTo("少于 0 字");
        assertThat(VectorQaTextChecks.shortLabel(1000)).isEqualTo("少于 1000 字");
    }

    @Test
    @DisplayName("Java-only：两张直方图的迭代序**就是**产物序（内层 TreeMap 升序、"
            + "byKind 外层走 JsObjectKeys）")
    void histogramIterationOrderIsProductOrder() {
        VectorQaConfig config = VectorQaConfig.normalize(Json.read("{\"fields\":["
                + "{\"column\":\"备注\",\"kind\":\"note\",\"separators\":[],\"inLibrary\":true,\"asQuery\":false},"
                + "{\"column\":\"答案\",\"kind\":\"0\",\"separators\":[],\"inLibrary\":true,\"asQuery\":false},"
                + "{\"column\":\"2024\",\"kind\":\"query\",\"separators\":[],\"inLibrary\":true,\"asQuery\":true}]}"));
        RunParams params = VectorQaRunParams.normalizeRunParams(null, config, "check").params();
        List<IdRecord> records = List.of(
                new IdRecord("A", "甲", 2, List.of(
                        new TextItem("一", "note", List.of("note"), List.of("备注")),
                        new TextItem("二", "note", List.of("note"), List.of("备注")),
                        new TextItem("三", "0", List.of("0"), List.of("答案"))),
                        Map.of("备注", 2, "答案", 1), List.of()),
                new IdRecord("B", "乙", 3, List.of(), Map.of("2024", 1), List.of()));
        Result result = VectorQaTextChecks.textChecks(records, config, params);

        assertThat(result.summary().textCountHistogram().keySet())
                .as("数字键升序：A 3 条、B 0 条").containsExactly(0, 3);
        assertThat(result.summary().textCountByKind().keySet())
                .as("kind 是 `0` ⇒ 整数样键被提到最前，其余保 config 序")
                .containsExactly("0", "note", "query");
        assertThat(result.summary().fieldMissing().keySet())
                .as("列名 `2024` 是整数样键 ⇒ 提到最前").containsExactly("2024", "备注", "答案");
        assertThat(project(result.toJson()).get("textCountByKindKeys").toString())
                .isEqualTo("[\"0\",\"note\",\"query\"]");
    }

    @Test
    @DisplayName("Java-only：PLACEHOLDER_PATTERN 的字符类穷举——四个字符任意混排、"
            + "单个不中、无锚点、必须连续")
    void placeholderPatternCoversExactlyFourCharacters() {
        Pattern pattern = Pattern.compile(VectorQaTextChecks.PLACEHOLDER_PATTERN);
        char[] four = {'X', 'x', '\uFF38', '\uFF58'};
        for (char first : four) {
            for (char second : four) {
                assertThat(pattern.matcher("" + first + second).find())
                        .as("%s%s 是 4×4 = 16 种混排之一", first, second).isTrue();
            }
            assertThat(pattern.matcher(String.valueOf(first)).find())
                    .as("单个 %s 不中（{2,}）", first).isFalse();
        }
        assertThat(pattern.matcher("XXX").find()).isTrue();
        assertThat(pattern.matcher("xxxxxxxxxx").find()).as("{2,} 无上界").isTrue();
        assertThat(pattern.matcher("答案XX结尾").find()).as("无锚点 ⇒ 中间也中").isTrue();
        assertThat(pattern.matcher("X-X").find()).as("必须连续").isFalse();
        assertThat(pattern.matcher("X X").find()).isFalse();
        assertThat(pattern.matcher("XxX").find()).as("Xx 连续 ⇒ 中").isTrue();
        assertThat(pattern.matcher("").find()).isFalse();
        assertThat(pattern.matcher("ＹＹ").find()).as("全角 Y 不在字符类里").isFalse();
        assertThat(pattern.matcher("ХХ").find())
                .as("西里尔 Х(U+0425) 与拉丁 X 同形但不同码位 ⇒ 不中").isFalse();
    }

    @Test
    @DisplayName("Java-only：三处 || 兜底（name / fieldCounts / placeholders）与纯函数性"
            + "（跑两遍产物逐字相同、不改入参）")
    void textChecksIsPureAndToleratesMissingSubObjects() {
        VectorQaConfig config = VectorQaConfig.normalize(Json.read(CONFIG_JSON));
        RunParams params = VectorQaRunParams.normalizeRunParams(null, config, "check").params();
        List<IdRecord> records = List.of(new IdRecord("A", null, 2,
                List.of(new TextItem("短", "answer", List.of("answer"), List.of("答案"))),
                null, null));
        Result first = VectorQaTextChecks.textChecks(records, config, params);
        Result second = VectorQaTextChecks.textChecks(records, config, params);
        assertThat(Json.write(project(first.toJson())))
                .as("纯函数：跑两遍逐字相同").isEqualTo(Json.write(project(second.toJson())));
        assertThat(first.fieldMissing()).hasSize(3);
        assertThat(first.fieldMissing().get(0).name()).as("rec.name || '' ⇒ null 变空串").isEmpty();
        assertThat(first.thin()).hasSize(1);
        assertThat(first.thin().get(0).reason()).isEqualTo(VectorQaTextChecks.REASON_SHORT);
        assertThat(records).as("不改入参").hasSize(1);
        assertThat(records.get(0).fieldCounts()).as("fieldCounts 保持 null，没被就地兜成空表").isNull();
        assertThat(records.get(0).placeholders()).isNull();
    }

    @Test
    @DisplayName("Java-only：records 为 null 时必须抛 NPE（Node 侧是 TypeError）——"
            + "静默当空表会让上游故障变成一份全零报告")
    void nullRecordsThrowsLikeNode() {
        VectorQaConfig config = VectorQaConfig.normalize(Json.read(CONFIG_JSON));
        RunParams params = VectorQaRunParams.normalizeRunParams(null, config, "check").params();
        assertThatThrownBy(() -> VectorQaTextChecks.textChecks(null, config, params))
                .isInstanceOf(NullPointerException.class);
    }
}
