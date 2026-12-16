package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;

import java.util.ArrayList;
import java.util.List;

/**
 * 一个工作表的只读视图，对应 Node {@code tools/vector-qa/workbook.js} 的
 * {@code readWorkbook} / {@code readCsv} 产物形状：{@code { name, headers, rows }}。
 *
 * <p>批次 V1b 只用到「已经解析好的表」这一层；批次 V2a 补上了 CSV 通道
 * （{@link VectorQaCsv}，纯文本 ⇒ 仍在 core），xlsx 的<b>二进制解析</b>要等 V2b 的
 * workbook SPI（宿主侧用 POI 实现）。所以这里刻意只接受结构化的描述，不引入任何解析依赖。
 *
 * <p>三处 JS 形状差异必须原样保留，否则 {@code texts.js} 的口径会漂：
 * <ul>
 *   <li><b>{@code rows} 可能整个不存在</b>：{@code summarizeSheets} 的产物是
 *       {@code { name, headers, rowCount }}，没有 {@code rows}。
 *       {@code suggestIntent} 用的是 {@code (sheet.rows || [])}（⇒ {@link #rowsOrEmpty()}），
 *       而 {@code extractTexts} / {@code validateConfig} / {@code intentSummary} 直接
 *       {@code sheet.rows.forEach}（⇒ {@link #rows()}，缺了就 NPE，与 Node 抛 TypeError 同位）；</li>
 *   <li><b>行可以比表头短</b>：{@code row[idx]} 越界得到 {@code undefined}，
 *       {@link #cellAt} 折成 {@link MissingNode}，再由
 *       {@link VectorQaTexts#cellText} 变成空串；</li>
 *   <li><b>单元格保留原始类型</b>：数值型 ID 要能判出「前导零可能已丢」
 *       （{@code typeof raw === 'number'} ⇒ {@link JsonNode#isNumber()}），
 *       所以格子存的是 {@link JsonNode} 而不是 {@code String}。</li>
 * </ul>
 */
public final class VectorQaSheet {

    private final String name;
    private final List<String> headers;
    private final List<List<JsonNode>> rows;
    private final Integer rowCount;

    private VectorQaSheet(String name, List<String> headers, List<List<JsonNode>> rows, Integer rowCount) {
        this.name = name;
        this.headers = headers;
        this.rows = rows;
        this.rowCount = rowCount;
    }

    /**
     * 从 golden 的声明式 spec 造表。约定（与 {@code parity/dump-vectorqa.js} 的
     * {@code buildSheet} 逐字对应）：{@code rows} 为 JSON {@code null} 或缺失 ⇒ 这张表
     * <b>没有 {@code rows} 键</b>；{@code name} / {@code rowCount} 缺失 ⇒ 没有那个键。
     *
     * @param spec {@code null} / JSON null 表示「表不存在」（{@code getSheet} 没找到的情形）
     * @return 表，或 {@code null}
     */
    public static VectorQaSheet fromJson(JsonNode spec) {
        if (spec == null || spec.isNull() || spec.isMissingNode()) {
            return null;
        }
        String name = spec.hasNonNull("name") ? spec.get("name").asText() : null;
        List<String> headers = new ArrayList<>();
        JsonNode headersNode = spec.get("headers");
        if (headersNode != null && headersNode.isArray()) {
            headersNode.forEach(header -> headers.add(header.asText()));
        }
        List<List<JsonNode>> rows = null;
        JsonNode rowsNode = spec.get("rows");
        if (rowsNode != null && rowsNode.isArray()) {
            rows = new ArrayList<>();
            for (JsonNode row : rowsNode) {
                List<JsonNode> cells = new ArrayList<>();
                row.forEach(cells::add);
                rows.add(cells);
            }
        }
        Integer rowCount = spec.hasNonNull("rowCount") ? spec.get("rowCount").intValue() : null;
        return new VectorQaSheet(name, headers, rows, rowCount);
    }

    /**
     * 直接造一张表（解析器的出口用这一支：批次 V2a 的 {@link VectorQaCsv}）。
     *
     * <p>三个参数都<b>原样存下</b>，不做防御性拷贝也不做归一——Node 的
     * {@code readWorkbook} / {@code readCsv} 就是把 {@code aoa.slice(1)} 直接挂上去的，
     * 多一层拷贝只会掩盖「同一份 rows 被两处共享」这类事实。
     *
     * @param name    表名；{@code null} 表示「没有 {@code name} 键」
     * @param headers 表头（第 1 行按列位置，已 trim）
     * @param rows    数据行（第 2 行起）；{@code null} 表示「没有 {@code rows} 键」
     * @return 表
     */
    public static VectorQaSheet of(String name, List<String> headers, List<List<JsonNode>> rows) {
        return new VectorQaSheet(name, headers, rows, null);
    }

    /**
     * 还原成 Node 的表对象，<b>键序与 workbook.js 的产物一致</b>
     * （{@code name} → {@code headers} → {@code rows}）。
     *
     * <p>{@code null} 的字段就是「没有这个键」，不会被写成 JSON {@code null}——
     * 这条与 {@link #fromJson} 的入参约定互为逆运算，D/C 段的逐字对拍靠它闭环。
     *
     * @return 表的 JSON 视图
     */
    public ObjectNode toJson() {
        ObjectNode node = Json.obj();
        if (name != null) {
            node.put("name", name);
        }
        ArrayNode headerNode = node.putArray("headers");
        headers.forEach(headerNode::add);
        if (rows != null) {
            ArrayNode rowNode = node.putArray("rows");
            for (List<JsonNode> row : rows) {
                ArrayNode cells = rowNode.addArray();
                row.forEach(cells::add);
            }
        }
        if (rowCount != null) {
            node.put("rowCount", rowCount.intValue());
        }
        return node;
    }

    /** {@code sheet.name}；spec 里没有这个键时是 {@code null}（不是空串）。 */
    public String name() {
        return name;
    }

    /** {@code sheet.headers}（第 1 行，按列位置）。 */
    public List<String> headers() {
        return headers;
    }

    /** {@code sheet.rows} 原样：<b>没有 {@code rows} 键时返回 {@code null}</b>。 */
    public List<List<JsonNode>> rows() {
        return rows;
    }

    /** {@code (sheet.rows || [])}：摘要形状的表（只有 {@code rowCount}）走这一支。 */
    public List<List<JsonNode>> rowsOrEmpty() {
        return rows == null ? List.of() : rows;
    }

    /** {@code sheet.rowCount}；spec 里没有这个键时是 {@code null}。 */
    public Integer rowCount() {
        return rowCount;
    }

    /**
     * {@code row[idx]}：{@code idx < 0} 或越界都折成 {@link MissingNode}
     * （JS 的 {@code undefined}），交给 {@link VectorQaTexts#cellText} 变空串。
     */
    public static JsonNode cellAt(List<JsonNode> row, int index) {
        if (row == null || index < 0 || index >= row.size()) {
            return MissingNode.getInstance();
        }
        JsonNode cell = row.get(index);
        return cell == null ? MissingNode.getInstance() : cell;
    }
}
