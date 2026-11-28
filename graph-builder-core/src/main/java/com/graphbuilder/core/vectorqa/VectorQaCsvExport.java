package com.graphbuilder.core.vectorqa;

import com.graphbuilder.core.text.JsNumbers;
import com.graphbuilder.core.vectorqa.VectorQaChecks.CoverageRow;
import com.graphbuilder.core.vectorqa.VectorQaChecks.DuplicateRow;
import com.graphbuilder.core.vectorqa.VectorQaChecks.LooByIdRow;
import com.graphbuilder.core.vectorqa.VectorQaChecks.NearestRow;
import com.graphbuilder.core.vectorqa.VectorQaChecks.OutlierRow;
import com.graphbuilder.core.vectorqa.VectorQaChecks.TopEntry;
import com.graphbuilder.core.vectorqa.VectorQaPairs.Conflict;
import com.graphbuilder.core.vectorqa.VectorQaPairs.ConfusedWith;
import com.graphbuilder.core.vectorqa.VectorQaPairs.Evidence;
import com.graphbuilder.core.vectorqa.VectorQaPairs.IdAccuracy;
import com.graphbuilder.core.vectorqa.VectorQaPairs.LooRow;
import com.graphbuilder.core.vectorqa.VectorQaPairs.PairRow;
import com.graphbuilder.core.vectorqa.VectorQaPairs.PairSide;
import com.graphbuilder.core.vectorqa.VectorQaPairs.SharedText;
import com.graphbuilder.core.vectorqa.VectorQaTextChecks.MissingRow;
import com.graphbuilder.core.vectorqa.VectorQaTextChecks.PlaceholderRow;
import com.graphbuilder.core.vectorqa.VectorQaTextChecks.ThinRow;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * <b>CSV 导出</b>，对应 Node {@code tools/vector-qa/checks.js} 的导出那一面：
 * {@code csvCell}（:341–:344）、{@code pct} / {@code directionText} / {@code conflictText} /
 * {@code evidenceText}（:975–:996）、{@code BY_ID_COLUMNS} / {@code DETAIL_COLUMNS}（:997–:1021）
 * 与 {@code toCsv}（:1022–:1026）。
 *
 * <p>⚠ 类名<b>不是</b> {@code VectorQaCsv}——那个名字 V2a 已经用于<b>读</b> CSV 的
 * {@code readCsv}（{@code parse-document} 通道），语义正好相反，混用会读错。
 *
 * <p>这一面是「质检报告」页<b>下载 CSV</b> 的全部实现：前端把 {@code details} 的表名发给
 * {@code GET /api/vector-qa/tasks/:id/export}，宿主用 {@link #detailCsv} 一把出串
 * ⇒ <b>列序就是契约</b>（前端按列序渲染、Excel 按列序对齐），
 * 表头文案（{@code label}）由用户直接看见，改一个字就是可观测的契约分叉。
 *
 * <p>七处必须逐字照抄的反直觉口径（golden 的 {@code csvexport} 段 30 例逐条钉）：
 * <ul>
 *   <li><b>{@code DETAIL_COLUMNS} 是 11 张表 / 101 列，不是「十张」</b>。文档里长期写的
 *       「十张」是把 {@code BY_ID_COLUMNS} 的 <b>10 列</b>混成了表数
 *       （{@code csvDetailColumnsTableOrder} 一例把 11 与 101 同时钉住）。</li>
 *   <li><b>{@code pct} 把 {@code null} 折成空串而不是 {@code null}</b>，且非空值<b>原样返回</b>
 *       （数字仍是数字）。两条兜 {@code null} 的路径同时存在：{@code accuracy} 走 {@code pct}、
 *       {@code meanMargin} 是裸键 ⇒ 都由 {@link #csvCell} 兜成空串，但<b>分支不同</b>。</li>
 *   <li><b>{@code conflictText} 长度 1 走另一条分支</b>：{@code a ↔ b}，<b>不带</b>
 *       {@code （N 组）}；长度 0 是<b>空串</b>（不是 {@code 无}，与 {@code directionText} 的
 *       空分支相反）；只有长度 ≥2 才用中文分号连接。</li>
 *   <li><b>{@code evidenceText} 的两种格式</b>：{@code identical} 用中文冒号与
 *       {@code kinds.join("/")}、<b>不出现任何得分</b>；其余三种 type 共用
 *       {@code [typeLabel·column] …（ownScore vs otherScore）}，其中 {@code column} 是
 *       <b>真值</b>判断（{@code null} 与<b>空串</b>都不加点号），两个得分是<b>模板插值</b>
 *       ⇒ {@code null} 写成字面量 {@code null}（<b>不是</b>空串，与 {@code pct} 相反）。</li>
 *   <li><b>{@code toCsv} 的 BOM 只在开头一次、行尾恒 CRLF（最后一行也有）</b>
 *       ⇒ CRLF 数 == 行数 == {@code rows.size() + 1}；表头取的是 {@code label} 而<b>不是</b>
 *       {@code key}，且照样过 {@link #csvCell}。</li>
 *   <li><b>{@code get ? get(r) : r[key]}</b> 的分支选择：{@link Column#get()} 非空时
 *       行里的同名字段<b>整个被忽略</b>；同一张表允许<b>重复 key</b>（{@code toCsv} 不去重）。</li>
 *   <li><b>{@code looById} 是 {@code ['column', ...BY_ID_COLUMNS, …]} 的展开</b>
 *       ⇒ 13 列 = 1 + 10 + 2。{@code BY_ID_COLUMNS} 是<b>共享</b>定义
 *       （{@code evaluate.js:167} 的 {@code oosById} 也 {@code concat} 它，V4 直接复用），
 *       所以 Java 侧用 {@link #lift} 把它<b>抬</b>到 {@code LooByIdRow} 上，而不是抄一份。</li>
 * </ul>
 *
 * <p>🟡 {@code csvCell} 的入参在 Node 侧是任意值（{@code String(v)} 会把数字、布尔也转成串），
 * 所以这里有两个重载：{@link #csvCell(String)} 是 V3b-4 的矩阵写入方专用的窄口径，
 * {@link #csvCell(Object)} 是本批加的通用口径（走 {@link #jsString}）。
 *
 * <p>⚠ {@code BOM} / {@code EOL} / {@code SEPARATOR} 三个常量与
 * {@link VectorQaMatrixWriter} 里那三个<b>同值但各自私有</b>——Node 侧也是两处各写一遍字面量
 * （{@code openMatrixWriter} 的 {@code '\\uFEFF'} 与 {@code toCsv} 的 {@code '\\uFEFF'}），
 * 合并成一个会让「矩阵写盘」与「CSV 导出」两条互不相干的路径共享改动面。
 */
public final class VectorQaCsvExport {

    /** {@code /[",\n\r]/}：只有命中这四个字符之一才需要整体加引号。 */
    private static final Pattern NEEDS_QUOTES = Pattern.compile("[\",\n\r]");

    /** UTF-8 BOM：{@code toCsv} 只在产物<b>开头</b>加一次（不是每行一次）。 */
    public static final String BOM = "\uFEFF";

    /** 行尾：恒 CRLF，<b>最后一行也有</b>。 */
    public static final String EOL = "\r\n";

    /** 单元格分隔符（半角逗号）。 */
    public static final String SEPARATOR = ",";

    /** 中文分号：数组列（{@code ids} / {@code names} / {@code kinds} / {@code topk}）与冲突/证据的连接符。 */
    public static final String CN_SEMICOLON = "；";

    /** 中文顿号：{@code directionText} 里三个片段的连接符。 */
    public static final String CN_COMMA = "、";

    /** {@code pairs} 表「冲突文本」列的截断条数（{@code r.evidence.slice(0, 3)}）。 */
    public static final int EVIDENCE_EXPORT_LIMIT = 3;

    /** {@code evidenceText} 的翻面判据：{@code e.from === 'A'}（其余一律走 else 支）。 */
    public static final String FROM_A = "A";

    /** {@code coverage.category} 的四个结论文案（{@code ok} 是<b>空串</b>，不是 {@code null}）。 */
    public static final String COVERAGE_LABEL_NO_QUERY = "本列 0 条：本列检索不到";
    public static final String COVERAGE_LABEL_SINGLE_QUERY = "本列 1 条：无法做列内留一法";
    public static final String COVERAGE_LABEL_BELOW_MIN = "本列少于 N 条";
    public static final String COVERAGE_LABEL_OK = "";

    /** 覆盖四分类 → 结论文案。⚠ 查不到时给 {@code null}（与 Node 的对象字面量查表同口径）。 */
    public static final Map<String, String> COVERAGE_CATEGORY_LABELS;

    /** {@code nearest.status} 的两个文案（{@code tie} → 并列，其余一律 误判）。 */
    public static final String NEAREST_LABEL_TIE = "并列";
    public static final String NEAREST_LABEL_MISS = "误判";

    /** {@code outliers.looWrong} 的两个文案（第三态 {@code null} 由 {@link #csvCell} 兜成空串）。 */
    public static final String LOO_WRONG_YES = "是";
    public static final String LOO_WRONG_NO = "否";

    /** 按 ID 准确率的 10 列（{@code evaluate.js} 的 {@code oosById} 也复用它，V4 直接接上）。 */
    public static final List<Column<IdAccuracy>> BY_ID_COLUMNS = byIdColumns();

    public static final List<Column<NearestRow>> NEAREST_COLUMNS = nearestColumns();
    public static final List<Column<DuplicateRow>> DUPLICATES_COLUMNS = duplicatesColumns();
    public static final List<Column<LooRow>> LOO_COLUMNS = looColumns();
    public static final List<Column<LooByIdRow>> LOO_BY_ID_COLUMNS = looByIdColumns();
    public static final List<Column<PairRow>> PAIRS_COLUMNS = pairsColumns();
    public static final List<Column<SharedText>> SHARED_TEXTS_COLUMNS = sharedTextsColumns();
    public static final List<Column<OutlierRow>> OUTLIERS_COLUMNS = outliersColumns();
    public static final List<Column<CoverageRow>> COVERAGE_COLUMNS = coverageColumns();
    public static final List<Column<MissingRow>> FIELD_MISSING_COLUMNS = fieldMissingColumns();
    public static final List<Column<ThinRow>> THIN_TEXTS_COLUMNS = thinTextsColumns();
    public static final List<Column<PlaceholderRow>> PLACEHOLDER_TEXTS_COLUMNS = placeholderTextsColumns();

    /**
     * 11 张明细表的列定义。<b>键序 = Node 对象字面量的插入序 = 前端导出下拉框的顺序</b>
     * （表名全是普通标识符 ⇒ 不触发 JS 的整数样键提前排序，台账 #236）。
     *
     * <p>值类型是 {@code List<Column<?>>}：11 张表的行类型各不相同，Java 没有 JS 的鸭子类型
     * ⇒ 只能在这一层擦掉类型参数，用 {@link #detailColumns} / {@link #detailCsv} 按表名取回。
     * 需要编译期类型安全的调用方直接用 {@link #NEAREST_COLUMNS} 这些<b>具名常量</b>。
     */
    public static final Map<String, List<Column<?>>> DETAIL_COLUMNS;

    static {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put(CoverageRow.CATEGORY_NO_QUERY, COVERAGE_LABEL_NO_QUERY);
        labels.put(CoverageRow.CATEGORY_SINGLE_QUERY, COVERAGE_LABEL_SINGLE_QUERY);
        labels.put(CoverageRow.CATEGORY_BELOW_MIN, COVERAGE_LABEL_BELOW_MIN);
        labels.put(CoverageRow.CATEGORY_OK, COVERAGE_LABEL_OK);
        COVERAGE_CATEGORY_LABELS = Collections.unmodifiableMap(labels);

        Map<String, List<Column<?>>> tables = new LinkedHashMap<>();
        tables.put("nearest", widen(NEAREST_COLUMNS));
        tables.put("duplicates", widen(DUPLICATES_COLUMNS));
        tables.put("loo", widen(LOO_COLUMNS));
        tables.put("looById", widen(LOO_BY_ID_COLUMNS));
        tables.put("pairs", widen(PAIRS_COLUMNS));
        tables.put("sharedTexts", widen(SHARED_TEXTS_COLUMNS));
        tables.put("outliers", widen(OUTLIERS_COLUMNS));
        tables.put("coverage", widen(COVERAGE_COLUMNS));
        tables.put("fieldMissing", widen(FIELD_MISSING_COLUMNS));
        tables.put("thinTexts", widen(THIN_TEXTS_COLUMNS));
        tables.put("placeholderTexts", widen(PLACEHOLDER_TEXTS_COLUMNS));
        DETAIL_COLUMNS = Collections.unmodifiableMap(tables);
    }

    private VectorQaCsvExport() {
    }

    // ── csvCell ──

    /**
     * {@code csvCell(v)}：一个 CSV 单元格。
     *
     * <p>⚠ 三条口径逐字照抄：
     * <ul>
     *   <li>{@code null} 与 JS 的 {@code undefined} 一律折成<b>空串</b>，而空串<b>不加</b>引号
     *       ⇒ 矩阵表头会出现连续两个逗号；</li>
     *   <li>只有命中 {@link #NEEDS_QUOTES} 才整体加引号，内部 {@code "} <b>翻倍</b>
     *       （不是反斜杠转义）；</li>
     *   <li>命中判断用的是<b>原始</b>串：先判定、后替换，所以 {@code a"b} 出来是 {@code "a""b"}。</li>
     * </ul>
     *
     * <p>🟡 值本身带 BOM（{@code \uFEFF}）时<b>不</b>触发引号 ⇒ 产物里会出现第二个 BOM
     * （{@code csvCell} 不认它，golden 的 {@code csvToCsvValueTypes} 一例钉住）。
     */
    public static String csvCell(String value) {
        String text = value == null ? "" : value;
        return NEEDS_QUOTES.matcher(text).find() ? "\"" + text.replace("\"", "\"\"") + "\"" : text;
    }

    /**
     * {@code csvCell(v)} 的通用口径：先按 JS 的 {@code String(v)} 转成串，再走
     * {@link #csvCell(String)}。
     *
     * <p>{@code null} 走<b>短路</b>那一支（{@code v === null || v === undefined ? '' : …}）
     * ⇒ 空串，而<b>不是</b> {@link #jsString} 的 {@code "null"}。这个区别在
     * {@code evidenceText} 里是可观测的：那里是<b>模板插值</b>（{@code ${null}} → {@code "null"}），
     * 这里是 {@code csvCell}（→ 空串）。
     */
    public static String csvCell(Object value) {
        if (value == null || value instanceof String) {
            return csvCell((String) value);
        }
        return csvCell(jsString(value));
    }

    /**
     * JS 的 {@code String(v)}（模板插值与字符串拼接用的都是它）。
     *
     * <p>⚠ 数字一律走 {@link JsNumbers#toString}：{@code Double.toString} 会把 {@code 1e21}
     * 写成 {@code 1.0E21}、{@code 1e-7} 写成 {@code 1.0E-7}、{@code -0.0} 写成 {@code -0.0}
     * ——三处都与 Node 产物逐字节不同（台账 #222 的同一条口径）。
     * {@code null} 给字面量 {@code "null"}（JS 的 {@code String(null)}）。
     */
    public static String jsString(Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof String text) {
            return text;
        }
        if (value instanceof Boolean flag) {
            return flag.booleanValue() ? "true" : "false";
        }
        if (value instanceof Number number) {
            return JsNumbers.toString(number.doubleValue());
        }
        return String.valueOf(value);
    }

    // ── 四个文案函数 ──

    /**
     * {@code pct(v)}：{@code v === null || v === undefined ? '' : v}。
     *
     * <p>⚠ 返回的是<b>空串</b>不是 {@code null}，而且非空值<b>原样返回</b>（数字仍是数字，
     * 之后由 {@link #csvCell(Object)} 走 {@code String(v)}）。返回类型因此是 {@code Object}：
     * 收窄成 {@code String} 就把「数字原样透传」这一半口径丢了。
     *
     * <p>{@code false} 也<b>原样</b>返回——{@code === null} 是严格相等，<b>不做真值判定</b>。
     */
    public static Object pct(Object value) {
        return value == null ? "" : value;
    }

    /**
     * {@code directionText(d)}：ID 对一个方向的计数，
     * 「{@code 误判 2、无法区分 1 / 共 12 条查询}」。
     *
     * <p>⚠ 三个片段的<b>推入顺序恒为 误判 → 无法区分 → 领先幅度偏低</b>，用中文顿号连接；
     * 判断用的是 {@code if (d.wrong)} 的<b>真值</b> ⇒ 计数为 0 的片段整个跳过。
     * 三个都为 0 时走 {@code 无} 分支，但<b>分母照样输出</b>
     * （{@code 无 / 共 0 条查询}——它只是拼串，没有零除保护）。
     */
    public static String directionText(PairSide direction) {
        List<String> parts = new ArrayList<>(3);
        if (direction.wrong() != 0) {
            parts.add("误判 " + direction.wrong());
        }
        if (direction.indistinguishable() != 0) {
            parts.add("无法区分 " + direction.indistinguishable());
        }
        if (direction.lowMargin() != 0) {
            parts.add("领先幅度偏低 " + direction.lowMargin());
        }
        return (parts.isEmpty() ? "无" : String.join(CN_COMMA, parts))
                + " / 共 " + direction.evaluated() + " 条查询";
    }

    /**
     * {@code conflictText(conflict)}：冲突列。
     *
     * <p>⚠ <b>长度 1 走另一条分支</b>：{@code a ↔ b}，<b>不带</b> {@code （N 组）} 后缀
     * （{@code count} 被整个丢掉）。长度 0 是 {@code [].join('；')} 的<b>空串</b>
     * （不是 {@code 无}）。只有长度 ≥2 才是「每项带组数、中文分号连接」。
     */
    public static String conflictText(List<Conflict> conflict) {
        if (conflict.size() == 1) {
            Conflict only = conflict.get(0);
            return only.a() + " ↔ " + only.b();
        }
        List<String> parts = new ArrayList<>(conflict.size());
        for (Conflict entry : conflict) {
            parts.add(entry.a() + " ↔ " + entry.b() + "（" + entry.count() + " 组）");
        }
        return String.join(CN_SEMICOLON, parts);
    }

    /**
     * {@code evidenceText(e, pair)}：一组冲突文本。
     *
     * <p>格式（非 identical）：
     * {@code [误判·查询列] 查询所属ID「查询」→ 对方ID「对方最相似文本」（本 ID 得分 vs 对方得分）}。
     *
     * <p>⚠ 四处反直觉口径：
     * <ul>
     *   <li>{@code e.from === 'A'} 决定 own / other 的<b>翻面</b>：{@code 'A'} ⇒
     *       own = {@code pair.aId}、other = {@code pair.bId}；<b>其余一律反过来</b>
     *       （三元表达式的 else 支，不是 {@code === 'B'} 的判断）；</li>
     *   <li>{@code identical} 用<b>另一条格式</b>：中文冒号 {@code ：}、两个 kinds 数组各自
     *       {@code join("/")}（<b>斜杠</b>）、两组之间是中文分号，且<b>不出现任何得分</b>；</li>
     *   <li>{@code e.column ? `·${e.column}` : ''} 是<b>真值</b>判断 ⇒ {@code null} 与
     *       <b>空串</b>都不加点号；</li>
     *   <li>两个得分是<b>模板插值</b> ⇒ 走 {@link #jsString}，{@code null} 写成字面量
     *       {@code null}（<b>不是</b>空串，与 {@link #pct} 相反），{@code 1e21} 写成
     *       {@code 1e+21}、{@code 1e-7} 写成 {@code 1e-7}。</li>
     * </ul>
     */
    public static String evidenceText(Evidence evidence, PairRow pair) {
        boolean fromA = FROM_A.equals(evidence.from());
        String own = fromA ? pair.aId() : pair.bId();
        String other = fromA ? pair.bId() : pair.aId();
        if (VectorQaPairs.DIAGNOSIS_IDENTICAL.equals(evidence.type())) {
            return "[完全相同] 「" + evidence.text() + "」（" + own + "："
                    + String.join("/", evidence.kinds()) + CN_SEMICOLON + other + "："
                    + String.join("/", evidence.otherKinds()) + "）";
        }
        String column = truthy(evidence.column()) ? "·" + evidence.column() : "";
        return "[" + evidence.typeLabel() + column + "] " + own + "「" + evidence.text()
                + "」→ " + other + "「" + evidence.otherText() + "」（"
                + jsString(evidence.ownScore()) + " vs " + jsString(evidence.otherScore()) + "）";
    }

    /** JS 的真值判定，只用在 {@code String} 上（{@code null} 与空串都假）。 */
    private static boolean truthy(String value) {
        return value != null && !value.isEmpty();
    }

    // ── toCsv ──

    /**
     * {@code toCsv(rows, columns)}：一张表的 CSV 串。
     *
     * <p>结构是 {@code '\uFEFF' + lines.join('\r\n') + '\r\n'}，其中第 0 行是表头
     * （取 {@code c[1]}，也就是 {@link Column#label()}）⇒ <b>BOM 只出现一次</b>、
     * <b>最后一行也有 CRLF</b>、CRLF 数恒等于 {@code rows.size() + 1}。
     * 零行时产物就是「BOM + 表头 + CRLF」。
     *
     * <p>每格走 {@code get ? get(r) : r[key]}（{@link Column#value}）再过
     * {@link #csvCell(Object)}。<b>重复 key 不去重</b>：同一张表里两列共用一个 key 时
     * 各取一次值、表头是两个不同的 label。
     */
    public static <T> String toCsv(List<T> rows, List<Column<T>> columns) {
        List<String> lines = new ArrayList<>(rows.size() + 1);
        lines.add(joinCells(columns, null));
        for (T row : rows) {
            lines.add(joinCells(columns, row));
        }
        return BOM + String.join(EOL, lines) + EOL;
    }

    /** {@code row == null} 表示表头行（取 label），否则取每列的值。 */
    private static <T> String joinCells(List<Column<T>> columns, T row) {
        StringBuilder line = new StringBuilder();
        for (int index = 0; index < columns.size(); index += 1) {
            if (index > 0) {
                line.append(SEPARATOR);
            }
            Column<T> column = columns.get(index);
            line.append(row == null ? csvCell(column.label()) : csvCell(column.value(row)));
        }
        return line.toString();
    }

    /**
     * 按表名导出 {@code details} 的一张表——{@code GET …/export} 端点（V7a）就是这一把。
     *
     * @param table {@link #DETAIL_COLUMNS} 的键之一（{@code nearest} … {@code placeholderTexts}）
     * @throws IllegalArgumentException 表名不在 11 张里（Node 侧是
     *                                  {@code toCsv(rows, undefined)} 的 {@code TypeError}）
     */
    public static String detailCsv(String table, List<?> rows) {
        return toCsv(new ArrayList<Object>(rows), VectorQaCsvExport.<Object>detailColumns(table));
    }

    /**
     * 按表名取列定义。⚠ 这里有一次<b>刻意的</b>未检查转换：11 张表的行类型各不相同，
     * 而调用方（导出端点）手里只有前端传来的表名 ⇒ 类型只能在调用点由 {@code T} 补回。
     * 编译期安全的调用方请直接用 {@link #NEAREST_COLUMNS} 这些具名常量。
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

    /**
     * 把一份列定义<b>抬</b>到外层行类型上：key / label / 有无 getter 都沿用内层那一份，
     * 只有取值多走一步 {@code lift}。
     *
     * <p>这是 JS 展开语法 {@code [...BY_ID_COLUMNS]} 的 Java 等价物——Node 靠鸭子类型
     * 直接复用（{@code r.id} 在两种行上都有），Java 必须显式给出「从外层行拿到内层行」的那一步
     * （{@code LooByIdRow.row().base()}）。<b>不抄第二份</b>是关键：{@code BY_ID_COLUMNS}
     * 一改，{@code looById} 与 V4 的 {@code oosById} 必须同时变。
     */
    private static <T, R> Column<T> lift(Function<T, R> lift, Column<R> column) {
        return new Column<>(column.key(), column.label(),
                column.get() == null ? null : row -> column.get().apply(lift.apply(row)),
                column.plain() == null ? null : row -> column.plain().apply(lift.apply(row)));
    }

    // ── 11 张表的列定义 ──

    /** {@code BY_ID_COLUMNS}（:997–:998）：10 列，<b>只有 {@code accuracy} 一列带 getter</b>。 */
    private static List<Column<IdAccuracy>> byIdColumns() {
        return List.of(
                Column.plain("id", "功能ID", IdAccuracy::id),
                Column.plain("name", "功能名称", IdAccuracy::name),
                Column.plain("queries", "查询数", IdAccuracy::queries),
                Column.plain("evaluated", "参与评测", IdAccuracy::evaluated),
                Column.plain("correct", "正确", IdAccuracy::correct),
                Column.plain("wrong", "误判", IdAccuracy::wrong),
                Column.plain("indistinguishable", "无法区分", IdAccuracy::indistinguishable),
                Column.plain("notEvaluable", "无法评测", IdAccuracy::notEvaluable),
                Column.getter("accuracy", "准确率", row -> pct(row.accuracy())),
                Column.plain("meanMargin", "平均领先幅度", IdAccuracy::meanMargin));
    }

    /** {@code nearest} 13 列：{@code status} 的 getter 是二值映射，三个得分列都是裸键。 */
    private static List<Column<NearestRow>> nearestColumns() {
        return List.of(
                Column.plain("comboLabel", "组合", NearestRow::comboLabel),
                Column.getter("status", "类型",
                        row -> NearestRow.STATUS_TIE.equals(row.status())
                                ? NEAREST_LABEL_TIE : NEAREST_LABEL_MISS),
                Column.plain("id", "功能ID", NearestRow::id),
                Column.plain("name", "功能名称", NearestRow::name),
                Column.plain("kind", "类型", NearestRow::kind),
                Column.plain("text", "文本", NearestRow::text),
                Column.plain("bestSameScore", "本ID最高分", NearestRow::bestSameScore),
                Column.plain("bestSameText", "本ID最相似文本", NearestRow::bestSameText),
                Column.plain("nnId", "最近邻ID", NearestRow::nnId),
                Column.plain("nnName", "最近邻名称", NearestRow::nnName),
                Column.plain("nnScore", "最近邻得分", NearestRow::nnScore),
                Column.plain("nnText", "最近邻文本", NearestRow::nnText),
                Column.plain("gap", "差值", NearestRow::gap));
    }

    /** {@code duplicates} 5 列：三个数组列一律 {@code join('；')}（中文分号）。 */
    private static List<Column<DuplicateRow>> duplicatesColumns() {
        return List.of(
                Column.plain("text", "文本", DuplicateRow::text),
                Column.plain("idCount", "ID数", DuplicateRow::idCount),
                Column.getter("ids", "功能ID", row -> String.join(CN_SEMICOLON, row.ids())),
                Column.getter("names", "功能名称", row -> String.join(CN_SEMICOLON, row.names())),
                Column.getter("kinds", "类型", row -> String.join(CN_SEMICOLON, row.kinds())));
    }

    /** {@code loo} 16 列（列数最多）：{@code topk} 的 getter 是 {@code id:score} 用中文分号连接。 */
    private static List<Column<LooRow>> looColumns() {
        return List.of(
                Column.plain("column", "查询列", LooRow::column),
                Column.plain("id", "功能ID", LooRow::id),
                Column.plain("name", "功能名称", LooRow::name),
                Column.plain("kind", "类型", LooRow::kind),
                Column.plain("text", "查询", LooRow::text),
                Column.plain("statusLabel", "结果", LooRow::statusLabel),
                Column.plain("rank", "正确ID名次", LooRow::rank),
                Column.plain("correctId", "正确ID", LooRow::correctId),
                Column.plain("correctScore", "正确ID得分", LooRow::correctScore),
                Column.plain("correctText", "正确ID最相似文本", LooRow::correctText),
                Column.plain("bestOtherId", "其他ID最高", LooRow::bestOtherId),
                Column.plain("bestOtherName", "其他ID名称", LooRow::bestOtherName),
                Column.plain("bestOtherScore", "其他ID得分", LooRow::bestOtherScore),
                Column.plain("bestOtherText", "其他ID最相似文本", LooRow::bestOtherText),
                Column.plain("margin", "领先幅度", LooRow::margin),
                Column.getter("topk", "前k名", row -> joinTopk(row.topk())));
    }

    /** {@code looById} 13 列 = {@code column} + <b>展开的</b> {@link #BY_ID_COLUMNS} + 2 列。 */
    private static List<Column<LooByIdRow>> looByIdColumns() {
        List<Column<LooByIdRow>> columns = new ArrayList<>(13);
        columns.add(Column.plain("column", "查询列", LooByIdRow::column));
        for (Column<IdAccuracy> column : BY_ID_COLUMNS) {
            columns.add(lift(row -> row.row().base(), column));
        }
        columns.add(Column.plain("tierLabel", "体检", row -> row.row().tierLabel()));
        columns.add(Column.getter("confusedWith", "主要被认成",
                row -> joinConfused(row.row().confusedWith())));
        return Collections.unmodifiableList(columns);
    }

    /** {@code pairs} 15 列：四个 getter 全是文案函数，{@code evidence} 还要 {@code slice(0, 3)}。 */
    private static List<Column<PairRow>> pairsColumns() {
        return List.of(
                Column.plain("tierLabel", "级别", PairRow::tierLabel),
                Column.plain("diagnosisLabel", "诊断", PairRow::diagnosisLabel),
                Column.plain("aId", "ID A", PairRow::aId),
                Column.plain("aName", "A名称", PairRow::aName),
                Column.plain("aPairs", "A涉及对数", PairRow::aPairs),
                Column.plain("bId", "ID B", PairRow::bId),
                Column.plain("bName", "B名称", PairRow::bName),
                Column.plain("bPairs", "B涉及对数", PairRow::bPairs),
                Column.getter("ab", "A→B", row -> directionText(row.ab())),
                Column.getter("ba", "B→A", row -> directionText(row.ba())),
                Column.plain("identical", "完全相同文本数", PairRow::identical),
                Column.getter("maxRate", "出错比例（较高一方）", row -> pct(row.maxRate())),
                Column.getter("conflict", "冲突列", row -> conflictText(row.conflict())),
                Column.plain("action", "建议动作", PairRow::action),
                Column.getter("evidence", "冲突文本（前 " + EVIDENCE_EXPORT_LIMIT + " 组）",
                        row -> joinEvidence(row)));
    }

    /** {@code sharedTexts} 5 列：与 {@code duplicates} <b>同形不同源</b>，两份定义各写各的。 */
    private static List<Column<SharedText>> sharedTextsColumns() {
        return List.of(
                Column.plain("text", "文本", SharedText::text),
                Column.plain("idCount", "ID数", SharedText::idCount),
                Column.getter("ids", "功能ID", row -> String.join(CN_SEMICOLON, row.ids())),
                Column.getter("names", "功能名称", row -> String.join(CN_SEMICOLON, row.names())),
                Column.getter("kinds", "类型", row -> String.join(CN_SEMICOLON, row.kinds())));
    }

    /** {@code outliers} 13 列：{@code looWrong} 是 101 列里唯一显式返回 {@code null} 的 getter。 */
    private static List<Column<OutlierRow>> outliersColumns() {
        return List.of(
                Column.plain("severityLabel", "程度", OutlierRow::severityLabel),
                Column.plain("id", "功能ID", OutlierRow::id),
                Column.plain("name", "功能名称", OutlierRow::name),
                Column.plain("kind", "类型", OutlierRow::kind),
                Column.plain("text", "文本", OutlierRow::text),
                Column.plain("bestSameScore", "本ID最高分", OutlierRow::bestSameScore),
                Column.plain("bestSameText", "本ID最相似文本", OutlierRow::bestSameText),
                Column.plain("bestOtherId", "其他ID", OutlierRow::bestOtherId),
                Column.plain("bestOtherName", "其他ID名称", OutlierRow::bestOtherName),
                Column.plain("bestOtherScore", "其他ID最高分", OutlierRow::bestOtherScore),
                Column.plain("bestOtherText", "其他ID最相似文本", OutlierRow::bestOtherText),
                Column.plain("gap", "差值", OutlierRow::gap),
                Column.getter("looWrong", "留一法也误判", row -> row.looWrong() == null ? null
                        : (row.looWrong().booleanValue() ? LOO_WRONG_YES : LOO_WRONG_NO)));
    }

    /** {@code coverage} 8 列：{@code category} 的 getter 是四分类查表（{@code ok} → 空串）。 */
    private static List<Column<CoverageRow>> coverageColumns() {
        return List.of(
                Column.plain("column", "查询列", CoverageRow::column),
                Column.plain("id", "功能ID", CoverageRow::id),
                Column.plain("name", "功能名称", CoverageRow::name),
                Column.plain("textCount", "文本数", CoverageRow::textCount),
                Column.plain("libraryCount", "候选库文本数", CoverageRow::libraryCount),
                Column.plain("queryCount", "本列文本数", CoverageRow::queryCount),
                Column.plain("looNotEvaluable", "留一法无法评测", CoverageRow::looNotEvaluable),
                Column.getter("category", "结论",
                        row -> COVERAGE_CATEGORY_LABELS.get(row.category())));
    }

    /** {@code fieldMissing} 4 列，全裸键。⚠ {@code column} 的 label 是「字段」，不是「查询列」。 */
    private static List<Column<MissingRow>> fieldMissingColumns() {
        return List.of(
                Column.plain("column", "字段", MissingRow::column),
                Column.plain("id", "功能ID", MissingRow::id),
                Column.plain("name", "功能名称", MissingRow::name),
                Column.plain("otherTexts", "其他字段文本数", MissingRow::otherTexts));
    }

    /** {@code thinTexts} 5 列：{@code column} 在<b>第三位</b>，导出的是 {@code reasonLabel} 不是 {@code reason}。 */
    private static List<Column<ThinRow>> thinTextsColumns() {
        return List.of(
                Column.plain("id", "功能ID", ThinRow::id),
                Column.plain("name", "功能名称", ThinRow::name),
                Column.plain("column", "字段", ThinRow::column),
                Column.plain("text", "文本", ThinRow::text),
                Column.plain("reasonLabel", "原因", ThinRow::reasonLabel));
    }

    /** {@code placeholderTexts} 4 列：三张文本表的列序<b>互不相同</b>，不能共用一份定义。 */
    private static List<Column<PlaceholderRow>> placeholderTextsColumns() {
        return List.of(
                Column.plain("id", "功能ID", PlaceholderRow::id),
                Column.plain("name", "功能名称", PlaceholderRow::name),
                Column.plain("kind", "类型", PlaceholderRow::kind),
                Column.plain("text", "文本", PlaceholderRow::text));
    }

    // ── 三个拼接辅助 ──

    /**
     * {@code r.topk.map((t) => `${t.id}:${t.score}`).join('；')}：冒号半角、分隔符中文分号。
     *
     * <p>⚠ <b>包内可见</b>：{@code evaluate.js:166} 的 {@code oos.topk} getter 是<b>逐字相同</b>的
     * 一句 ⇒ 批次 V4 的 {@link VectorQaEvaluate} 复用这一份（台账 #256 的 I02 从此对两张表同时生效）。
     */
    static String joinTopk(List<TopEntry> topk) {
        StringBuilder out = new StringBuilder();
        for (int index = 0; index < topk.size(); index += 1) {
            if (index > 0) {
                out.append(CN_SEMICOLON);
            }
            TopEntry entry = topk.get(index);
            out.append(entry.id()).append(':').append(jsString(entry.score()));
        }
        return out.toString();
    }

    /** {@code (r.confusedWith || []).map((c) => `${c.id} ${c.name}×${c.count}`).join('；')}。 */
    private static String joinConfused(List<ConfusedWith> confused) {
        StringBuilder out = new StringBuilder();
        for (int index = 0; index < confused.size(); index += 1) {
            if (index > 0) {
                out.append(CN_SEMICOLON);
            }
            ConfusedWith entry = confused.get(index);
            out.append(entry.id()).append(' ').append(entry.name()).append('×').append(entry.count());
        }
        return out.toString();
    }

    /**
     * {@code r.evidence.slice(0, 3).map((e) => evidenceText(e, r)).join('；')}。
     *
     * <p>⚠ {@code evidenceText} 的第二个入参是<b>整行</b>（要读 {@code aId} / {@code bId} 翻面）；
     * 这里的 {@code slice(0, 3)} 是<b>导出时的第二次截断</b>——{@code MAX_EVIDENCE} 只限产物里的
     * 条数，两者数值相同但<b>位置不同</b>，删掉这一个不会立刻显形。
     * {@code subList} 的负数与越界语义与 JS 的 {@code slice} 不同 ⇒ 必须夹一次。
     */
    private static String joinEvidence(PairRow row) {
        List<Evidence> evidence = row.evidence();
        List<String> parts = new ArrayList<>(Math.min(EVIDENCE_EXPORT_LIMIT, evidence.size()));
        for (Evidence entry : evidence.subList(0, Math.min(EVIDENCE_EXPORT_LIMIT, evidence.size()))) {
            parts.add(evidenceText(entry, row));
        }
        return String.join(CN_SEMICOLON, parts);
    }

    /**
     * 一列的定义：{@code [key, label, getter?]} 的 Java 形态。
     *
     * <p>Node 的 {@code get ? get(r) : r[key]} 在 Java 里拆成<b>两个</b>函数：
     * {@link #get()} 对应 {@code c[2]}（可以为 {@code null}），{@link #plain()} 对应
     * {@code r[key]}（record 的取值器）。两者<b>恰有一个非空</b>，
     * {@link #hasGetter()} 就是 golden 里那个 {@code c.length > 2} 的布尔。
     *
     * @param key    {@code details.*} 行对象的字段名（进 golden 的列定义面，不进 CSV）
     * @param label  CSV 表头文案（用户直接看见）
     */
    public record Column<T>(String key, String label, Function<T, Object> get,
                            Function<T, Object> plain) {

        /** 无 getter 的一列（Node 的 {@code [key, label]}，取值走 {@code r[key]}）。 */
        public static <T> Column<T> plain(String key, String label, Function<T, Object> plain) {
            return new Column<>(key, label, null, plain);
        }

        /** 有 getter 的一列（Node 的 {@code [key, label, get]}，行里的同名字段被整个忽略）。 */
        public static <T> Column<T> getter(String key, String label, Function<T, Object> get) {
            return new Column<>(key, label, get, null);
        }

        /** {@code c.length > 2}：Node 侧靠数组长度判断，Java 侧靠 {@code get} 是否为空。 */
        public boolean hasGetter() {
            return get != null;
        }

        /** {@code get ? get(r) : r[key]}。 */
        public Object value(T row) {
            return get != null ? get.apply(row) : plain.apply(row);
        }
    }
}
