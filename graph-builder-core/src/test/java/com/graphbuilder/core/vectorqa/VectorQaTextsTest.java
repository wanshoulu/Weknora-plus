package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;

import static com.graphbuilder.core.vectorqa.VectorQaGolden.args;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.assertCase;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.drop;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.keyOrder;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.separators;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.strings;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.value;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * D2 段：{@code texts} 41 例 —— Node {@code tools/vector-qa/texts.js} 里「抽取那一半」
 * （{@code cellText} / {@code splitCell} / {@code extractTexts} / {@code buildPreview} /
 * {@code uniqueTexts} / {@code queryWarnings} / {@code withoutIds}）。
 *
 * <p>抽取结果会原样落进 {@code texts.json}，之后被 V3 的数值核（{@code checks.js}）与
 * V6 的 worker 反复读，所以这一段钉的是<b>数据契约</b>：键序、行号偏移、去重边界、
 * 计数口径。五处 JS 语义必须逐字照抄：
 * <ul>
 *   <li><b>{@code split} 的分隔符是字面量不是正则</b>：{@code '::'} 要能切；{@code ''} 会把串
 *       拆成 UTF-16 码元；而 {@code ''.split('')} 是 <b>{@code []}</b> 不是 {@code ['']}
 *       （{@code splitCellEmptyValueWithEmptySeparator}）⇒ Java 绝不能直接用 {@code String.split}；</li>
 *   <li><b>{@code cellText} 是 {@code String(value)}</b>：数值走 ECMA 的 {@code Number::toString}，
 *       {@code String(1e21)} 是 {@code "1e+21"}。⚠ 这条<b>不能</b>复用
 *       {@code JsonValues.jsString}——它对数字走 {@code Json.numberText}，而后者在
 *       {@code |x| >= 1e21} 时退回 {@code Double.toString} ⇒ {@code "1.0E21"}（台账 #222，
 *       {@code splitCellNumberExponential} 钉住）；</li>
 *   <li><b>去重只在同一 ID 内</b>：跨 ID 的重复文本全部保留（重复文本检查要用它），
 *       到 {@code uniqueTexts} 才全局去重（{@code extractTextsKeepsCrossIdDuplicates} vs
 *       {@code uniqueTextsKeepsFirstOccurrenceOrder}）；</li>
 *   <li><b>{@code fieldCounts} 只数留下的文本</b>：命中 {@code emptyValues} 的占位值进
 *       {@code placeholders} 而不计数（{@code extractTextsFieldCountsOnlyCountsKept}）；</li>
 *   <li><b>{@code withoutIds} 空集合时返回原对象</b>（{@code drop.size ? … : extracted}），
 *       golden 的 {@code sameObject} 就是钉这条 ⇒ Java 必须返回<b>同一实例</b>，
 *       不能无条件重建。</li>
 * </ul>
 *
 * <p>Node 的 {@code withoutIds} 用 {@code ids instanceof Set} 分流，两支产物相同；
 * Java 统一收 {@link Collection}，但仍按 {@code args.asSet} 传真集合 / 真列表，
 * 让「入参形状」在两侧都是显式的。
 */
@DisplayName("vector-qa 文本抽取 D2：抽取与预览（45 例）")
class VectorQaTextsTest {

    private static final String SECTION = "texts";

    private static final List<String> SPLIT_SEPARATOR_CASES = List.of(
            "splitCellNoSeparators", "splitCellSingleSeparator", "splitCellChainedSeparators",
            "splitCellMultiCharLiteralSeparator", "splitCellNullSeparators",
            "splitCellEmptySeparatorSplitsChars", "splitCellEmptyValueWithEmptySeparator",
            "splitCellEmptyValueWithSeparator", "splitCellTrailingSeparatorKeepsEmptyPart",
            "splitCellConsecutiveSeparatorsKeepEmptyParts");

    private static final List<String> SPLIT_COERCION_CASES = List.of(
            "splitCellTrimsEveryPart", "splitCellNumberValue", "splitCellNumberExponential",
            "splitCellBooleanValue", "splitCellNullValue", "splitCellWideWhitespaceTrimmed",
            "splitCellUndefinedValue");

    private static final List<String> EXTRACT_ROW_CASES = List.of(
            "extractTextsBasicShape", "extractTextsBlankAndInvalidRows", "extractTextsShortRowMissingCells",
            "extractTextsEmptyRows", "extractTextsTrimsIdAndName", "extractTextsNumericIdAndName");

