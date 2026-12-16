package com.graphbuilder.server.adapter;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.CTSheetDimension;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.CTWorksheet;

/**
 * {@code sheet['!ref']} 的等价物：四个下标都是闭区间、零基。
 *
 * <p>范围<b>决定</b>输出形状，而不是「有哪些格子就出多少」：{@code A1:C4} 里的空行空列
 * 照样各出一行一列。这一点与 {@link SheetJsCell#of} 返回 {@code null} 的空洞合起来，
 * 才复现出 {@code sheet_to_json(header:1, defval:'')} 的等长矩形。
 */
record SheetJsRange(int startRow, int startColumn, int endRow, int endColumn) {

    static SheetJsRange resolve(Sheet sheet) {
        if (sheet instanceof XSSFSheet xssf) {
            SheetJsRange declared = dimension(xssf);
            if (declared != null) {
                return declared;
            }
        }
        return guess(sheet);
    }

    /**
     * {@code <dimension ref="A1:C4"/>}；缺失或非法（{@code parse_ws_xml_dim} 不采纳）时返回 null。
     *
     * <p>⚠ <b>单格 ref 一律不采纳</b>——这是 SheetJS 的一条硬口径，不是简化：它抽 ref 用的正则是
     * {@code var dimregex = /"(\w*:\w*)"/}（<b>要求引号里有冒号</b>），而且只在
     * {@code data1.slice(ridx, ridx+50)} 这 50 个字符的窗口里找。于是 {@code <dimension ref="A1"/>}
     * 匹配不上 ⇒ {@code parse_ws_xml_dim} 根本不被调用 ⇒ {@code !ref} 保持 {@code undefined}
     * ⇒ {@code sheet_to_json} 第一行就短路返回 {@code []}（表头是 {@code []} 而不是 {@code [""]}）。
     *
     * <p>这条为什么以前没被发现：{@code SheetJS.write} 给<b>没有格子的表</b>写的正是
     * {@code <dimension ref="A1"/>} + 自闭合的 {@code <sheetData/>}（自闭合又让
     * {@code sheetdataregex} 匹配不上 ⇒ {@code refguess} 停在初值 ⇒ 也不会补 {@code !ref}），
     * 而 2D-2 的 {@code /parse-document} 出口把「1×1 全空」与「零行」压成了同一个产物
     * （{@code sheetEntry} 会把表头行从 {@code data} 里切掉、又把空表头过滤光），
     * 于是差异被<b>掩盖</b>了。V2b 的 {@code readWorkbook} 直接暴露 AOA，才把它照出来
     * （golden 的 {@code readWorkbookSheetWithoutRefHasNoHeaders} 与
     * {@code readWorkbookSampleEdge} 的「空表」）。台账 #232。
     *
     * <p>{@code ref} 里带冒号时，50 字符窗口内的第一个 {@code "x:y"} 就是 ref 本身，
     * 所以「有冒号才采纳」与 SheetJS 的行为在真实文件上一致。
     */
    private static SheetJsRange dimension(XSSFSheet sheet) {
        CTWorksheet worksheet = sheet.getCTWorksheet();
        if (!worksheet.isSetDimension()) {
            return null;
        }
        CTSheetDimension dimension = worksheet.getDimension();
        // ref 在 schema 里是必需属性，XmlBeans 因此没有 isSetRef()；缺失时 getRef() 给 null
        String reference = dimension.getRef();
        return reference == null || reference.indexOf(':') < 0 ? null : decode(reference);
    }

    /**
     * {@code safe_decode_range} + {@code parse_ws_xml_dim} 的合法性检查。
     *
     * <p>解码规则很宽松（非法字符直接停在原地），所以照抄而不是用正则：
     * 列段是 26 进制且<b>不含</b>数字，行段是 10 进制；没有 {@code ':'} 时退化成单格范围。
     * 检查只看 {@code s.r<=e.r && s.c<=e.c && s.r>=0 && s.c>=0}——{@code e} 的负值<b>不</b>拦。
     */
    private static SheetJsRange decode(String reference) {
        if (reference == null || reference.isEmpty()) {
            return null;
        }
        int length = reference.length();
        int index = 0;
        int digits = 0;
        int character = 0;
        for (; index < length; index += 1) {
            character = reference.charAt(index) - 64;
            if (character < 1 || character > 26) {
                break;
            }
            digits = 26 * digits + character;
        }
        int startColumn = digits - 1;
        digits = 0;
        for (; index < length; index += 1) {
            character = reference.charAt(index) - 48;
            if (character < 0 || character > 9) {
                break;
            }
            digits = 10 * digits + character;
        }
        int startRow = digits - 1;
        if (index >= length || character != 10) {
            return accept(startRow, startColumn, startRow, startColumn);
        }
        index += 1;
        digits = 0;
        for (; index < length; index += 1) {
            character = reference.charAt(index) - 64;
            if (character < 1 || character > 26) {
                break;
            }
            digits = 26 * digits + character;
        }
        int endColumn = digits - 1;
        digits = 0;
        for (; index < length; index += 1) {
            character = reference.charAt(index) - 48;
            if (character < 0 || character > 9) {
                break;
            }
            digits = 10 * digits + character;
        }
        return accept(startRow, startColumn, digits - 1, endColumn);
    }

    private static SheetJsRange accept(int startRow, int startColumn, int endRow, int endColumn) {
        if (startRow > endRow || startColumn > endColumn || startRow < 0 || startColumn < 0) {
            return null;
        }
        return new SheetJsRange(startRow, startColumn, endRow, endColumn);
    }

    /**
     * 没有可用的 {@code <dimension>} 时按实际格子取包围盒，对应 SheetJS 的 {@code refguess}
     * （xlsx 初值 {@code {s:{r:2000000,c:2000000},e:{r:0,c:0}}}，只有 {@code e>=s} 才落 {@code !ref}）。
     * 一个格子都没有 → 没有 {@code !ref} → {@code sheet_to_json} 返 {@code []}、{@code sheet_to_csv} 返 {@code ""}。
     */
    private static SheetJsRange guess(Sheet sheet) {
        int startRow = Integer.MAX_VALUE;
        int startColumn = Integer.MAX_VALUE;
        int endRow = -1;
        int endColumn = -1;
        for (Row row : sheet) {
            for (Cell cell : row) {
                if (!SheetJsCell.exists(cell)) {
                    continue;
                }
                startRow = Math.min(startRow, cell.getRowIndex());
                startColumn = Math.min(startColumn, cell.getColumnIndex());
                endRow = Math.max(endRow, cell.getRowIndex());
                endColumn = Math.max(endColumn, cell.getColumnIndex());
            }
        }
        if (endRow < startRow || endColumn < startColumn) {
            return null;
        }
        return new SheetJsRange(startRow, startColumn, endRow, endColumn);
    }
}
