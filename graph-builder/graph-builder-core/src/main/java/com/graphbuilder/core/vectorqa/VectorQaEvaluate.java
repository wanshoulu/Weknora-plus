package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.text.JsNumbers;
import com.graphbuilder.core.vectorqa.VectorQaChecks.Ranked;
import com.graphbuilder.core.vectorqa.VectorQaChecks.Scored;
import com.graphbuilder.core.vectorqa.VectorQaChecks.TopEntry;
import com.graphbuilder.core.vectorqa.VectorQaChecks.Verdict;
import com.graphbuilder.core.vectorqa.VectorQaCsvExport.Column;
import com.graphbuilder.core.vectorqa.VectorQaPairs.IdAccuracy;
import com.graphbuilder.core.vectorqa.VectorQaPairs.Judged;
import com.graphbuilder.core.vectorqa.VectorQaPairs.JudgedSummary;
import com.graphbuilder.core.vectorqa.VectorQaRunParams.RunParams;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 向量质检 — <b>库外评测</b>，对应 Node {@code tools/vector-qa/evaluate.js}（172 行，批次 V4
 * 整文件移植）：{@code parseTestset}（:21–:54）、{@code runEvaluate}（:66–:130）、
 * {@code rejectionSweep}（:133–:161）、{@code DETAIL_COLUMNS}（:163–:170）与两个模块私有常量
 * {@code COLS} / {@code ID_SEP}（:13–:14）。
 *
 * <p>测试集是 xlsx 或 csv，三列：{@code query}（必填）、{@code expected_ids}（多个 ID 用全角
 * {@code ；} 或半角 {@code ;} 分隔，留空 = 负样本）、{@code note}（选填）。判定口径与库内留一法
 * <b>同一套</b>：查询向量与候选库（运行参数勾选的 {@code libraryFields}）全部文本比对，按 ID 汇总后
 * 交给 {@link VectorQaChecks#judge}（正确 / 误判 / 无法区分 / 无法评测；命中任一期望 ID 或其等价 ID
 * 即正确）。拒识只在测试集<b>有负样本</b>时统计：按「第一名 ID 的最高余弦」{@code t} 以 0.01 为步长扫描，
 * 得分 {@code < t} 视为拒识。
 *
 * <p>九处必须逐字照抄的 JS 口径（每一条都有 golden 用例，见 {@code docs/03} §3.36）：
 * <ol>
 *   <li><b>同一个「行对象」有两套键序</b>：负样本支 17 键、正样本支 21 键（多
 *       {@code excludedExpected}，且它排在 {@code rank} <b>之后</b>；还多 {@code correctText} /
 *       {@code bestOtherName} / {@code bestOtherText}）⇒ {@link EvalRow#toJson()} 分两支写，
 *       负样本行的 {@code excludedExpected} 是 {@code null}（= 键<b>缺席</b>，不是 {@code false}）。</li>
 *   <li><b>{@code top1Score} 取 {@code top1.max} 而不是 {@code top1.score}</b>：{@code max} 是该 ID
 *       全部条目里的最高单条余弦，{@code score} 是聚合分 ⇒ 两者在 {@code topkMean} / {@code vote}
 *       下必然不同。而 {@code correctScore} / {@code bestOtherScore} / {@code topk[].score} 取的
 *       是 {@code score} ⇒ 同一行里两种得分并存。</li>
 *   <li><b>{@code cands.sort((a, b) => b.s - a.s)} 是裸减法</b>：比较器可能返回 NaN，
 *       {@code Array.prototype.sort} 把 NaN 当 0 且排序稳定 ⇒ 用
 *       {@link VectorQaChecks#jsCompare}（红线 #6）。</li>
 *   <li><b>拒识阈值是闭区间</b>：{@code k = floor(min * 100) … ceil(max * 100) + 1}
 *       （{@code +1} 只在 hi 上），{@code min} / {@code max} 取的是<b>已 round4 的</b>
 *       {@code top1Score}；{@code Math.floor} 向负无穷（余弦可以为负 ⇒ {@code lo} 可以为负）。</li>
 *   <li><b>任一得分是 NaN 时整个扫描表为空</b>：{@code lo} / {@code hi} 都是 NaN ⇒
 *       {@code for (k = NaN; NaN <= NaN; k++)} 一次都不进。Java 的 {@code (int) NaN} 是 0
 *       ⇒ 必须<b>显式</b>判 NaN，否则会凭空多出 {@code k = 0 … 1} 两档。</li>
 *   <li><b>{@code f1} 的三元判据是 {@code precision} 的真值</b>：{@code precision} 为
 *       {@code null}（一个都没拒）与为 {@code 0}（拒了但全是正样本）走<b>同一条</b> {@code : 0} 支，
 *       而 {@code rejectPrecision} 那一列却把两者分成 {@code null} 与 {@code 0}；分母的
 *       {@code precision + recall || 1} 是真值兜底（0 与 NaN 都回落到 1）。</li>
 *   <li><b>nullish 参与数值比较</b>：{@code r.top1Score < t} 里 {@code null} 被折成
 *       {@code 0}（TypedArray 的 {@code ToNumber} 同口径）⇒ 只要 {@code t > 0}，
 *       {@code top1Score} 为 {@code null} 的<b>负样本算被拒</b>；而 {@code >= t} 那一支同样折成
 *       {@code 0 >= t} ⇒ {@code t > 0} 时<b>不算</b>「未拒且正确」。两个方向相反。</li>
 *   <li><b>{@code bestF1} 的并列取先出现的</b>：{@code reduce((a, b) => (b.f1 > a.f1 ? b : a))}
 *       是<b>严格大于</b> ⇒ 改成 {@code >=} 会取到最后一档。</li>
 *   <li><b>{@code expected_ids} 的分隔符只有 {@code ；} 与 {@code ;}</b>（{@link #ID_SEP}），
 *       切完 {@code trim} 再 {@code filter(Boolean)} 再 {@code Set} 去重<b>保插入序</b>；
 *       Java 的 {@code Pattern.split} 默认吃掉尾随空串 ⇒ 必须 {@code split(text, -1)}。</li>
 * </ol>
 *
 * <p>另有三处「早退 / 降级」口径：{@link #parseTestset} 找不到 {@code query} 列时返回的
 * {@link Testset} <b>没有 {@code sheet} 与 {@code stats} 两个键</b>（调用方必须先看 {@code ok}）；
 * {@code expected_ids} 列缺失只<b>告警</b>（{@code ok} 仍是 {@code true}）且所有行都成负样本；
 * 空 query 的行只在「这一行还有别的非空格子」时才计入 {@code skipped}
 * （⚠ {@code String(undefined)} 是字面量 {@code undefined} ⇒ 全 {@code undefined} 的行<b>要</b>计，
 * 全空<b>串</b>的行不计）。
 *
 * <p>{@code oosById} 的 11 列 = {@link VectorQaCsvExport#BY_ID_COLUMNS} 的 10 列 +
 * {@code topkHits}，而 Node 那边是 {@code C.BY_ID_COLUMNS.concat([...])} ⇒ <b>共享同一批列定义对象</b>
 * （Java 侧同样是同一批 {@link Column} 实例，golden 的 {@code sharedElements} 钉住）。
 * 与 {@code checks.DETAIL_COLUMNS.looById} 的区别：那个要 {@code lift} 换行类型，
 * 所以 Node 侧共享、Java 侧不共享 ⇒ 那一条<b>不进</b> golden。
 *
 * <p><b>core 模块零第三方依赖</b>这条线照旧：本类只用 JDK + Jackson。
 */
public final class VectorQaEvaluate {

    // ── 常量（Node 的模块私有件 + 文案字面量）──

    /** {@code COLS.query}：测试集的查询列名。 */
    public static final String COL_QUERY = "query";

    /** {@code COLS.expected}：期望 ID 列名。 */
    public static final String COL_EXPECTED = "expected_ids";

    /** {@code COLS.note}：备注列名。 */
    public static final String COL_NOTE = "note";

    /**
     * {@code COLS}（:13）：三个列名常量。<b>键序 query → expected → note</b> 就是
     * {@link #ERROR_NO_QUERY_COLUMN} 那句提示里的顺序。
     */
    public static final Map<String, String> COLS;

    /**
     * {@code ID_SEP = /[；;]/}（:14）：期望 ID 的分隔符，<b>只有</b>全角分号（U+FF1B）与半角分号。
     *
     * <p>⚠ 与 {@code texts.js} 的 {@code parseEquivalenceText} 那套 {@code [；;，,、\s]}
     * <b>不一样</b>：这里不认逗号、顿号与空白。
     */
    public static final Pattern ID_SEP = Pattern.compile("[；;]");

    /** {@code rowNumber = r + 2}：表头算第 1 行（与 {@link VectorQaTexts#ROW_NUMBER_OFFSET} 同口径）。 */
    public static final int ROW_NUMBER_OFFSET = 2;

    /** 找不到 {@code query} 列时那唯一一条错误文案（含三个列名的提示）。 */
    public static final String ERROR_NO_QUERY_COLUMN =
            "测试集缺少 query 列（列名须为 query、expected_ids、note）";

    /** {@code expected_ids} 列缺失时的告警（⚠ 不是错误，{@code ok} 仍为 {@code true}）。 */
    public static final String WARNING_NO_EXPECTED_COLUMN = "测试集没有 expected_ids 列，全部按负样本处理";

    /** 一行有效 query 都没有时的错误文案。 */
    public static final String ERROR_NO_VALID_QUERY = "测试集没有有效的 query";

    /** {@code `${skipped} 行 query 为空，已跳过`} 的后半段。 */
    public static final String WARNING_BLANK_QUERY_SUFFIX = " 行 query 为空，已跳过";

    /** 未知 ID 告警：数量与列表之间的固定文案。 */
    public static final String UNKNOWN_WARNING_PREFIX = " 个期望 ID 不在任务中：";

    /** 未知 ID 告警：ID 之间的连接符是<b>顿号</b>。 */
    public static final String UNKNOWN_WARNING_JOINER = "、";

    /** 未知 ID 告警：超过 {@link #UNKNOWN_WARNING_LIMIT} 个才加的后缀（<b>半角空格</b> + U+2026）。 */
    public static final String UNKNOWN_WARNING_MORE = " …";

    /** 未知 ID 告警：尾部的固定说明。 */
    public static final String UNKNOWN_WARNING_SUFFIX = "（只含这些 ID 的样本记为无法评测）";

    /** 告警里最多列出多少个未知 ID（判据是 {@code size > 20} 的<b>严格大于</b>）。 */
    public static final int UNKNOWN_WARNING_LIMIT = 20;

    /** 负样本行的 {@code status}（不在 {@link VectorQaChecks#STATUS_LABELS} 里）。 */
    public static final String STATUS_NEGATIVE = "negative";

    /** 负样本行的 {@code statusLabel}。 */
    public static final String LABEL_NEGATIVE = "负样本";

    /**
     * 期望 ID 全被排除时的 {@code statusLabel}。⚠ 此时 {@code status} <b>仍是</b>
     * {@link VectorQaChecks#STATUS_NOT_EVALUABLE}，两者不同步。
     */
    public static final String LABEL_EXCLUDED_EXPECTED = "无法评测（期望为非意图节点）";

    /** {@code summary.rejectScore}：硬编码的中文说明串，前端直接渲染。 */
    public static final String REJECT_SCORE_LABEL = "第一名 ID 的最高余弦";

    /** 拒识扫描的步长分母：{@code t = k / 100}（步长 0.01）。 */
    public static final int SWEEP_SCALE = 100;

    /** {@code oos} 15 列：两个 getter 都是数组拼接，其余 13 列是裸键。 */
    public static final List<Column<EvalRow>> OOS_COLUMNS = oosColumns();

    /** {@code oosById} 11 列 = {@link VectorQaCsvExport#BY_ID_COLUMNS} 的 10 列 + {@code topkHits}。 */
    public static final List<Column<IdAccuracy>> OOS_BY_ID_COLUMNS = oosByIdColumns();

    /** {@code oosReject} 9 列，<b>0 个 getter</b>。 */
    public static final List<Column<RejectRow>> OOS_REJECT_COLUMNS = oosRejectColumns();

    /**
     * evaluate 的 3 张明细表（{@code oos} / {@code oosById} / {@code oosReject}）。
     *
     * <p><b>键序就是 {@code routes/vector-qa.js:792} 那句报错文案的顺序</b>
     * （{@code `check 须为 ${Object.keys(all).join(' / ')} 之一`}），
     * 且与 {@link VectorQaCsvExport#DETAIL_COLUMNS} 的 11 张表<b>互不相交</b>
     * （只有 {@code run.type === 'evaluate'} 时才走这一份）。
     */
    public static final Map<String, List<Column<?>>> DETAIL_COLUMNS;

    /** 三张表的名字（{@link #DETAIL_COLUMNS} 的键序）。 */
    public static final String TABLE_OOS = "oos";
    public static final String TABLE_OOS_BY_ID = "oosById";
    public static final String TABLE_OOS_REJECT = "oosReject";

    static {
        Map<String, String> cols = new LinkedHashMap<>();
        cols.put("query", COL_QUERY);
        cols.put("expected", COL_EXPECTED);
        cols.put("note", COL_NOTE);
        COLS = Collections.unmodifiableMap(cols);

        Map<String, List<Column<?>>> tables = new LinkedHashMap<>();
        tables.put(TABLE_OOS, widen(OOS_COLUMNS));
        tables.put(TABLE_OOS_BY_ID, widen(OOS_BY_ID_COLUMNS));
        tables.put(TABLE_OOS_REJECT, widen(OOS_REJECT_COLUMNS));
        DETAIL_COLUMNS = Collections.unmodifiableMap(tables);
    }

    private VectorQaEvaluate() {
    }

    // ── parseTestset ──

    /**
     * 测试集的一行，对应 {@code parseTestset} 里 {@code rows.push} 的那个<b>四键</b>对象字面量。
     *
     * <p>⚠ 键序 {@code rowNumber → query → expectedIds → note} 就是字面量序；{@code note}
     * <b>恒在</b>（缺列时是空串而不是缺席）。
     */
    public record TestRow(int rowNumber, String query, List<String> expectedIds, String note) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("rowNumber", rowNumber);
            out.put("query", query);
            ArrayNode ids = out.putArray("expectedIds");
            expectedIds.forEach(ids::add);
            out.put("note", note);
            return out;
        }

        /** {@code store.readJsonSafe(testset.json)} 的一行 → {@link TestRow}（V6 的 worker 用）。 */
        public static TestRow fromJson(JsonNode node) {
            List<String> ids = new ArrayList<>();
            node.path("expectedIds").forEach(item -> ids.add(item.asText()));
            return new TestRow(node.path("rowNumber").asInt(), node.path("query").asText(""),
                    Collections.unmodifiableList(ids), node.path("note").asText(""));
        }
    }

    /** {@code parseTestset} 产物的 {@code stats}：<b>五键</b>。 */
    public record TestsetStats(int rows, int positives, int negatives, int uniqueQueries,
                               List<String> unknownIds) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("rows", rows);
            out.put("positives", positives);
            out.put("negatives", negatives);
            out.put("uniqueQueries", uniqueQueries);
            ArrayNode ids = out.putArray("unknownIds");
            unknownIds.forEach(ids::add);
            return out;
        }
    }

    /**
     * {@code parseTestset} 的产物。
     *
     * <p>⚠ <b>两套键序</b>：正常支是 {@code ok / errors / warnings / sheet / rows / stats} 六键；
     * 「没有任何表含 {@code query} 列」的早退支只有 {@code ok / errors / warnings / rows} 四键
     * （{@link #sheet()} 与 {@link #stats()} 都是 {@code null} ⇒ 键<b>缺席</b>）
     * ⇒ 调用方<b>必须</b>先看 {@link #ok()}，否则读 {@code stats.rows} 会 NPE
     * （Node 侧是 TypeError）。
     */
    public record Testset(boolean ok, List<String> errors, List<String> warnings, String sheet,
                          List<TestRow> rows, TestsetStats stats) {

        /** 早退支：{@code {ok: false, errors, warnings: [], rows: []}}。 */
        public static Testset earlyExit(List<String> errors) {
            return new Testset(false, List.copyOf(errors), List.of(), null, List.of(), null);
        }

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("ok", ok);
            ArrayNode errorArray = out.putArray("errors");
            errors.forEach(errorArray::add);
            ArrayNode warningArray = out.putArray("warnings");
            warnings.forEach(warningArray::add);
            if (sheet != null) {
                out.put("sheet", sheet);
            }
            ArrayNode rowArray = out.putArray("rows");
            rows.forEach(row -> rowArray.add(row.toJson()));
            if (stats != null) {
                out.set("stats", stats.toJson());
            }
            return out;
        }
    }

    /**
     * 解析测试集工作簿（取<b>第一个</b>含 {@code query} 列的工作表）。对应 {@code parseTestset}
     * （:21–:54）。
     *
     * @param workbook {@code readWorkbook} / {@code readCsv} 的产物
     * @param knownIds 任务中的全部功能 ID（用来算「未知 ID」告警；⚠ 计数值不进产物，
     *                 只用 {@code size} 与 {@code keys()}）
     */
    public static Testset parseTestset(VectorQaWorkbook workbook, Set<String> knownIds) {
        VectorQaSheet sheet = firstQuerySheet(workbook);
        if (sheet == null) {
            return Testset.earlyExit(List.of(ERROR_NO_QUERY_COLUMN));
        }
        int qi = headerIndex(sheet, COL_QUERY);
        int ei = headerIndex(sheet, COL_EXPECTED);
        int ni = headerIndex(sheet, COL_NOTE);
        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        if (ei < 0) {
            warnings.add(WARNING_NO_EXPECTED_COLUMN);
        }
        List<TestRow> rows = new ArrayList<>();
        Map<String, Integer> unknown = new LinkedHashMap<>();
        int skipped = 0;
        // ⚠ Node 是 `sheet.rows.forEach`：摘要形状的表（只有 rowCount）在 Node 侧抛 TypeError，
        // 这里同样 NPE（不做防御性兜底，免得掩盖调用方喂错了表）。
        List<List<JsonNode>> data = sheet.rows();
        for (int index = 0; index < data.size(); index += 1) {
            List<JsonNode> row = data.get(index);
            String query = JsonValues.jsTrim(VectorQaTexts.cellText(VectorQaSheet.cellAt(row, qi)));
            if (query.isEmpty()) {
                if (hasNonBlankCell(row)) {
                    skipped += 1;
                }
                continue;
            }
            List<String> expectedIds = ei < 0 ? List.of() : splitIds(
                    VectorQaTexts.cellText(VectorQaSheet.cellAt(row, ei)));
            for (String id : expectedIds) {
                if (!knownIds.contains(id)) {
                    unknown.merge(id, 1, Integer::sum);
                }
            }
            rows.add(new TestRow(index + ROW_NUMBER_OFFSET, query, expectedIds,
                    ni < 0 ? "" : JsonValues.jsTrim(
                            VectorQaTexts.cellText(VectorQaSheet.cellAt(row, ni)))));
        }
        if (rows.isEmpty()) {
            errors.add(ERROR_NO_VALID_QUERY);
        }
        if (skipped != 0) {
            warnings.add(skipped + WARNING_BLANK_QUERY_SUFFIX);
        }
        if (!unknown.isEmpty()) {
            warnings.add(unknownWarning(unknown.keySet()));
        }
        int positives = 0;
        Set<String> uniqueQueries = new LinkedHashSet<>();
        for (TestRow row : rows) {
            if (!row.expectedIds().isEmpty()) {
                positives += 1;
            }
            uniqueQueries.add(row.query());
        }
        return new Testset(errors.isEmpty(), errors, warnings, sheet.name(), rows,
                new TestsetStats(rows.size(), positives, rows.size() - positives,
                        uniqueQueries.size(), List.copyOf(unknown.keySet())));
    }

    /** {@code workbook.sheets.find(s => s.headers.some(h => norm(h) === 'query'))}。 */
    private static VectorQaSheet firstQuerySheet(VectorQaWorkbook workbook) {
        for (VectorQaSheet sheet : workbook.sheets()) {
            for (String header : sheet.headers()) {
                if (COL_QUERY.equals(normalizeHeader(header))) {
                    return sheet;
                }
            }
        }
        return null;
    }

    /** {@code sheet.headers.findIndex(h => norm(h) === name)}：找不到给 {@code -1}。 */
    private static int headerIndex(VectorQaSheet sheet, String name) {
        List<String> headers = sheet.headers();
        for (int index = 0; index < headers.size(); index += 1) {
            if (name.equals(normalizeHeader(headers.get(index)))) {
                return index;
            }
        }
        return -1;
    }

    /** {@code norm = (h) => String(h || '').trim().toLowerCase()}。 */
    private static String normalizeHeader(String header) {
        String text = header == null || header.isEmpty() ? "" : header;
        return JsonValues.jsTrim(text).toLowerCase(Locale.ROOT);
    }

    /** {@code row.some(v => String(v).trim() !== '')}。 */
    private static boolean hasNonBlankCell(List<JsonNode> row) {
        for (JsonNode cell : row) {
            if (!JsonValues.jsTrim(jsStringOf(cell)).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /**
     * JS 的 {@code String(v)}：{@code undefined} → 字面量 {@code undefined}、{@code null} →
     * 字面量 {@code null}（⚠ 与 {@link VectorQaTexts#cellText} 的「nullish 折成空串」相反），
     * 数字走 {@link JsNumbers#toString}（台账 #222：{@code 1e21} 要写成 {@code 1e+21}）。
     */
    private static String jsStringOf(JsonNode value) {
        if (value == null || value.isMissingNode()) {
            return "undefined";
        }
        if (value.isNull()) {
            return "null";
        }
        if (value.isNumber()) {
            return JsNumbers.toString(value.doubleValue());
        }
        return JsonValues.jsString(value);
    }

    /**
     * {@code [...new Set(String(cell).split(ID_SEP).map(s => s.trim()).filter(Boolean))]}。
     *
     * <p>⚠ {@code split(text, -1)}：Java 的 {@code Pattern.split} 默认<b>吃掉尾随空串</b>，
     * 而 JS 的 {@code String.split} 保留（{@code "A；"} 给 {@code ["A", ""]}）。
     * 这里因为后面 {@code filter(Boolean)} 会丢掉空串，两条路径的<b>产物</b>相同——
     * 但 {@code -1} 必须留着：换成默认值会让「尾随分隔符」这一档失去可观测性。
     */
    private static List<String> splitIds(String cell) {
        Set<String> seen = new LinkedHashSet<>();
        for (String piece : ID_SEP.split(cell, -1)) {
            String trimmed = JsonValues.jsTrim(piece);
            if (!trimmed.isEmpty()) {
                seen.add(trimmed);
            }
        }
        return Collections.unmodifiableList(new ArrayList<>(seen));
    }

    /**
     * 未知 ID 告警：{@code `${size} 个期望 ID 不在任务中：` + 前 20 个用顿号连接
     * + (size > 20 ? ' …' : '') + '（只含这些 ID 的样本记为无法评测）'}。
     *
     * <p>⚠ 列出的个数（最多 20）与计数（{@code size}）<b>可以不同</b>，这是刻意的。
     */
    private static String unknownWarning(Set<String> unknownIds) {
        List<String> listed = new ArrayList<>();
        for (String id : unknownIds) {
            if (listed.size() >= UNKNOWN_WARNING_LIMIT) {
                break;
            }
            listed.add(id);
        }
        return unknownIds.size() + UNKNOWN_WARNING_PREFIX
                + String.join(UNKNOWN_WARNING_JOINER, listed)
                + (unknownIds.size() > UNKNOWN_WARNING_LIMIT ? UNKNOWN_WARNING_MORE : "")
                + UNKNOWN_WARNING_SUFFIX;
    }

    // ── runEvaluate ──

    /**
     * {@code opts} 的三个键：等价 ID 组、本次排除的非意图节点、进度回调（都可以缺省）。
     *
     * <p>⚠ 与 {@link VectorQaChecks.Opts} <b>不是同一个类型</b>：那边第二个键是矩阵落盘路径
     * （库内质检专用），这边是 {@code excludedIds}（库外评测专用）。
     */
    public record Opts(List<List<String>> equivalenceGroups, List<String> excludedIds,
                       VectorQaChecks.ProgressListener onProgress) {

        /** 什么都不给的 {@code opts}（Node 的 {@code opts = {}}）。 */
        public static final Opts EMPTY = new Opts(null, null, null);
    }

    /** {@link #rejectionSweep} 只需要这两个键（{@code oos} 行与测试用的轻量行都满足它）。 */
    public interface Rejectable {

        /** 第一名 ID 的最高余弦（已 {@code round4}）；候选库为空时是 {@code null}。 */
        Double top1Score();

        String status();
    }

    /**
     * 库外评测的一行，对应 {@code runEvaluate} 里两个 {@code rows.push} 的对象字面量。
     *
     * <p>⚠ <b>两套键序</b>（见类注释第 1 条）：{@link #negative()} 为真时写 17 键、
     * 为假时写 21 键。负样本行的 {@link #excludedExpected()} 是 {@code null}
     * （= 键缺席），<b>不是</b> {@code false}。
     *
     * <p>同时满足 {@link Judged}（⇒ {@link VectorQaPairs#summarizeJudged} 与
     * {@link VectorQaPairs#byIdAccuracy} 两侧共用）与 {@link Rejectable}
     * （⇒ {@link #rejectionSweep} 直接吃 {@code oos} 行）。
     */
    public record EvalRow(int rowNumber, String query, List<String> expectedIds, String note,
                          String top1Id, String top1Name, Double top1Score, List<TopEntry> topk,
                          boolean negative, String status, String statusLabel, Integer rank,
                          Boolean excludedExpected, String correctId, Double correctScore,
                          String correctText, String bestOtherId, String bestOtherName,
                          Double bestOtherScore, String bestOtherText, Double margin)
            implements Judged, Rejectable {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("rowNumber", rowNumber);
            out.put("query", query);
            ArrayNode ids = out.putArray("expectedIds");
            expectedIds.forEach(ids::add);
            out.put("note", note);
            out.put("top1Id", top1Id);
            out.put("top1Name", top1Name);
            putDouble(out, "top1Score", top1Score);
            ArrayNode topkArray = out.putArray("topk");
            topk.forEach(entry -> topkArray.add(entry.toJson()));
            out.put("negative", negative);
            out.put("status", status);
            out.put("statusLabel", statusLabel);
            if (rank == null) {
                out.putNull("rank");
            } else {
                out.put("rank", rank.intValue());
            }
            if (negative) {
                out.put("correctId", correctId);
                putDouble(out, "correctScore", correctScore);
                out.put("bestOtherId", bestOtherId);
                putDouble(out, "bestOtherScore", bestOtherScore);
            } else {
                out.put("excludedExpected", excludedExpected.booleanValue());
                out.put("correctId", correctId);
                putDouble(out, "correctScore", correctScore);
                out.put("correctText", correctText);
                out.put("bestOtherId", bestOtherId);
                out.put("bestOtherName", bestOtherName);
                putDouble(out, "bestOtherScore", bestOtherScore);
                out.put("bestOtherText", bestOtherText);
            }
            putDouble(out, "margin", margin);
            return out;
        }
    }

    /** {@code rejectionSweep} 的一档：<b>九键</b>，键序即字面量序。 */
    public record RejectRow(double threshold, int rejected, int negRejected, int posRejected,
                            Double rejectRecall, Double rejectPrecision, int posAcceptedCorrect,
                            Double posAccuracy, double f1) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.set("threshold", Json.jsNumber(threshold));
            out.put("rejected", rejected);
            out.put("negRejected", negRejected);
            out.put("posRejected", posRejected);
            putDouble(out, "rejectRecall", rejectRecall);
            putDouble(out, "rejectPrecision", rejectPrecision);
            out.put("posAcceptedCorrect", posAcceptedCorrect);
            putDouble(out, "posAccuracy", posAccuracy);
            out.set("f1", Json.jsNumber(f1));
            return out;
        }
    }

    /** {@code summary.rejection}：{@code {thresholds, bestF1}} 两键（{@code bestF1} 可为 {@code null}）。 */
    public record Rejection(int thresholds, RejectRow bestF1) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("thresholds", thresholds);
            out.set("bestF1", bestF1 == null ? NullNode.getInstance() : bestF1.toJson());
            return out;
        }
    }

    /**
     * {@code runEvaluate} 的 {@code summary}：<b>十九键</b>。
     *
     * <p>⚠ 中间十一个键是 {@code ...judged} 的<b>展开</b>（就地插进 {@code negatives} 之后）
     * ⇒ {@link #toJson()} 用 {@code setAll} 而不是嵌一层对象。其中 {@code queries} 与
     * {@code positives} <b>同值不同名</b>（都是正样本行数）。
     */
    public record EvalSummary(int rows, int positives, int negatives, JudgedSummary judged,
                              int excludedExpected, VectorQaMaths.Stats negativeTop1,
                              VectorQaMaths.Stats positiveTop1, Rejection rejection,
                              String rejectScore) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("rows", rows);
            out.put("positives", positives);
            out.put("negatives", negatives);
            out.setAll(judged.toJson());
            out.put("excludedExpected", excludedExpected);
            out.set("negativeTop1", negativeTop1 == null ? NullNode.getInstance()
                    : negativeTop1.toJson());
            out.set("positiveTop1", positiveTop1 == null ? NullNode.getInstance()
                    : positiveTop1.toJson());
            out.set("rejection", rejection == null ? NullNode.getInstance() : rejection.toJson());
            out.put("rejectScore", rejectScore);
            return out;
        }
    }

    /** {@code runEvaluate} 的 {@code details}：<b>三张表</b>（{@code oos} / {@code oosById} / {@code oosReject}）。 */
    public record EvalDetails(List<EvalRow> oos, List<IdAccuracy> oosById, List<RejectRow> oosReject) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            ArrayNode oosArray = out.putArray("oos");
            oos.forEach(row -> oosArray.add(row.toJson()));
            ArrayNode byIdArray = out.putArray("oosById");
            oosById.forEach(row -> byIdArray.add(row.toJson()));
            ArrayNode rejectArray = out.putArray("oosReject");
            oosReject.forEach(row -> rejectArray.add(row.toJson()));
            return out;
        }
    }

    /** {@code runEvaluate} 的产物：{@code {summary, details}} 两个键。 */
    public record EvalResult(EvalSummary summary, EvalDetails details) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.set("summary", summary.toJson());
            out.set("details", details.toJson());
            return out;
        }
    }

    /** {@code runEvaluate(ds, params, testset, queryVectors)}：{@code opts} 缺省（Node 的 {@code opts = {}}）。 */
    public static EvalResult runEvaluate(VectorQaDataset dataset, RunParams params,
                                         List<TestRow> testsetRows, List<double[]> queryVectors) {
        return runEvaluate(dataset, params, testsetRows, queryVectors, Opts.EMPTY);
    }

    /**
     * 库外评测。对应 {@code runEvaluate}（:66–:130）。
     *
     * @param dataset      {@link VectorQaDataset#build} 的产物（生产路径上已经用
     *                     {@link VectorQaTexts#withoutIds} 去掉被排除的非意图节点）
     * @param params       {@link VectorQaRunParams#normalizeRunParams} 的产物；⚠ {@code type} 必须是
     *                     {@code "evaluate"}（那一支<b>不校验查询字段</b>）。只读
     *                     {@code libraryFields} / {@code aggregate} / {@code aggregateK} /
     *                     {@code topK} / {@code useEquivalence}
     * @param testsetRows  {@link #parseTestset} 的 {@code rows}（worker 那边是 JSON 里读回来的）
     * @param queryVectors 与 {@code testsetRows} <b>等长</b>；短了或维度不符都会抛
     * @param opts         等价 ID 组 / 被排除的 ID / 进度回调
     * @throws IllegalStateException 某一行没有查询向量（越界或 {@code null}）或维度与
     *                               {@code dataset.dim()} 不符（Node 是 {@code new Error}）
     */
    public static EvalResult runEvaluate(VectorQaDataset dataset, RunParams params,
                                         List<TestRow> testsetRows, List<double[]> queryVectors,
                                         Opts opts) {
        List<VectorQaDataset.Item> items = dataset.items();
        Map<String, String> names = dataset.names();
        Set<String> librarySet = new LinkedHashSet<>(params.libraryFields());
        List<Integer> libraryIdx = new ArrayList<>();
        for (VectorQaDataset.Item item : items) {
            for (String field : item.fields()) {
                if (librarySet.contains(field)) {
                    libraryIdx.add(item.idx());
                    break;
                }
            }
        }
        Set<String> libraryIds = new LinkedHashSet<>();
        for (int index : libraryIdx) {
            libraryIds.add(items.get(index).id());
        }
        Map<String, Set<String>> eqIndex = VectorQaEquivalence.equivalenceIndex(
                params.useEquivalence() ? opts.equivalenceGroups() : List.of());
        Set<String> excluded = new LinkedHashSet<>(
                opts.excludedIds() == null ? List.of() : opts.excludedIds());
        double[] rowSims = new double[dataset.m()];
        List<EvalRow> rows = new ArrayList<>();
        for (int n = 0; n < testsetRows.size(); n += 1) {
            TestRow test = testsetRows.get(n);
            double[] vector = n < queryVectors.size() ? queryVectors.get(n) : null;
            if (vector == null || vector.length != dataset.dim()) {
                throw new IllegalStateException(
                        "第 " + test.rowNumber() + " 行查询向量维度不一致");
            }
            VectorQaMaths.cosineToRows(dataset, VectorQaMaths.normalizeVector(vector), 0, rowSims);
            List<Scored> cands = new ArrayList<>(libraryIdx.size());
            for (int index : libraryIdx) {
                cands.add(new Scored(index, rowSims[items.get(index).row()]));
            }
            cands.sort((left, right) -> VectorQaChecks.jsCompare(right.s() - left.s()));
            List<Ranked> ranked = VectorQaChecks.rankIds(cands, items, params.aggregate(),
                    params.aggregateK());
            Ranked top1 = ranked.isEmpty() ? null : ranked.get(0);
            List<TopEntry> topk = VectorQaChecks.topList(ranked, params.topK(), items, names);
            String top1Id = top1 == null ? null : top1.id();
            String top1Name = top1 == null ? null : orEmpty(names.get(top1.id()));
            // ⚠ 是 top1.max（该 ID 的最高单条余弦）而**不是** top1.score（聚合分）
            Double top1Score = top1 == null ? null : VectorQaMaths.round4(top1.max());
            if (test.expectedIds().isEmpty()) {
                rows.add(new EvalRow(test.rowNumber(), test.query(), test.expectedIds(), test.note(),
                        top1Id, top1Name, top1Score, topk, true, STATUS_NEGATIVE, LABEL_NEGATIVE,
                        null, null, null, null, null, null, null, null, null, null));
            } else {
                Set<String> group = new LinkedHashSet<>();
                for (String id : test.expectedIds()) {
                    group.addAll(VectorQaEquivalence.groupOf(eqIndex, id));
                }
                boolean evaluable = false;
                boolean excludedExpected = false;
                for (String id : group) {
                    if (libraryIds.contains(id)) {
                        evaluable = true;
                        break;
                    }
                }
                if (!evaluable) {
                    for (String id : group) {
                        if (excluded.contains(id)) {
                            excludedExpected = true;
                            break;
                        }
                    }
                }
                Verdict verdict = evaluable
                        ? VectorQaChecks.judge(ranked, group, params.aggregate())
                        : new Verdict(VectorQaChecks.STATUS_NOT_EVALUABLE, null, null, null, null);
                Ranked correct = verdict.correct();
                Ranked bestOther = verdict.bestOther();
                rows.add(new EvalRow(test.rowNumber(), test.query(), test.expectedIds(), test.note(),
                        top1Id, top1Name, top1Score, topk, false, verdict.status(),
                        excludedExpected ? LABEL_EXCLUDED_EXPECTED
                                : VectorQaChecks.STATUS_LABELS.get(verdict.status()),
                        verdict.rank(), excludedExpected,
                        correct == null ? null : correct.id(),
                        correct == null ? null : VectorQaMaths.round4(correct.score()),
                        correct == null ? null : items.get(correct.maxJ()).text(),
                        bestOther == null ? null : bestOther.id(),
                        bestOther == null ? null : orEmpty(names.get(bestOther.id())),
                        bestOther == null ? null : VectorQaMaths.round4(bestOther.score()),
                        bestOther == null ? null : items.get(bestOther.maxJ()).text(),
                        VectorQaMaths.round4(verdict.margin())));
            }
            if (opts.onProgress() != null) {
                opts.onProgress().onProgress(n + 1, testsetRows.size());
            }
        }

        List<EvalRow> positives = new ArrayList<>();
        List<EvalRow> negatives = new ArrayList<>();
        for (EvalRow row : rows) {
            if (row.negative()) {
                negatives.add(row);
            } else {
                positives.add(row);
            }
        }
        JudgedSummary judged = VectorQaPairs.summarizeJudged(positives, params.topK());
        List<IdAccuracy> byId = VectorQaPairs.byIdAccuracy(positives, names,
                row -> keptIds(row.expectedIds(), excluded), params.topK());
        List<RejectRow> reject = negatives.isEmpty() ? List.of() : rejectionSweep(positives, negatives);
        int excludedCount = 0;
        for (EvalRow row : positives) {
            if (Boolean.TRUE.equals(row.excludedExpected())) {
                excludedCount += 1;
            }
        }
        EvalSummary summary = new EvalSummary(rows.size(), positives.size(), negatives.size(), judged,
                excludedCount,
                negatives.isEmpty() ? null : VectorQaMaths.describeValues(coercedScores(negatives)),
                positives.isEmpty() ? null : VectorQaMaths.describeValues(nonNullScores(positives)),
                negatives.isEmpty() ? null : new Rejection(reject.size(), bestF1(reject)),
                REJECT_SCORE_LABEL);
        return new EvalResult(summary, new EvalDetails(rows, byId, reject));
    }

    /** {@code r.expectedIds.filter(id => !excluded.has(id))}：被排除的 ID 不进按 ID 准确率表。 */
    private static List<String> keptIds(List<String> expectedIds, Set<String> excluded) {
        List<String> kept = new ArrayList<>();
        for (String id : expectedIds) {
            if (!excluded.contains(id)) {
                kept.add(id);
            }
        }
        return kept;
    }

    /** {@code reject.reduce((a, b) => (b.f1 > a.f1 ? b : a))}：<b>严格大于</b> ⇒ 并列取先出现的。 */
    private static RejectRow bestF1(List<RejectRow> reject) {
        RejectRow best = null;
        for (RejectRow row : reject) {
            if (best == null || row.f1() > best.f1()) {
                best = row;
            }
        }
        return best;
    }

    /** {@code Float64Array.from(negatives.map(r => r.top1Score))}：{@code null} 被折成 {@code 0}。 */
    private static double[] coercedScores(List<EvalRow> rows) {
        double[] out = new double[rows.size()];
        for (int index = 0; index < out.length; index += 1) {
            Double score = rows.get(index).top1Score();
            out[index] = score == null ? 0d : score.doubleValue();
        }
        return out;
    }

    /** {@code positives.filter(r => r.top1Score !== null).map(r => r.top1Score)}：<b>不</b>折 0。 */
    private static double[] nonNullScores(List<EvalRow> rows) {
        List<Double> kept = new ArrayList<>();
        for (EvalRow row : rows) {
            if (row.top1Score() != null) {
                kept.add(row.top1Score());
            }
        }
        double[] out = new double[kept.size()];
        for (int index = 0; index < out.length; index += 1) {
            out[index] = kept.get(index).doubleValue();
        }
        return out;
    }

    /** {@code names.get(id) || ''}：缺失与空名产物相同。 */
    private static String orEmpty(String value) {
        return value == null || value.isEmpty() ? "" : value;
    }

    // ── rejectionSweep ──

    /**
     * 拒识阈值扫描：得分 {@code < t} 视为拒识。拒识召回 = 被拒的负样本 / 负样本；
     * 拒识准确率 = 被拒的负样本 / 全部被拒。对应 {@code rejectionSweep}（:133–:161）。
     *
     * @param positives 正样本行（{@code status} 为 {@code not_evaluable} 的会被 {@code evaluable}
     *                  过滤掉，<b>不参与</b> {@code posRejected} / {@code posAccuracy}）
     * @param negatives 负样本行；<b>调用方保证非空</b>（{@code runEvaluate} 只在
     *                  {@code negatives.length} 时才调），因为 {@code recall} 的分母是它的大小
     * @return 每档一行；<b>一个得分都没有</b>（全是 {@code null}）或<b>任一得分是 NaN</b> 时是空表
     */
    public static List<RejectRow> rejectionSweep(List<? extends Rejectable> positives,
                                                 List<? extends Rejectable> negatives) {
        List<Double> scores = new ArrayList<>();
        boolean nan = false;
        for (Rejectable row : positives) {
            if (row.top1Score() != null) {
                scores.add(row.top1Score());
            }
        }
        for (Rejectable row : negatives) {
            if (row.top1Score() != null) {
                scores.add(row.top1Score());
            }
        }
        if (scores.isEmpty()) {
            return List.of();
        }
        double min = scores.get(0).doubleValue();
        double max = min;
        for (Double score : scores) {
            double value = score.doubleValue();
            if (Double.isNaN(value)) {
                nan = true;
            }
            min = Math.min(min, value);
            max = Math.max(max, value);
        }
        // ⚠ Node 那边 lo / hi 都是 NaN ⇒ for 循环一次都不进；Java 的 (int) NaN 是 0
        // ⇒ 不显式判就会凭空多出 k = 0 … 1 两档
        if (nan) {
            return List.of();
        }
        int lo = (int) Math.floor(min * SWEEP_SCALE);
        int hi = (int) Math.ceil(max * SWEEP_SCALE) + 1;
        List<Rejectable> evaluable = new ArrayList<>();
        for (Rejectable row : positives) {
            if (!VectorQaChecks.STATUS_NOT_EVALUABLE.equals(row.status())) {
                evaluable.add(row);
            }
        }
        List<RejectRow> out = new ArrayList<>();
        for (int k = lo; k <= hi; k += 1) {
            double threshold = k / (double) SWEEP_SCALE;
            int negRejected = countBelow(negatives, threshold);
            int posRejected = countBelow(evaluable, threshold);
            int posAcceptedCorrect = 0;
            for (Rejectable row : evaluable) {
                if (coerce(row.top1Score()) >= threshold
                        && VectorQaChecks.STATUS_CORRECT.equals(row.status())) {
                    posAcceptedCorrect += 1;
                }
            }
            int rejected = negRejected + posRejected;
            double recall = negRejected / (double) negatives.size();
            Double precision = rejected != 0 ? negRejected / (double) rejected : null;
            Double f1;
            if (precision == null || !(precision.doubleValue() != 0d)) {
                // `precision ? … : 0`：null 与 0（以及 NaN）都走这一支
                f1 = Double.valueOf(0d);
            } else {
                double denominator = precision.doubleValue() + recall;
                if (!(denominator != 0d)) {
                    denominator = 1d;
                }
                f1 = VectorQaMaths.round4(2 * precision.doubleValue() * recall / denominator);
            }
            out.add(new RejectRow(threshold, rejected, negRejected, posRejected,
                    VectorQaMaths.round4(recall),
                    precision == null ? null : VectorQaMaths.round4(precision),
                    posAcceptedCorrect,
                    evaluable.isEmpty() ? null
                            : VectorQaMaths.round4(posAcceptedCorrect / (double) evaluable.size()),
                    f1.doubleValue()));
        }
        return Collections.unmodifiableList(out);
    }

    /** {@code rows.filter(r => r.top1Score < t).length}：{@code null} 折成 {@code 0} 再比。 */
    private static int countBelow(List<? extends Rejectable> rows, double threshold) {
        int count = 0;
        for (Rejectable row : rows) {
            if (coerce(row.top1Score()) < threshold) {
                count += 1;
            }
        }
        return count;
    }

    /** JS 的关系比较：{@code null} 与 {@code undefined} 都先过 {@code ToNumber}（{@code null} → 0）。 */
    private static double coerce(Double value) {
        return value == null ? 0d : value.doubleValue();
    }

    // ── DETAIL_COLUMNS（3 张表 / 35 列）──

    /** {@code oos} 15 列：{@code expectedIds} 与 {@code topk} 两个 getter，其余 13 列裸键。 */
    private static List<Column<EvalRow>> oosColumns() {
        return List.of(
                Column.plain("rowNumber", "行号", EvalRow::rowNumber),
                Column.plain("query", "查询", EvalRow::query),
                Column.getter("expectedIds", "期望ID",
                        row -> String.join(VectorQaCsvExport.CN_SEMICOLON, row.expectedIds())),
                Column.plain("note", "备注", EvalRow::note),
                Column.plain("statusLabel", "结果", EvalRow::statusLabel),
                Column.plain("rank", "期望ID名次", EvalRow::rank),
                Column.plain("top1Id", "第一名ID", EvalRow::top1Id),
                Column.plain("top1Name", "第一名名称", EvalRow::top1Name),
                Column.plain("top1Score", "第一名最高余弦", EvalRow::top1Score),
                Column.plain("correctId", "命中的期望ID", EvalRow::correctId),
                Column.plain("correctScore", "期望ID得分", EvalRow::correctScore),
                Column.plain("bestOtherId", "其他ID最高", EvalRow::bestOtherId),
                Column.plain("bestOtherScore", "其他ID得分", EvalRow::bestOtherScore),
                Column.plain("margin", "领先幅度", EvalRow::margin),
                Column.getter("topk", "前k名", row -> VectorQaCsvExport.joinTopk(row.topk())));
    }

    /**
     * {@code oosById} = {@code C.BY_ID_COLUMNS.concat([['topkHits', '前k名命中']])} ⇒ 11 列。
     *
     * <p>⚠ <b>不抄第二份</b>：前 10 列直接复用 {@link VectorQaCsvExport#BY_ID_COLUMNS} 里的
     * <b>同一批 {@link Column} 实例</b>（Node 的 {@code .concat} 复制的是元素引用）⇒
     * 改一列两张表一起变。行类型同为 {@link IdAccuracy} ⇒ <b>不需要</b> {@code lift}
     * （与 {@code checks.DETAIL_COLUMNS.looById} 的区别正在这里）。
     */
    private static List<Column<IdAccuracy>> oosByIdColumns() {
        List<Column<IdAccuracy>> columns =
                new ArrayList<>(VectorQaCsvExport.BY_ID_COLUMNS.size() + 1);
        columns.addAll(VectorQaCsvExport.BY_ID_COLUMNS);
        columns.add(Column.plain("topkHits", "前k名命中", IdAccuracy::topkHits));
        return Collections.unmodifiableList(columns);
    }

    /** {@code oosReject} 9 列，全裸键（0 个 getter）。 */
    private static List<Column<RejectRow>> oosRejectColumns() {
        return List.of(
                Column.plain("threshold", "阈值", RejectRow::threshold),
                Column.plain("rejected", "拒识数", RejectRow::rejected),
                Column.plain("negRejected", "拒识的负样本", RejectRow::negRejected),
                Column.plain("posRejected", "拒识的正样本", RejectRow::posRejected),
                Column.plain("rejectRecall", "拒识召回率", RejectRow::rejectRecall),
                Column.plain("rejectPrecision", "拒识准确率", RejectRow::rejectPrecision),
                Column.plain("posAcceptedCorrect", "未拒识且正确", RejectRow::posAcceptedCorrect),
                Column.plain("posAccuracy", "正样本端到端准确率", RejectRow::posAccuracy),
                Column.plain("f1", "F1", RejectRow::f1));
    }

    /**
     * 按表名导出 {@code details} 的一张表（{@code GET …/export} 端点在 {@code run.type ===
     * 'evaluate'} 时走这一把；⚠ Node 侧用的是 {@code checks.js} 的 {@code toCsv}，
     * evaluate <b>没有</b>自己的 {@code toCsv}）。
     *
     * @throws IllegalArgumentException 表名不在 3 张里
     */
    public static String detailCsv(String table, List<?> rows) {
        return VectorQaCsvExport.toCsv(new ArrayList<Object>(rows), detailColumns(table));
    }

    /**
     * 按表名取列定义。⚠ 与 {@link VectorQaCsvExport#detailColumns} 同法的一次<b>刻意</b>未检查转换：
     * 3 张表的行类型各不相同，而调用方手里只有前端传来的表名。
     */
    @SuppressWarnings("unchecked")
    public static <T> List<Column<T>> detailColumns(String table) {
        List<Column<?>> columns = DETAIL_COLUMNS.get(table);
        if (columns == null) {
            throw new IllegalArgumentException("未知的明细表：" + table
                    + "（可选：" + String.join("、", DETAIL_COLUMNS.keySet()) + "）");
        }
        return (List<Column<T>>) (List<?>) columns;
    }

    /** {@code List<Column<T>>} → {@code List<Column<?>>}（只为塞进 {@link #DETAIL_COLUMNS}）。 */
    private static <T> List<Column<?>> widen(List<Column<T>> columns) {
        return List.copyOf(columns);
    }

    /** {@code null} → JSON {@code null}，其余走 {@link Json#jsNumber}（与 {@code Stats.toJson} 同口径）。 */
    private static void putDouble(ObjectNode target, String field, Double value) {
        target.set(field, value == null ? NullNode.getInstance() : Json.jsNumber(value.doubleValue()));
    }
}
