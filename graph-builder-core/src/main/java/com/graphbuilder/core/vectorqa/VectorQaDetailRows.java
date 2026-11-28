package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.vectorqa.VectorQaCsvExport.Column;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * 明细表的<b>JSON 面</b>：把 {@code runs/run-<id>/<check>.jsonl} 里读回来的原始行
 * （{@link JsonNode}）喂给 {@link VectorQaCsvExport#DETAIL_COLUMNS} /
 * {@link VectorQaEvaluate#DETAIL_COLUMNS} 那 14 张表的列定义（批次 V7）。
 *
 * <p>为什么需要这一层：Node 侧 {@code routes/vector-qa.js:786} 的 {@code detailOf} 是
 * <pre>columns.forEach(([key, , get]) =&gt; { const v = get ? get(r) : r[key]; … })</pre>
 * 那个 {@code r} 是<b>刚从 jsonl 读出来的普通对象</b>，getter 直接在它上面取字段；Java 侧的
 * {@link Column} 是 {@code Column<T>}，{@code T} 是 {@code NearestRow} 这些<b>具名 record</b>
 * ⇒ 中间必须有一次「JSON 行 → record」的还原。这一层就是那次还原，也是<b>唯一</b>的一次：
 * 列的取值逻辑仍然只有一份（record 的 getter），这里不重写任何文案函数。
 *
 * <p><b>还原口径</b>：13 张表的 JSON 形状与 record 的组件名<b>逐一对应</b>，走
 * {@link Json#convert}（{@code FAIL_ON_UNKNOWN_PROPERTIES} 已在 {@code Json.mapper()} 上关掉，
 * 于是 jsonl 里多出来的键不会炸）；唯一的例外是 {@code looById}——
 * {@link VectorQaChecks.LooByIdRow#toJson()} 把 {@link VectorQaPairs.IdHealthRow} <b>摊平</b>了
 * （{@code {column, ...base, tier, tierLabel, confusedWith}}），而
 * {@code IdHealthRow.toJson()} 又把 {@link VectorQaPairs.IdAccuracy} 摊平了
 * ⇒ 这一张只能手工拼回去（见 {@link #looByIdRow}）。
 *
 * <p>⚠ 还原必须在 {@code Json.write → Json.read} <b>之后</b>的节点上做：{@code toJson()} 直接
 * 产出的 {@code Double} 字段是 {@code JsNumberNode}（JS 数字字面量口径），Jackson 认不出来
 * （{@code VALUE_EMBEDDED_OBJECT}）。从盘上读回来的行是普通 {@code DoubleNode} ⇒ 没有这个问题，
 * 而这一层的调用方（导出端点）手里永远只有盘上读回来的行。
 */
public final class VectorQaDetailRows {

    /** 库内质检的 11 张表（{@code run.type !== 'evaluate'}）。 */
    public static final Set<String> CHECK_TABLES = VectorQaCsvExport.DETAIL_COLUMNS.keySet();

    /** 库外评测的 3 张表（{@code run.type === 'evaluate'}）。 */
    public static final Set<String> EVALUATE_TABLES = VectorQaEvaluate.DETAIL_COLUMNS.keySet();

    /** 表名 → 「JSON 行 → 该表的行对象」。14 张表的名字<b>互不相交</b>，所以可以合成一张。 */
    private static final Map<String, Function<JsonNode, Object>> FACTORIES;

    static {
        Map<String, Function<JsonNode, Object>> factories = new LinkedHashMap<>();
        factories.put("nearest", node -> Json.convert(node, VectorQaChecks.NearestRow.class));
        factories.put("duplicates", node -> Json.convert(node, VectorQaChecks.DuplicateRow.class));
        factories.put("loo", node -> Json.convert(node, VectorQaPairs.LooRow.class));
        factories.put("looById", VectorQaDetailRows::looByIdRow);
        factories.put("pairs", node -> Json.convert(node, VectorQaPairs.PairRow.class));
        factories.put("sharedTexts", node -> Json.convert(node, VectorQaPairs.SharedText.class));
        factories.put("outliers", node -> Json.convert(node, VectorQaChecks.OutlierRow.class));
        factories.put("coverage", node -> Json.convert(node, VectorQaChecks.CoverageRow.class));
        factories.put("fieldMissing", node -> Json.convert(node, VectorQaTextChecks.MissingRow.class));
        factories.put("thinTexts", node -> Json.convert(node, VectorQaTextChecks.ThinRow.class));
        factories.put("placeholderTexts",
                node -> Json.convert(node, VectorQaTextChecks.PlaceholderRow.class));
        factories.put(VectorQaEvaluate.TABLE_OOS, node -> Json.convert(node, VectorQaEvaluate.EvalRow.class));
        factories.put(VectorQaEvaluate.TABLE_OOS_BY_ID,
                node -> Json.convert(node, VectorQaPairs.IdAccuracy.class));
        factories.put(VectorQaEvaluate.TABLE_OOS_REJECT,
                node -> Json.convert(node, VectorQaEvaluate.RejectRow.class));
        FACTORIES = Collections.unmodifiableMap(factories);
    }

    private VectorQaDetailRows() {
    }

    /** 两张 {@code DETAIL_COLUMNS} 里按 {@code evaluate} 二选一（Node 的 {@code all} 那一行）。 */
    public static Map<String, List<Column<?>>> columnsOf(boolean evaluate) {
        return evaluate ? VectorQaEvaluate.DETAIL_COLUMNS : VectorQaCsvExport.DETAIL_COLUMNS;
    }

    /** 表名 → 列定义（跨两张表；表名互不相交，所以不需要先知道 {@code run.type}）。 */
    public static List<Column<Object>> columns(String table) {
        if (VectorQaEvaluate.DETAIL_COLUMNS.containsKey(table)) {
            return VectorQaEvaluate.detailColumns(table);
        }
        return VectorQaCsvExport.detailColumns(table);
    }

    /** 一行 JSON → 该表的行对象。表名未知时抛 {@link IllegalArgumentException}（与 {@code columns} 同口径）。 */
    public static Object row(String table, JsonNode node) {
        Function<JsonNode, Object> factory = FACTORIES.get(table);
        if (factory == null) {
            throw new IllegalArgumentException("未知的明细表：" + table);
        }
        return factory.apply(node);
    }

    /**
     * {@code detailOf} 的 {@code display} 那一半：每行按列定义算出<b>展示值</b>，
     * {@code undefined} 折成 {@code null}（于是键<b>恒在</b>，与 CSV 那半的「折成空串」不同）。
     */
    public static List<ObjectNode> display(String table, List<JsonNode> raw) {
        List<Column<Object>> columns = columns(table);
        List<ObjectNode> out = new ArrayList<>(raw.size());
        for (JsonNode node : raw) {
            Object typed = row(table, node);
            ObjectNode row = Json.obj();
            for (Column<Object> column : columns) {
                row.set(column.key(), jsonValue(column.value(typed)));
            }
            out.add(row);
        }
        return out;
    }

    /** {@code C.toCsv(raw, columns)}：导出端点那一句（行是 JSON，列定义照旧）。 */
    public static String toCsv(String table, List<JsonNode> raw) {
        List<Object> rows = new ArrayList<>(raw.size());
        for (JsonNode node : raw) {
            rows.add(row(table, node));
        }
        return VectorQaCsvExport.toCsv(rows, columns(table));
    }

    /**
     * {@code looById} 的手工还原：JSON 是<b>三层摊平</b>的
     * （{@code {column, ...IdAccuracy, tier, tierLabel, confusedWith}}）。
     */
    private static VectorQaChecks.LooByIdRow looByIdRow(JsonNode node) {
        VectorQaPairs.IdAccuracy base = Json.convert(node, VectorQaPairs.IdAccuracy.class);
        List<VectorQaPairs.ConfusedWith> confusedWith = new ArrayList<>();
        JsonNode array = node.get("confusedWith");
        if (array != null && array.isArray()) {
            for (JsonNode item : array) {
                confusedWith.add(Json.convert(item, VectorQaPairs.ConfusedWith.class));
            }
        }
        return new VectorQaChecks.LooByIdRow(text(node, "column"),
                new VectorQaPairs.IdHealthRow(base, text(node, "tier"), text(node, "tierLabel"),
                        confusedWith));
    }

    private static String text(JsonNode node, String key) {
        JsonNode value = node.get(key);
        return value == null || value.isNull() ? null : value.asText();
    }

    /**
     * 列的取值结果 → JSON 值。数字一律走 {@link Json#jsNumber}（JS 字面量口径：
     * {@code 1.0} 写成 {@code 1}、{@code 1e21} 写成 {@code 1e+21}），
     * 于是 {@code JSON.stringify} 出来的响应体与 Node 逐字节相同。
     *
     * <p>⚠ <b>包内可见是刻意留的 seam</b>（批次 V8 的反向验证 {@code V8-D09} / {@code V8-D10} /
     * {@code V8-D11} 逼出来的，纪律同 V6 的 {@code tryParse} / {@code parentRefOf}）：
     * 14 张表的列定义里<b>没有任何一个 getter 交出裸 {@code Boolean}</b>
     * （唯一的布尔字段 {@code OutlierRow.looWrong} 在 {@code outliers} 的列里已经被
     * getter 翻成了「是 / 否」文案），所以 {@code instanceof Boolean} 与
     * {@code instanceof Number} 两支<b>照不到</b>——走 {@code display} 的语料断言永远碰不到它们。
     * 直接钉这四个支的产物形状，比在语料上间接推断可靠。
     */
    static JsonNode jsonValue(Object value) {
        if (value == null) {
            return com.fasterxml.jackson.databind.node.NullNode.getInstance();
        }
        if (value instanceof String text) {
            return com.fasterxml.jackson.databind.node.TextNode.valueOf(text);
        }
        if (value instanceof Boolean flag) {
            return com.fasterxml.jackson.databind.node.BooleanNode.valueOf(flag.booleanValue());
        }
        if (value instanceof Number number) {
            return Json.jsNumber(number.doubleValue());
        }
        return com.fasterxml.jackson.databind.node.TextNode.valueOf(String.valueOf(value));
    }
}
