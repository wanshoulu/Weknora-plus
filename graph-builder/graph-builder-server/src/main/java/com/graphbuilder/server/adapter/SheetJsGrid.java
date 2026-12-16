package com.graphbuilder.server.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.text.JsNumbers;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;

import java.util.ArrayList;
import java.util.List;

/**
 * 一张表读回后的矩形：{@code null} 范围表示 SheetJS 的 {@code sheet['!ref'] == null}。
 *
 * <p>批次 2D-2 建（当时是 {@code PoiXlsxTextExtractor.Grid} 这个内部类），批次 V2b 提出来与
 * {@link PoiWorkbookReader} 共用——两条出口对 {@code !ref} 的依赖<b>完全一样</b>：
 * 范围决定行列数，范围内的空格子照样出一行一列。
 *
 * <p>四个出口：{@link #arrayOfArrays()} / {@link #toCsv(boolean)}（2D-2 的
 * {@code /parse-document}）与 {@link #headerStrings()} / {@link #rawRows()}（V2b 的
 * {@code readWorkbook}）。
 */
final class SheetJsGrid {

    private final SheetJsRange range;
    private final SheetJsCell[][] cells;
    private final int rows;
    private final int columns;

    private SheetJsGrid(SheetJsRange range, SheetJsCell[][] cells) {
        this.range = range;
        this.cells = cells;
        this.rows = cells.length;
        this.columns = rows == 0 ? 0 : cells[0].length;
    }

    static SheetJsGrid read(Sheet sheet, Workbook workbook) {
        SheetJsRange range = SheetJsRange.resolve(sheet);
        if (range == null) {
            return new SheetJsGrid(null, new SheetJsCell[0][0]);
        }
        int rows = range.endRow() - range.startRow() + 1;
        int columns = range.endColumn() - range.startColumn() + 1;
        SheetJsCell[][] cells = new SheetJsCell[rows][columns];
        for (int rowIndex = range.startRow(); rowIndex <= range.endRow(); rowIndex += 1) {
            Row row = sheet.getRow(rowIndex);
            if (row == null) {
                continue;
            }
            for (int columnIndex = range.startColumn(); columnIndex <= range.endColumn(); columnIndex += 1) {
                Cell source = row.getCell(columnIndex);
                if (source != null) {
                    cells[rowIndex - range.startRow()][columnIndex - range.startColumn()] =
                            SheetJsCell.of(source, workbook);
                }
            }
        }
        return new SheetJsGrid(range, cells);
    }

    /** {@code sheet_to_json(ws, {header:1, defval:''})} → 逐格 {@code String(v)}。 */
    ArrayNode arrayOfArrays() {
        ArrayNode aoa = Json.arr();
        for (int rowIndex = 0; rowIndex < rows; rowIndex += 1) {
            ArrayNode line = Json.arr();
            for (int columnIndex = 0; columnIndex < columns; columnIndex += 1) {
                line.add(SheetJsCell.rawValue(cells[rowIndex][columnIndex]));
            }
            aoa.add(line);
        }
        return aoa;
    }

    /** {@code XLSX.utils.sheet_to_csv(ws)}（默认参数）：行间单个 {@code \n}，无尾随换行，空行照出。 */
    String toCsv(boolean date1904) {
        if (range == null) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        for (int rowIndex = 0; rowIndex < rows; rowIndex += 1) {
            if (rowIndex > 0) {
                out.append('\n');
            }
            for (int columnIndex = 0; columnIndex < columns; columnIndex += 1) {
                if (columnIndex > 0) {
                    out.append(',');
                }
                out.append(csvText(cells[rowIndex][columnIndex], date1904));
            }
        }
        return out.toString();
    }

    /** {@code make_csv_row} 的逐格四分支。 */
    private static String csvText(SheetJsCell cell, boolean date1904) {
        if (cell == null || cell.value == null) {
            if (cell != null && cell.formula != null) {
                String formula = "=" + cell.formula;
                return formula.indexOf(',') >= 0 ? quote(formula) : formula;
            }
            return "";
        }
        String text = quoteIfNeeded(cell.formatted(date1904));
        // SheetJS 的怪癖：内容恰好是 ID 两个字母时无条件加引号（Excel 会把它认成列名）
        return "ID".equals(text) ? "\"ID\"" : text;
    }

    /** 含 {@code ,} / {@code \n} / {@code "} 才加引号——{@code \r} 刻意不在内，与 SheetJS 一致。 */
    private static String quoteIfNeeded(String text) {
        for (int index = 0; index < text.length(); index += 1) {
            char character = text.charAt(index);
            if (character == ',' || character == '\n' || character == '"') {
                return quote(text);
            }
        }
        return text;
    }

    private static String quote(String text) {
        return "\"" + text.replace("\"", "\"\"") + "\"";
    }

    // ══════════ V2b：readWorkbook 的出口（raw 默认 true，值**不**字符串化）══════════

    /**
     * {@code (aoa[0] || []).map(v => String(v).trim())}——{@code readWorkbook} 的表头。
     *
     * <p>三步都不能省：先取 <b>raw 值</b>（{@link SheetJsCell#rawValue}，不是渲染值），
     * 再做 JS 的 {@code String(v)}（数字走 {@link JsNumbers}；{@code #NULL!} 的 {@code null}
     * 得到字面量 {@code "null"} 而不是空串），最后 {@code .trim()}——而 JS 的 trim 吃
     * U+00A0 / U+FEFF 这些 JDK {@code String#trim} 不吃的字符，所以走
     * {@link JsonValues#jsTrim}。
     *
     * <p>⚠ 数据行<b>不 trim</b>（{@link #rawRows()} 原样返回）。这条不对称是 Node 的原文，
     * 不是笔误：{@code workbook.js} 只在表头那一次调了 {@code .trim()}。
     */
    List<String> headerStrings() {
        List<String> headers = new ArrayList<>();
        if (rows == 0) {
            return headers;
        }
        for (int column = 0; column < columns; column += 1) {
            headers.add(JsonValues.jsTrim(SheetJsCell.rawValue(cells[0][column])));
        }
        return headers;
    }

    /**
     * {@code aoa.slice(1)}——{@code readWorkbook} 的数据行，每格是 {@code make_json_row}
     * 在 {@code raw} 默认 true 下的产物（{@link SheetJsCell#rawNode}）。
     *
     * <p>行数恒等于范围行数减一：{@code defval} 有值时 {@code isempty} 永远是 false，
     * 而 {@code blankrows !== false} 也恒真 ⇒ 范围内的每一行都会进 AOA
     * （整行空格子的那一行是一整行 {@code ''}）。没有 {@code !ref} 时
     * {@code sheet_to_json} 第一行就短路返回 {@code []} ⇒ 这里是空列表。
     */
    List<List<JsonNode>> rawRows() {
        List<List<JsonNode>> out = new ArrayList<>();
        for (int row = 1; row < rows; row += 1) {
            List<JsonNode> line = new ArrayList<>(columns);
            for (int column = 0; column < columns; column += 1) {
                line.add(SheetJsCell.rawNode(cells[row][column]));
            }
            out.add(line);
        }
        return out;
    }
}