    private static final List<String> EXTRACT_TEXT_CASES = List.of(
            "extractTextsPlaceholdersForEmptyValues", "extractTextsDedupesWithinIdAcrossFields",
            "extractTextsKeepsCrossIdDuplicates", "extractTextsFieldCountsOnlyCountsKept");

    private static final List<String> EXTRACT_COLUMN_CASES = List.of(
            "extractTextsNameColumnCleared", "extractTextsNameColumnNotInHeaders",
            "extractTextsFieldColumnNotInHeaders");

    private static final List<String> PREVIEW_CASES = List.of(
            "buildPreviewShape", "buildPreviewByKindFollowsFieldOrder",
            "buildPreviewLibraryAndQueryCounts", "buildPreviewEmptyExtracted",
            "buildPreviewMixedFlagSources");

    private static final List<String> QUERY_WARNING_CASES = List.of(
            "queryWarningsForFieldWithoutMultiSplit", "queryWarningsEmptyWhenSomeIdSplitsTwo",
            "queryWarningsIgnoresNonAsQueryFields");

    private static final List<String> WITHOUT_IDS_CASES = List.of(
            "withoutIdsArrayDrop", "withoutIdsSetDrop", "withoutIdsUnknownIdKeepsAll",
            "withoutIdsEmptyDropReturnsSameObject", "withoutIdsNullDropReturnsSameObject");

    @AfterAll
    static void guard() {
        VectorQaGolden.assertSectionSize(SECTION);
        VectorQaGolden.assertSectionCovered(SECTION);
    }

    @Test
    @DisplayName("splitCell：分隔符是字面量、依次链式拆、空分隔符拆码元、''.split('') 是 []")
    void splitCellSeparators() {
        assertSplit(SPLIT_SEPARATOR_CASES);
    }

    @Test
    @DisplayName("splitCell：cellText 的隐式转换（1e21 → '1e+21'）与 JS 宽空白 trim")
    void splitCellCoercion() {
        assertSplit(SPLIT_COERCION_CASES);
    }

    @Test
    @DisplayName("extractTexts：行号从 2 起、空行与「有内容但没 ID」分开计、短行折成空串")
    void extractTextsRows() {
        assertExtract(EXTRACT_ROW_CASES);
    }

    @Test
    @DisplayName("extractTexts：占位值不计数、同 ID 内去重并追加来源、跨 ID 的重复保留")
    void extractTextsTexts() {
        assertExtract(EXTRACT_TEXT_CASES);
    }

    @Test
    @DisplayName("extractTexts：名称列清空 / 不在表头 / 字段列不在表头时都折成空，而不是报错")
    void extractTextsColumns() {
        assertExtract(EXTRACT_COLUMN_CASES);
    }

    @Test
    @DisplayName("buildPreview：byKind 键序跟着字段顺序，library/query 各自按来源列集合计")
    void buildPreview() {
        for (String name : PREVIEW_CASES) {
            VectorQaConfig config = VectorQaGolden.normalized(args(SECTION, name), "config");
            VectorQaTexts.Preview preview = VectorQaTexts.buildPreview(VectorQaGolden.extracted(args(SECTION, name)), config);
            ObjectNode json = preview.toJson();
            ObjectNode out = Json.obj();
            out.set("preview", json);
            out.set("keyOrder", keyOrder(json));
            out.set("byKindKeyOrder", keyOrder(json.get("byKind")));
            assertCase(SECTION, name, out);
        }
    }

    @Test
    @DisplayName("uniqueTexts：全局去重且保持首次出现顺序（向量文件的行序就是它）")
    void uniqueTexts() {
        String first = "uniqueTextsKeepsFirstOccurrenceOrder";
        List<String> texts = VectorQaTexts.uniqueTexts(VectorQaGolden.extracted(args(SECTION, first)));
        ObjectNode out = Json.obj();
        out.set("texts", strings(texts));
        out.put("count", texts.size());
        assertCase(SECTION, first, out);

        // 跨 ID 的重复在 extractTexts 阶段是**刻意保留**的（重复文本检查要用），
        // 到这里才全局去重 ⇒ 两例合起来才钉得住「哪一层去重」。
        String dedupe = "uniqueTextsDedupesAcrossIds";
        VectorQaTexts.Extracted extracted = VectorQaGolden.extracted(args(SECTION, dedupe));
        List<String> unique = VectorQaTexts.uniqueTexts(extracted);
        ObjectNode dedupeOut = Json.obj();
        dedupeOut.set("texts", strings(unique));
        dedupeOut.put("count", unique.size());
        dedupeOut.put("beforeDedupe", extracted.ids().stream().mapToInt(r -> r.texts().size()).sum());
        assertCase(SECTION, dedupe, dedupeOut);
    }

