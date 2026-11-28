package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * <b>运行参数归一化</b>，对应 Node {@code tools/vector-qa/checks.js} 的
 * {@code normalizeRunParams}（:290–:334）与 {@code splittableColumns}（:337–:339）。
 *
 * <p>前端「运行质检 / 运行评测」表单传来的任意形状，在这里被压成<b>固定 15 键</b>的
 * {@link RunParams} + 一组中文错误文案。它是 {@code runChecks}（V3b-4）与
 * {@code evaluate}（V4）的唯一入参口径，也是前端默认值表
 * （{@code web/src/pages/VectorQa/ReportPanel.tsx:93}）的对照物 ⇒
 * <b>键序、默认值、错误文案与错误顺序全都是契约</b>，改一个字前端就对不上。
 *
 * <p>五处反直觉口径（golden 的 {@code runparams} 段逐条钉）：
 * <ul>
 *   <li><b>{@code intIn} 与 {@code numIn} 对空值的处理相反</b>。{@code intIn} 直接
 *       {@code Number(v)} ⇒ {@code Number(null)} 是 <b>0</b>、{@code Number('')} 是 <b>0</b>、
 *       {@code Number(true)} 是 <b>1</b>，都<b>参与范围判断</b>；{@code numIn} 先把
 *       {@code null} / {@code ''} / boolean 一律折成 <b>NaN</b> ⇒ 恒回落默认值。
 *       所以 {@code aggregateK: null} 与 {@code pairWrongRatePct: null} 走的是两条完全不同的路。</li>
 *   <li><b>越界是「回落默认值」而不是「夹取到边界」</b>：{@code topK: 51} 得 5，不是 50。</li>
 *   <li><b>{@code minQueries} 的默认值本身就是 {@code null}</b> ⇒ 传 {@code 1001}（越界）
 *       会<b>静默变成「不设下限」</b>，用户不会收到任何提示。</li>
 *   <li><b>{@code pick} 的产物顺序恒等于配置里的字段顺序</b>：它是
 *       {@code columns.filter((c) => v.includes(c))}，不是 {@code v.filter(...)}
 *       ⇒ 前端把「备注」勾在最前面，产物里它仍在最后（红线 #18）。</li>
 *   <li><b>{@code excludeNonIntent = !!config.intentColumn && p.excludeNonIntent !== false}</b>：
 *       没有意图列时<b>恒为 false</b>（显式传 {@code true} 也没用）；而 {@code !==} 是严格比较，
 *       {@code 0 !== false} 为<b>真</b> ⇒ 传 {@code 0} 照样<b>开启</b>。</li>
 * </ul>
 *
 * <p>⚠ {@code numIn} 会<b>原样返回 {@code -0}</b>（{@code -0 >= 0 && -0 <= 50} 为真），
 * 而 {@code JSON.stringify(-0)} 是 {@code "0"} ⇒ 这条口径在对拍语料里靠
 * {@code "@-0"} 哨兵记入参（{@code docs/03-parity-testing.md} §3.31），
 * Java 侧读回 {@code -0.0} 才能复现。
 */
public final class VectorQaRunParams {

    /**
     * 15 个参数键，<b>顺序就是 Node 对象字面量的顺序</b>。
     *
     * <p>钉它是为了钉「前端与 CSV 导出按这个序读参数表」这件事：
     * 谁把 {@code topK} 挪到 {@code aggregateK} 前面，golden 的
     * {@code normalizeRunParamsParamKeyOrder} 立刻红。
     */
    public static final List<String> PARAM_KEYS = List.of(
            "aggregate", "aggregateK", "topK", "libraryFields", "queryFields",
            "useEquivalence", "excludeNonIntent", "minQueries", "minTextLength", "thinFields",
            "pairWrongRatePct", "pairLowMarginPct", "idLowAccuracyPct",
            "outlierStrongGap", "outlierMediumGap");

    // ── 错误文案（用户可见，逐字契约）──

