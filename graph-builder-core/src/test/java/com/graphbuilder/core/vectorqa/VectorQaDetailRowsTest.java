package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.vectorqa.VectorQaChecks.Details;
import com.graphbuilder.core.vectorqa.VectorQaCsvExport.Column;
import com.graphbuilder.core.vectorqa.VectorQaEvaluate.EvalDetails;
import com.graphbuilder.core.vectorqa.VectorQaEvaluate.Opts;
import com.graphbuilder.core.vectorqa.VectorQaEvaluate.TestRow;
import com.graphbuilder.core.vectorqa.VectorQaPairs.IdHealthRow;
import com.graphbuilder.core.vectorqa.VectorQaRunParams.RunParams;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.graphbuilder.core.vectorqa.VectorQaGolden.args;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link VectorQaDetailRows} 的 <b>Java-only</b> 面：14 张明细表的「JSON 行 → record」还原，
 * 以及还原之后两条产出口径（{@code display} / {@code toCsv}）与<b>既有已对拍的具名 record 路径</b>
 * 逐字相同（批次 V7）。
 *
 * <p>为什么这一段不进 golden：Node 侧没有对位物——{@code detailOf}（{@code routes/vector-qa.js:786}）
 * 的 getter 直接吃「刚从 jsonl 读出来的普通对象」，两种形状在 JS 里是同一个东西；
 * Java 侧的 {@link Column} 是 {@code Column<T>}、{@code T} 是具名 record ⇒ 中间那一次还原
 * 是<b>移植带来的</b>，不是契约。要钉的因此是「还原<b>不改变产物</b>」这条不变量，
 * 而它的 oracle 现成就有：K7（{@code csvexport} 段 15 例）与 J3（{@code evaluate} 段）
 * 已经把「具名 record → CSV」那一半逐字对拍过了，这里只要证明
 * 「record → 落盘 JSON → 还原 → CSV」与它是<b>同一个串</b>。
 *
 * <p><b>语料一律是真实产物</b>（与 K7 同一条纪律，不手拼行对象）：11 张库内表喂
 * {@link VectorQaChecks#runChecks} 的 {@code details.*}，3 张库外表喂
 * {@link VectorQaEvaluate#runEvaluate} 的 {@code result.details()}。手拼的行会让
 * getter 的入参形状与生产路径分叉，round-trip 就成了自证。
 *
 * <p>⚠ 顺带把 {@link VectorQaDetailRows} 类注释里那条取舍钉成用例（{@link #convertNeedsDiskJson}）：
 * {@code Json.convert} <b>吃不下</b> {@code toJson()} 直接产出的节点（里面的 {@code Double}
 * 是 {@code JsNumberNode}，Jackson 判成 {@code VALUE_EMBEDDED_OBJECT}），
 * 但<b>吃得下</b> {@code Json.write → Json.read} 之后的节点。生产路径上导出端点手里
 * 永远只有「从盘上读回来」的行，所以这条限制不影响契约——但它一旦被人「顺手优化」掉
 * （直接拿 {@code toJson()} 的产物去 {@code convert}），就会炸在运行时而不是编译期。
 */
@DisplayName("vector-qa 明细行还原面：14 张表的 JSON ↔ record round-trip（Java-only）")
class VectorQaDetailRowsTest {

    private static final String CSV_SECTION = "csvexport";
    private static final String EVALUATE_SECTION = "evaluate";

    /**
     * 11 张库内质检表 → 喂它的 K7 用例（15 条全用上：4 条补强语料各归各的表，
     * 于是 {@code coverage} / {@code pairs} / {@code sharedTexts} / {@code placeholderTexts}
     * 各拿到两份<b>不同形状</b>的真实产物）。
     */
    private static final Map<String, List<String>> CHECK_CORPUS = corpus();

    /** 3 张库外评测表共用一条 J 段用例（那一条的三份 details 都非空）。 */
    private static final String EVALUATE_CORPUS = "evaluateCsvOos";

    private static Map<String, List<String>> corpus() {
        Map<String, List<String>> cases = new LinkedHashMap<>();
        cases.put("nearest", List.of("csvDetailTableNearest"));
        cases.put("duplicates", List.of("csvDetailTableDuplicates"));
        cases.put("loo", List.of("csvDetailTableLoo"));
        cases.put("looById", List.of("csvDetailTableLooById"));
        cases.put("pairs", List.of("csvDetailTablePairs", "csvDetailTablePairsTwoConflicts"));
        cases.put("sharedTexts",
                List.of("csvDetailTableSharedTexts", "csvDetailTableSharedTextsThreeIds"));
        cases.put("outliers", List.of("csvDetailTableOutliers"));
        cases.put("coverage", List.of("csvDetailTableCoverage", "csvDetailTableCoverageBelowMin"));
        cases.put("fieldMissing", List.of("csvDetailTableFieldMissing"));
        cases.put("thinTexts", List.of("csvDetailTableThinTexts"));
        cases.put("placeholderTexts",
                List.of("csvDetailTablePlaceholderTexts", "csvDetailTablePlaceholderHits"));
        return cases;
    }

    // ── 表的清单与两个入口 ──

    @Test
    @DisplayName("14 张表：库内 11 + 库外 3，两张清单互不相交，本类的语料表恰好覆盖库内那 11 张")
    void fourteenTablesAreNamedAndDisjoint() {
        assertThat(VectorQaDetailRows.CHECK_TABLES).hasSize(11).containsExactly(
                "nearest", "duplicates", "loo", "looById", "pairs", "sharedTexts", "outliers",
                "coverage", "fieldMissing", "thinTexts", "placeholderTexts");
        assertThat(VectorQaDetailRows.EVALUATE_TABLES).hasSize(3).containsExactly(
                VectorQaEvaluate.TABLE_OOS, VectorQaEvaluate.TABLE_OOS_BY_ID,
                VectorQaEvaluate.TABLE_OOS_REJECT);
        assertThat(VectorQaDetailRows.CHECK_TABLES)
                .doesNotContainAnyElementsOf(VectorQaDetailRows.EVALUATE_TABLES);
        assertThat(CHECK_CORPUS.keySet()).containsExactlyInAnyOrderElementsOf(
                VectorQaDetailRows.CHECK_TABLES);
        // 14 张表每一张都能取到列定义，且**就是源表里那批 Column 实例**（不是抄的第二份）
        for (String table : allTables()) {
            List<Column<Object>> columns = VectorQaDetailRows.columns(table);
            List<Column<?>> source = sourceColumns(table);
            assertThat(columns).as("%s 的列数", table).hasSameSizeAs(source);
            for (int index = 0; index < source.size(); index += 1) {
                assertThat(columns.get(index)).as("%s 第 %d 列", table, index)
                        .isSameAs(source.get(index));
            }
        }
    }

    @Test
    @DisplayName("columnsOf(evaluate) 就是在两张 DETAIL_COLUMNS 里二选一（Node 的 all 那一行）")
    void columnsOfPicksBetweenTheTwoTables() {
        assertThat(VectorQaDetailRows.columnsOf(false))
                .isSameAs(VectorQaCsvExport.DETAIL_COLUMNS);
        assertThat(VectorQaDetailRows.columnsOf(true))
                .isSameAs(VectorQaEvaluate.DETAIL_COLUMNS);
    }

    @Test
    @DisplayName("未知表名：row 与 columns 两个入口都抛 IllegalArgumentException，文案带表名")
    void unknownTableThrowsOnBothEntries() {
        assertThatThrownBy(() -> VectorQaDetailRows.row("nope", Json.obj()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("未知的明细表：nope");
        assertThatThrownBy(() -> VectorQaDetailRows.columns("nope"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> VectorQaDetailRows.toCsv("nope", List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> VectorQaDetailRows.display("nope", List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ── round-trip：11 张库内表 ──

    @Test
    @DisplayName("11 张库内表：runChecks 的真实产物落盘再读回来，CSV 与「直接喂 record」逐字相同")
    void checkTablesRoundTripThroughDiskJson() {
        for (Map.Entry<String, List<String>> entry : CHECK_CORPUS.entrySet()) {
            String table = entry.getKey();
            int rows = 0;
            for (String name : entry.getValue()) {
                Details details = checkDetails(name);
                List<?> typed = checkRows(details, table);
                rows += typed.size();
                if (typed.isEmpty()) {
                    // 空表也要过一遍：表头那一行照样得逐字相同（K7 的 csvToCsvHeaderOnly 同一条口径）
                    assertThat(VectorQaDetailRows.toCsv(table, List.of()))
                            .as("%s（语料 %s）空表的 CSV", table, name)
                            .isEqualTo(VectorQaCsvExport.detailCsv(table, typed));
                    continue;
                }
                List<JsonNode> revived = viaDisk(typed);
                assertThat(VectorQaDetailRows.row(table, revived.get(0)))
                        .as("%s 的还原类型", table)
                        .hasSameClassAs(typed.get(0));
                assertThat(VectorQaDetailRows.toCsv(table, revived))
                        .as("%s（语料 %s）的 CSV", table, name)
                        .isEqualTo(VectorQaCsvExport.detailCsv(table, typed));
            }
            // 每张表**至少**要有一份非空语料，否则 round-trip 成了自证
            assertThat(rows).as("%s 的语料总行数", table).isPositive();
        }
    }

    // ── round-trip：3 张库外表 ──

    @Test
    @DisplayName("3 张库外表：runEvaluate 的真实产物落盘再读回来，CSV 与「直接喂 record」逐字相同")
    void evaluateTablesRoundTripThroughDiskJson() {
        EvalDetails details = evaluateDetails(EVALUATE_CORPUS);
        for (String table : VectorQaDetailRows.EVALUATE_TABLES) {
            List<?> typed = evaluateRows(details, table);
            assertThat(typed).as("%s 不该是空表", table).isNotEmpty();
            List<JsonNode> revived = viaDisk(typed);
            assertThat(VectorQaDetailRows.row(table, revived.get(0)))
                    .as("%s 的还原类型", table)
                    .hasSameClassAs(typed.get(0));
            assertThat(VectorQaDetailRows.toCsv(table, revived))
                    .as("%s 的 CSV", table)
                    .isEqualTo(VectorQaEvaluate.detailCsv(table, typed));
        }
    }

    // ── display 面 ──

    @Test
    @DisplayName("display：每行的键恒等于该表的列序（undefined 折成 null 但键不消失），14 张表全覆盖")
    void displayKeepsEveryColumnKeyInOrder() {
        for (Map.Entry<String, List<String>> entry : CHECK_CORPUS.entrySet()) {
            String table = entry.getKey();
            Details details = checkDetails(entry.getValue().get(0));
            assertDisplay(table, viaDisk(checkRows(details, table)));
        }
        EvalDetails details = evaluateDetails(EVALUATE_CORPUS);
        for (String table : VectorQaDetailRows.EVALUATE_TABLES) {
            assertDisplay(table, viaDisk(evaluateRows(details, table)));
        }
    }

    private static void assertDisplay(String table, List<JsonNode> revived) {
        List<String> keys = columnKeys(table);
        List<ObjectNode> shown = VectorQaDetailRows.display(table, revived);
        assertThat(shown).as("%s 的展示行数", table).hasSize(revived.size());
        for (ObjectNode row : shown) {
            assertThat(keyListOf(row)).as("%s 的展示键序", table).containsExactlyElementsOf(keys);
            // 值可以是 null（NullNode），但不能是「键缺席」那种 MissingNode
            assertThat(row.get(keys.get(0))).isNotNull();
        }
    }

    /**
     * {@code V8-D09} / {@code V8-D10} / {@code V8-D11}：{@code jsonValue} 四个支<b>各自</b>的产物形状。
     *
     * <p>为什么不走 {@code display}：14 张表的列定义里<b>没有一个 getter 交出裸 {@code Boolean}</b>
     * （{@code outliers.looWrong} 已在列的 getter 里翻成「是 / 否」文案），数字那一支虽然走得到、
     * 但「整值 vs 带小数」的差别要凑巧语料里有整值才照得见 ⇒ 三支都<b>够不着或照不全</b>。
     * 按 V6 立的纪律抽了包内 seam 直接钉（而不是放宽到 {@code public}）。
     *
     * <p>⚠ 期望值按 V6 的<b>字面量纪律</b>写死字面量，不引被测常量。
     */
    @Test
    @DisplayName("Java-only：jsonValue 的四个支 ⇒ null 是 NullNode、布尔是真布尔、数字走 jsNumber 的 JS 字面量口径")
    void jsonValueCoversAllFourBranches() {
        // V8-D10：null 支必须写 NullNode。写成 MissingNode 的话键会整个消失，
        // 而 Node 侧 detailOf 的 `v === undefined ? null : v` 是「键恒在、值是 null」。
        assertThat(VectorQaDetailRows.jsonValue(null))
                .as("null 支 ⇒ NullNode（键仍在）").isInstanceOf(NullNode.class);
        assertThat(keyListOf(Json.obj().set("k", VectorQaDetailRows.jsonValue(null))))
                .as("NullNode 不会让键消失").containsExactly("k");

        assertThat(VectorQaDetailRows.jsonValue("文案"))
                .as("文本支 ⇒ TextNode 原样").isInstanceOf(TextNode.class);
        assertThat(VectorQaDetailRows.jsonValue("文案").asText()).isEqualTo("文案");

        // V8-D11：布尔支必须是真布尔。写成 TextNode 的话响应体里会出现 "true" 两个引号，
        // 与 Node 的 JSON.stringify(true) === "true" 分叉（前端 `if (v)` 的语义也跟着变）。
        assertThat(VectorQaDetailRows.jsonValue(Boolean.TRUE))
                .as("布尔支 ⇒ BooleanNode，不是字符串化的 \"true\"").isInstanceOf(BooleanNode.class);
        assertThat(Json.write(VectorQaDetailRows.jsonValue(Boolean.FALSE))).isEqualTo("false");

        // V8-D09：数字支必须过 Json.jsNumber。裸 DoubleNode 会把整值写成 3.0，
        // 而 JS 的 String(3.0) === "3" ⇒ 逐字节比对会红（红线 #1）。
        assertThat(Json.write(VectorQaDetailRows.jsonValue(3.0d))).as("整值的 Double ⇒ 3 而不是 3.0")
                .isEqualTo("3");
        assertThat(Json.write(VectorQaDetailRows.jsonValue(Integer.valueOf(3)))).as("Integer 也走同一支")
                .isEqualTo("3");
        assertThat(Json.write(VectorQaDetailRows.jsonValue(0.5d))).as("小数原样").isEqualTo("0.5");
        assertThat(Json.write(VectorQaDetailRows.jsonValue(1e21))).as("大数走 JS 的指数写法")
                .isEqualTo("1e+21");
        // 兜底支：既不是 null / String / Boolean / Number 的对象 ⇒ String.valueOf
        assertThat(VectorQaDetailRows.jsonValue(List.of("a")).asText()).isEqualTo("[a]");
    }

    // ── looById 的三层摊平 ──

    @Test
    @DisplayName("looById：JSON 是三层摊平的，手工还原要把 column / tier / tierLabel / confusedWith "
            + "与 IdAccuracy 的十一键一起拼回去")
    void looByIdRevivesAllThreeFlattenedLayers() {
        Details details = checkDetails("csvDetailTableLooById");
        List<?> typed = checkRows(details, "looById");
        assertThat(typed).isNotEmpty();
        JsonNode revived = viaDisk(typed).get(0);
        VectorQaChecks.LooByIdRow row =
                (VectorQaChecks.LooByIdRow) VectorQaDetailRows.row("looById", revived);
        VectorQaChecks.LooByIdRow source = (VectorQaChecks.LooByIdRow) typed.get(0);
        assertThat(row.column()).isEqualTo(source.column());
        IdHealthRow health = row.row();
        assertThat(health).isNotNull();
        assertThat(health.tier()).isEqualTo(source.row().tier());
        assertThat(health.tierLabel()).isEqualTo(source.row().tierLabel());
        assertThat(health.confusedWith()).isEqualTo(source.row().confusedWith());
        // 摊平进来的 IdAccuracy 那一层：整个 record 逐字段相等（含 accuracy / meanMargin 的 Double）
        assertThat(health.base()).isEqualTo(source.row().base());
        // 摊平后 JSON 上**没有** base / row 这两个键 ⇒ 还原只能靠手工那一段
        assertThat(revived.has("row")).isFalse();
        assertThat(revived.has("base")).isFalse();
    }

    // ── 那条取舍：Json.convert 只吃「从盘上读回来」的节点 ──

    @Test
    @DisplayName("取舍：Json.convert 吃不下 toJson() 直出的节点（JsNumberNode → VALUE_EMBEDDED_OBJECT），"
            + "吃得下 write → read 之后的节点")
    void convertNeedsDiskJson() {
        Details details = checkDetails("csvDetailTableNearest");
        List<?> typed = checkRows(details, "nearest");
        assertThat(typed).isNotEmpty();
        VectorQaChecks.NearestRow source = (VectorQaChecks.NearestRow) typed.get(0);
        ObjectNode direct = source.toJson();
        // 前提：这一行确实带 Double 字段，否则这条用例钉不到东西
        assertThat(direct.get("gap")).isNotNull();
        assertThatThrownBy(() -> Json.convert(direct, VectorQaChecks.NearestRow.class))
                .as("toJson() 直出的节点里有 JsNumberNode，convertValue 认不出来")
                .isInstanceOf(IllegalArgumentException.class);
        JsonNode fromDisk = Json.read(Json.write(direct));
        assertThat(Json.convert(fromDisk, VectorQaChecks.NearestRow.class)).isEqualTo(source);
    }

    // ── 助手 ──

    private static List<String> allTables() {
        List<String> tables = new ArrayList<>(VectorQaDetailRows.CHECK_TABLES);
        tables.addAll(VectorQaDetailRows.EVALUATE_TABLES);
        return tables;
    }

    /** 该表在**源表**里的列定义（库内走 checks 那张，库外走 evaluate 那张）。 */
    private static List<Column<?>> sourceColumns(String table) {
        return VectorQaDetailRows.EVALUATE_TABLES.contains(table)
                ? VectorQaEvaluate.DETAIL_COLUMNS.get(table)
                : VectorQaCsvExport.DETAIL_COLUMNS.get(table);
    }

    private static List<String> columnKeys(String table) {
        List<String> keys = new ArrayList<>();
        for (Column<Object> column : VectorQaDetailRows.columns(table)) {
            keys.add(column.key());
        }
        return keys;
    }

    /**
     * 「写进 {@code runs/run-<id>/<check>.jsonl} 再读回来」的模拟：
     * {@code toJson() → Json.write → Json.read}（见 {@link #convertNeedsDiskJson}）。
     */
    private static List<JsonNode> viaDisk(List<?> typed) {
        List<JsonNode> out = new ArrayList<>(typed.size());
        for (Object row : typed) {
            out.add(Json.read(Json.write(toJson(row))));
        }
        return out;
    }

    private static ObjectNode toJson(Object row) {
        try {
            Method method = row.getClass().getMethod("toJson");
            return (ObjectNode) method.invoke(row);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException(row.getClass().getName() + " 没有可用的 toJson()", error);
        }
    }

    private static List<String> keyListOf(JsonNode node) {
        List<String> keys = new ArrayList<>();
        node.fieldNames().forEachRemaining(keys::add);
        return keys;
    }

    /** K7 那 15 例的语料现场：与 {@code VectorQaCsvExportTest#details} 同一套三件套归一。 */
    private static Details checkDetails(String name) {
        JsonNode caseArgs = args(CSV_SECTION, name);
        VectorQaConfig config = VectorQaGolden.runParamsConfig(caseArgs);
        RunParams params = VectorQaRunParams
                .normalizeRunParams(VectorQaGolden.revivedArg(caseArgs, "raw"), config, "check")
                .params();
        return VectorQaChecks
                .runChecks(VectorQaGolden.dataset(caseArgs), config, params)
                .details();
    }

    /** J 段的语料现场：与 {@code VectorQaEvaluateTest#run} 同一套还原（groups / excluded 可选）。 */
    private static EvalDetails evaluateDetails(String name) {
        JsonNode caseArgs = args(EVALUATE_SECTION, name);
        RunParams params = VectorQaRunParams
                .normalizeRunParams(VectorQaGolden.revivedArg(caseArgs, "raw"),
                        VectorQaGolden.runParamsConfig(caseArgs), "evaluate")
                .params();
        List<List<String>> groups = caseArgs.has("groups")
                ? VectorQaGolden.equivalenceGroups(caseArgs) : null;
        List<String> excluded = caseArgs.has("excluded") ? strings(caseArgs.get("excluded")) : null;
        List<TestRow> testset = new ArrayList<>();
        caseArgs.path("testset").forEach(row -> testset.add(TestRow.fromJson(row)));
        List<double[]> vectors = new ArrayList<>();
        for (JsonNode row : caseArgs.path("vectors")) {
            if (row.isNull()) {
                vectors.add(null);
                continue;
            }
            double[] vector = new double[row.size()];
            for (int index = 0; index < vector.length; index += 1) {
                vector[index] = VectorQaGolden.parseJsNum(row.get(index));
            }
            vectors.add(vector);
        }
        return VectorQaEvaluate
                .runEvaluate(VectorQaGolden.dataset(caseArgs), params, testset, vectors,
                        new Opts(groups, excluded, null))
                .details();
    }

    private static List<String> strings(JsonNode node) {
        List<String> out = new ArrayList<>(node.size());
        node.forEach(item -> out.add(item.asText()));
        return out;
    }

    private static List<?> checkRows(Details details, String table) {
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

    private static List<?> evaluateRows(EvalDetails details, String table) {
        switch (table) {
            case "oos": return details.oos();
            case "oosById": return details.oosById();
            case "oosReject": return details.oosReject();
            default: throw new IllegalArgumentException("未知的明细表：" + table);
        }
    }
}
