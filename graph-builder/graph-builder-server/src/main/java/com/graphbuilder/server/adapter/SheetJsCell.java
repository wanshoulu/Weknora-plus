package com.graphbuilder.server.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.text.JsNumbers;
import com.graphbuilder.core.text.SheetJsFormat;
import org.apache.poi.ss.usermodel.BuiltinFormats;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFCell;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.CTCell;

/**
 * SheetJS 单元格对象 {@code {t, v, f, XF.numFmtId, z}} 的等价物——批次 2D-2 建、批次 V2b 从
 * {@link PoiXlsxTextExtractor} 里提出来共用（提出来时<b>一行语义都没改</b>，只改了可见性与类名）。
 *
 * <p>三个使用者，各要一种取值口径：
 * <table border="1">
 *   <caption>同一个格子、三种出口</caption>
 *   <tr><th>出口</th><th>对应 SheetJS</th><th>用在哪</th></tr>
 *   <tr><td>{@link #formatted(boolean)}</td><td>{@code cell.w}（SSF 渲染值）</td>
 *       <td>2D-2 的 {@code sheet_to_csv} ⇒ {@code /parse-document} 的 {@code text}</td></tr>
 *   <tr><td>{@link #rawValue(SheetJsCell)}</td><td>{@code String(v)}（原始值再字符串化）</td>
 *       <td>2D-2 的 {@code sheet_to_json} + 路由的 {@code String(v)} ⇒ {@code sheets[].data}</td></tr>
 *   <tr><td>{@link #rawNode(SheetJsCell)}</td><td>{@code v} 原样（{@code raw} 默认 true）</td>
 *       <td>V2b 的 {@code readWorkbook} ⇒ 数字仍是 JSON 数字、布尔仍是布尔</td></tr>
 * </table>
 *
 * <p>⚠ 后两个看着像，其实差一层：{@code rawValue} 给<b>字符串</b>（因为路由紧接着做了
 * {@code String(v)}），{@code rawNode} 给<b>节点</b>（因为 vector-qa 的 {@code readWorkbook}
 * 不做那一步，前端要按 {@code typeof} 判「数值型 ID 可能丢了前导零」）。
 * 表头那一行两者会<b>同时</b>用到：{@code headers} 是 {@code String(rawV).trim()}。
 */
/**
 * SheetJS 单元格对象 {@code {t, v, f, XF.numFmtId, z}} 的等价物，只留路由用得上的字段。
 *
 * <p>{@link #of} 对「SheetJS 读回后根本不存在」的格子返回 {@code null}，
 * 这样 {@link SheetJsGrid} 的矩阵空洞与 SheetJS 的稀疏对象一一对应。
 */
final class SheetJsCell {

    final char type;
    final Object value;
    final String formula;
    private final int formatId;
    private final String declaredFormat;

    private SheetJsCell(char type, Object value, String formula, int formatId, String declaredFormat) {
        this.type = type;
        this.value = value;
        this.formula = formula;
        this.formatId = formatId;
        this.declaredFormat = declaredFormat;
    }

    static SheetJsCell of(Cell source, Workbook workbook) {
        CellType type = source.getCellType();
        String formula = null;
        if (type == CellType.FORMULA) {
            if (formulaWithoutCachedValue(source)) {
                return null;
            }
            formula = source.getCellFormula();
            type = source.getCachedFormulaResultType();
        }
        CellStyle style = source.getCellStyle();
        int formatId = style == null ? 0 : style.getDataFormat() & 0xFFFF;
        String declared = formatId == 0 ? null : declaredFormat(workbook, style, (short) formatId);
        return switch (type) {
            case STRING -> {
                String text = source.getRichStringCellValue() == null
                        ? null : source.getRichStringCellValue().getString();
                yield text == null ? null : new SheetJsCell('s', text, formula, formatId, declared);
            }
            // 不用 getDateCellValue：路由没开 cellDates，日期在 SheetJS 里就是序列号 t:'n'
            case NUMERIC -> new SheetJsCell('n', source.getNumericCellValue(), formula, formatId, declared);
            case BOOLEAN -> new SheetJsCell('b', source.getBooleanCellValue(), formula, formatId, declared);
            case ERROR -> new SheetJsCell('e', errorText(source), formula, formatId, declared);
            default -> null;
        };
    }