    public static final String ERROR_NO_LIBRARY_FIELDS = "候选库至少勾选 1 个字段";
    public static final String ERROR_OUTLIER_GAP_ORDER =
            "离群文本分级：「较明显」的差值不能大于「明显」的差值";
    public static final String ERROR_NO_SPLITTABLE =
            "没有配置分隔符的字段，无法做列内留一法：请「复制为新任务」并为作查询的字段配置分隔符";
    public static final String ERROR_UNSPLITTABLE_QUERY_PREFIX =
            "查询字段须配置分隔符（留一法在列内比较，一格要能拆出多条文本）：";
    public static final String ERROR_NO_QUERY_FIELDS = "查询至少勾选 1 个字段";

    /** {@code unsplittable.join('、')} 的连接符。 */
    private static final String COLUMN_JOINER = "、";

    /** {@code type === 'evaluate'} 时提前返回（只校验候选库那一条）。 */
    private static final String TYPE_EVALUATE = "evaluate";

    private VectorQaRunParams() {
    }

    /**
     * 归一化后的 15 个运行参数。
     *
     * @param aggregate        {@link VectorQaChecks#AGGREGATES} 之一（非法值回落 {@code "max"}）
     * @param aggregateK       {@code topkMean} 取每个 ID 的前 K 条、{@code vote} 取全局前 K 名；[1, 50]，默认 3
     * @param topK             报告里每条查询展开多少个候选；[1, 50]，默认 5
     * @param libraryFields    进候选库的字段；默认 = 全部 {@code inLibrary} 的列
     * @param queryFields      作查询的字段；默认 = {@code asQuery} <b>且可拆</b>的列
     * @param useEquivalence   是否启用等价 ID（判定见 {@link VectorQaEquivalence#groupOf}）
     * @param excludeNonIntent 排除非意图节点；<b>没有意图列时恒 false</b>
     * @param minQueries       每个 ID 至少要有多少条查询才纳入统计；{@code null} = 不设下限
     * @param minTextLength    短文本告警的阈值；[0, 1000]，默认 8
     * @param thinFields       「薄字段」清单；默认 = 全部 {@code !asQuery} 的列
     * @param pairWrongRatePct 一方误判比例达到此百分比 → 必须处理；[1, 100]，默认 50
     * @param pairLowMarginPct 领先幅度落在全部判对查询的最低此百分比 → 酌情处理；[0, 50]，默认 5（0 = 不划分）
     * @param idLowAccuracyPct 留一法按 ID：准确率不为 0 但低于此百分比 → 准确率偏低；[1, 100]，默认 50
     * @param outlierStrongGap 离群文本差值达到此值 → 明显；[0, 2]，默认 0.1
     * @param outlierMediumGap 达到此值 → 较明显，其余为轻微；[0, 2]，默认 0.05
     */
    public record RunParams(String aggregate, int aggregateK, int topK,
                            List<String> libraryFields, List<String> queryFields,
                            boolean useEquivalence, boolean excludeNonIntent,
                            Integer minQueries, int minTextLength, List<String> thinFields,
                            double pairWrongRatePct, double pairLowMarginPct,
                            double idLowAccuracyPct, double outlierStrongGap,
                            double outlierMediumGap) {

        /**
         * API 形状：键序 = {@link VectorQaRunParams#PARAM_KEYS}，数字走
         * {@link Json#jsNumber}（{@code -0.0} 写成 {@code 0}、非有限值折成 {@code null}），
         * 与 {@code JSON.stringify} 逐字相同。
         */
        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("aggregate", aggregate);
            out.put("aggregateK", aggregateK);
            out.put("topK", topK);
            putColumns(out, "libraryFields", libraryFields);
            putColumns(out, "queryFields", queryFields);
            out.put("useEquivalence", useEquivalence);
            out.put("excludeNonIntent", excludeNonIntent);
            out.set("minQueries", minQueries == null ? NullNode.getInstance()
                    : Json.jsNumber(minQueries.doubleValue()));
            out.put("minTextLength", minTextLength);
            putColumns(out, "thinFields", thinFields);
            out.set("pairWrongRatePct", Json.jsNumber(pairWrongRatePct));
            out.set("pairLowMarginPct", Json.jsNumber(pairLowMarginPct));
            out.set("idLowAccuracyPct", Json.jsNumber(idLowAccuracyPct));
            out.set("outlierStrongGap", Json.jsNumber(outlierStrongGap));
            out.set("outlierMediumGap", Json.jsNumber(outlierMediumGap));
            return out;
        }

