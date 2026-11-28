package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.graphbuilder.core.vectorqa.VectorQaGolden.args;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.assertCase;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.keyOrder;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.normalized;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.sheet;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.sheets;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.strings;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * D1 段：{@code config} 68 例 —— Node {@code tools/vector-qa/texts.js} 里「配置那一半」
 * （{@code DEFAULT_CONFIG} / {@code suggestConfig} / {@code normalizeConfig} /
 * {@code validateConfig} / {@code validateIntent} / {@code intentSummary}）。
 *
 * <p>这一段全是纯函数，没有时钟 / 随机源 / 文件系统的接缝，所以风险集中在
 * <b>JS 的隐式转换与真值判定</b>上，六条最要命的口径都各有专例：
 * <ul>
 *   <li>{@code str()} <b>只对字符串</b> trim，{@code 5} / {@code null} / {@code {}} / {@code true}
 *       一律折成空串（{@code normalizeConfigNonStringsBecomeEmpty}）；trim 还是 JS 的
 *       <b>宽空白集</b>，U+00A0 / U+3000 / U+FEFF / U+2028 都要剥（{@code …WideWhitespaceIsTrimmed}，
 *       台账 #148 / #177）；</li>
 *   <li>{@code emptyValues} 只有<b>非数组</b>才回落 {@code ['无']}：显式传 {@code []} 得到空表
 *       （{@code …EmptyArrayStaysEmpty}）——写反了会让「无」这种占位值重新被当成真文本向量化；</li>
 *   <li>{@code inLibrary} 是 {@code !(f.inLibrary === false)}：<b>只有严格 false</b> 关得掉，
 *       {@code 0} / 缺失都是 true；{@code asQuery} 是 {@code !!(f.asQuery)}（{@code …FieldFlags}）；</li>
 *   <li>{@code separators} <b>不 trim</b>（空格是合法分隔符），只滤空串与非字符串
 *       （{@code …SeparatorsKeepSpacesAndDropNonStrings}）；</li>
 *   <li>{@code suggestIntent} 选列按 {@code INTENT_COLUMNS} 的<b>常量顺序</b>而不是表头顺序，
 *       取值按 {@code INTENT_YES_VALUES} 的顺序过滤且<b>大小写敏感</b>
 *       （{@code 'True'} 不算，{@code 'TRUE'} 才算）；</li>
 *   <li>{@code valueCounts} 按计数降序且<b>稳定</b>（同计数保持首次出现序），
 *       截断到 20 种后 {@code validateIntent} 会<b>跳过</b>「取值没出现」的告警——
 *       看不全就硬判会误报（{@code validateIntentSkipsAbsentCheckWhenCountsTruncated}）。</li>
 * </ul>
 *
 * <p>{@code suggestIntent} 与 {@code cellText} 不在 Node 的 {@code module.exports} 里，
 * 只能经 {@code suggestConfig} 间接观察；它们的常量由
 * {@link VectorQaGolden#assertSources()} 的三条机械抽取串钉住。
 */
@DisplayName("vector-qa 文本抽取 D1：字段配置（68 例）")
class VectorQaConfigTest {

    private static final String SECTION = "config";

    private static final List<String> SUGGEST_CONFIG_CASES = List.of(
            "suggestConfigOnV01ThreeColumns",
            "suggestConfigKeepsNameColumnWhenPresent",
            "suggestConfigPicksFirstMatchingSheet",
            "suggestConfigNullWhenRequiredColumnMissing",
            "suggestConfigNullOnEmptyList",
            "suggestConfigNullOnNullSheets",
            "suggestConfigOnSummarySheetWithoutRows");

    private static final List<String> SUGGEST_INTENT_CASES = List.of(
            "suggestIntentDetectsChineseYes",
            "suggestIntentPrefersIntentColumnsOrderOverHeaderOrder",
            "suggestIntentKeepsYesValuesInConstantOrder",
            "suggestIntentTrimsCellBeforeMatch",
            "suggestIntentSkipsColumnWithoutYesValues",
            "suggestIntentIsCaseSensitiveForAscii");

    private static final List<String> NORMALIZE_NON_OBJECT_CASES = List.of(
            "normalizeConfigEmptyObject", "normalizeConfigNull", "normalizeConfigString", "normalizeConfigArray");

    private static final List<String> NORMALIZE_STRING_CASES = List.of(
            "normalizeConfigTrimsStrings", "normalizeConfigNonStringsBecomeEmpty",
            "normalizeConfigWideWhitespaceIsTrimmed");

    private static final List<String> NORMALIZE_EMPTY_VALUE_CASES = List.of(
            "normalizeConfigEmptyValuesFiltersBlankAndNonString",
            "normalizeConfigEmptyValuesNonArrayFallsBack",
            "normalizeConfigEmptyValuesEmptyArrayStaysEmpty");

    private static final List<String> NORMALIZE_FIELD_CASES = List.of(
            "normalizeConfigFieldDefaults", "normalizeConfigSeparatorsKeepSpacesAndDropNonStrings",
            "normalizeConfigSeparatorsNonArrayIsEmpty", "normalizeConfigFieldFlags",
            "normalizeConfigFieldNullEntry", "normalizeConfigFieldsNonArrayIsEmpty");

    private static final List<String> NORMALIZE_INTENT_CASES = List.of(
            "normalizeConfigIntentValuesClearedWithoutColumn",
            "normalizeConfigIntentValuesDedupedTrimmedAndFiltered",
            "normalizeConfigIntentValuesNonArrayIsEmpty");

    private static final List<String> VALIDATE_CONFIG_CASES = List.of(
            "validateConfigOkOnSuggestedShape", "validateConfigMissingSheet",
            "validateConfigEmptyConfigCollectsAllErrors", "validateConfigIdColumnNotInHeaders",
            "validateConfigNameColumnNotInHeaders", "validateConfigFieldColumnNotInHeaders",
            "validateConfigFieldWithoutColumn", "validateConfigDuplicateFieldColumn",
            "validateConfigIdColumnAlsoAsField", "validateConfigAsQueryWithoutSeparators",
            "validateConfigNoLibraryField", "validateConfigNoQueryField",
            "validateConfigDuplicateIds", "validateConfigDuplicateIdsTruncatedAt20",
            "validateConfigNumericIdWarning", "validateConfigSkipsDuplicateScanWhenErrorsExist",
            "validateConfigBlankIdRowsAreNotDuplicates", "validateConfigAppendsIntentErrors");

    private static final List<String> VALIDATE_INTENT_CASES = List.of(
            "validateIntentNoColumnIsOk", "validateIntentMissingSheet",
            "validateIntentColumnNotInHeaders", "validateIntentColumnSameAsIdColumn",
            "validateIntentEmptyValues", "validateIntentWarnsAbsentValues",
            "validateIntentWarnsNoIntentIds", "validateIntentSkipsAbsentCheckWhenCountsTruncated");

    private static final List<String> INTENT_SUMMARY_CASES = List.of(
            "intentSummaryNullWithoutSheet", "intentSummaryNullWithoutIntentColumn",
            "intentSummaryNullWhenIdColumnNotInHeaders", "intentSummaryNullWhenIntentColumnNotInHeaders",
            "intentSummaryCountsAndExcludedIds", "intentSummaryNonIntentTextsFromExtracted",
            "intentSummaryValueCountsStableOnTiesAndSkipsBlankIds", "intentSummaryValueCountsCappedAt20");

    @AfterAll
    static void guard() {
        VectorQaGolden.assertSectionSize(SECTION);
        VectorQaGolden.assertSectionCovered(SECTION);
    }

    @Test
    @DisplayName("DEFAULT_CONFIG：四键固定序，且改拿到手的副本污染不到共享默认值")
    void defaultConfigShape() {
        String name = "defaultConfigShape";
        ObjectNode defaults = VectorQaConfig.defaultConfig();
        ObjectNode copy = (ObjectNode) Json.read(Json.write(defaults));
        copy.put("idColumn", "mutated");
        ((ObjectNode) copy.get("fields").get(0)).put("column", "mutated");
        // 「默认值改不动」两侧手段不同（Node 递归 Object.freeze，Java 每次发深拷贝），
        // 但可观察结论相同 ⇒ 这里用「再取一份仍然完好」来证明，不硬编码 true。
        ObjectNode fresh = VectorQaConfig.defaultConfig();
        ObjectNode out = Json.obj();
        out.set("config", defaults);
        out.set("keyOrder", keyOrder(defaults));
        out.set("fieldKeyOrder", keyOrder(defaults.get("fields").get(0)));
        out.put("deeplyFrozen", fresh.path("idColumn").asText().equals("功能ID")
                && fresh.get("fields").get(0).path("column").asText().equals("业务功能说明/描述"));
        out.put("copyIsIndependent", copy.path("idColumn").asText().equals("mutated")
                && copy.get("fields").get(0).path("column").asText().equals("mutated"));
        assertCase(SECTION, name, out);
    }

    @Test
    @DisplayName("suggestConfig：v0.1 三列齐全才套用默认配置，取第一个满足的工作表；名称列缺了就清空")
    void suggestConfig() {
        for (String name : SUGGEST_CONFIG_CASES) {
            VectorQaConfig config = VectorQaConfig.suggest(sheets(args(SECTION, name)));
            ObjectNode out = Json.obj();
            if (config == null) {
                out.putNull("config");
            } else {
                out.set("config", config.toJson());
            }
            assertCase(SECTION, name, out);
        }
    }

    @Test
    @DisplayName("suggestIntent：按 INTENT_COLUMNS 顺序选列、按 INTENT_YES_VALUES 顺序取值、大小写敏感")
    void suggestIntent() {
        for (String name : SUGGEST_INTENT_CASES) {
            VectorQaConfig config = VectorQaConfig.suggest(sheets(args(SECTION, name)));
            ObjectNode out = Json.obj();
            out.put("intentColumn", config.intentColumn());
            out.set("intentValues", strings(config.intentValues()));
            out.set("config", config.toJson());
            assertCase(SECTION, name, out);
        }
    }

    @Test
    @DisplayName("suggestConfig 不污染 DEFAULT_CONFIG，且每次返回新实例")
    void suggestConfigDoesNotMutateDefault() {
        String name = "suggestConfigDoesNotMutateDefault";
        List<VectorQaSheet> tables = sheets(args(SECTION, name));
        VectorQaConfig first = VectorQaConfig.suggest(tables);
        VectorQaConfig second = VectorQaConfig.suggest(tables);
        // Node 侧这一步是 first.idColumn = 'mutated'；Java 的配置不可变 ⇒ 改成「乱改拿到的
        // 默认值副本」，两者钉的是同一条不变量：改一次产物既污染不到 DEFAULT_CONFIG，
        // 也污染不到下一次 suggest。
        ObjectNode handed = VectorQaConfig.defaultConfig();
        handed.put("idColumn", "mutated");
        ((ObjectNode) handed.get("fields").get(0)).put("column", "mutated");
        ObjectNode fresh = VectorQaConfig.defaultConfig();
        ObjectNode out = Json.obj();
        out.put("defaultUnchanged", fresh.path("idColumn").asText().equals("功能ID")
                && fresh.get("fields").get(0).path("column").asText().equals("业务功能说明/描述"));
        out.put("secondUnaffected", second.idColumn());
        out.put("sameObject", first == second);
        assertCase(SECTION, name, out);
    }

    @Test
    @DisplayName("normalizeConfig：非对象入参一律当空对象（数组也算——typeof [] === 'object'）")
    void normalizeNonObjects() {
        assertNormalized(NORMALIZE_NON_OBJECT_CASES);
    }

    @Test
    @DisplayName("normalizeConfig：只有字符串才 trim，且 trim 走 JS 宽空白集（U+00A0 / U+3000 / U+FEFF / U+2028）")
    void normalizeStrings() {
        assertNormalized(NORMALIZE_STRING_CASES);
    }

    @Test
    @DisplayName("normalizeConfig：emptyValues 只有「非数组」才回落 ['无']，显式空表就是空表")
    void normalizeEmptyValues() {
        assertNormalized(NORMALIZE_EMPTY_VALUE_CASES);
    }

    @Test
    @DisplayName("normalizeConfig：kind 回落列名、分隔符不 trim、inLibrary/asQuery 的两种 coercion")
    void normalizeFields() {
        assertNormalized(NORMALIZE_FIELD_CASES);
    }

    @Test
    @DisplayName("normalizeConfig：未选意图列时取值一并清空；选了列才去重 + trim + 滤空")
    void normalizeIntent() {
        assertNormalized(NORMALIZE_INTENT_CASES);
    }

    @Test
    @DisplayName("validateConfig：错误与告警的文案与顺序（含重复 ID 截断到前 20 个 + ' …'）")
    void validateConfig() {
        for (String name : VALIDATE_CONFIG_CASES) {
            assertValidation(name, VectorQaGolden.normalized(args(SECTION, name), "config").validate(sheet(args(SECTION, name))));
        }
    }

    @Test
    @DisplayName("validateIntent：只看意图列与取值；valueCounts 截断时跳过「取值没出现」的告警")
    void validateIntent() {
        for (String name : VALIDATE_INTENT_CASES) {
            assertValidation(name, normalized(args(SECTION, name), "config").validateIntent(sheet(args(SECTION, name))));
        }
    }

    @Test
    @DisplayName("intentSummary：三种 null、计数与排除、同计数稳定序、截断到 20 种")
    void intentSummary() {
        for (String name : INTENT_SUMMARY_CASES) {
            JsonNode args = args(SECTION, name);
            VectorQaSheet table = sheet(args);
            VectorQaConfig config = normalized(args, "config");
            VectorQaTexts.Extracted extracted = args.path("withExtracted").asBoolean(false)
                    ? VectorQaTexts.extractTexts(table, config)
                    : null;
            VectorQaConfig.IntentSummary summary = config.intentSummary(table, extracted);
            ObjectNode out = Json.obj();
            if (summary == null) {
                out.putNull("summary");
                out.set("keyOrder", Json.arr());
                out.set("valueCountKeyOrder", Json.arr());
            } else {
                ObjectNode json = summary.toJson();
                out.set("summary", json);
                out.set("keyOrder", keyOrder(json));
                out.set("valueCountKeyOrder", summary.valueCounts().isEmpty()
                        ? Json.arr() : keyOrder(json.get("valueCounts").get(0)));
            }
            assertCase(SECTION, name, out);
        }
    }

    /** {@code normalizeConfig} 那一族共用的产物形状：配置本体 + 两处键序。 */
    private static void assertNormalized(List<String> names) {
        for (String name : names) {
            VectorQaConfig config = VectorQaConfig.normalize(args(SECTION, name).get("raw"));
            ObjectNode json = config.toJson();
            ObjectNode out = Json.obj();
            out.set("config", json);
            out.set("keyOrder", keyOrder(json));
            out.set("fieldKeyOrder", config.fields().isEmpty() ? Json.arr() : keyOrder(json.get("fields").get(0)));
            assertCase(SECTION, name, out);
        }
    }

    /** {@code validateConfig} / {@code validateIntent} 共用的产物形状：{@code { validation, keyOrder }}。 */
    private static void assertValidation(String name, VectorQaConfig.Validation validation) {
        ObjectNode json = validation.toJson();
        ObjectNode out = Json.obj();
        out.set("validation", json);
        out.set("keyOrder", keyOrder(json));
        assertCase(SECTION, name, out);
        // 双向守卫之外再补一条语义断言：ok 必须与 errors 为空严格等价
        assertThat(validation.ok()).isEqualTo(validation.errors().isEmpty());
    }
}
