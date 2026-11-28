package com.graphbuilder.core.source;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.projection.IdTreeMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A 段：源模型构建 {@code SourceModel.fromRows}（60 例）——「原始表格行（对象数组，键 = 表头）
 * → ID 树源模型」。
 *
 * <p>这是 {@code POST /extract} 的 ID 直连通道（批次 3D-3）的第一跳：Excel 解析出来的行
 * 先在这里被判 {@code rowStatus} 四态、拆语义素材、补默认字段，之后才交给
 * {@link IdTreeMapper#buildDocumentFromIdTree}。任何一处口径漂移都会让「同一张表」在两个版本
 * 里建出不同的图谱，而且漂移会一路传到草稿文件与部署产物（{@code digest} 是行内容的哈希）。
 *
 * <p>golden 钉住的几处 JS 怪癖：
 * <ul>
 *   <li><b>{@code headers} 缺省时取 {@code Object.keys(rows[0] || {})}</b>：JS 的
 *       {@code Object.keys} 对<b>字符串</b>返回字符下标（{@code ['0','1','2']}）、
 *       对数组返回元素下标，对 {@code null} / 标量返回 {@code []}
 *       （{@code headersFromFirstRowEmptyObject} / {@code rowScalar}）；</li>
 *   <li><b>{@code normalizeColumnMap} 的缺失列回落 {@code '__' + key} 虚拟列</b>：于是
 *       {@code columns.intentFlag} <b>恒非空</b>，{@code fromRows} 里那个
 *       「有没有意图列」的三元在 Node 侧<b>永远走真分支</b>
 *       （{@code columnsPartial} / {@code columnsEmptyObject} / {@code intentFlagColumnMissing}）；</li>
 *   <li><b>单元格取值走 {@code String(value).trim()}</b>，不是 Jackson 的 {@code asText}：
 *       对象单元格变成 {@code "[object Object]"}、数组变成 {@code "1,2"}
 *       （{@code cellObjectBecomesObjectObject}，见台账 #177）；</li>
 *   <li><b>去重索引用 {@code Object.create(null)}</b>：{@code toString} / {@code constructor}
 *       这类原型链上的键不算重复（{@code rowStatusPrototypeKeyNotDuplicate}）；</li>
 *   <li><b>{@code rowNumber = index + 2}</b>（表头占第 1 行，{@code rowNumberStartsAtTwo}）；</li>
 *   <li><b>{@code origin} / {@code fileName} / {@code importedAt} 都是 JS 真值判定</b>：
 *       {@code ''} / {@code 0} / {@code null} 一律回落默认，而<b>显式传入的原值透传</b>
 *       （{@code fileNameCoerced} 那类：数字就是数字，不转字符串）。</li>
 * </ul>
 */
@DisplayName("源模型构建：fromRows 的 60 个用例")
class SourceModelFromRowsTest {

    private static final String SECTION = "fromRows";

    @AfterAll
    static void guard() {
        SourceBuildGolden.assertSectionSize(SECTION);
        SourceBuildGolden.assertSectionCovered(SECTION);
    }

    private void assertCase(String name) {
        SourceBuildGolden.assertCase(SECTION, name,
                SourceModel.fromRows(SourceBuildGolden.args(SECTION, name)));
    }

    @Test
    @DisplayName("基线与入参回落：options 为 undefined / null / 缺 rows / rows 不是数组，一律得到空模型")
    void baselineAndFalsyOptions() {
        List.of("basicThreeRows", "optionsUndefined", "optionsNull",
                "rowsMissing", "rowsNotArray", "rowsEmpty").forEach(this::assertCase);
    }

    @Test
    @DisplayName("headers 缺省时取 Object.keys(rows[0] || {})：假值被过滤、数字被 String() 化")
    void headersResolution() {
        List.of("headersFromFirstRow", "headersFromFirstRowEmptyObject", "headersFromNoRows",
                "headersFalsyFiltered", "headersNumericCoerced").forEach(this::assertCase);
    }

    @Test
    @DisplayName("列映射：缺失列回落 __key 虚拟列 ⇒ intentFlag 恒非空（三元永远走真分支）")
    void columnMapNormalization() {
        List.of("columnsPartial", "columnsNull", "columnsEmptyObject",
                "columnsNumericValues", "columnsWhitespaceValues").forEach(this::assertCase);
    }

    @Test
    @DisplayName("rowStatus 四态：缺失 / 非法（空格、标点、超 32 位）/ 重复，与 ID 恰 32 位的边界")
    void rowStatusStates() {
        List.of("rowStatusMissingId", "rowStatusInvalidIdSpace", "rowStatusInvalidIdPunctuation",
                "rowStatusInvalidIdTooLong", "rowStatusIdExactly32", "rowStatusDuplicateId",
                "rowStatusDuplicateIdThreeRows", "rowStatusPrototypeKeyNotDuplicate",
                "rowStatusIdTrimmedBeforeDedupe", "rowNumberStartsAtTwo",
                "rowStatusDuplicateInvalidId", "rowStatusIdWithNelTerminator").forEach(this::assertCase);
        // ⚠ Java 正则口径：ID_FORMAT.test(x) 翻成 matches()（整段）而不是 find()。
        // 差别藏在 `$` 上——Java 默认模式的 `$` 还能匹配「结尾的最后一个行终止符之前」，
        // 行终止符集里有 U+0085(NEL)/U+2028/U+2029，而 JS 的 `$`（无 m 标志）只认字符串末尾。
        // 'ABC\u0085' 两侧 trim 都不吃（JS 不认它是空白，jsTrim 的集合里也没有）⇒ 两侧都判非法；
        // 'ABC\u2028' 被 JS 的 trim 吃掉 ⇒ 变成合法的 'ABC'（Java 侧必须走 jsTrim 才同口径）。
        JsonNode nel = SourceModel.fromRows(
                SourceBuildGolden.args(SECTION, "rowStatusIdWithNelTerminator")).get("rows");
        assertThat(nel.get(0).get("rowStatus").asText()).as("U+0085 不被 trim ⇒ 非法 ID")
                .isEqualTo("invalid_id");
        assertThat(nel.get(0).get("funcId").asText()).as("U+0085 原样留下").isEqualTo("ABC\u0085");
        assertThat(nel.get(1).get("rowStatus").asText()).as("U+2028 被 JS trim 吃掉 ⇒ 合法 ID")
                .isEqualTo("valid");
        assertThat(nel.get(1).get("funcId").asText()).isEqualTo("ABC");
        // ⚠ 三态判定的**顺序**：格式检查在去重之前 ⇒ 两行同一个非法 ID 都是 invalid_id，
        // 第二行不会变成 duplicate_id（去重索引里仍然登记了它，但那是 validate 的事）
        assertThat(SourceModel.fromRows(SourceBuildGolden.args(SECTION, "rowStatusDuplicateInvalidId"))
                .get("rows"))
                .as("两行同一个非法 ID")
                .allSatisfy(row -> assertThat(row.get("rowStatus").asText()).isEqualTo("invalid_id"));
    }

    @Test
    @DisplayName("单元格取值走 String(value).trim()：对象 → [object Object]、数组 → 逗号串")
    void cellCoercion() {
        List.of("cellsCoerced", "cellObjectBecomesObjectObject", "rowNull", "rowScalar",
                "rowScalarWithHugeIndexColumn").forEach(this::assertCase);
        // ⚠ 行是字符串时 readCell 走 JS 的 value[key]：键必须是**规范数组下标**（≤9 位）。
        // '9999999999' 超出上限 ⇒ Node 得到 undefined ⇒ funcId 是空串、rowStatus 是 missing_id，
        // 而不是在 Integer.parseInt 上炸掉
        JsonNode huge = SourceModel.fromRows(
                SourceBuildGolden.args(SECTION, "rowScalarWithHugeIndexColumn")).get("rows").get(0);
        assertThat(huge.get("funcId").asText()).as("超范围下标取不到值").isEmpty();
        assertThat(huge.get("rowStatus").asText()).isEqualTo("missing_id");
    }

    @Test
    @DisplayName("语义素材拆分：分号族 / 只有能力码用逗号 / 停用词过滤 / 跳转参数占位符 / 易混淆说明不按逗号拆")
    void semanticSplitting() {
        List.of("splitSemicolonFields", "splitCommaOnlyForCapability", "capabilityStopwordsFiltered",
                "capabilityStopwordsCaseInsensitive", "jumpParamPlaceholderFiltered", "splitMultiRef",
                "confusedNotesNotSplitByComma").forEach(this::assertCase);
    }

    @Test
    @DisplayName("意图标记三态：真值集 → true、假值集 → false、其余（含空串）→ null")
    void intentFlagParsing() {
        List.of("intentFlagColumnMissing", "intentFlagTruthySet", "intentFlagFalsySet",
                "intentFlagUnknownIsNull").forEach(this::assertCase);
    }

    @Test
    @DisplayName("raw 原样留档：未知列全保留（键序按 Object.keys），null 行得到空对象")
    void rawSnapshot() {
        List.of("rawKeepsUnknownColumns", "rawOfNullRowIsEmptyObject").forEach(this::assertCase);
    }

    @Test
    @DisplayName("模型头三件：origin 真值回落、fileName/sheetName 强制字符串、importedAt 原值透传或取时钟")
    void modelHeader() {
        List.of("originDefault", "originCustom", "originEmptyStringFallsBack", "sourceFileNamesCoerced",
                "importedAtFalsyUsesClock").forEach(this::assertCase);
        // ⚠ 逐字比（不归一时钟）：证明 `opts.importedAt || new Date().toISOString()` 走了真值分支
        SourceBuildGolden.assertCaseRaw(SECTION, "importedAtExplicit",
                SourceModel.fromRows(SourceBuildGolden.args(SECTION, "importedAtExplicit")));
    }

    @Test
    @DisplayName("derived 的 Object.assign 键序：三个默认键留在原位，源里的 extra 追加到末尾")
    void derivedMerging() {
        List.of("derivedPassthrough", "derivedNullFallsBack", "derivedArraysResetToObjects")
                .forEach(this::assertCase);
    }

    @Test
    @DisplayName("pending：fromRows 从不把 opts.pending 传下去 ⇒ 恒得到三键回落（这条口径本体见 E 段）")
    void pendingNeverComesFromOptions() {
        List.of("pendingPassthrough", "pendingItemsNotArrayReset").forEach(this::assertCase);
    }

    @Test
    @DisplayName("键序即契约：模型 10 个顶层键、行 21 个字段的顺序必须与 Node 字面量一致")
    void keyOrderIsContract() {
        List.of("modelKeyOrder", "arrayFieldsCoercedAndFiltered", "unknownTopLevelKeyKept")
                .forEach(this::assertCase);
        assertThat(Json.write(SourceModel.fromRows(SourceBuildGolden.args(SECTION, "modelKeyOrder"))))
                .as("模型顶层键序")
                .startsWith("{\"schema\":2,\"origin\":\"import\",\"sourceFile\":");
        // unknownTopLevelKeyKept 钉的是反面：fromRows 只认那七个 opts 键，
        // 传进去的 `warnings` 之类**不会**出现在产物里（normalize 的「保留未知键」只在直接调它时才可见）
        assertThat(Json.write(SourceModel.fromRows(
                SourceBuildGolden.args(SECTION, "unknownTopLevelKeyKept"))))
                .as("fromRows 丢弃未知 opts 键")
                .doesNotContain("warnings");
    }

    @Test
    @DisplayName("golden 顶层全局量：Node 的 module.exports 常量与 Java 侧常量逐一对齐")
    void globalsMatchNodeExports() {
        assertThat(SourceBuildGolden.stringList("columnKeys"))
                .as("COLUMN_KEYS：18 个规范字段名，序即 normalizeColumnMap 的落键序")
                .containsExactlyElementsOf(SourceModel.COLUMN_KEYS);
        ObjectNode defaultColumns = Json.obj();
        SourceModel.defaultColumns().forEach(defaultColumns::put);
        assertThat(Json.write(SourceBuildGolden.value("defaultColumns")))
                .as("DEFAULT_COLUMNS：18 个默认列名，键序 = COLUMN_KEYS")
                .isEqualTo(Json.write(defaultColumns));
        assertThat(SourceBuildGolden.scalar("schemaVersion")).as("SCHEMA_VERSION")
                .isEqualTo(String.valueOf(SourceModel.SCHEMA_VERSION));
        assertThat(SourceBuildGolden.scalar("idFormatSource")).as("ID_FORMAT 的字面量")
                .isEqualTo("/" + SourceModel.ID_FORMAT.pattern() + "/");
        assertThat(SourceBuildGolden.stringList("renderableStatus"))
                .as("RENDERABLE_STATUS：Set 的插入序（valid / synthesized / generated_id）")
                .containsExactly("valid", "synthesized", "generated_id")
                .containsExactlyInAnyOrderElementsOf(SourceModel.RENDERABLE_STATUS);
        assertThat(SourceBuildGolden.compact("generatedFuncIdOfSegmentsJoin"))
                .as("generatedFuncId('__sm_' 种子)：sha1(segments.join('>')) 前 12 位")
                .isEqualTo("\"" + SourceModel.generatedFuncId("手机银行>账户>余额查询") + "\"");
        SourceBuildGolden.assertTotal();
    }

    @Test
    @DisplayName("列探测：detectIdTreeColumns / detectPathTreeColumns 的产物就是 golden 用的那两份列映射")
    void detectedColumnsMatchGolden() {
        assertThat(Json.write(IdTreeMapper.detectIdTreeColumns(
                SourceBuildGolden.value("idHeaders"))))
                .as("detectIdTreeColumns(ID_HEADERS)")
                .isEqualTo(SourceBuildGolden.compact("detectIdTreeColumns"));
        assertThat(Json.write(IdTreeMapper.detectPathTreeColumns(
                SourceBuildGolden.value("pathHeaders"))))
                .as("detectPathTreeColumns(PATH_HEADERS)")
                .isEqualTo(SourceBuildGolden.compact("detectPathTreeColumns"));
        assertThat(Json.write(IdTreeMapper.detectPathTreeColumns(
                Json.read("[\"功能ID\",\"功能菜单路径\"]"))))
                .as("detectPathTreeColumns(只有两列)：其余 16 列回落 __key 虚拟列")
                .isEqualTo(SourceBuildGolden.compact("minPathColumns"));
    }
}