        /**
         * {@code run.params}（运行记录里存的那份<b>已归一化</b>参数）→ {@link RunParams}。
         *
         * <p>批次 V6 的 worker 需要它：Node 的 {@code worker.js:53} / {@code :56} 把
         * {@code run.params} 原样交给 {@code runEvaluate} / {@code runChecks}，而那份参数是
         * {@code routes/vector-qa.js:753} 用 {@link #normalizeRunParams} 算好后落盘的 ⇒
         * <b>worker 里不重新归一化</b>（重新归一化需要 {@code config} 与 {@code type}，
         * 而且会把「已落盘的运行参数」与「今天的缺省值」搅在一起：改了缺省值就会让
         * 历史运行记录换一套阈值重跑）。
         *
         * <p>⚠ 三个读法上的口径：① {@code minQueries} 是<b>三态</b>（{@code null} / 整数），
         * {@code toJson} 用 {@code Json.jsNumber} 写，读回来时 {@code null} 与非数字都折成
         * {@code null}；② 数组一律 {@code List.copyOf}（不可变、保序）；③ <b>缺键给
         * {@link #normalizeRunParams} 的同一套缺省值</b>，不抛——生产路径上十五个键恒在，
         * 缺键只可能是手写的运行记录，此时与 Node 的 {@code params.x === undefined} 一样
         * 「带着 undefined 往下走」，而 Java 没有 undefined ⇒ 落到缺省值是最接近的口径。
         */
        public static RunParams fromJson(JsonNode node) {
            JsonNode source = node == null ? MissingNode.getInstance() : node;
            JsonNode minQueriesNode = source.get("minQueries");
            Integer minQueries = minQueriesNode == null || minQueriesNode.isNull()
                    || !minQueriesNode.isNumber() ? null : minQueriesNode.asInt();
            return new RunParams(
                    source.path("aggregate").asText("max"),
                    source.path("aggregateK").asInt(3),
                    source.path("topK").asInt(5),
                    columnsOf(source.path("libraryFields")),
                    columnsOf(source.path("queryFields")),
                    source.path("useEquivalence").asBoolean(),
                    source.path("excludeNonIntent").asBoolean(),
                    minQueries,
                    source.path("minTextLength").asInt(8),
                    columnsOf(source.path("thinFields")),
                    source.path("pairWrongRatePct").asDouble(50),
                    source.path("pairLowMarginPct").asDouble(5),
                    source.path("idLowAccuracyPct").asDouble(50),
                    source.path("outlierStrongGap").asDouble(0.1),
                    source.path("outlierMediumGap").asDouble(0.05));
        }

        private static List<String> columnsOf(JsonNode array) {
            List<String> columns = new ArrayList<>();
            array.forEach(item -> columns.add(item.asText()));
            return List.copyOf(columns);
        }

