package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 工作簿：Node {@code tools/vector-qa/workbook.js} 的 {@code { sheets }} 那层壳，
 * 外加它的两个纯函数 {@code summarizeSheets} / {@code getSheet}。
 *
 * <p>{@code workbook.js} 的四个导出在 Java 侧分成三处，是刻意的：
 * <table border="1">
 *   <caption>workbook.js → Java 落点</caption>
 *   <tr><th>Node 导出</th><th>Java 落点</th><th>批次</th></tr>
 *   <tr><td>{@code readCsv}</td><td>{@link VectorQaCsv#readCsv(byte[])}（纯文本 ⇒ 留在 core）</td><td>V2a</td></tr>
 *   <tr><td>{@code summarizeSheets}</td><td>{@link #summarizeSheets(VectorQaWorkbook)}</td><td>V2a</td></tr>
 *   <tr><td>{@code getSheet}</td><td>{@link #getSheet(VectorQaWorkbook, String)}</td><td>V2a</td></tr>
 *   <tr><td>{@code readWorkbook}</td><td>server 侧的 {@code WorkbookReader} SPI（要 POI）</td><td>V2b</td></tr>
 * </table>
 *
 * <p>{@code summarizeSheets} / {@code getSheet} 做成<b>静态方法</b>而不是实例方法，
 * 就是为了能把「workbook 本身是 {@code null}」和「{@code workbook.sheets} 不存在」这两种
 * Node 侧的 TypeError 分开表达——实例方法在 {@code null} 上根本调不起来，
 * golden 里那四条 throws 用例（{@code summarizeSheetsNullWorkbookThrows} /
 * {@code summarizeSheetsMissingSheetsThrows} / {@code getSheetNullWorkbookThrows} /
 * {@code getSheetMissingSheetsThrows}）也就对不上了。
 */
public final class VectorQaWorkbook {

    private final List<VectorQaSheet> sheets;

    /**
     * @param sheets 表清单；{@code null} 对应 Node 的 {@code workbook.sheets === undefined}
     *               （读的时候抛 NPE，与 Node 抛 TypeError 同位）
     */
    public VectorQaWorkbook(List<VectorQaSheet> sheets) {
        this.sheets = sheets;
    }

    /** 单表工作簿（CSV 通道永远只有这一张 {@code Sheet1}）。 */
    public static VectorQaWorkbook ofSingle(VectorQaSheet sheet) {
        List<VectorQaSheet> list = new ArrayList<>();
        list.add(sheet);
        return new VectorQaWorkbook(list);
    }

    /** {@code workbook.sheets} 原样，可能是 {@code null}。 */
    public List<VectorQaSheet> sheets() {
        return sheets;
    }

    /**
     * {@code workbook.sheets.map(s => ({name: s.name, headers: s.headers.filter(Boolean),
     * rowCount: s.rows.length}))}。
     *
     * <p>三处要命的口径：
     * <ul>
     *   <li>产物<b>没有 {@code rows} 键</b>，只有 {@code rowCount}——所以把摘要<b>喂回</b>本方法
     *       会抛（{@code s.rows.length} 读不到），golden 用
     *       {@code summarizeSheetsWithoutRowsKeyThrows} 钉住这条；</li>
     *   <li>{@code headers.filter(Boolean)} 吃掉空串表头（{@code readCsv} 把第 1 行
     *       {@code String(v).trim()} 之后，空白列就成了 {@code ''}）；</li>
     *   <li>键序恒为 {@code name} → {@code headers} → {@code rowCount}；但 {@code s.name} 是
     *       {@code undefined} 时 {@code JSON.stringify} 会把 {@code name} 这个键<b>整个丢掉</b>
     *       （不是落成 {@code null}），所以 {@link VectorQaSheet#name()} 为 {@code null} 时这里也不写。
     *       ⚠ 这与 {@code Object.keys} 的结论相反——键<b>在</b>对象上，只是<b>不进</b> JSON。</li>
     * </ul>
     *
     * @param workbook 工作簿；{@code null} 时抛 NPE（Node: TypeError）
     * @return 摘要数组
     */
    public static ArrayNode summarizeSheets(VectorQaWorkbook workbook) {
        ArrayNode out = Json.arr();
        for (VectorQaSheet sheet : workbook.sheets()) {
            ObjectNode entry = Json.obj();
            // ⚠ 表没有 name 键时不能写成 JSON null：Node 的 { name: undefined, … } 经
            // JSON.stringify 会**整个丢掉这个键**（undefined 不落 JSON），写成 null 就是分叉
            if (sheet.name() != null) {
                entry.put("name", sheet.name());
            }
            ArrayNode headers = entry.putArray("headers");
            for (String header : sheet.headers()) {
                if (header != null && !header.isEmpty()) {
                    headers.add(header);
                }
            }
            entry.put("rowCount", sheet.rows().size());
            out.add(entry);
        }
        return out;
    }

    /**
     * {@code workbook.sheets.find(s => s.name === name) || null}。
     *
     * <p>{@code ===} 在两侧都是 {@code undefined} 时成立 ⇒ Java 用 {@link Objects#equals}
     * 且 {@code name} 允许为 {@code null}（golden 的
     * {@code getSheetUndefinedNameMatchesUndefinedQuery} 钉的就是这条：
     * 一张<b>没有 {@code name} 键</b>的表能被 {@code getSheet(wb, undefined)} 找到）。
     * 重名取<b>第一个</b>（{@code find} 语义）；找不到返回 {@code null} 而不是抛。
     *
     * @param workbook 工作簿；{@code null} 时抛 NPE（Node: TypeError）
     * @param name     表名；{@code null} 对应 JS 的 {@code undefined}
     * @return 命中的表，或 {@code null}
     */
    public static VectorQaSheet getSheet(VectorQaWorkbook workbook, String name) {
        for (VectorQaSheet sheet : workbook.sheets()) {
            if (Objects.equals(sheet.name(), name)) {
                return sheet;
            }
        }
        return null;
    }

    /**
     * 还原成 Node 的 {@code { sheets }}，键序与 {@code readCsv} / {@code readWorkbook} 的产物一致。
     *
     * <p>{@code sheets} 为 {@code null} 时<b>不写这个键</b>（{@code JSON.stringify} 丢掉
     * {@code undefined}），与 {@link #summarizeSheets} 对 {@code name} 的处理是同一条口径。
     */
    public ObjectNode toJson() {
        ObjectNode node = Json.obj();
        if (sheets != null) {
            ArrayNode array = node.putArray("sheets");
            sheets.forEach(sheet -> array.add(sheet.toJson()));
        }
        return node;
    }

    @Override
    public String toString() {
        return "VectorQaWorkbook{sheets=" + (sheets == null ? "null" : sheets.size()) + "}";
    }
}