    /**
     * 「只有 {@code <f>} 没有缓存值」的公式格，SheetJS 读回后<b>整格丢弃</b>。
     *
     * <p>丢弃的路径很绕，但必须对上，否则 CSV 会多出一个 SheetJS 没有的 {@code =NA()}：
     * {@code parse_ws_xml_cell} 见到 {@code tag.t == null && p.v === undefined} 且有 {@code p.f}
     * 时先补 {@code p.v = 0; p.t = "n"}，紧接着的 {@code case 'n'} 判的是
     * {@code p.v == "" || p.v == null}——JS 里 {@code 0 == ""} 为<b>真</b>，于是
     * {@code !sheetStubs} 分支 {@code continue}，格子压根不进 sheet 对象。
     *
     * <p>POI 对同一个格子给的是 FORMULA + cached NUMERIC + 值 0（{@code isSetV()} 为假时
     * {@code getCachedFormulaResultType()} 落到默认的 NUMERIC），所以要直接看 CT 上有没有
     * {@code <v>} 与 {@code t} 属性；BIFF 侧没有 CT，退回 cached BLANK 的判断。
     */
    private static boolean formulaWithoutCachedValue(Cell source) {
        CellType cached = source.getCachedFormulaResultType();
        if (cached == CellType.BLANK || cached == CellType._NONE) {
            return true;
        }
        if (source instanceof XSSFCell xssf) {
            CTCell cell = xssf.getCTCell();
            return !cell.isSetV() && !cell.isSetT();
        }
        return false;
    }

    /**
     * SheetJS 把文件里的错误<b>字面量</b>放进 {@code p.w}、把 {@code RBErr} 查出的码放进
     * {@code p.v}；POI 反过来只给码。xlsx 侧直接取字面量：{@code XSSFCell.getErrorCellValue()}
     * 对 {@code #GETTING_DATA}（0x2B）会抛 {@code IllegalArgumentException}（{@code FormulaError}
     * 枚举里没有它），而 SheetJS 认这个码。BIFF 才需要用码去查 {@link SheetJsFormat#errorText}。
     */
    private static String errorText(Cell source) {
        if (source instanceof XSSFCell xssf) {
            return xssf.getErrorCellString();
        }
        String text = SheetJsFormat.errorText(source.getErrorCellValue() & 0xFF);
        return text == null ? "" : text;
    }

    /** SheetJS 读回后是否存在这个格子（用于 refguess 的包围盒）。 */
    static boolean exists(Cell source) {
        CellType type = source.getCellType();
        if (type == CellType.BLANK || type == CellType._NONE) {
            return false;
        }
        return type != CellType.FORMULA || !formulaWithoutCachedValue(source);
    }

    /** {@code cell.w}：CSV 通道用的渲染值。 */
    String formatted(boolean date1904) {
        if (type == 'e') {
            // safe_format 里错误格走的是 p.w = p.w || BErr[p.v]：w 在读回时就定成文件里的字面量，
            // 不再过格式串，所以这里直接返回建模时存下的那个字符串
            return (String) value;
        }
        return SheetJsFormat.safeFormat(type, value, formatId, declaredFormat, date1904);
    }

