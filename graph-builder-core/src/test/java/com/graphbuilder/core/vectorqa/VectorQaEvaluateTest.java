package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.IntNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.vectorqa.VectorQaChecks.ProgressListener;
import com.graphbuilder.core.vectorqa.VectorQaCsvExport.Column;
import com.graphbuilder.core.vectorqa.VectorQaEvaluate.EvalDetails;
import com.graphbuilder.core.vectorqa.VectorQaEvaluate.EvalResult;
import com.graphbuilder.core.vectorqa.VectorQaEvaluate.EvalRow;
import com.graphbuilder.core.vectorqa.VectorQaEvaluate.Opts;
import com.graphbuilder.core.vectorqa.VectorQaEvaluate.RejectRow;
import com.graphbuilder.core.vectorqa.VectorQaEvaluate.TestRow;
import com.graphbuilder.core.vectorqa.VectorQaEvaluate.Testset;
import com.graphbuilder.core.vectorqa.VectorQaPairs.IdAccuracy;
import com.graphbuilder.core.vectorqa.VectorQaPairs.JudgedSummary;
import com.graphbuilder.core.vectorqa.VectorQaRunParams.RunParams;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.graphbuilder.core.vectorqa.VectorQaGolden.args;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.assertCase;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * J 段：{@code evaluate} 的 53 例 —— {@code tools/vector-qa/evaluate.js} <b>整文件</b>
 * （161 行）：{@code COLS} / {@code ID_SEP}（:13–:14，<b>都未导出</b>）、
 * {@code parseTestset}（:21–:54）、{@code runEvaluate}（:66–:130）、
 * {@code rejectionSweep}（:133–:161）与 {@code DETAIL_COLUMNS}（:163–:172）。
 * 逐条口径见 {@link VectorQaEvaluate} 的类注释。
 *
 * <p>这一面是「库外评测」（out-of-sample evaluation）的全部实现：用户上传一份带
 * {@code query / expected_ids / note} 三列的测试集，逐行算余弦、判对误、按 ID 汇总，
 * 再扫一遍<b>拒识阈值</b>给出 F1 最优档 ⇒ V7a 的
 * {@code POST /api/vector-qa/tasks/:id/runs}（{@code type === 'evaluate'}）与
 * {@code worker.js} 都直接调它，<b>产物键序就是前端契约</b>。
 *
 * <p><b>五个分组</b>（与生成器的 J0–J4 一一对应）：
 * <ul>
 *   <li>J0 常量与导出面 5 例：{@code COLS} 的三个列名 + {@code ID_SEP} 的分隔符字符集
 *       （含 {@code split} 的尾随空串与去重保序）、3 张表 / 35 列的键序与
 *       {@code [key, label, 有无 getter]} 三元组、{@code oosById} 与
 *       {@code checks.BY_ID_COLUMNS} 的<b>元素级共享</b>、Node 的导出面；</li>
 *   <li>J1 {@code parseTestset} 18 例：第一个含 {@code query} 列的表、表头归一、
 *       两个缺列降级支（⚠ 表头是<b>全等</b>匹配，{@code notes} ≠ {@code note}、
 *       {@code expected_ids_v2} ≠ {@code expected_ids}）、空 query 跳过与
 *       「全空<b>串</b>行不计 / 全 {@code undefined} 行要计 / 全 JSON {@code null} 行也要计」的三方分野、
 *       {@code skipped} 判据是 {@code if (skipped)} 的真值（<b>恰好 1 行也报</b>）、
 *       格子的类型转换、期望 ID 去重、未知 ID 告警的拼接与 20 个截断
 *       （<b>恰好 20</b> 不加省略号 / <b>25</b> 加且只列 20，两档分开钉）、
 *       「一个有效 query 都没有」这条<b>正常支</b>的 {@code ok:false}（六键、{@code stats} 照样出）、
 *       {@code stats} 五键；</li>
 *   <li>J2 {@code runEvaluate} 17 例：全量产物 5 例（EV1 综合语料 + 宽库 + 空库 + EV2 小语料
 *       + MF1 多列命中语料）、
 *       定点投影 6 例（两种聚合 / 等价组开关 / {@code excludedExpected} / F1 并列取先）、
 *       八处键序 1 例、进度序列 1 例、维度不一致与向量缺失两条抛错、
 *       <b>自定义投影</b> 2 例（无负样本 ⇒ {@code rejection} / {@code negativeTop1} 双双 {@code null}；
 *       宽库 + {@code vote} ⇒ {@code fields.some} 短路语义的唯一观测点）；</li>
 *   <li>J3 {@code rejectionSweep} 9 例：无得分早退、闭区间端点、负阈值下界、
 *       {@code precision} 的 {@code null} / {@code 0} 两支、{@code null} 得分折 0 参与比较、
 *       无可评测正样本、完整九列表、{@code hi} 的<b>小数上界</b>
 *       （四位小数得分 ⇒ {@code Math.ceil} 的唯一观测点）；</li>
 *   <li>J4 导出面 4 例：三张表各自的 {@code toCsv}，外加 {@code detailOf} 的 <b>display 投影</b>。</li>
 * </ul>
 *
 * <p><b>入参还原缝</b>（三处，都留在本类本地、不进 {@link VectorQaGolden}）：
 * <ul>
 *   <li><b>J2/J4 的三件套现场归一</b>：与 G / K 段同一条缝
 *       （{@link VectorQaGolden#dataset} + {@link VectorQaConfig#normalize} +
 *       {@link VectorQaRunParams#normalizeRunParams}），⚠ {@code type} 必须是
 *       {@code "evaluate"}（那一支<b>不校验查询字段</b>）；golden 记的是<b>原始</b>
 *       {@code config} 与 {@code raw}，另加 {@code testset}（四键行对象）与
 *       {@code vectors}（jsnum 串数组，⚠ 可以<b>比行数短</b>——那正是
 *       {@code runEvaluateMissingVectorThrows} 的语料）；</li>
 *   <li><b>J1 的工作簿深还原</b>：{@code "@undefined"} 哨兵藏在 {@code rows} 的格子里
 *       ⇒ 必须过 {@link VectorQaGolden#revive}（浅还原会让被测代码拿到字面量串）；</li>
 *   <li><b>J3 的值编码是 {@code [类型标签, 字面量]} 二元组</b>（{@link #reviveScore}）：
 *       {@code null} 与 {@code 0} 在 {@code rejectionSweep} 里走<b>两条不同的支</b>
 *       （前者被 {@code scores} 过滤掉、后者参与比较），只记 {@code String(v)} 分不开。
 *       行对象只喂 {@code top1Score} + {@code status} 两个键——被测方法<b>只读这两个</b>。</li>
 * </ul>
 *
 * <p>另含 {@value #JAVA_ONLY} 个 <b>Java-only 断言</b>：三张列定义表<b>逐层</b>不可变
 * （源表 + {@code widen} 抬进 map 的副本）、{@code detailColumns} 的未知表名要抛且文案含三个表名、
 * {@code detailCsv} 与 {@code toCsv} 等价、{@code oosById} 与 {@code BY_ID_COLUMNS} 是<b>真共享</b>
 * （{@code isSameAs} 逐个比引用）、{@code Testset.earlyExit} 的四键与 {@code sheet}/{@code stats}
 * 为 {@code null}、四参重载与 {@code Opts.EMPTY} 逐字等价、负样本行 17 键 / 正样本行 21 键、
 * <b>{@code rejectionSweep} 遇 NaN 得分返回空表</b>（golden 的 JSON 编码造不出 NaN，只能钉这里）、
 * {@code top1Score} 取的是 {@code max} 而不是聚合分、{@code EvalRow} 真满足 {@code Judged}
 * （直接喂 {@code summarizeJudged} / {@code byIdAccuracy} 与 {@code summary} 一致）、
 * {@code TestRow} 的 JSON 往返、{@code ID_SEP.split} 的 {@code -1} 语义。
 */
@DisplayName("vector-qa 库外评测 J0–J4：常量与导出面 / parseTestset / runEvaluate / "
        + "rejectionSweep / CSV 与 display 投影（53 例 + 12 个 Java-only 断言）")
class VectorQaEvaluateTest {

    private static final String SECTION = "evaluate";

    private static final int JAVA_ONLY = 12;

    /** J0 常量与导出面：5 条。 */
    private static final List<String> SURFACE_CASES = List.of(
            "evaluateExportSurface", "evaluateColsAndIdSep", "evaluateDetailColumnsTableOrder",
            "evaluateDetailColumnsSurface", "evaluateOosByIdConcatsById");

    /** J1 parseTestset：18 条（后 5 条是 V4 反向验证补的语料，见台账 #259）。 */
    private static final List<String> TESTSET_CASES = List.of(
            "parseTestsetBasic", "parseTestsetNoQueryColumn", "parseTestsetHeaderNormalized",
            "parseTestsetMissingExpectedColumn", "parseTestsetMissingNoteColumn",
            "parseTestsetFirstMatchingSheetWins", "parseTestsetBlankQuerySkipped",
            "parseTestsetFullyBlankRowNotCounted", "parseTestsetNullishAndTypedCells",
            "parseTestsetDedupesExpectedIds", "parseTestsetUnknownIdsWarning",
            "parseTestsetUnknownIdsTruncatedAt20", "parseTestsetStatsAndDuplicateQueries",
            "parseTestsetNoValidQuery", "parseTestsetSingleSkippedRow",
            "parseTestsetNullCellsCountAsSkipped", "parseTestsetHeaderMatchIsExactNotSubstring",
            "parseTestsetUnknownIdsExactly20");

    /** J2 全量产物：5 条（末一条是 V4 反向验证补的 MF1 多列命中语料，见台账 #259）。 */
    private static final List<String> FULL_CASES = List.of(
            "runEvaluateFull", "runEvaluateWideLibrary", "runEvaluateEmptyLibrary",
            "runEvaluateSmallCorpusFull", "runEvaluateMultiFieldLibraryMean");

    /** J2 定点投影：6 条。 */
    private static final List<String> PICK_CASES = List.of(
            "runEvaluateAggregateTopkMean", "runEvaluateAggregateVote",
            "runEvaluateEquivalenceOn", "runEvaluateEquivalenceOff",
            "runEvaluateExcludedExpected", "runEvaluateRejectionBestTiePicksFirst");

    /** J2 键序：1 条。 */
    private static final List<String> KEYS_CASES = List.of("runEvaluateKeyOrder");

    /** J2 自定义投影（进度序列）：1 条。 */
    private static final List<String> CUSTOM_CASES = List.of("runEvaluateProgressSequence");

    /**
     * J2 自定义投影（产物形状）：2 条。⚠ 这两条<b>不能</b>走 {@code spec.pick} 那条通道——
     * 投影里有拼接串（{@code "<id>:<jsnum(score)>"}）与整份 {@code summary}，
     * 只能在 Java 侧现搭（{@link #projectionOf}）。
     */
    private static final List<String> PROJECTION_CASES = List.of(
            "runEvaluateNoNegatives", "runEvaluateWideLibraryVote");

    /** J2 两条抛错：维度不一致与向量缺失（Node 侧是<b>同一句</b>文案）。 */
    private static final List<String> THROW_CASES = List.of(
            "runEvaluateDimMismatchThrows", "runEvaluateMissingVectorThrows");

    /** J3 rejectionSweep：9 条。 */
    private static final List<String> SWEEP_CASES = List.of(
            "rejectionSweepNoScores", "rejectionSweepSingleScoreBounds",
            "rejectionSweepNegativeScoreBounds", "rejectionSweepPrecisionNullWhenNothingRejected",
            "rejectionSweepPrecisionZeroF1Zero", "rejectionSweepNullScoreComparesAsZero",
            "rejectionSweepNoEvaluablePositives", "rejectionSweepFullTable",
            "rejectionSweepFractionalHiBounds");

    /** J4 三张表的 CSV：3 条。 */
    private static final List<String> EXPORT_CASES = List.of(
            "evaluateCsvOos", "evaluateCsvOosById", "evaluateCsvOosReject");

    /** J4 detailOf 的 display 投影：1 条（⚠ 台账 #256 的 N01 在这里从 ⓒ 转 RED）。 */
    private static final List<String> DISPLAY_CASES = List.of("evaluateDetailDisplayProjection");

    /**
     * 生成器 {@code evaluateExportSurface} 里那两个写死的清单（顺序也照抄，与 F9 / K1 同法）。
     * ⚠ {@code COLS} 与 {@code ID_SEP} 在 Node 侧<b>未导出</b>，生成器靠 {@code __private}
     * 副本才拍到；Java 侧没有模块私有一层 ⇒ 只能 {@code public}。
     */
    private static final List<String> NODE_EXPORTED =
            List.of("parseTestset", "runEvaluate", "rejectionSweep", "DETAIL_COLUMNS");
    private static final List<String> NODE_PRIVATE_ONLY = List.of("COLS", "ID_SEP");
    private static final int NODE_EXPORT_COUNT = 4;

    /** {@code evaluateColsAndIdSep} 的 14 个分隔符输入（与生成器 {@code ID_SEP_INPUTS} 逐字同序）。 */
    private static final List<String> ID_SEP_INPUTS = List.of(
            "A；B", "A;B", "A；；B", "；A", "A；", "A，B", "A,B", "A B", "Ａ；Ｂ",
            "a；b；a", "  A ； B ", "", "；", "A；B；C；D；E");

    /** {@code rejectionSweep} 一档的九键（生成器 {@code SWEEP_KEYS} 的镜像）。 */
    private static final List<String> SWEEP_KEYS = List.of(
            "threshold", "rejected", "negRejected", "posRejected", "rejectRecall",
            "rejectPrecision", "posAcceptedCorrect", "posAccuracy", "f1");

    @AfterAll
    static void guard() {
        VectorQaGolden.assertSectionSize(SECTION);
        VectorQaGolden.assertSectionCovered(SECTION);
        assertThat(SURFACE_CASES).hasSize(5);
        assertThat(TESTSET_CASES).hasSize(18);
        assertThat(FULL_CASES).hasSize(5);
        assertThat(PICK_CASES).hasSize(6);
        assertThat(KEYS_CASES).hasSize(1);
        assertThat(CUSTOM_CASES).hasSize(1);
        assertThat(PROJECTION_CASES).hasSize(2);
        assertThat(THROW_CASES).hasSize(2);
        assertThat(SWEEP_CASES).hasSize(9);
        assertThat(EXPORT_CASES).hasSize(3);
        assertThat(DISPLAY_CASES).hasSize(1);
        assertThat(SURFACE_CASES.size() + TESTSET_CASES.size() + FULL_CASES.size()
                + PICK_CASES.size() + KEYS_CASES.size() + CUSTOM_CASES.size()
                + PROJECTION_CASES.size() + THROW_CASES.size() + SWEEP_CASES.size()
                + EXPORT_CASES.size() + DISPLAY_CASES.size())
                .isEqualTo(VectorQaGolden.CASE_COUNTS.get(SECTION));
    }

    // ── J0 常量与导出面 ──

    @Test
    @DisplayName("J0 Node 的导出面：四个名字全在 module.exports 里，COLS / ID_SEP 模块私有，"
            + "toCsv **不在** evaluate 这边（三张表用的是 checks.js 那一份）")
    void exportSurfaceMatchesGolden() {
        ObjectNode out = Json.obj();
        ArrayNode exported = out.putArray("exported");
        NODE_EXPORTED.forEach(exported::add);
        ArrayNode privateOnly = out.putArray("privateOnly");
        NODE_PRIVATE_ONLY.forEach(privateOnly::add);
        out.put("exportCount", NODE_EXPORT_COUNT);
        ArrayNode tables = out.putArray("detailTableNames");
        VectorQaEvaluate.DETAIL_COLUMNS.keySet().forEach(tables::add);
        out.put("toCsvExported", declaredPublicStatic("toCsv"));
        assertCase(SECTION, "evaluateExportSurface", out);
    }

    @Test
    @DisplayName("J0 COLS 的三个列名（键序 query → expected → note）与 ID_SEP 的分隔符字符集："
            + "只认全角/半角分号，split 保留尾随空串，切完再 trim + 去空 + 去重保序")
    void colsAndIdSepMatchGolden() {
        assertThat(VectorQaEvaluate.ID_SEP.flags())
                .as("ID_SEP 不带任何标志位（golden 的 flags 是空串）").isZero();
        ObjectNode out = Json.obj();
        ArrayNode colsKeys = out.putArray("colsKeys");
        VectorQaEvaluate.COLS.keySet().forEach(colsKeys::add);
        ObjectNode cols = out.putObject("cols");
        VectorQaEvaluate.COLS.forEach(cols::put);
        out.put("pattern", "/" + VectorQaEvaluate.ID_SEP.pattern() + "/");
        out.put("flags", "");
        ArrayNode splits = out.putArray("splits");
        for (String text : ID_SEP_INPUTS) {
            ArrayNode one = splits.addArray();
            for (String piece : VectorQaEvaluate.ID_SEP.split(text, -1)) {
                one.add(piece);
            }
        }
        ArrayNode deduped = out.putArray("deduped");
        for (String text : ID_SEP_INPUTS) {
            ArrayNode one = deduped.addArray();
            Set<String> seen = new LinkedHashSet<>();
            for (String piece : VectorQaEvaluate.ID_SEP.split(text, -1)) {
                String trimmed = JsonValues.jsTrim(piece);
                if (!trimmed.isEmpty()) {
                    seen.add(trimmed);
                }
            }
            seen.forEach(one::add);
        }
        assertCase(SECTION, "evaluateColsAndIdSep", out);
    }

    @Test
    @DisplayName("J0 DETAIL_COLUMNS：3 张表 / 35 列，键序 = 导出下拉序 = 路由那句报错文案的顺序")
    void detailColumnsTableOrderMatchesGolden() {
        ObjectNode out = Json.obj();
        out.put("tableCount", VectorQaEvaluate.DETAIL_COLUMNS.size());
        ArrayNode tables = out.putArray("tables");
        VectorQaEvaluate.DETAIL_COLUMNS.keySet().forEach(tables::add);
        out.put("totalColumns", VectorQaEvaluate.DETAIL_COLUMNS.values().stream()
                .mapToInt(List::size).sum());
        ObjectNode perTable = out.putObject("perTable");
        VectorQaEvaluate.DETAIL_COLUMNS.forEach((table, columns) -> perTable.put(table, columns.size()));
        ObjectNode getterPerTable = out.putObject("getterPerTable");
        VectorQaEvaluate.DETAIL_COLUMNS.forEach((table, columns) -> getterPerTable.put(table,
                (int) columns.stream().filter(Column::hasGetter).count()));
        assertCase(SECTION, "evaluateDetailColumnsTableOrder", out);
    }

    @Test
    @DisplayName("J0 35 列的 [key, label, 有无 getter] 三元组逐列相同（label 是用户看得见的中文表头）")
    void detailColumnsSurfaceMatchesGolden() {
        ObjectNode out = Json.obj();
        VectorQaEvaluate.DETAIL_COLUMNS
                .forEach((table, columns) -> out.set(table, columnSurface(columns)));
        assertCase(SECTION, "evaluateDetailColumnsSurface", out);
    }

    @Test
    @DisplayName("J0 oosById 的 11 列 = BY_ID_COLUMNS 的 10 列 + topkHits，前 10 列**元素级共享**"
            + "（改一列，checks.looById 与 evaluate.oosById 两处一起变）")
    void oosByIdConcatsByIdMatchesGolden() {
        List<Column<IdAccuracy>> byId = VectorQaCsvExport.BY_ID_COLUMNS;
        List<Column<IdAccuracy>> oosById = VectorQaEvaluate.OOS_BY_ID_COLUMNS;
        ObjectNode out = Json.obj();
        out.set("oosById", strings(keysOf(oosById)));
        out.set("byId", strings(keysOf(byId)));
        out.set("head", strings(keysOf(oosById.subList(0, byId.size()))));
        out.set("tail", strings(keysOf(oosById.subList(byId.size(), oosById.size()))));
        out.put("sameKeyLabel", keyLabelPairs(oosById.subList(0, byId.size()))
                .equals(keyLabelPairs(byId)));
        out.put("sameGetterPresence", getterPresence(oosById.subList(0, byId.size()))
                .equals(getterPresence(byId)));
        ArrayNode shared = out.putArray("sharedElements");
        for (int index = 0; index < byId.size(); index += 1) {
            shared.add(oosById.get(index) == byId.get(index));
        }
        assertCase(SECTION, "evaluateOosByIdConcatsById", out);
    }

    // ── J1 parseTestset ──

    @Test
    @DisplayName("J1 parseTestset 18 例：第一个含 query 列的表、表头归一（trim + 小写）"
            + "**全等**匹配（notes ≠ note）、缺 expected_ids 降级为全负样本、缺 note 恒空串、"
            + "早退支只有四键、空 query 跳过（全空串行不计 / 全 undefined 与全 null 行要计）、"
            + "skipped 恰好 1 行也报、一个有效 query 都没有 ⇒ 正常支的 ok:false 且 stats 照样出、"
            + "格子类型转换走 String(v)、期望 ID 去重保序、未知 ID 告警的顿号拼接与 20 个截断"
            + "（恰好 20 不加省略号 / 25 加）、stats 五键")
    void parseTestsetMatchesGolden() {
        for (String name : TESTSET_CASES) {
            assertCase(SECTION, name, parseTestset(name).toJson());
        }
    }

    // ── J2 runEvaluate ──

    @Test
    @DisplayName("J2 全量产物 5 例：summary 十九键 + details 三张表；覆盖宽库、"
            + "空库（top1 三键全 null、negativeTop1 把 null 折成 0、rejection 空表）、"
            + "EV2 小语料（62 档拒识扫描）与 MF1 多列命中语料（一个 item 的 fields 有两列，"
            + "libraryIdx 靠 some 短路只入库一次 ⇒ topkMean 的聚合分 0.8 而不是 1）")
    void runEvaluateFullMatchesGolden() {
        for (String name : FULL_CASES) {
            assertCase(SECTION, name, run(name).result().toJson());
        }
    }

    @Test
    @DisplayName("J2 定点投影 6 例：topkMean / vote 两种聚合、等价组开关的两侧、"
            + "excludedExpected 的两个条件都要、F1 并列时 reduce 的严格大于取先出现")
    void runEvaluatePicksMatchGolden() {
        for (String name : PICK_CASES) {
            JsonNode caseArgs = args(SECTION, name);
            assertCase(SECTION, name,
                    JsonPaths.pick(run(name).result().toJson(), caseArgs.get("pick")));
        }
    }

    @Test
    @DisplayName("J2 八处键序一次钉死：summary 十九键、details 三键、正样本行 21 键、"
            + "负样本行 17 键（少 excludedExpected / correctText / bestOtherName / bestOtherText）、"
            + "oosById 十一键、oosReject 九键、rejection 两键、Stats 八键")
    void runEvaluateKeyOrderMatchesGolden() {
        String name = "runEvaluateKeyOrder";
        JsonNode caseArgs = args(SECTION, name);
        assertCase(SECTION, name,
                JsonPaths.keys(run(name).result().toJson(), caseArgs.get("keys")));
    }

    @Test
    @DisplayName("J2 进度回调：每行一次、在 rows.push **之后**、total 恒等于测试集行数"
            + "⇒ 序列是 [[1,8], …, [8,8]]（与 runChecks 的「每个条目一次」不同）")
    void runEvaluateProgressMatchesGolden() {
        String name = "runEvaluateProgressSequence";
        Run run = run(name);
        ObjectNode out = Json.obj();
        out.set("calls", progressArray(run.progress()));
        out.put("count", run.progress().size());
        out.set("last", pair(run.progress().get(run.progress().size() - 1)));
        out.put("rowsInProduct", run.result().details().oos().size());
        out.set("summaryKeys", VectorQaGolden.keyOrder(run.result().summary().toJson()));
        assertCase(SECTION, name, out);
    }

    @Test
    @DisplayName("J2 自定义投影 2 例：① 一个负样本都没有 ⇒ reject 是空数组、"
            + "summary.rejection 与 summary.negativeTop1 双双 null（守卫是 negatives.length 的真值）；"
            + "② 宽库 + vote 聚合 ⇒ fields.some 的短路语义（「人工客服」同时在 问题/答案 两列，"
            + "多入库一次会让 cands 长一位 ⇒ 后面所有条目的 pos 挪格 ⇒ votes / score / topk 全变）")
    void runEvaluateProjectionsMatchGolden() {
        for (String name : PROJECTION_CASES) {
            assertCase(SECTION, name, projectionOf(name, run(name).result()));
        }
    }

    @Test
    @DisplayName("J2 两条抛错：查询向量维度不符与 queryVectors 比 rows 短，"
            + "Node 侧是**同一句**文案，行号取测试集的 rowNumber（Excel 行号）而不是数组下标")
    void runEvaluateThrowsMatchGolden() {
        for (String name : THROW_CASES) {
            VectorQaGolden.assertThrows(SECTION, name, () -> run(name));
        }
    }

    // ── J3 rejectionSweep ──

    @Test
    @DisplayName("J3 rejectionSweep 9 例：得分全 null 直接返回空表、闭区间 "
            + "[floor(min*100), ceil(max*100)+1]、lo 可为负、hi 的小数上界（ceil 与 floor 只在"
            + "四位小数得分下分得开）、precision 的 null 与 0 两支、"
            + "null 得分折成 0 参与比较（两条方向相反）、无可评测正样本、完整九列表")
    void rejectionSweepMatchesGolden() {
        for (String name : SWEEP_CASES) {
            assertCase(SECTION, name, encodeSweep(name, sweep(name)));
        }
    }

    // ── J4 导出面 ──

    @Test
    @DisplayName("J4 三张表的 CSV：语料一律喂 runEvaluate 的真实产物（details.*），"
            + "覆盖两个 getter（expectedIds / topk 的全角分号拼接）、pct(null) 的空串、"
            + "裸键 null 由 csvCell 兜成空串")
    void evaluateCsvTablesMatchGolden() {
        for (String name : EXPORT_CASES) {
            String table = args(SECTION, name).get("table").asText();
            List<?> rows = rowsOf(run(name).result().details(), table);
            String csv = VectorQaEvaluate.detailCsv(table, rows);
            ObjectNode out = Json.obj();
            out.put("table", table);
            out.put("columns", VectorQaEvaluate.detailColumns(table).size());
            out.put("rowCount", rows.size());
            out.put("csv", csv);
            out.put("length", csv.length());
            out.put("bomCount", countOf(csv, VectorQaCsvExport.BOM));
            out.put("crlfCount", countOf(csv, VectorQaCsvExport.EOL));
            out.put("header", csv.substring(0, csv.indexOf(VectorQaCsvExport.EOL)));
            assertCase(SECTION, name, out);
        }
    }

    @Test
    @DisplayName("J4 detailOf 的 display 投影：逐列取 get ? get(r) : r[key]，undefined 折成 null"
            + " ⇒ 每个 key 都在、值**不过 csvCell**。⚠ 这是 BY_ID_COLUMNS.accuracy 那个 pct getter"
            + " 唯一可观测的地方（pct(null) 是空串、去掉 getter 是 null ⇒ JSON 里不同）")
    void detailDisplayProjectionMatchesGolden() {
        String name = "evaluateDetailDisplayProjection";
        EvalDetails details = run(name).result().details();
        ObjectNode out = Json.obj();
        for (Map.Entry<String, List<Column<?>>> entry : VectorQaEvaluate.DETAIL_COLUMNS.entrySet()) {
            ArrayNode table = out.putArray(entry.getKey());
            for (Object row : rowsOf(details, entry.getKey())) {
                table.add(displayRow(entry.getValue(), row));
            }
        }
        assertCase(SECTION, name, out);
    }

    // ── Java-only ──

    @Test
    @DisplayName("Java-only 1：三张列定义表**逐层**不可变（源表 + widen 抬进 map 的副本），"
            + "COLS 不可变且键序写死，几个常量与文案的取值钉住")
    void columnTablesAreImmutableAndOrdered() {
        assertThat(VectorQaEvaluate.DETAIL_COLUMNS.keySet()).containsExactly(
                VectorQaEvaluate.TABLE_OOS, VectorQaEvaluate.TABLE_OOS_BY_ID,
                VectorQaEvaluate.TABLE_OOS_REJECT);
        assertThat(VectorQaEvaluate.DETAIL_COLUMNS.values().stream().mapToInt(List::size))
                .containsExactly(15, 11, 9);
        assertThatThrownBy(() -> VectorQaEvaluate.DETAIL_COLUMNS.remove(VectorQaEvaluate.TABLE_OOS))
                .isInstanceOf(UnsupportedOperationException.class);
        VectorQaEvaluate.DETAIL_COLUMNS.forEach((table, columns) -> {
            assertThatThrownBy(() -> columns.remove(0))
                    .as("%s 在 map 里那份副本应不可变", table)
                    .isInstanceOf(UnsupportedOperationException.class);
            assertThatThrownBy(() -> columns.set(0, columns.get(0)))
                    .as("%s 在 map 里那份副本应不可写", table)
                    .isInstanceOf(UnsupportedOperationException.class);
        });
        // 「map 里那份不可变」不等于「源表不可变」⇒ 三张源表各自再钉一次（#256 M03 的教训）
        assertThatThrownBy(() -> VectorQaEvaluate.OOS_COLUMNS.remove(0))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> VectorQaEvaluate.OOS_BY_ID_COLUMNS.remove(0))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> VectorQaEvaluate.OOS_REJECT_COLUMNS.remove(0))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> VectorQaEvaluate.COLS.put("extra", "x"))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThat(VectorQaEvaluate.COLS.keySet()).containsExactly("query", "expected", "note");
        assertThat(VectorQaEvaluate.COLS.get("query")).isEqualTo(VectorQaEvaluate.COL_QUERY);
        assertThat(VectorQaEvaluate.COLS.get("expected")).isEqualTo(VectorQaEvaluate.COL_EXPECTED);
        assertThat(VectorQaEvaluate.COLS.get("note")).isEqualTo(VectorQaEvaluate.COL_NOTE);
        assertThat(VectorQaEvaluate.ID_SEP.pattern()).isEqualTo("[；;]");
        assertThat(VectorQaEvaluate.ROW_NUMBER_OFFSET).isEqualTo(VectorQaTexts.ROW_NUMBER_OFFSET);
        assertThat(VectorQaEvaluate.UNKNOWN_WARNING_LIMIT).isEqualTo(20);
        assertThat(VectorQaEvaluate.SWEEP_SCALE).isEqualTo(100);
    }

    @Test
    @DisplayName("Java-only 2：detailColumns 的未知表名要抛且文案列出三个表名"
            + "（Node 侧是 toCsv(rows, undefined) 的 TypeError），detailCsv 与 toCsv 逐字等价")
    void detailLookupRejectsUnknownTable() {
        assertThatThrownBy(() -> VectorQaEvaluate.detailColumns("nope"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("未知的明细表：nope")
                .hasMessageContaining("oos、oosById、oosReject");
        assertThatThrownBy(() -> VectorQaEvaluate.detailCsv("nope", List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        EvalDetails details = run("evaluateCsvOos").result().details();
        assertThat(VectorQaEvaluate.detailCsv(VectorQaEvaluate.TABLE_OOS, details.oos()))
                .isEqualTo(VectorQaCsvExport.toCsv(details.oos(), VectorQaEvaluate.OOS_COLUMNS));
        assertThat(VectorQaEvaluate.detailCsv(VectorQaEvaluate.TABLE_OOS_BY_ID, details.oosById()))
                .isEqualTo(VectorQaCsvExport.toCsv(details.oosById(),
                        VectorQaEvaluate.OOS_BY_ID_COLUMNS));
        assertThat(VectorQaEvaluate.detailCsv(VectorQaEvaluate.TABLE_OOS_REJECT, details.oosReject()))
                .isEqualTo(VectorQaCsvExport.toCsv(details.oosReject(),
                        VectorQaEvaluate.OOS_REJECT_COLUMNS));
    }

    @Test
    @DisplayName("Java-only 3：oosById 的前 10 列与 BY_ID_COLUMNS 是**同一批 Column 实例**"
            + "（isSameAs 逐个比引用，不是抄的第二份），map 里那份副本的元素同样共享")
    void oosByIdReallySharesByIdColumns() {
        List<Column<IdAccuracy>> byId = VectorQaCsvExport.BY_ID_COLUMNS;
        List<Column<IdAccuracy>> oosById = VectorQaEvaluate.OOS_BY_ID_COLUMNS;
        assertThat(oosById).hasSize(byId.size() + 1);
        for (int index = 0; index < byId.size(); index += 1) {
            assertThat(oosById.get(index)).as("第 %d 列应是同一个实例", index).isSameAs(byId.get(index));
        }
        assertThat(oosById.get(byId.size()).key()).isEqualTo("topkHits");
        assertThat(oosById.get(byId.size()).hasGetter()).isFalse();
        List<Column<?>> widened = VectorQaEvaluate.DETAIL_COLUMNS.get(VectorQaEvaluate.TABLE_OOS_BY_ID);
        assertThat(widened).hasSize(byId.size() + 1);
        for (int index = 0; index < byId.size(); index += 1) {
            assertThat(widened.get(index)).as("副本的第 %d 列也应是同一个实例", index)
                    .isSameAs(byId.get(index));
        }
        // 35 列里带 getter 的只有 3 列（oos 的 expectedIds / topk + oosById 继承来的 accuracy）
        int getters = 0;
        int plains = 0;
        for (List<Column<?>> columns : VectorQaEvaluate.DETAIL_COLUMNS.values()) {
            for (Column<?> column : columns) {
                assertThat(column.get() == null ^ column.plain() == null)
                        .as("%s 的 get/plain 应恰有一个非空", column.key()).isTrue();
                if (column.hasGetter()) {
                    getters += 1;
                } else {
                    plains += 1;
                }
            }
        }
        assertThat(getters).isEqualTo(3);
        assertThat(plains).isEqualTo(32);
        assertThat(getters + plains).isEqualTo(35);
    }

    @Test
    @DisplayName("Java-only 4：Testset 的两套键序——早退支四键且 sheet()/stats() 为 null"
            + "（调用方必须先看 ok，否则 Node 侧是 TypeError、Java 侧是 NPE），正常支六键")
    void testsetEarlyExitDropsSheetAndStats() {
        Testset early = Testset.earlyExit(List.of(VectorQaEvaluate.ERROR_NO_QUERY_COLUMN));
        assertThat(early.ok()).isFalse();
        assertThat(early.sheet()).isNull();
        assertThat(early.stats()).isNull();
        assertThat(early.rows()).isEmpty();
        assertThat(early.warnings()).isEmpty();
        assertThat(keyListOf(early.toJson()))
                .containsExactly("ok", "errors", "warnings", "rows");
        Testset normal = parseTestset("parseTestsetBasic");
        assertThat(normal.ok()).isTrue();
        assertThat(normal.sheet()).isNotNull();
        assertThat(normal.stats()).isNotNull();
        assertThat(keyListOf(normal.toJson()))
                .containsExactly("ok", "errors", "warnings", "sheet", "rows", "stats");
        assertThatThrownBy(() -> early.stats().rows()).isInstanceOf(NullPointerException.class);
    }

    @Test
    @DisplayName("Java-only 5：四参重载与 opts = Opts.EMPTY 逐字等价（Node 的 opts = {}），"
            + "Opts.EMPTY 的三个访问器全是 null")
    void fourArgOverloadMatchesEmptyOpts() {
        JsonNode caseArgs = args(SECTION, "runEvaluateFull");
        VectorQaDataset dataset = VectorQaGolden.dataset(caseArgs);
        RunParams params = params(caseArgs);
        List<TestRow> rows = testRows(caseArgs);
        List<double[]> vectors = vectors(caseArgs);
        assertThat(Opts.EMPTY.equivalenceGroups()).isNull();
        assertThat(Opts.EMPTY.excludedIds()).isNull();
        assertThat(Opts.EMPTY.onProgress()).isNull();
        assertThat(Json.write(VectorQaEvaluate.runEvaluate(dataset, params, rows, vectors).toJson()))
                .isEqualTo(Json.write(VectorQaEvaluate
                        .runEvaluate(dataset, params, rows, vectors, Opts.EMPTY).toJson()));
    }

    @Test
    @DisplayName("Java-only 6：负样本行的 excludedExpected() 是 null（= 键缺席，**不是** false）"
            + "且 toJson() 只有 17 键；正样本行 21 键、excludedExpected 紧跟 rank")
    void negativeRowsDropFourKeys() {
        List<EvalRow> rows = run("runEvaluateFull").result().details().oos();
        EvalRow negative = rows.get(2);
        assertThat(negative.negative()).isTrue();
        assertThat(negative.excludedExpected()).isNull();
        assertThat(negative.correctText()).isNull();
        assertThat(negative.bestOtherName()).isNull();
        assertThat(negative.bestOtherText()).isNull();
        assertThat(VectorQaGolden.keyOrder(negative.toJson())).hasSize(17);
        assertThat(VectorQaGolden.keyOrder(negative.toJson()).toString())
                .doesNotContain("excludedExpected");
        EvalRow positive = rows.get(0);
        assertThat(positive.negative()).isFalse();
        assertThat(positive.excludedExpected()).isNotNull();
        ArrayNode keys = VectorQaGolden.keyOrder(positive.toJson());
        assertThat(keys).hasSize(21);
        int rank = indexOf(keys, "rank");
        assertThat(rank).isPositive();
        assertThat(keys.get(rank + 1).asText()).isEqualTo("excludedExpected");
        // 两套键序的差集恰好是那四个
        List<String> missing = new ArrayList<>(keyListOf(positive.toJson()));
        keyListOf(negative.toJson()).forEach(missing::remove);
        assertThat(missing).containsExactly(
                "excludedExpected", "correctText", "bestOtherName", "bestOtherText");
    }

    @Test
    @DisplayName("Java-only 7：任一得分是 NaN ⇒ rejectionSweep 返回**空表**（golden 的 JSON"
            + "编码造不出 NaN，只能钉这里；Node 侧 lo/hi 都是 NaN ⇒ for 循环一次都不进，"
            + "而 Java 的 (int) NaN 是 0 ⇒ 不显式判就会凭空多两档）；返回值不可变")
    void rejectionSweepEmptyOnNaNAndImmutable() {
        List<SweepRow> positives = List.of(new SweepRow(Double.valueOf(Double.NaN), "correct"),
                new SweepRow(Double.valueOf(0.5d), "wrong"));
        List<SweepRow> negatives = List.of(new SweepRow(Double.valueOf(0.25d),
                VectorQaEvaluate.STATUS_NEGATIVE));
        assertThat(VectorQaEvaluate.rejectionSweep(positives, negatives)).isEmpty();
        List<SweepRow> onlyNaN = List.of(new SweepRow(Double.valueOf(Double.NaN), "correct"));
        assertThat(VectorQaEvaluate.rejectionSweep(onlyNaN, negatives)).isEmpty();
        // 没有负样本时同样是空表（runEvaluate 那边压根不调，这里是防线）
        assertThat(VectorQaEvaluate.rejectionSweep(List.of(), List.of())).isEmpty();
        List<RejectRow> swept = sweep("rejectionSweepSingleScoreBounds");
        assertThat(swept).isNotEmpty();
        assertThatThrownBy(() -> swept.remove(0)).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    @DisplayName("Java-only 8：top1Score 取的是 Ranked.max（该 ID 的最高单条余弦）而**不是**"
            + "聚合分——缺省聚合下两者恰好相等（分不出来），vote 聚合下分道扬镳")
    void top1ScoreIsMaxNotAggregate() {
        for (EvalRow row : run("runEvaluateFull").result().details().oos()) {
            if (!row.topk().isEmpty()) {
                assertThat(row.top1Score())
                        .as("缺省聚合下第 %d 行两者应相等", row.rowNumber())
                        .isEqualTo(row.topk().get(0).score());
            }
        }
        // ⚠ 只钉「不同」，不钉大小：vote 的聚合分是 votes/aggregateK，与余弦**不同量纲**
        //   ⇒ 全负余弦的行（负样本那条）聚合分反而**大于** max（0）
        int diverged = 0;
        for (EvalRow row : run("runEvaluateAggregateVote").result().details().oos()) {
            if (!row.topk().isEmpty() && !row.top1Score().equals(row.topk().get(0).score())) {
                diverged += 1;
            }
        }
        assertThat(diverged).as("vote 聚合下 top1Score 应与聚合分不同").isPositive();
        // topkMean 那一例**照样全等**：EV1 的候选库只勾了 `答案` 一列 ⇒ 每个 ID 只贡献
        // 一条库内文本 ⇒ 「前 K 条求均值」退化成「那一条」⇒ 与 max 同值。
        // ⇒ 「top1Score 取 .max 而不是 .score」这条口径**只有 vote 语料能观测**
        //   （这正是生成器把 vote 选作主观测点、topkMean 只作对照的原因）。
        for (EvalRow row : run("runEvaluateAggregateTopkMean").result().details().oos()) {
            if (!row.topk().isEmpty()) {
                assertThat(row.top1Score())
                        .as("topkMean 下第 %d 行两者仍应相等", row.rowNumber())
                        .isEqualTo(row.topk().get(0).score());
            }
        }
    }

    @Test
    @DisplayName("Java-only 9：EvalRow 真满足 Judged——直接喂 summarizeJudged 与 byIdAccuracy"
            + "（两侧共用同一批行对象），产物与 summary / details.oosById 逐字相同")
    void evalRowSatisfiesJudged() {
        String name = "runEvaluateFull";
        JsonNode caseArgs = args(SECTION, name);
        EvalResult result = run(name).result();
        RunParams params = params(caseArgs);
        List<EvalRow> positives = new ArrayList<>();
        for (EvalRow row : result.details().oos()) {
            if (!row.negative()) {
                positives.add(row);
            }
        }
        assertThat(positives).hasSize(result.summary().positives());
        JudgedSummary judged = VectorQaPairs.summarizeJudged(positives, params.topK());
        assertThat(Json.write(judged.toJson()))
                .isEqualTo(Json.write(result.summary().judged().toJson()));
        List<IdAccuracy> byId = VectorQaPairs.byIdAccuracy(positives,
                VectorQaGolden.dataset(caseArgs).names(), EvalRow::expectedIds, params.topK());
        assertThat(Json.write(arrayOf(byId)))
                .isEqualTo(Json.write(arrayOf(result.details().oosById())));
        // rejectionSweep 同样直接吃 oos 行（Rejectable 那一路）
        List<EvalRow> negatives = new ArrayList<>();
        for (EvalRow row : result.details().oos()) {
            if (row.negative()) {
                negatives.add(row);
            }
        }
        assertThat(VectorQaEvaluate.rejectionSweep(positives, negatives))
                .isEqualTo(result.details().oosReject());
    }

    @Test
    @DisplayName("Java-only 10：TestRow 的 JSON 往返相等（V6 的 worker 要把测试集写进 "
            + "testset.json 再读回来，fromJson(toJson()) 必须是恒等）")
    void testRowRoundTripsThroughJson() {
        for (TestRow row : parseTestset("parseTestsetBasic").rows()) {
            assertThat(TestRow.fromJson(row.toJson())).isEqualTo(row);
        }
        for (TestRow row : testRows(args(SECTION, "runEvaluateFull"))) {
            assertThat(TestRow.fromJson(row.toJson())).isEqualTo(row);
            assertThat(row.expectedIds()).isInstanceOf(List.class);
        }
        // 缺 expectedIds / note 键时 fromJson 给空表与空串（读旧版 testset.json 的容错）
        TestRow sparse = TestRow.fromJson(Json.obj().put("rowNumber", 7).put("query", "q"));
        assertThat(sparse.rowNumber()).isEqualTo(7);
        assertThat(sparse.expectedIds()).isEmpty();
        assertThat(sparse.note()).isEmpty();
    }

    @Test
    @DisplayName("Java-only 11：ID_SEP.split 必须带 -1——Java 默认吃掉尾随空串而 JS 保留，"
            + "这一档在 splitIds 里被 filter(Boolean) 抹平（产物相同）但在 splits 投影里可观测")
    void idSepSplitKeepsTrailingEmpty() {
        assertThat(VectorQaEvaluate.ID_SEP.split("A；", -1)).containsExactly("A", "");
        assertThat(VectorQaEvaluate.ID_SEP.split("A；")).containsExactly("A");
        assertThat(VectorQaEvaluate.ID_SEP.split("；；", -1)).containsExactly("", "", "");
        assertThat(VectorQaEvaluate.ID_SEP.split("", -1)).containsExactly("");
        assertThat(VectorQaEvaluate.ID_SEP.split("A；B;C", -1)).containsExactly("A", "B", "C");
        // 不认逗号 / 顿号 / 空白（与 texts.js 的 parseEquivalenceText 那套正好相反）
        assertThat(VectorQaEvaluate.ID_SEP.split("A，B、C D", -1)).containsExactly("A，B、C D");
    }

    @Test
    @DisplayName("Java-only 12：四个导出名在 Java 侧都是 public static，toCsv **不在**本类"
            + "（三张表复用 checks.js 那一份），COLS / ID_SEP 只能 public（Node 侧是模块私有）")
    void exportedNamesArePublicStaticAndToCsvIsAbsent() {
        for (String name : NODE_EXPORTED) {
            assertThat(declaredPublicStatic(name)).as("%s 应是 public static", name).isTrue();
        }
        for (String name : NODE_PRIVATE_ONLY) {
            assertThat(declaredPublicStatic(name)).as("%s 应是 public static", name).isTrue();
        }
        assertThat(declaredPublicStatic("detailCsv")).isTrue();
        assertThat(declaredPublicStatic("detailColumns")).isTrue();
        assertThat(declaredPublicStatic("toCsv")).isFalse();
        assertThat(declaredMethodNames()).doesNotContain("toCsv");
        // widen / keptIds / bestF1 / coercedScores / nonNullScores 是**私有**辅助
        for (String name : List.of("widen", "keptIds", "bestF1", "coercedScores",
                "nonNullScores", "splitIds", "unknownWarning", "jsStringOf", "normalizeHeader",
                "hasNonBlankCell", "firstQuerySheet", "headerIndex", "countBelow", "coerce")) {
            assertThat(isPrivateStatic(name)).as("%s 应是 private static", name).isTrue();
        }
    }

    // ── 入参还原 ──

    /** 一次 runEvaluate 的产物 + 进度序列。 */
    private record Run(EvalResult result, List<int[]> progress) {
    }

    /** {@code rejectionSweep} 只读 {@code top1Score} + {@code status} 两个键 ⇒ 用最小面喂它。 */
    private record SweepRow(Double top1Score, String status)
            implements VectorQaEvaluate.Rejectable {
    }

    private static RunParams params(JsonNode caseArgs) {
        return VectorQaRunParams
                .normalizeRunParams(VectorQaGolden.revivedArg(caseArgs, "raw"),
                        VectorQaGolden.runParamsConfig(caseArgs), "evaluate")
                .params();
    }

    private static Run run(String name) {
        JsonNode caseArgs = args(SECTION, name);
        VectorQaDataset dataset = VectorQaGolden.dataset(caseArgs);
        RunParams params = params(caseArgs);
        List<List<String>> groups = caseArgs.has("groups")
                ? VectorQaGolden.equivalenceGroups(caseArgs) : null;
        List<String> excluded = caseArgs.has("excluded") ? strings(caseArgs.get("excluded")) : null;
        List<int[]> progress = new ArrayList<>();
        ProgressListener listener = caseArgs.path("progress").asBoolean(false)
                ? (done, total) -> progress.add(new int[] {done, total}) : null;
        EvalResult result = VectorQaEvaluate.runEvaluate(dataset, params, testRows(caseArgs),
                vectors(caseArgs), new Opts(groups, excluded, listener));
        return new Run(result, progress);
    }

    /** {@code args.testset} → 四键行对象（与 {@link TestRow#toJson} 同形状）。 */
    private static List<TestRow> testRows(JsonNode caseArgs) {
        List<TestRow> rows = new ArrayList<>();
        caseArgs.path("testset").forEach(row -> rows.add(TestRow.fromJson(row)));
        return rows;
    }

    /**
     * {@code args.vectors} → 查询向量。每格是 jsnum 串（{@code -0} / {@code NaN} 都要还原），
     * ⚠ 整个数组可以<b>比 testset 短</b>（{@code runEvaluateMissingVectorThrows} 就是这么造的）。
     */
    private static List<double[]> vectors(JsonNode caseArgs) {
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
        return vectors;
    }

    /** {@code args.workbook} 深还原（{@code "@undefined"} 藏在格子里）+ {@code args.known}。 */
    private static Testset parseTestset(String name) {
        JsonNode caseArgs = args(SECTION, name);
        JsonNode workbook = VectorQaGolden.revive(caseArgs.get("workbook"));
        List<VectorQaSheet> sheets = new ArrayList<>();
        workbook.path("sheets").forEach(sheet -> sheets.add(VectorQaSheet.fromJson(sheet)));
        Set<String> known = new LinkedHashSet<>();
        caseArgs.path("known").forEach(id -> known.add(id.asText()));
        return VectorQaEvaluate.parseTestset(new VectorQaWorkbook(sheets), known);
    }

    private static List<RejectRow> sweep(String name) {
        JsonNode caseArgs = args(SECTION, name);
        List<SweepRow> positives = new ArrayList<>();
        for (JsonNode row : caseArgs.path("positives")) {
            positives.add(new SweepRow(reviveScore(row.get(0)), row.get(1).asText()));
        }
        List<SweepRow> negatives = new ArrayList<>();
        for (JsonNode row : caseArgs.path("negatives")) {
            negatives.add(new SweepRow(reviveScore(row.get(0)), VectorQaEvaluate.STATUS_NEGATIVE));
        }
        return VectorQaEvaluate.rejectionSweep(positives, negatives);
    }

    /** {@code [类型标签, 字面量]} ⇒ {@code Double}（{@code null} 与 {@code 0} 是两条不同的支）。 */
    private static Double reviveScore(JsonNode spec) {
        switch (spec.get(0).asText()) {
            case "null":
            case "undefined":
                return null;
            case "number":
                return Double.valueOf(VectorQaGolden.parseJsNum(spec.get(1)));
            default:
                throw new IllegalArgumentException("rejectionSweep 的得分只能是 null 或数字：" + spec);
        }
    }

    /**
     * 两条 J2 自定义投影（键序必须与生成器的对象字面量逐字相同）。
     *
     * <p>⚠ 第一键是<b>整份 {@code summary}</b>（十九键），不是 {@code summary.judged}——
     * {@code runEvaluate} 用 {@code ...judged} 展开，产物上压根<b>没有</b> {@code judged} 这个键。
     * 生成器早先写成 {@code result.summary.judged}，被 {@code assertNoUndefined} 拦成一条
     * {@code throws} 用例（等于什么都没观测到，B01 变异体照样跑绿）⇒ 台账 #259。
     */
    private static JsonNode projectionOf(String name, EvalResult result) {
        ObjectNode out = Json.obj();
        out.set("summary", result.summary().toJson());
        if ("runEvaluateNoNegatives".equals(name)) {
            ArrayNode reject = out.putArray("oosReject");
            result.details().oosReject().forEach(row -> reject.add(row.toJson()));
            out.put("rows", result.details().oos().size());
            return out;
        }
        if ("runEvaluateWideLibraryVote".equals(name)) {
            ArrayNode rows = out.putArray("rows");
            for (EvalRow row : result.details().oos()) {
                ObjectNode one = rows.addObject();
                one.put("status", row.status());
                if (row.rank() == null) {
                    one.putNull("rank");
                } else {
                    one.put("rank", row.rank().intValue());
                }
                one.put("top1Id", row.top1Id());
                one.put("top1Score", jsnumOf(row.top1Score()));
                ArrayNode topk = one.putArray("topk");
                row.topk().forEach(entry -> topk.add(entry.id() + ":" + jsnumOf(entry.score())));
            }
            out.set("byId", arrayOf(result.details().oosById()));
            return out;
        }
        throw new IllegalArgumentException("没有为 " + name + " 写投影");
    }

    /**
     * 生成器的 {@code jsnum}：{@code Object.is(v, -0) ? '-0' : String(v)}。
     * ⚠ {@code null} 走 JS 的 {@code String(null)} ⇒ 字面量 {@code "null"}（不是 JSON null），
     * 与 {@link VectorQaGolden#maybeNum} 的口径<b>不同</b>，别混用。
     */
    private static String jsnumOf(Double value) {
        return value == null ? "null" : VectorQaGolden.jsNum(value.doubleValue());
    }

    /** 九条 J3 用例各自的投影（键序必须与生成器的对象字面量逐字相同）。 */
    private static JsonNode encodeSweep(String name, List<RejectRow> rows) {
        ObjectNode out = Json.obj();
        out.put("length", rows.size());
        switch (name) {
            case "rejectionSweepNoScores":
                out.set("rows", rowsArray(rows));
                out.set("best", bestOf(rows));
                return out;
            case "rejectionSweepSingleScoreBounds":
                out.set("thresholds", thresholdsOf(rows));
                out.set("rows", rowsArray(rows));
                out.set("best", bestOf(rows));
                return out;
            case "rejectionSweepNegativeScoreBounds":
                out.set("first", rows.get(0).toJson());
                out.set("last", rows.get(rows.size() - 1).toJson());
                out.set("thresholds", thresholdsOf(rows));
                out.set("best", bestOf(rows));
                return out;
            case "rejectionSweepPrecisionNullWhenNothingRejected":
                out.set("head", rowsArray(rows.subList(0, 4)));
                out.set("tail", rowsArray(tail(rows, 3)));
                out.set("best", bestOf(rows));
                return out;
            case "rejectionSweepPrecisionZeroF1Zero": {
                List<RejectRow> zeros = new ArrayList<>();
                int nulls = 0;
                for (RejectRow row : rows) {
                    if (row.rejectPrecision() == null) {
                        nulls += 1;
                    } else if (row.rejectPrecision().doubleValue() == 0d) {
                        zeros.add(row);
                    }
                }
                out.put("zeroPrecision", zeros.size());
                out.put("nullPrecision", nulls);
                out.set("sample", rowsArray(zeros.subList(0, Math.min(2, zeros.size()))));
                out.set("keys", keysOfFirst(rows));
                out.set("best", bestOf(rows));
                return out;
            }
            case "rejectionSweepNullScoreComparesAsZero": {
                List<RejectRow> near = new ArrayList<>();
                for (RejectRow row : rows) {
                    if (row.threshold() >= -0.01d && row.threshold() <= 0.02d) {
                        near.add(row);
                    }
                }
                out.set("rows", rowsArray(near));
                out.set("last", rows.get(rows.size() - 1).toJson());
                out.set("best", bestOf(rows));
                return out;
            }
            case "rejectionSweepNoEvaluablePositives": {
                boolean allNull = true;
                for (RejectRow row : rows) {
                    if (row.posAccuracy() != null) {
                        allNull = false;
                    }
                }
                out.set("head", rowsArray(rows.subList(0, 3)));
                out.set("tail", rowsArray(tail(rows, 3)));
                out.put("allPosAccuracyNull", allNull);
                out.set("best", bestOf(rows));
                return out;
            }
            case "rejectionSweepFullTable":
                out.set("keys", keysOfFirst(rows));
                out.put("keyOrderMatches", keyListOfFirst(rows).equals(SWEEP_KEYS));
                out.set("thresholds", thresholdsOf(rows));
                out.set("best", bestOf(rows));
                out.set("rows", rowsArray(rows));
                return out;
            case "rejectionSweepFractionalHiBounds":
                out.set("first", rows.get(0).toJson());
                out.set("last", rows.get(rows.size() - 1).toJson());
                out.set("thresholds", thresholdsOf(rows));
                out.set("best", bestOf(rows));
                return out;
            default:
                throw new IllegalArgumentException("没有为 " + name + " 写投影");
        }
    }

    /** {@code rows.reduce((a, b) => (b.f1 > a.f1 ? b : a))}：<b>严格大于</b> ⇒ 并列取先出现的。 */
    private static JsonNode bestOf(List<RejectRow> rows) {
        if (rows.isEmpty()) {
            return NullNode.getInstance();
        }
        RejectRow best = rows.get(0);
        for (int index = 1; index < rows.size(); index += 1) {
            if (rows.get(index).f1() > best.f1()) {
                best = rows.get(index);
            }
        }
        return best.toJson();
    }

    private static ArrayNode rowsArray(List<RejectRow> rows) {
        ArrayNode out = Json.arr();
        rows.forEach(row -> out.add(row.toJson()));
        return out;
    }

    private static ArrayNode thresholdsOf(List<RejectRow> rows) {
        ArrayNode out = Json.arr();
        rows.forEach(row -> out.add(VectorQaGolden.jsNum(row.threshold())));
        return out;
    }

    private static JsonNode keysOfFirst(List<RejectRow> rows) {
        return rows.isEmpty() ? strings(SWEEP_KEYS)
                : VectorQaGolden.keyOrder(rows.get(0).toJson());
    }

    private static List<String> keyListOfFirst(List<RejectRow> rows) {
        return rows.isEmpty() ? SWEEP_KEYS : keyListOf(rows.get(0).toJson());
    }

    private static List<RejectRow> tail(List<RejectRow> rows, int count) {
        return rows.subList(rows.size() - count, rows.size());
    }

    /** {@code details} 的三张表按名取——与 {@link VectorQaEvaluate#DETAIL_COLUMNS} 的键一一对应。 */
    private static List<?> rowsOf(EvalDetails details, String table) {
        switch (table) {
            case "oos": return details.oos();
            case "oosById": return details.oosById();
            case "oosReject": return details.oosReject();
            default: throw new IllegalArgumentException("未知的明细表：" + table);
        }
    }

    private static ObjectNode displayRow(List<Column<?>> columns, Object row) {
        ObjectNode out = Json.obj();
        for (Column<?> column : columns) {
            out.set(column.key(), displayValue(valueOf(column, row)));
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Object valueOf(Column<?> column, Object row) {
        return ((Column<Object>) column).value(row);
    }

    /** display 值 → JSON（⚠ 数字仍是数字、{@code pct(null)} 的空串仍是空串，不一律当字符串）。 */
    private static JsonNode displayValue(Object value) {
        if (value == null) {
            return NullNode.getInstance();
        }
        if (value instanceof String) {
            return TextNode.valueOf((String) value);
        }
        if (value instanceof Boolean) {
            return BooleanNode.valueOf(((Boolean) value).booleanValue());
        }
        if (value instanceof Integer) {
            return IntNode.valueOf(((Integer) value).intValue());
        }
        if (value instanceof Double) {
            return Json.jsNumber(((Double) value).doubleValue());
        }
        throw new IllegalArgumentException("display 投影编码不了的值类型：" + value.getClass());
    }

    private static ArrayNode progressArray(List<int[]> progress) {
        ArrayNode out = Json.arr();
        progress.forEach(entry -> out.add(pair(entry)));
        return out;
    }

    private static ArrayNode pair(int[] entry) {
        ArrayNode out = Json.arr();
        out.add(entry[0]);
        out.add(entry[1]);
        return out;
    }

    private static ArrayNode arrayOf(List<IdAccuracy> rows) {
        ArrayNode out = Json.arr();
        rows.forEach(row -> out.add(row.toJson()));
        return out;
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

    private static List<String> keyLabelPairs(List<? extends Column<?>> columns) {
        List<String> pairs = new ArrayList<>(columns.size() * 2);
        columns.forEach(column -> {
            pairs.add(column.key());
            pairs.add(column.label());
        });
        return pairs;
    }

    private static List<Boolean> getterPresence(List<? extends Column<?>> columns) {
        List<Boolean> presence = new ArrayList<>(columns.size());
        columns.forEach(column -> presence.add(Boolean.valueOf(column.hasGetter())));
        return presence;
    }

    private static ArrayNode strings(List<String> values) {
        ArrayNode out = Json.arr();
        values.forEach(out::add);
        return out;
    }

    private static List<String> strings(JsonNode node) {
        List<String> out = new ArrayList<>(node.size());
        node.forEach(item -> out.add(item.asText()));
        return out;
    }

    private static List<String> keyListOf(JsonNode node) {
        List<String> keys = new ArrayList<>();
        node.fieldNames().forEachRemaining(keys::add);
        return keys;
    }

    private static int indexOf(ArrayNode keys, String name) {
        for (int index = 0; index < keys.size(); index += 1) {
            if (name.equals(keys.get(index).asText())) {
                return index;
            }
        }
        return -1;
    }

    private static boolean declaredPublicStatic(String name) {
        for (Method method : VectorQaEvaluate.class.getDeclaredMethods()) {
            if (method.getName().equals(name) && Modifier.isPublic(method.getModifiers())
                    && Modifier.isStatic(method.getModifiers())) {
                return true;
            }
        }
        try {
            Field field = VectorQaEvaluate.class.getDeclaredField(name);
            return Modifier.isPublic(field.getModifiers()) && Modifier.isStatic(field.getModifiers());
        } catch (NoSuchFieldException error) {
            return false;
        }
    }

    private static boolean isPrivateStatic(String name) {
        for (Method method : VectorQaEvaluate.class.getDeclaredMethods()) {
            if (method.getName().equals(name)) {
                return Modifier.isPrivate(method.getModifiers())
                        && Modifier.isStatic(method.getModifiers());
            }
        }
        return false;
    }

    private static List<String> declaredMethodNames() {
        List<String> names = new ArrayList<>();
        for (Method method : VectorQaEvaluate.class.getDeclaredMethods()) {
            names.add(method.getName());
        }
        return names;
    }

    /**
     * JS 的 {@code s.split(sep).length - 1}：从左到右数<b>不重叠</b>出现次数
     * （与 K 段同一个实现；空串必须直接拒绝，否则循环永不前进会把 JVM 挂死）。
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
}
