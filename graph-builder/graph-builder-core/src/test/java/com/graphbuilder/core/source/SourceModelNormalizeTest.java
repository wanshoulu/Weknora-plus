package com.graphbuilder.core.source;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * E 段：模型归一化本体 {@code SourceModel.normalize}（28 例）。
 *
 * <p>为什么要单独一段：A/B/C/D 四个函数都<b>各自返回一个新的对象字面量</b>再交给 normalize，
 * 从不把 {@code opts.pending} 传下去，所以 normalize 里两条最容易被 Java 写错的口径在那四段里
 * <b>完全不可观察</b>：
 * <ol>
 *   <li><b>{@code Object.assign} 的键序</b>——目标是<b>默认字面量</b>、源覆盖上去，
 *       于是默认键<b>留在原位</b>、源里多出来的键<b>追加到末尾</b>。
 *       {@code {sceneType:{X:1}, extra:2}} 归一后必须是
 *       {@code sceneType, relationMeta, capabilityMeta, extra}，
 *       写成「先拷源、再补缺失默认键」会得到 {@code sceneType, extra, relationMeta, capabilityMeta}
 *       （台账 #178）；</li>
 *   <li><b>pending 已存在时不补键</b>——Node 只在 pending 为假值时才回落成
 *       {@code {schema:1, batchId:'', items:[]}}；pending 是个对象就<b>原样留着</b>，
 *       仅当 {@code items} 不是数组时补一个空数组。多补两个键会让 {@code pendingDigest} 与 Node 分叉
 *       （台账 #179）。</li>
 * </ol>
 *
 * <p>第 2 条不是学究细节：草稿源模型是<b>落盘后再 normalize</b> 的
 * （{@code routes/org-graph.js} 的 {@code loadDraftSourceModel}），而
 * {@code review-apply} 用 {@code canonicalDigest} / {@code pendingDigest} 判断
 * {@code sourceChanged}——摘要一变就等于「用户改了源表」，会把已应用的审核项重新走一遍冲突检测。
 *
 * <p>另一处被 golden 钉住的 JS 怪癖：<b>顶层键的位置取决于模型原本有没有那个键</b>。
 * {@code Object.assign({}, model)} 先铺模型自己的键，之后 {@code next.schema = 2} 是<b>追加</b>；
 * 所以模型原本没有 {@code schema} 时，产物里 {@code schema} 排在未知键<b>之后</b>
 * （{@code unknownTopLevelKeyKeptAndSchemaAppended}），原本有 {@code origin} 时
 * {@code origin} 反而排在 {@code schema} <b>之前</b>（{@code originFalsyFallsBack}）。
 * 键序会一路带进草稿文件与导出 Excel，两个版本必须一致。
 */
@DisplayName("模型归一化本体：normalize 的 28 个用例")
class SourceModelNormalizeTest {

    private static final String SECTION = "normalize";

    @AfterAll
    static void guard() {
        SourceBuildGolden.assertSectionSize(SECTION);
        SourceBuildGolden.assertSectionCovered(SECTION);
    }

    private void assertCase(String name) {
        SourceBuildGolden.assertCase(SECTION, name,
                SourceModel.normalize(SourceBuildGolden.args(SECTION, name)));
    }

    @Test
    @DisplayName("空模型与假值入参：null / undefined / {} 都得到同一份十键骨架")
    void emptyAndFalsy() {
        List.of("emptyModel", "nullModel", "undefinedModel").forEach(this::assertCase);
        // 三种入参得到同一份骨架（时钟字段归一后比：每次调用的 importedAt 都是真实当前时刻）
        String empty = SourceBuildGolden.normalize(
                Json.write(SourceModel.normalize(SourceBuildGolden.args(SECTION, "emptyModel"))));
        assertThat(SourceBuildGolden.normalize(
                Json.write(SourceModel.normalize(SourceBuildGolden.args(SECTION, "nullModel")))))
                .as("null 与 {} 同骨架").isEqualTo(empty);
        assertThat(SourceBuildGolden.normalize(Json.write(SourceModel.normalize(
                SourceBuildGolden.args(SECTION, "undefinedModel")))))
                .as("undefined 与 {} 同骨架").isEqualTo(empty);
        List<String> skeleton = new ArrayList<>();
        SourceModel.normalize(Json.obj()).fieldNames().forEachRemaining(skeleton::add);
        assertThat(skeleton).as("十键骨架的键序")
                .containsExactly("schema", "origin", "sourceFile", "columns", "headers", "rows",
                        "derived", "pending", "canonicalDigest", "pendingDigest");
    }