        private static void putColumns(ObjectNode target, String field, List<String> columns) {
            ArrayNode array = target.putArray(field);
            columns.forEach(array::add);
        }
    }

    /** 归一化的产物：{@code { params, errors }}（{@code errors} 非空时前端不许起跑）。 */
    public record Result(RunParams params, List<String> errors) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.set("params", params.toJson());
            ArrayNode errorArray = out.putArray("errors");
            errors.forEach(errorArray::add);
            return out;
        }
    }

    /**
     * {@code normalizeRunParams(raw, config, type = 'check')}。
     *
     * @param raw    前端传来的任意形状。Node 是 {@code raw && typeof raw === 'object' ? raw : {}}
     *               ⇒ ⚠ <b>数组也是 object</b>（{@code typeof [] === 'object'}），会被当成参数表用，
     *               而数组上没有 {@code aggregate} 这些键 ⇒ 效果等同全缺省；
     *               {@code null} / 字符串 / 数字折成空对象（<b>不会</b>去解析查询串）
     * @param config 已 {@link VectorQaConfig#normalize} 过的任务配置（只用 {@code fields} 与 {@code intentColumn}）
     * @param type   {@code "evaluate"} 时只校验候选库就返回；其余任何值（含 {@code null} 与拼错的）都走完整校验
     */
    public static Result normalizeRunParams(JsonNode raw, VectorQaConfig config, String type) {
        JsonNode source = isJsObject(raw) ? raw : MissingNode.getInstance();
        List<String> splittable = splittableColumns(config);
        List<String> columns = new ArrayList<>();
        for (VectorQaConfig.Field field : config.fields()) {
            columns.add(field.column());
        }
        List<String> defaultLibrary = new ArrayList<>();
        List<String> defaultQuery = new ArrayList<>();
        List<String> defaultThin = new ArrayList<>();
        for (VectorQaConfig.Field field : config.fields()) {
            if (field.inLibrary()) {
                defaultLibrary.add(field.column());
            }
            if (field.asQuery() && splittable.contains(field.column())) {
                defaultQuery.add(field.column());
            }
            if (!field.asQuery()) {
                defaultThin.add(field.column());
            }
        }
        JsonNode aggregateNode = source.get("aggregate");
        String aggregate = aggregateNode != null && aggregateNode.isTextual()
                && VectorQaChecks.AGGREGATES.contains(aggregateNode.textValue())
                ? aggregateNode.textValue() : "max";
        JsonNode minQueriesNode = source.get("minQueries");
        Integer minQueries = minQueriesNode == null || minQueriesNode.isNull()
                || (minQueriesNode.isTextual() && minQueriesNode.textValue().isEmpty())
                ? null
                : intIn(minQueriesNode, 1, 1000, null);
        RunParams params = new RunParams(
                aggregate,
                intIn(source.get("aggregateK"), 1, 50, 3),
                intIn(source.get("topK"), 1, 50, 5),
                pick(source.get("libraryFields"), defaultLibrary, columns),
                pick(source.get("queryFields"), defaultQuery, columns),
                JsonValues.truthy(source.get("useEquivalence")),
                !config.intentColumn().isEmpty() && !isStrictFalse(source.get("excludeNonIntent")),
                minQueries,
                intIn(source.get("minTextLength"), 0, 1000, 8),
                pick(source.get("thinFields"), defaultThin, columns),
                numIn(source.get("pairWrongRatePct"), 1, 100, 50),
                numIn(source.get("pairLowMarginPct"), 0, 50, 5),
                numIn(source.get("idLowAccuracyPct"), 1, 100, 50),
                numIn(source.get("outlierStrongGap"), 0, 2, 0.1),
                numIn(source.get("outlierMediumGap"), 0, 2, 0.05));
        List<String> errors = new ArrayList<>();
        if (params.libraryFields().isEmpty()) {
            errors.add(ERROR_NO_LIBRARY_FIELDS);
        }
        if (TYPE_EVALUATE.equals(type)) {
            return new Result(params, errors);
        }
        if (params.outlierMediumGap() > params.outlierStrongGap()) {
            errors.add(ERROR_OUTLIER_GAP_ORDER);
        }
        List<String> unsplittable = new ArrayList<>();
        for (String column : params.queryFields()) {
            if (!splittable.contains(column)) {
                unsplittable.add(column);
            }
        }
        if (splittable.isEmpty()) {
            errors.add(ERROR_NO_SPLITTABLE);
        } else if (!unsplittable.isEmpty()) {
            errors.add(ERROR_UNSPLITTABLE_QUERY_PREFIX + String.join(COLUMN_JOINER, unsplittable));
        } else if (params.queryFields().isEmpty()) {
            errors.add(ERROR_NO_QUERY_FIELDS);
        }
        return new Result(params, errors);
    }

    /**
     * {@code splittableColumns(config)}：配置了分隔符的字段，<b>只有这些字段能作列内留一法的查询</b>。
     *
     * <p>顺序恒等于 {@code config.fields} 的顺序（不是字典序）。
     *
     * <p>⚠ 判据是 Node 的 {@code f.separators && f.separators.length}；Java 侧读的是
     * {@link VectorQaConfig#normalize} 之后的 {@code separators}，而<b>两侧的 normalize
     * 都会滤掉空串与非字符串</b>（{@code texts.js:60} 与 {@code VectorQaConfig} 同法）
     * ⇒ {@code separators: ['']} 两边都算「不可拆」，不会分叉。
     */
    public static List<String> splittableColumns(VectorQaConfig config) {
        List<String> columns = new ArrayList<>();
        for (VectorQaConfig.Field field : config.fields()) {
            if (!field.separators().isEmpty()) {
                columns.add(field.column());
            }
        }
        return columns;
    }

    // ── Node 的三个内嵌小函数 ──

    /**
     * {@code intIn(v, lo, hi, dflt)}：{@code Number.isInteger(Number(v)) && lo <= n <= hi ? n : dflt}。
     *
     * <p>⚠ 空值<b>不</b>特判 ⇒ {@code Number(null)} 与 {@code Number('')} 都是 <b>0</b>，
     * 会真的参与范围判断（{@code minTextLength: null} 因此得 <b>0</b>，不是默认的 8）。
     * 越界回落 {@code dflt} 而不是夹取。
     */
    private static Integer intIn(JsonNode value, int low, int high, Integer fallback) {
        double number = JsonValues.jsNumber(value);
        // ⚠ 必须显式装箱：写成 `? (int) number : fallback` 时条件表达式的类型是 `int`
        //（二元数值提升），于是 `fallback` 被**拆箱**——而 `minQueries` 的默认值恰恰是
        // `null`，越界那一支会直接 NPE，把「静默变成不设下限」这条口径变成崩溃
        return JsonValues.isJsInteger(number) && number >= low && number <= high
                ? Integer.valueOf((int) number) : fallback;
    }

    /**
     * {@code numIn(v, lo, hi, dflt)}：{@code null} / {@code ''} / boolean <b>先折成 NaN</b>，
     * 再 {@code Number.isFinite(n) && lo <= n <= hi ? n : dflt}。
     *
     * <p>⚠ 与 {@link #intIn} 的关键差别就在这一层折叠；另外它<b>原样返回 {@code -0}</b>
     * （{@code -0 >= 0} 为真），所以返回类型是 {@code double} 而不是 {@code int}。
     */
    private static double numIn(JsonNode value, double low, double high, double fallback) {
        boolean folded = value == null || value.isNull()
                || (value.isTextual() && value.textValue().isEmpty())
                || value.isBoolean();
        double number = folded ? Double.NaN : JsonValues.jsNumber(value);
        return Double.isFinite(number) && number >= low && number <= high ? number : fallback;
    }

    /**
     * {@code pick(v, dflt)}：{@code Array.isArray(v) ? columns.filter((c) => v.includes(c)) : dflt}。
     *
     * <p>⚠ 过滤方向是<b>配置 → 入参</b> ⇒ 产物顺序恒为 {@code columns} 的顺序，
     * 不在配置里的列被丢掉；非数组（含 {@code null}、字符串、对象）一律回<b>默认值</b>而不是空表。
     * {@code includes} 是 SameValueZero ⇒ 只有<b>字符串</b>元素能命中，
     * 入参里的数字 {@code 5} 不会匹配列名 {@code "5"}。
     */
    private static List<String> pick(JsonNode value, List<String> fallback, List<String> columns) {
        if (value == null || !value.isArray()) {
            return fallback;
        }
        Set<String> wanted = new LinkedHashSet<>();
        for (JsonNode item : value) {
            if (item != null && item.isTextual()) {
                wanted.add(item.textValue());
            }
        }
        List<String> picked = new ArrayList<>();
        for (String column : columns) {
            if (wanted.contains(column)) {
                picked.add(column);
            }
        }
        return picked;
    }

    /** JS 的 {@code raw && typeof raw === 'object'}：{@code null} 被 {@code &&} 挡掉，数组算 object。 */
    private static boolean isJsObject(JsonNode value) {
        return value != null && !value.isNull() && !value.isMissingNode()
                && (value.isObject() || value.isArray());
    }

    /** JS 的 {@code v !== false}（严格比较）取反：只有 JSON 的 {@code false} 算「显式关闭」。 */
    private static boolean isStrictFalse(JsonNode value) {
        return value != null && value.isBoolean() && !value.booleanValue();
    }
}