    @Test
    @DisplayName("queryWarnings：只查 asQuery 字段，没有任何 ID 拆出 ≥2 条就给一条告警")
    void queryWarnings() {
        for (String name : QUERY_WARNING_CASES) {
            JsonNode args = args(SECTION, name);
            List<String> warnings = VectorQaTexts.queryWarnings(
                    VectorQaGolden.extracted(args), VectorQaGolden.normalized(args, "config"));
            ObjectNode out = Json.obj();
            out.set("warnings", strings(warnings));
            assertCase(SECTION, name, out);
        }
    }

    @Test
    @DisplayName("withoutIds：空集合返回同一实例，非空才重建（ids 过滤，其余原样带过去）")
    void withoutIds() {
        for (String name : WITHOUT_IDS_CASES) {
            JsonNode args = args(SECTION, name);
            VectorQaTexts.Extracted extracted = VectorQaGolden.extracted(args);
            List<String> dropped = drop(args);
            Collection<String> ids = args.path("asSet").asBoolean(false) && dropped != null
                    ? new LinkedHashSet<>(dropped)
                    : dropped;
            VectorQaTexts.Extracted result = VectorQaTexts.withoutIds(extracted, ids);
            ObjectNode out = Json.obj();
            out.put("sameObject", result == extracted);
            ArrayNode remainingIds = out.putArray("remainingIds");
            ArrayNode textCounts = out.putArray("remainingTextCounts");
            for (VectorQaTexts.IdRecord record : result.ids()) {
                remainingIds.add(record.id());
                textCounts.add(record.texts().size());
            }
            ArrayNode invalidRows = out.putArray("invalidRows");
            result.invalidRows().forEach(row -> invalidRows.add(row.toJson()));
            out.put("blankRows", result.blankRows());
            assertCase(SECTION, name, out);
            // 「空集合返回原对象」这条不能只对拍布尔，还要实证引用相等
            assertThat(result == extracted).isEqualTo(dropped == null || dropped.isEmpty());
        }
    }

    private static void assertSplit(List<String> names) {
        for (String name : names) {
            JsonNode args = args(SECTION, name);
            ObjectNode out = Json.obj();
            out.set("parts", strings(VectorQaTexts.splitCell(value(args), separators(args))));
            assertCase(SECTION, name, out);
        }
    }

    private static void assertExtract(List<String> names) {
        for (String name : names) {
            assertCase(SECTION, name, extractedResult(VectorQaGolden.extracted(args(SECTION, name))));
        }
    }

    /**
     * {@code extractTexts} 那一族共用的产物形状：抽取结果本体 + 五处键序。
     *
     * <p>键序本身就是契约（{@code texts.json} 会被前端与 V3 的数值核直接读），
     * 所以生成器把 {@code ids[0]} / 第一个有文本的 {@code texts[0]} / 第一个有占位值的
     * {@code placeholders[0]} / {@code invalidRows[0]} 的键序都记了下来。
     */
    private static ObjectNode extractedResult(VectorQaTexts.Extracted extracted) {
        ObjectNode json = extracted.toJson();
        ArrayNode ids = (ArrayNode) json.get("ids");
        JsonNode firstText = null;
        JsonNode firstPlaceholder = null;
        for (JsonNode record : ids) {
            if (firstText == null && record.get("texts").size() > 0) {
                firstText = record.get("texts").get(0);
            }
            if (firstPlaceholder == null && record.get("placeholders").size() > 0) {
                firstPlaceholder = record.get("placeholders").get(0);
            }
        }
        ArrayNode invalidRows = (ArrayNode) json.get("invalidRows");
        ObjectNode out = Json.obj();
        out.set("extracted", json);
        out.set("keyOrder", keyOrder(json));
        out.set("idKeyOrder", ids.isEmpty() ? Json.arr() : keyOrder(ids.get(0)));
        out.set("textKeyOrder", firstText == null ? Json.arr() : keyOrder(firstText));
        out.set("placeholderKeyOrder", firstPlaceholder == null ? Json.arr() : keyOrder(firstPlaceholder));
        out.set("invalidRowKeyOrder", invalidRows.isEmpty() ? Json.arr() : keyOrder(invalidRows.get(0)));
        return out;
    }
}