    @Test
    @DisplayName("顶层键序：Object.assign({}, model) 先铺模型自己的键，之后 next.xxx = … 是追加")
    void topLevelKeyOrderFollowsAssignSemantics() {
        List.of("unknownTopLevelKeyKeptAndSchemaAppended", "schemaOverwrittenInPlace",
                "originFalsyFallsBack", "originZeroFallsBack").forEach(this::assertCase);
        // 未知键留在最前，schema 被追加到它们之后（模型原本没有 schema）
        assertThat(keyOrder("unknownTopLevelKeyKeptAndSchemaAppended"))
                .as("unknownTopLevelKeyKeptAndSchemaAppended 的顶层键序")
                .startsWith("warnings", "zz", "schema");
        // 模型原本有 schema / origin 时，它们留在原位（schema 仍是第一个）
        assertThat(keyOrder("schemaOverwrittenInPlace")).startsWith("schema", "origin");
        assertThat(keyOrder("originFalsyFallsBack")).startsWith("origin", "schema");
    }

    @Test
    @DisplayName("sourceFile / columns：默认字面量的键留在原位，源里的新键追加到末尾")
    void nestedAssignKeepsDefaultSlots() {
        List.of("sourceFilePartialKeepsDefaultOrder", "sourceFileExtraKeyAppended",
                "columnsMergedOverDefaults").forEach(this::assertCase);
        assertThat(keyOrderOf("sourceFileExtraKeyAppended", "sourceFile"))
                .as("sourceFile 的键序：name, sheet, importedAt 原位，zz 追加")
                .containsExactly("name", "sheet", "importedAt", "zz");
        assertThat(keyOrderOf("columnsMergedOverDefaults", "columns"))
                .as("columns 的键序：18 个默认键原位，zz 追加在最后")
                .hasSize(19)
                .startsWith("funcId", "parentId", "name")
                .endsWith("confusedNote", "zz");
    }

    @Test
    @DisplayName("显式 importedAt 原值透传（不归一时钟）：证明 Object.assign 的源覆盖了默认时钟")
    void explicitImportedAtPassesThrough() {
        JsonNode actual = SourceModel.normalize(
                SourceBuildGolden.args(SECTION, "sourceFileImportedAtExplicit"));
        assertThat(actual.path("sourceFile").path("importedAt").asText())
                .as("显式 importedAt 应原值留下，不被 Timestamps.now() 覆盖")
                .isEqualTo("2020-01-02T03:04:05.000Z");
        SourceBuildGolden.assertCaseRaw(SECTION, "sourceFileImportedAtExplicit", actual);
    }

    @Test
    @DisplayName("headers 走 .map(text).filter(Boolean)：对象 → [object Object]、数组 → 逗号串，都是真值故留下")
    void headersCoercion() {
        List.of("headersCoercedAndFiltered", "headersNotArrayReset").forEach(this::assertCase);
        assertThat(SourceModel.normalize(SourceBuildGolden.args(SECTION, "headersCoercedAndFiltered"))
                .get("headers"))
                .as("0 是 text() 之后的字符串 '0'（真值），与数字 0（假值）不是一回事")
                .hasSize(6);
    }

    @Test
    @DisplayName("rows：缺 rowNumber 时按 index + 2 重排，raw 原样留档，非数组回落空表")
    void rowsNormalization() {
        List.of("rowsRenumberedWhenRowNumberMissing", "rowsNotArrayReset", "rowsRawAliased")
                .forEach(this::assertCase);
        JsonNode rows = SourceModel.normalize(
                SourceBuildGolden.args(SECTION, "rowsRenumberedWhenRowNumberMissing")).get("rows");
        assertThat(rows.get(0).get("rowNumber").asInt()).isEqualTo(2);
        assertThat(rows.get(1).get("rowNumber").asInt()).isEqualTo(3);
    }