    /**
     * {@code sheet_to_json(header:1, defval:'')} 之后路由再做的那次 {@code String(v)}。
     *
     * <p>刻意<b>预字符串化</b>成 TextNode 再交给 {@link com.graphbuilder.core.source.DocumentParse#sheetEntry}：
     * 数值节点会走 {@code Json.numberText}，而它用的是 JDK 的 {@code Double.toString}，
     * 与 JS 的 {@code String(v)} 在 {@code ≥1e21} / {@code <1e-6} 上写法不同。
     */
    static String rawValue(SheetJsCell cell) {
        if (cell == null) {
            return "";
        }
        return switch (cell.type) {
            case 'n' -> JsNumbers.toString((Double) cell.value);
            case 'b' -> Boolean.TRUE.equals(cell.value) ? "true" : "false";
            // make_json_row：case 'e' 时 v = (v == 0 ? null : undefined)。只有 #NULL!（码 0）
            // 落 JSON null（路由再 String(null) 成 "null"），其余错误码落 defval ''；
            // 文件里写了 SheetJS 不认识的错误串时 p.v 是 undefined，undefined == 0 为假，同样落 ''
            case 'e' -> "#NULL!".equals(cell.value) ? "null" : "";
            case 's' -> cell.value == null ? "" : (String) cell.value;
            default -> "";
        };
    }

    /**
     * 文件<b>显式声明</b>的 numFmt 才用声明值，否则返回 {@code null} 交给
     * {@link SheetJsFormat} 的内建表——POI 的内建表与 SheetJS 的不完全一致。
     */
    private static String declaredFormat(Workbook workbook, CellStyle style, short formatId) {
        if (workbook instanceof XSSFWorkbook xssf) {
            // StylesTable 只收录 styles.xml 的 <numFmts>，未声明的内建 id 返回 null
            return xssf.getStylesSource().getNumberFormatAt(formatId);
        }
        String declared = style.getDataFormatString();
        if (declared == null || declared.isEmpty()) {
            return null;
        }
        return declared.equals(BuiltinFormats.getBuiltinFormat(formatId)) ? null : declared;
    }

    /**
     * {@code make_json_row} 在 {@code raw} 默认 true 下的取值，直接给 JSON 节点
     * （批次 V2b 的 {@code readWorkbook} 通道）。
     *
     * <p>逐条对位 {@code make_json_row}：
     * <ul>
     *   <li>格子不存在（{@code val === undefined || val.t === undefined}）⇒ {@code defval}
     *       ⇒ 空串。<b>这条不动 {@code isempty}</b>，但 {@code blankrows !== false} 恒真，
     *       所以整行空的照样进 AOA；</li>
     *   <li>{@code 'e'} ⇒ {@code v = (v == 0 ? null : undefined)}：只有 {@code #NULL!}（码 0）
     *       落 JSON {@code null}；其余错误码 {@code v == null} 成立但 {@code v !== null}
     *       ⇒ 走 {@code defval} 落空串；</li>
     *   <li>{@code 'n'} ⇒ 数值原样。<b>{@code NaN} 是个坑</b>：{@code NaN == null} 为假
     *       ⇒ 不进 defval 分支，而是原样塞进 row，再由 {@code JSON.stringify} 写成 {@code null}
     *       （{@link Json#jsNumber} 对非有限值正是返回 {@code NullNode}）；</li>
     *   <li>{@code 'b'} ⇒ JSON 布尔；{@code 's'} ⇒ JSON 字符串。</li>
     * </ul>
     *
     * <p>⚠ 表头那一行<b>不能</b>用本方法：{@code String(null)} 是 {@code "null"}，
     * 而 JSON 里是 {@code null}——两者只在 {@link #rawValue} 那条路上同形。
     */
    static JsonNode rawNode(SheetJsCell cell) {
        if (cell == null) {
            return TextNode.valueOf("");
        }
        return switch (cell.type) {
            case 'n' -> Json.jsNumber((Double) cell.value);
            case 'b' -> BooleanNode.valueOf(Boolean.TRUE.equals(cell.value));
            case 'e' -> "#NULL!".equals(cell.value) ? NullNode.getInstance() : TextNode.valueOf("");
            case 's' -> TextNode.valueOf(cell.value == null ? "" : (String) cell.value);
            default -> TextNode.valueOf("");
        };
    }
}
