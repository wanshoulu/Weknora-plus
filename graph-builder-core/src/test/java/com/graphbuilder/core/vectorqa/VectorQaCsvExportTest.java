package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.vectorqa.VectorQaChecks.Details;
import com.graphbuilder.core.vectorqa.VectorQaCsvExport.Column;
import com.graphbuilder.core.vectorqa.VectorQaPairs.Conflict;
import com.graphbuilder.core.vectorqa.VectorQaPairs.Evidence;
import com.graphbuilder.core.vectorqa.VectorQaPairs.IdAccuracy;
import com.graphbuilder.core.vectorqa.VectorQaPairs.PairRow;
import com.graphbuilder.core.vectorqa.VectorQaPairs.PairSide;
import com.graphbuilder.core.vectorqa.VectorQaRunParams.RunParams;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static com.graphbuilder.core.vectorqa.VectorQaGolden.args;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.assertCase;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * K 段：{@code csvexport} 的 30 例 —— {@code tools/vector-qa/checks.js} 的 <b>CSV 导出面</b>
 * （{@code :975–:1026}，52 行）：{@code pct} / {@code directionText} / {@code conflictText} /
 * {@code evidenceText}（:975–:996，<b>四个都未导出</b>）、{@code BY_ID_COLUMNS} /
 * {@code DETAIL_COLUMNS}（:997–:1021）与 {@code toCsv}（:1022–:1026）。
 * 逐条口径见 {@link VectorQaCsvExport} 的类注释。
 *
 * <p>这一面是「质检报告」页<b>下载 CSV</b> 的全部实现，V7a 的
 * {@code GET /api/vector-qa/tasks/:id/export} 只是把它包一层响应头
 * ⇒ <b>列序与表头文案就是契约</b>，改一个字用户直接看得见。
 *
 * <p><b>七个分组</b>（与生成器的 K1–K7 一一对应）：
 * <ul>
 *   <li>K1 列定义表 5 例：{@code BY_ID_COLUMNS} 的 10 列、{@code DETAIL_COLUMNS} 的
 *       <b>11 张表 / 101 列</b>、101 列的 {@code [key, label, 有无 getter]} 三元组、
 *       {@code looById} 的展开、Node 的导出面；</li>
 *   <li>K2 {@code pct} 1 例：{@code null} 与 {@code undefined} → <b>空串</b>（不是 {@code null}），
 *       非空值原样返回（{@code typeof} 与 {@code String(v)} 一起记）；</li>
 *   <li>K3 {@code directionText} 2 例：「无」支与「顿号连接」支；</li>
 *   <li>K4 {@code conflictText} 2 例：<b>长度 1 的另一条分支</b>与长度 0 / ≥2；</li>
 *   <li>K5 {@code evidenceText} 2 例：{@code identical} 与其余三种 type 的两种格式、A/B 翻面；</li>
 *   <li>K6 {@code toCsv} 3 例：BOM 一次 + 行尾恒 CRLF、{@code get ? get(r) : r[key]}、
 *       {@code csvCell} 的全部输入类型；</li>
 *   <li>K7 十一张表 15 例：语料是 {@code runChecks} 的<b>真实产物</b>（综合语料 C1 十一张表
 *       + 4 条补强），<b>不手拼行对象</b>。</li>
 * </ul>
 *
 * <p><b>入参还原缝</b>（两处，都留在本类本地、不进 {@link VectorQaGolden}）：
 * <ul>
 *   <li><b>值编码是 {@code [类型标签, 字面量]} 二元组</b>（{@link #reviveValue}）：
 *       {@code undefined} / {@code null} / {@code ''} / {@code 0} / {@code '0'} / {@code -0} /
 *       {@code NaN} / {@code ±Infinity} 两两之间都有一种编码撞车，只记 {@code String(v)} 会分不开。
 *       ⚠ Java 只有一个 {@code null}，所以 {@code undefined} 与 {@code null} 折成同一个值——
 *       这在 {@code pct} 与 {@code csvCell} 上<b>恰好同口径</b>（两者都把 nullish 折成空串），
 *       是本批唯一一处「Java 表达不出 JS 的三态但不影响产物」的地方；</li>
 *   <li><b>K7 的三件套现场归一</b>：与 G 段同一条缝（{@link VectorQaGolden#dataset} +
 *       {@link VectorQaConfig#normalize} + {@link VectorQaRunParams#normalizeRunParams}），
 *       golden 记的是<b>原始</b> {@code config} 与 {@code raw}。</li>
 * </ul>
 *
 * <p><b>getter 本体不可序列化</b> ⇒ args 里记的是它的<b>源码文本</b>
 * （{@code "(r) => 'g:' + r.n"}），Java 侧用 {@link #GETTERS} 那张表按文本认领实现。
 * 这与 G 段 {@code MW_DEFAULT_ITEMS} 的镜像手法同源：生成器改了 getter，
 * args 里的文本就对不上 {@link #GETTERS} 的键 ⇒ 直接 {@code NullPointerException} 变红。
 *
 * <p>另含 {@value #JAVA_ONLY} 个 <b>Java-only 断言</b>：两张列定义表不可变、
 * {@code detailColumns} 的未知表名要抛、{@code detailCsv} 与 {@code toCsv} 等价、
 * {@code Column} 的 get/plain <b>互斥</b>、{@code looById} 与 {@code BY_ID_COLUMNS} 的共享是
 * <b>真共享</b>（不是抄的第二份）、{@code jsString(-0)} 与 {@code jsNum(-0)} 相反、
 * {@code toCsv} 的 BOM 只在 index 0、八个名字在 Java 侧都是 {@code public static}
 * （⚠ 自 V4 起 {@code joinTopk} 例外：降为包内可见，见 Java-only 8）。
 */
@DisplayName("vector-qa CSV 导出面 K1–K7：列定义表 / pct / 三个文案函数 / toCsv / 十一张表"
        + "（30 例 + 8 个 Java-only 断言）")
class VectorQaCsvExportTest {

    private static final String SECTION = "csvexport";

    private static final int JAVA_ONLY = 8;

    /** K1 列定义表：5 条。 */
    private static final List<String> SURFACE_CASES = List.of(
            "csvByIdColumnsSurface", "csvDetailColumnsTableOrder", "csvDetailColumnsSurface",
            "csvLooByIdSpreadsById", "csvExportSurface");

    /** K3–K5 三个文案函数：6 条。 */
    private static final List<String> TEXT_CASES = List.of(
            "csvDirectionTextNone", "csvDirectionTextParts",
            "csvConflictTextSingleOmitsCount", "csvConflictTextJoined",
            "csvEvidenceTextIdentical", "csvEvidenceTextScored");

    /** K6 toCsv：3 条。 */
    private static final List<String> TO_CSV_CASES = List.of(
            "csvToCsvHeaderOnly", "csvToCsvGetterOverridesKey", "csvToCsvValueTypes");

    /** K7 十一张表：11 条（综合语料 C1）+ 4 条补强。 */
    private static final List<String> TABLE_CASES = List.of(
            "csvDetailTableNearest", "csvDetailTableDuplicates", "csvDetailTableLoo",
            "csvDetailTableLooById", "csvDetailTablePairs", "csvDetailTableSharedTexts",
            "csvDetailTableOutliers", "csvDetailTableCoverage", "csvDetailTableFieldMissing",
            "csvDetailTableThinTexts", "csvDetailTablePlaceholderTexts",
            "csvDetailTableCoverageBelowMin", "csvDetailTablePairsTwoConflicts",
            "csvDetailTableSharedTextsThreeIds", "csvDetailTablePlaceholderHits");

    /**
     * 生成器 {@code csvExportSurface} 里那两个写死的清单（顺序也照抄，与 F9 的
     * {@code checksExportsSurface} 同法）。⚠ 这四个文案函数在 Node 侧<b>未导出</b>，
     * 生成器靠 {@code __private} 副本才拍到；Java 侧没有模块私有一层 ⇒ 只能 {@code public}。
     */
    private static final List<String> NODE_EXPORTED =
            List.of("BY_ID_COLUMNS", "DETAIL_COLUMNS", "csvCell", "toCsv");
    private static final List<String> NODE_PRIVATE_ONLY =
            List.of("pct", "directionText", "conflictText", "evidenceText");
    private static final int NODE_EXPORT_COUNT = 32;

    /** args 里记的 getter 源码文本 → Java 实现（见类注释的第三条）。 */
    private static final Map<String, Function<Map<String, Object>, Object>> GETTERS = Map.of(
            "(r) => 'g:' + r.n", row -> "g:" + VectorQaCsvExport.jsString(row.get("n")));

    @AfterAll
    static void guard() {
        VectorQaGolden.assertSectionSize(SECTION);
        VectorQaGolden.assertSectionCovered(SECTION);
        assertThat(SURFACE_CASES).hasSize(5);
        assertThat(TEXT_CASES).hasSize(6);
        assertThat(TO_CSV_CASES).hasSize(3);
        assertThat(TABLE_CASES).hasSize(15);
        assertThat(SURFACE_CASES.size() + TEXT_CASES.size() + TO_CSV_CASES.size()
                + TABLE_CASES.size() + 1).isEqualTo(VectorQaGolden.CASE_COUNTS.get(SECTION));
    }

    // ── K1 列定义表 ──

    @Test
    @DisplayName("K1 BY_ID_COLUMNS：10 列、只有 accuracy 一列带 getter（pct），meanMargin 是裸键")
    void byIdColumnsSurfaceMatchesGolden() {
        ObjectNode out = Json.obj();
        out.put("count", VectorQaCsvExport.BY_ID_COLUMNS.size());
        out.set("columns", columnSurface(VectorQaCsvExport.BY_ID_COLUMNS));
        ArrayNode getterKeys = out.putArray("getterKeys");
        VectorQaCsvExport.BY_ID_COLUMNS.stream().filter(Column::hasGetter)
                .forEach(column -> getterKeys.add(column.key()));
        assertCase(SECTION, "csvByIdColumnsSurface", out);
    }

    @Test
    @DisplayName("K1 DETAIL_COLUMNS：11 张表 / 101 列，键序 = 前端导出下拉序")
    void detailColumnsTableOrderMatchesGolden() {
        ObjectNode out = Json.obj();
        out.put("tableCount", VectorQaCsvExport.DETAIL_COLUMNS.size());
        ArrayNode tables = out.putArray("tables");
        VectorQaCsvExport.DETAIL_COLUMNS.keySet().forEach(tables::add);
        out.put("totalColumns", VectorQaCsvExport.DETAIL_COLUMNS.values().stream()
                .mapToInt(List::size).sum());
        ObjectNode perTable = out.putObject("perTable");
        VectorQaCsvExport.DETAIL_COLUMNS.forEach((table, columns) -> perTable.put(table, columns.size()));
        ObjectNode getterPerTable = out.putObject("getterPerTable");
        VectorQaCsvExport.DETAIL_COLUMNS.forEach((table, columns) -> getterPerTable.put(table,
                (int) columns.stream().filter(Column::hasGetter).count()));
        assertCase(SECTION, "csvDetailColumnsTableOrder", out);
    }

    @Test
    @DisplayName("K1 101 列的 [key, label, 有无 getter] 三元组逐列相同（label 是用户看得见的中文表头）")
    void detailColumnsSurfaceMatchesGolden() {
        ObjectNode out = Json.obj();
        VectorQaCsvExport.DETAIL_COLUMNS
                .forEach((table, columns) -> out.set(table, columnSurface(columns)));
        assertCase(SECTION, "csvDetailColumnsSurface", out);
    }

    @Test
    @DisplayName("K1 looById 的 13 列 = column + 展开的 BY_ID_COLUMNS 10 列 + tierLabel + confusedWith")
    void looByIdSpreadsByIdMatchesGolden() {
        List<String> looById = keysOf(VectorQaCsvExport.LOO_BY_ID_COLUMNS);
        List<String> byId = keysOf(VectorQaCsvExport.BY_ID_COLUMNS);
        ObjectNode out = Json.obj();
        out.set("looById", strings(looById));
        out.set("byId", strings(byId));
        out.put("head", looById.get(0));
        List<String> spread = looById.subList(1, 1 + byId.size());
        out.set("spread", strings(spread));
        out.set("tail", strings(looById.subList(1 + byId.size(), looById.size())));
        out.put("spreadEqualsById", spread.equals(byId));
        out.put("spreadLabelsEqual", labelsOf(VectorQaCsvExport.LOO_BY_ID_COLUMNS
                .subList(1, 1 + byId.size())).equals(labelsOf(VectorQaCsvExport.BY_ID_COLUMNS)));
        assertCase(SECTION, "csvLooByIdSpreadsById", out);
    }

    @Test
    @DisplayName("K1 Node 的导出面：两个列定义表与 toCsv/csvCell 公开，四个文案函数模块私有")
    void exportSurfaceMatchesGolden() {
        ObjectNode out = Json.obj();
        ArrayNode exported = out.putArray("exported");
        NODE_EXPORTED.forEach(exported::add);
        ArrayNode privateOnly = out.putArray("privateOnly");
        NODE_PRIVATE_ONLY.forEach(privateOnly::add);
        out.put("exportCount", NODE_EXPORT_COUNT);
        assertCase(SECTION, "csvExportSurface", out);
        // Java 侧的对应量：八个名字都必须是 public static（Java 没有模块私有一层）
        List<String> names = new ArrayList<>(NODE_EXPORTED);
        names.addAll(NODE_PRIVATE_ONLY);
        for (String name : names) {
            assertThat(declaredPublicStatic(name)).as("%s 在 Java 侧应是 public static", name).isTrue();
        }
    }

    // ── K2 pct ──

    @Test
    @DisplayName("K2 pct：null 与 undefined 一律折成空串（不是 null），非空值原样返回（数字仍是数字）")
    void pctNullishMatchesGolden() {
        ObjectNode out = Json.obj();
        ArrayNode types = out.putArray("types");
        ArrayNode outs = out.putArray("outs");
        for (JsonNode spec : args(SECTION, "csvPctNullishBecomesEmptyString").get("inputs")) {
            Object value = VectorQaCsvExport.pct(reviveValue(spec));
            types.add(typeOf(value));
            outs.add(valueSpec(value));
        }
        assertCase(SECTION, "csvPctNullishBecomesEmptyString", out);
    }

    // ── K3–K5 三个文案函数 ──

    @Test
    @DisplayName("K3 directionText：三个计数全 0 走「无」支（分母照样输出），否则按固定顺序顿号连接")
    void directionTextMatchesGolden() {
        for (String name : List.of("csvDirectionTextNone", "csvDirectionTextParts")) {
            ObjectNode out = Json.obj();
            ArrayNode outs = out.putArray("outs");
            for (JsonNode one : args(SECTION, name).get("cases")) {
                outs.add(VectorQaCsvExport.directionText(new PairSide(
                        one.get("evaluated").asInt(), one.get("wrong").asInt(),
                        one.get("indistinguishable").asInt(), one.get("lowMargin").asInt())));
            }
            assertCase(SECTION, name, out);
        }
    }

    @Test
    @DisplayName("K4 conflictText：长度 1 不带「（N 组）」，长度 0 是空串，长度 ≥2 用中文分号连接")
    void conflictTextMatchesGolden() {
        ObjectNode single = Json.obj();
        JsonNode singleArgs = args(SECTION, "csvConflictTextSingleOmitsCount");
        single.put("out", VectorQaCsvExport.conflictText(conflicts(singleArgs.get("conflict"))));
        assertCase(SECTION, "csvConflictTextSingleOmitsCount", single);

        JsonNode joinedArgs = args(SECTION, "csvConflictTextJoined");
        List<Conflict> all = conflicts(joinedArgs.get("conflicts"));
        ObjectNode joined = Json.obj();
        ArrayNode outs = joined.putArray("outs");
        for (JsonNode length : joinedArgs.get("lengths")) {
            outs.add(VectorQaCsvExport.conflictText(all.subList(0, length.asInt())));
        }
        assertCase(SECTION, "csvConflictTextJoined", joined);
    }

    @Test
    @DisplayName("K5 evidenceText：identical 与其余两种格式、from === 'A' 决定 own/other 翻面、"
            + "column 是真值判断、两个得分走模板插值（null 写成字面量 null）")
    void evidenceTextMatchesGolden() {
        for (String name : List.of("csvEvidenceTextIdentical", "csvEvidenceTextScored")) {
            JsonNode caseArgs = args(SECTION, name);
            PairRow pair = pair(caseArgs.get("pair"));
            ObjectNode out = Json.obj();
            ArrayNode outs = out.putArray("outs");
            for (JsonNode one : caseArgs.get("evidences")) {
                outs.add(VectorQaCsvExport.evidenceText(evidence(one), pair));
            }
            assertCase(SECTION, name, out);
        }
    }

    // ── K6 toCsv ──

    @Test
    @DisplayName("K6 toCsv 零行：BOM 只在开头一次、表头取 label（照样过 csvCell）、最后一行也有 CRLF")
    void toCsvHeaderOnlyMatchesGolden() {
        String name = "csvToCsvHeaderOnly";
        String csv = VectorQaCsvExport.toCsv(List.of(),
                mapColumns(args(SECTION, name).get("columns")));
        ObjectNode out = Json.obj();
        out.put("csv", csv);
        out.put("length", csv.length());
        out.put("bomCount", countOf(csv, VectorQaCsvExport.BOM));
        out.put("crlfCount", countOf(csv, VectorQaCsvExport.EOL));
        out.put("lines", countOf(csv, VectorQaCsvExport.EOL) + 1);
        assertCase(SECTION, name, out);
    }

    @Test
    @DisplayName("K6 toCsv 的 get ? get(r) : r[key]：getter 让行里的同名字段整个失效、"
            + "缺席键兜成空串、重复 key 不去重")
    void toCsvGetterOverridesKeyMatchesGolden() {
        String name = "csvToCsvGetterOverridesKey";
        JsonNode caseArgs = args(SECTION, name);
        ObjectNode out = Json.obj();
        out.put("csv", VectorQaCsvExport.toCsv(rows(caseArgs.get("rows")),
                mapColumns(caseArgs.get("columns"))));
        assertCase(SECTION, name, out);
    }

    @Test
    @DisplayName("K6 toCsv 的全部输入类型：null/undefined → 空串、数字走 String(v)（-0 → 0、"
            + "1e21 → 1e+21、超 2^53 折成偶数）、布尔、只有命中 [\",\\n\\r] 才加引号")
    void toCsvValueTypesMatchesGolden() {
        String name = "csvToCsvValueTypes";
        JsonNode caseArgs = args(SECTION, name);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (JsonNode spec : caseArgs.get("valueSpecs")) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("v", reviveValue(spec));
            rows.add(row);
        }
        ObjectNode out = Json.obj();
        out.put("csv", VectorQaCsvExport.toCsv(rows, mapColumns(caseArgs.get("columns"))));
        assertCase(SECTION, name, out);
    }

    // ── K7 十一张表：语料是 runChecks 的真实产物 ──

    @Test
    @DisplayName("K7 十一张明细表的 CSV：语料一律喂 runChecks 的真实产物（details.*），"
            + "覆盖 conflictText 的两支、pct 的 null 支、looWrong 的三态、覆盖四分类、"
            + "topk 与 confusedWith 的中文分号拼接、evidence 的 slice(0,3) 截断")
    void detailTablesMatchGolden() {
        for (String name : TABLE_CASES) {
            String table = args(SECTION, name).get("table").asText();
            List<?> rows = rowsOf(details(name), table);
            String csv = VectorQaCsvExport.detailCsv(table, rows);
            ObjectNode out = Json.obj();
            out.put("table", table);
            out.put("columns", VectorQaCsvExport.detailColumns(table).size());
            out.put("rowCount", rows.size());
            out.put("csv", csv);
            out.put("length", csv.length());
            out.put("bomCount", countOf(csv, VectorQaCsvExport.BOM));
            out.put("crlfCount", countOf(csv, VectorQaCsvExport.EOL));
            out.put("header", csv.substring(0, csv.indexOf(VectorQaCsvExport.EOL)));
            assertCase(SECTION, name, out);
        }
    }

    // ── Java-only ──

    @Test
    @DisplayName("Java-only 1：两张列定义表不可变，且 11 张表的键序与逐表列数写死")
    void columnTablesAreImmutableAndOrdered() {
        assertThat(VectorQaCsvExport.DETAIL_COLUMNS.keySet()).containsExactly(
                "nearest", "duplicates", "loo", "looById", "pairs", "sharedTexts", "outliers",
                "coverage", "fieldMissing", "thinTexts", "placeholderTexts");
        assertThat(VectorQaCsvExport.DETAIL_COLUMNS.values().stream().mapToInt(List::size))
                .containsExactly(13, 5, 16, 13, 15, 5, 13, 8, 4, 5, 4);
        assertThat(VectorQaCsvExport.DETAIL_COLUMNS.values().stream().mapToInt(List::size).sum())
                .isEqualTo(101);
        assertThat(VectorQaCsvExport.BY_ID_COLUMNS).hasSize(10);
        assertThatThrownBy(() -> VectorQaCsvExport.DETAIL_COLUMNS.remove("nearest"))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> VectorQaCsvExport.NEAREST_COLUMNS.remove(0))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> VectorQaCsvExport.BY_ID_COLUMNS.remove(0))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> VectorQaCsvExport.LOO_BY_ID_COLUMNS.remove(0))
                .isInstanceOf(UnsupportedOperationException.class);
        // widen() 抬进 DETAIL_COLUMNS 的那 11 份副本同样必须不可变：
        // 「源表不可变」不等于「表里那份副本不可变」（Node 侧是同一份数组、两侧都冻结）
        VectorQaCsvExport.DETAIL_COLUMNS.forEach((table, columns) -> {
            assertThatThrownBy(() -> columns.remove(0))
                    .isInstanceOf(UnsupportedOperationException.class);
            assertThatThrownBy(() -> columns.set(0, columns.get(0)))
                    .isInstanceOf(UnsupportedOperationException.class);
        });
        // COVERAGE_CATEGORY_LABELS 的键序 = CoverageRow 的四个 CATEGORY_* 常量
        assertThat(VectorQaCsvExport.COVERAGE_CATEGORY_LABELS.keySet()).containsExactly(
                VectorQaChecks.CoverageRow.CATEGORY_NO_QUERY,
                VectorQaChecks.CoverageRow.CATEGORY_SINGLE_QUERY,
                VectorQaChecks.CoverageRow.CATEGORY_BELOW_MIN,
                VectorQaChecks.CoverageRow.CATEGORY_OK);
        assertThat(VectorQaCsvExport.COVERAGE_CATEGORY_LABELS
                .get(VectorQaChecks.CoverageRow.CATEGORY_OK)).isEmpty();
    }

    @Test
    @DisplayName("Java-only 2：detailColumns 的未知表名要抛（Node 侧是 toCsv(rows, undefined) 的 TypeError），"
            + "detailCsv 与 toCsv(rows, detailColumns(t)) 逐字等价")
    void detailLookupRejectsUnknownTable() {
        assertThatThrownBy(() -> VectorQaCsvExport.detailColumns("nope"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("未知的明细表：nope");
        assertThatThrownBy(() -> VectorQaCsvExport.detailCsv("nope", List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        Details details = details("csvDetailTableNearest");
        assertThat(VectorQaCsvExport.detailCsv("nearest", details.nearest()))
                .isEqualTo(VectorQaCsvExport.toCsv(details.nearest(), VectorQaCsvExport.NEAREST_COLUMNS));
        assertThat(VectorQaCsvExport.detailCsv("pairs", details("csvDetailTablePairs").pairs()))
                .isEqualTo(VectorQaCsvExport.toCsv(details("csvDetailTablePairs").pairs(),
                        VectorQaCsvExport.PAIRS_COLUMNS));
    }

    @Test
    @DisplayName("Java-only 3：Column 的 get 与 plain 恰有一个非空（对应 Node 的 c.length > 2），"
            + "hasGetter 就是那个布尔，value 走的是非空的那一个")
    void columnGetAndPlainAreExclusive() {
        int getters = 0;
        int plains = 0;
        for (List<Column<?>> columns : VectorQaCsvExport.DETAIL_COLUMNS.values()) {
            for (Column<?> column : columns) {
                assertThat(column.get() == null ^ column.plain() == null)
                        .as("%s 的 get/plain 应恰有一个非空", column.key()).isTrue();
                assertThat(column.hasGetter()).isEqualTo(column.get() != null);
                if (column.hasGetter()) {
                    getters += 1;
                } else {
                    plains += 1;
                }
            }
        }
        for (Column<IdAccuracy> column : VectorQaCsvExport.BY_ID_COLUMNS) {
            assertThat(column.get() == null ^ column.plain() == null).isTrue();
        }
        // 101 列里带 getter 的有 17 列（与 golden 的 getterPerTable 之和一致：
        // nearest 1 / duplicates 3 / loo 1 / looById 2 / pairs 5 / sharedTexts 3 /
        // outliers 1 / coverage 1，三张文本表全 0）；BY_ID_COLUMNS 另有一列（accuracy）
        assertThat(getters).isEqualTo(17);
        assertThat(plains).isEqualTo(84);
        assertThat(getters + plains).isEqualTo(101);
    }

    @Test
    @DisplayName("Java-only 4：looById 与 BY_ID_COLUMNS 是**真共享**（lift 抬上来的，不是抄的第二份）"
            + "——逐列同 key、同 label、同 getter 存在性")
    void looByIdReallySharesByIdColumns() {
        List<Column<IdAccuracy>> byId = VectorQaCsvExport.BY_ID_COLUMNS;
        List<Column<VectorQaChecks.LooByIdRow>> spread =
                VectorQaCsvExport.LOO_BY_ID_COLUMNS.subList(1, 1 + byId.size());
        for (int index = 0; index < byId.size(); index += 1) {
            assertThat(spread.get(index).key()).isEqualTo(byId.get(index).key());
            assertThat(spread.get(index).label()).isEqualTo(byId.get(index).label());
            assertThat(spread.get(index).hasGetter()).isEqualTo(byId.get(index).hasGetter());
        }
        assertThat(VectorQaCsvExport.LOO_BY_ID_COLUMNS).hasSize(1 + byId.size() + 2);
        assertThat(VectorQaCsvExport.LOO_BY_ID_COLUMNS.get(0).key()).isEqualTo("column");
        assertThat(VectorQaCsvExport.LOO_BY_ID_COLUMNS.get(1 + byId.size()).key())
                .isEqualTo("tierLabel");
    }

    @Test
    @DisplayName("Java-only 5：jsString(-0) 是 \"0\"（产物口径）而 jsNum(-0) 是 \"-0\"（入参口径），"
            + "两个方向不能混用；csvCell(Object) 与 csvCell(String) 对字符串同口径")
    void jsStringAndCsvCellAgree() {
        assertThat(VectorQaCsvExport.jsString(Double.valueOf(-0.0d))).isEqualTo("0");
        assertThat(VectorQaGolden.jsNum(-0.0d)).isEqualTo("-0");
        assertThat(VectorQaCsvExport.jsString(null)).isEqualTo("null");
        assertThat(VectorQaCsvExport.jsString(Double.NaN)).isEqualTo("NaN");
        assertThat(VectorQaCsvExport.jsString(Double.POSITIVE_INFINITY)).isEqualTo("Infinity");
        assertThat(VectorQaCsvExport.jsString(1e21d)).isEqualTo("1e+21");
        assertThat(VectorQaCsvExport.jsString(Boolean.FALSE)).isEqualTo("false");
        assertThat(VectorQaCsvExport.csvCell((Object) "含,逗号"))
                .isEqualTo(VectorQaCsvExport.csvCell("含,逗号"));
        assertThat(VectorQaCsvExport.csvCell((Object) null)).isEmpty();
        assertThat(VectorQaCsvExport.csvCell((Object) Double.NaN)).isEqualTo("NaN");
        // pct 的返回值是 Object：数字原样透传，不收窄成字符串
        assertThat(VectorQaCsvExport.pct(Double.valueOf(0.5d))).isEqualTo(Double.valueOf(0.5d));
        assertThat(VectorQaCsvExport.pct(null)).isEqualTo("");
        assertThat(VectorQaCsvExport.pct(Boolean.FALSE)).isEqualTo(Boolean.FALSE);
    }

    @Test
    @DisplayName("Java-only 6：toCsv 的 BOM 只在 index 0、CRLF 数恒等于 rows + 1、"
            + "空表也有表头行")
    void toCsvShapeInvariants() {
        for (String name : TABLE_CASES) {
            String table = args(SECTION, name).get("table").asText();
            List<?> rows = rowsOf(details(name), table);
            String csv = VectorQaCsvExport.detailCsv(table, rows);
            assertThat(csv.startsWith(VectorQaCsvExport.BOM)).as("%s 应以 BOM 开头", name).isTrue();
            assertThat(csv.indexOf(VectorQaCsvExport.BOM, 1))
                    .as("%s 的 BOM 只应出现一次", name).isEqualTo(-1);
            assertThat(csv.endsWith(VectorQaCsvExport.EOL)).as("%s 应以 CRLF 结尾", name).isTrue();
            assertThat(countOf(csv, VectorQaCsvExport.EOL)).isEqualTo(rows.size() + 1);
            assertThat(countOf(csv, VectorQaCsvExport.BOM)).isEqualTo(1);
        }
        String empty = VectorQaCsvExport.toCsv(List.<Map<String, Object>>of(),
                mapColumns(args(SECTION, "csvToCsvHeaderOnly").get("columns")));
        assertThat(countOf(empty, VectorQaCsvExport.EOL)).isEqualTo(1);
        assertThat(empty).startsWith(VectorQaCsvExport.BOM);
    }

    @Test
    @DisplayName("Java-only 7：pairs 表的 evidence 列在导出时**再截一次**（slice(0,3)），"
            + "label 里的 3 与 EVIDENCE_EXPORT_LIMIT 同源")
    void evidenceExportLimitIsWiredIntoLabel() {
        assertThat(VectorQaCsvExport.EVIDENCE_EXPORT_LIMIT).isEqualTo(3);
        Column<PairRow> evidence = VectorQaCsvExport.PAIRS_COLUMNS
                .get(VectorQaCsvExport.PAIRS_COLUMNS.size() - 1);
        assertThat(evidence.key()).isEqualTo("evidence");
        assertThat(evidence.label()).isEqualTo("冲突文本（前 3 组）");
        assertThat(evidence.hasGetter()).isTrue();
        // MAX_EVIDENCE 限的是产物里的条数（10），导出限的是 3 ⇒ 两个数不相等才说明截断真的发生了
        assertThat(VectorQaPairs.MAX_EVIDENCE).isGreaterThan(VectorQaCsvExport.EVIDENCE_EXPORT_LIMIT);
        assertThat(keysOf(VectorQaCsvExport.PAIRS_COLUMNS)).hasSize(15);
        assertThat(keysOf(VectorQaCsvExport.LOO_COLUMNS)).hasSize(16);
    }

    @Test
    @DisplayName("Java-only 8：四个文案函数与两张列定义表在 Java 侧都是 public static"
            + "（Node 侧前四个是模块私有，Java 没有这一层）；joinTopk 自 V4 起降为**包内可见**"
            + "（被 VectorQaEvaluate 的 oos 表复用），其余三个拼接辅助仍是私有")
    void textHelpersArePublicStatic() {
        for (String name : NODE_PRIVATE_ONLY) {
            assertThat(declaredPublicStatic(name)).as("%s 应是 public static", name).isTrue();
        }
        assertThat(declaredPublicStatic("jsString")).isTrue();
        assertThat(declaredPublicStatic("detailCsv")).isTrue();
        assertThat(declaredPublicStatic("detailColumns")).isTrue();
        // lift / joinConfused / joinEvidence 是**私有**辅助（Node 侧是内联表达式）
        assertThat(isPrivateStatic("lift")).isTrue();
        assertThat(isPrivateStatic("joinConfused")).isTrue();
        assertThat(isPrivateStatic("joinEvidence")).isTrue();
        // joinTopk 例外：V4 的 VectorQaEvaluate.OOS_COLUMNS 与这里共用同一个拼接实现
        // ⇒ 只能包内可见（Node 侧两处同在一个模块文件里，本来就不用导出）
        assertThat(isPrivateStatic("joinTopk")).isFalse();
        assertThat(declaredPublicStatic("joinTopk")).isFalse();
        assertThat(isPackagePrivateStatic("joinTopk")).isTrue();
    }

    // ── 入参还原 ──

    private static boolean declaredPublicStatic(String name) {
        for (Method method : VectorQaCsvExport.class.getDeclaredMethods()) {
            if (method.getName().equals(name) && Modifier.isPublic(method.getModifiers())
                    && Modifier.isStatic(method.getModifiers())) {
                return true;
            }
        }
        try {
            java.lang.reflect.Field field = VectorQaCsvExport.class.getDeclaredField(name);
            return Modifier.isPublic(field.getModifiers()) && Modifier.isStatic(field.getModifiers());
        } catch (NoSuchFieldException error) {
            return false;
        }
    }

    private static boolean isPrivateStatic(String name) {
        for (Method method : VectorQaCsvExport.class.getDeclaredMethods()) {
            if (method.getName().equals(name)) {
                return Modifier.isPrivate(method.getModifiers())
                        && Modifier.isStatic(method.getModifiers());
            }
        }
        return false;
    }

    /** 包内可见（无 {@code public}/{@code protected}/{@code private}）且是 {@code static}。 */
    private static boolean isPackagePrivateStatic(String name) {
        for (Method method : VectorQaCsvExport.class.getDeclaredMethods()) {
            if (method.getName().equals(name)) {
                int modifiers = method.getModifiers();
                return Modifier.isStatic(modifiers) && !Modifier.isPublic(modifiers)
                        && !Modifier.isProtected(modifiers) && !Modifier.isPrivate(modifiers);
            }
        }
        return false;
    }

    /** {@code [类型标签, 字面量]} ⇒ 真值。⚠ Java 只有一个 {@code null} ⇒ undefined 与 null 同值。 */
    private static Object reviveValue(JsonNode spec) {
        switch (spec.get(0).asText()) {
            case "null":
            case "undefined":
                return null;
            case "number":
                return Double.valueOf(VectorQaGolden.parseJsNum(spec.get(1)));
            case "boolean":
                return Boolean.valueOf(spec.get(1).booleanValue());
            default:
                return spec.get(1).asText();
        }
    }

    /** 真值 ⇒ {@code [类型标签, 字面量]}（生成器 {@code valueSpec} 的镜像）。 */
    private static ArrayNode valueSpec(Object value) {
        ArrayNode out = Json.arr();
        if (value == null) {
            out.add("null");
        } else if (value instanceof String) {
            out.add("string");
            out.add((String) value);
        } else if (value instanceof Boolean) {
            out.add("boolean");
            out.add(((Boolean) value).booleanValue());
        } else if (value instanceof Number) {
            out.add("number");
            out.add(VectorQaGolden.jsNum(((Number) value).doubleValue()));
        } else {
            throw new IllegalArgumentException("编码不了的值类型：" + value.getClass());
        }
        return out;
    }

    /** JS 的 {@code typeof}（⚠ {@code typeof null === 'object'}）。 */
    private static String typeOf(Object value) {
        if (value instanceof String) {
            return "string";
        }
        if (value instanceof Boolean) {
            return "boolean";
        }
        if (value instanceof Number) {
            return "number";
        }
        return "object";
    }

    private static ArrayNode columnSurface(List<? extends Column<?>> columns) {
        ArrayNode out = Json.arr();
        for (Column<?> column : columns) {
            ArrayNode one = out.addArray();
            one.add(column.key());
            one.add(column.label());
            one.add(column.hasGetter());
        }
        return out;
    }

    private static List<String> keysOf(List<? extends Column<?>> columns) {
        List<String> keys = new ArrayList<>(columns.size());
        columns.forEach(column -> keys.add(column.key()));
        return keys;
    }

    private static List<String> labelsOf(List<? extends Column<?>> columns) {
        List<String> labels = new ArrayList<>(columns.size());
        columns.forEach(column -> labels.add(column.label()));
        return labels;
    }

    private static ArrayNode strings(List<String> values) {
        ArrayNode out = Json.arr();
        values.forEach(out::add);
        return out;
    }

    /** args 里的 {@code [[key, label], …]} / {@code [[key, label, getter 源码], …]} ⇒ 列定义。 */
    private static List<Column<Map<String, Object>>> mapColumns(JsonNode node) {
        List<Column<Map<String, Object>>> columns = new ArrayList<>(node.size());
        for (JsonNode spec : node) {
            String key = spec.get(0).asText();
            String label = spec.get(1).asText();
            columns.add(spec.size() > 2
                    ? Column.getter(key, label, GETTERS.get(spec.get(2).asText()))
                    : Column.plain(key, label, row -> row.get(key)));
        }
        return columns;
    }

    /** args 里的行对象（每个字段都是 {@code [类型标签, 字面量]}）⇒ {@code Map}。 */
    private static List<Map<String, Object>> rows(JsonNode node) {
        List<Map<String, Object>> rows = new ArrayList<>(node.size());
        for (JsonNode one : node) {
            Map<String, Object> row = new LinkedHashMap<>();
            one.fields().forEachRemaining(entry -> row.put(entry.getKey(), reviveValue(entry.getValue())));
            rows.add(row);
        }
        return rows;
    }

    private static List<Conflict> conflicts(JsonNode node) {
        List<Conflict> out = new ArrayList<>(node.size());
        for (JsonNode one : node) {
            out.add(new Conflict(one.get("a").asText(), one.get("b").asText(), one.get("count").asInt()));
        }
        return out;
    }

    private static Evidence evidence(JsonNode node) {
        String type = node.get("type").asText();
        return new Evidence(type, text(node, "column"), node.get("from").asText(),
                node.get("text").asText(), stringList(node.get("kinds")), text(node, "ownText"),
                number(node, "ownScore"), node.get("otherText").asText(),
                stringList(node.get("otherKinds")), number(node, "otherScore"),
                number(node, "margin"), VectorQaPairs.EVIDENCE_LABELS.get(type));
    }

    /** 只有 {@code aId} / {@code bId} 两个键进 {@code evidenceText}，其余组件给空值即可。 */
    private static PairRow pair(JsonNode node) {
        return new PairRow(null, null, null, null, null, node.get("aId").asText(), null, 0,
                node.get("bId").asText(), null, 0, null, null, 0, null, List.of(), 0, List.of());
    }

    private static String text(JsonNode node, String key) {
        return node.hasNonNull(key) ? node.get(key).asText() : null;
    }

    private static Double number(JsonNode node, String key) {
        return node.hasNonNull(key) ? Double.valueOf(node.get(key).doubleValue()) : null;
    }

    private static List<String> stringList(JsonNode node) {
        List<String> out = new ArrayList<>(node.size());
        node.forEach(one -> out.add(one.asText()));
        return out;
    }

    /**
     * JS 的 {@code s.split(sep).length - 1}：从左到右数<b>不重叠</b>出现次数。
     *
     * <p>⚠ 空串必须<b>直接拒绝</b>：{@code indexOf("", from)} 恒等于 {@code from}
     * ⇒ 步长 {@code at + needle.length()} 为 0，循环<b>永不前进</b>（JS 的 {@code split('')}
     * 是另一套语义：按字符切）。这条闸是反向验证 E07（把 {@code BOM} 改成空串）逼出来的：
     * 没有它，那条变异体不会变红，而是把测试 JVM <b>挂死</b>。
     */
    private static int countOf(String haystack, String needle) {
        if (needle.isEmpty()) {
            throw new IllegalArgumentException("needle 不能是空串：indexOf 不前进");
        }
        int count = 0;
        for (int at = haystack.indexOf(needle); at >= 0;
                at = haystack.indexOf(needle, at + needle.length())) {
            count += 1;
        }
        return count;
    }

    private static Details details(String name) {
        JsonNode caseArgs = args(SECTION, name);
        VectorQaDataset dataset = VectorQaGolden.dataset(caseArgs);
        VectorQaConfig config = VectorQaGolden.runParamsConfig(caseArgs);
        RunParams params = VectorQaRunParams
                .normalizeRunParams(VectorQaGolden.revivedArg(caseArgs, "raw"), config, "check")
                .params();
        return VectorQaChecks.runChecks(dataset, config, params).details();
    }

    /** {@code details} 的十一张表按名取——与 {@link VectorQaCsvExport#DETAIL_COLUMNS} 的键一一对应。 */
    private static List<?> rowsOf(Details details, String table) {
        switch (table) {
            case "nearest": return details.nearest();
            case "duplicates": return details.duplicates();
            case "loo": return details.loo();
            case "looById": return details.looById();
            case "pairs": return details.pairs();
            case "sharedTexts": return details.sharedTexts();
            case "outliers": return details.outliers();
            case "coverage": return details.coverage();
            case "fieldMissing": return details.fieldMissing();
            case "thinTexts": return details.thinTexts();
            case "placeholderTexts": return details.placeholderTexts();
            default: throw new IllegalArgumentException("未知的明细表：" + table);
        }
    }
}