    @Test
    @DisplayName("derived：三个默认键留在原位，源里的 extra 追加到末尾；非对象值就地重置成 {}")
    void derivedAssignKeyOrder() {
        List.of("derivedUnknownKeyAppended", "derivedDefaultsKeepTheirSlots",
                "derivedNonObjectValuesReset").forEach(this::assertCase);
        assertThat(keyOrderOf("derivedUnknownKeyAppended", "derived"))
                .as("extra 必须排在三个默认键之后")
                .containsExactly("sceneType", "relationMeta", "capabilityMeta", "extra");
        assertThat(keyOrderOf("derivedDefaultsKeepTheirSlots", "derived"))
                .as("源里已有的 capabilityMeta / sceneType 留在默认槽位，zz 追加")
                .containsExactly("sceneType", "relationMeta", "capabilityMeta", "zz");
    }

    @Test
    @DisplayName("pending：已存在就原样留着（不补 schema / batchId），只补非数组的 items；数组整体透传")
    void pendingIsNeverPadded() {
        List.of("pendingEmptyObjectGetsItemsOnly", "pendingFalsyFallsBack", "pendingZeroFallsBack",
                "pendingArrayPassthrough", "pendingNonEmptyArrayPassthrough", "pendingItemsNotArrayReset",
                "pendingUnknownKeyKeptItemsAppended", "pendingItemsArrayKeptAsIs").forEach(this::assertCase);
        // ⚠ 台账 #179 的正面断言：空对象只长出 items，不长出 schema / batchId
        assertThat(SourceModel.normalize(
                SourceBuildGolden.args(SECTION, "pendingEmptyObjectGetsItemsOnly")).get("pending"))
                .as("normalize({pending:{}}).pending")
                .isEqualTo(Json.read("{\"items\":[]}"));
        // pendingDigest 跟着 pending 走：{} 与三键回落的摘要必须不同
        assertThat(SourceModel.normalize(SourceBuildGolden.args(SECTION, "pendingEmptyObjectGetsItemsOnly"))
                .get("pendingDigest").asText())
                .as("pendingDigest 对 pending 形状敏感")
                .isNotEqualTo(SourceModel.normalize(Json.obj()).get("pendingDigest").asText());
    }

    @Test
    @DisplayName("幂等：对 fromRows 的产物再 normalize 一次，产物逐字不变（含显式 importedAt 与两个摘要）")
    void normalizeIsIdempotent() {
        JsonNode once = SourceModel.normalize(SourceBuildGolden.args(SECTION, "idempotentOnFullModel"));
        // 逐字比（不归一时钟）：入参里的 importedAt 是钉死的固定时刻，幂等必须原值留下
        assertThat(Json.write(SourceModel.normalize(once)))
                .as("normalize(normalize(model)) 应与 normalize(model) 逐字相同")
                .isEqualTo(Json.write(once));
        SourceBuildGolden.assertCaseRaw(SECTION, "idempotentOnFullModel", once);
    }

    @Test
    @DisplayName("canonicalDigest 不含 sourceFile：改 importedAt 不影响它，改行内容才影响")
    void canonicalDigestScope() {
        ObjectNode left = Json.obj();
        left.set("sourceFile", Json.read("{\"name\":\"a.xlsx\",\"importedAt\":\"2020-01-02T03:04:05.000Z\"}"));
        ObjectNode right = Json.obj();
        right.set("sourceFile", Json.read("{\"name\":\"b.xlsx\",\"importedAt\":\"2021-05-06T07:08:09.000Z\"}"));
        assertThat(SourceModel.normalize(left).get("canonicalDigest").asText())
                .as("canonicalPayload 只取 schema/columns/headers/rows/derived")
                .isEqualTo(SourceModel.normalize(right).get("canonicalDigest").asText());
        assertThat(SourceModel.normalize(left).get("pendingDigest").asText())
                .as("两侧 pending 都是三键回落 ⇒ 摘要相同")
                .isEqualTo(SourceModel.normalize(right).get("pendingDigest").asText());
    }

    private static List<String> keyOrder(String name) {
        return keyOrderOf(name, null);
    }

    private static List<String> keyOrderOf(String name, String field) {
        JsonNode node = SourceModel.normalize(SourceBuildGolden.args(SECTION, name));
        if (field != null) {
            node = node.path(field);
        }
        List<String> keys = new ArrayList<>();
        node.fieldNames().forEachRemaining(keys::add);
        return keys;
    }
}
