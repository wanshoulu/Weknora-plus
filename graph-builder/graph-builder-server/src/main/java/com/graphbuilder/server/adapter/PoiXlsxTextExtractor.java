package com.graphbuilder.server.adapter;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.source.DocumentParse;
import com.graphbuilder.server.spi.DocumentTextExtractor;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.CTWorkbook;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;

/**
 * xlsx / xls 的默认解码适配器：Apache POI 读字节，渲染口径**完全照 SheetJS**。
 *
 * <p>对应 {@code routes/org-graph.js:674-698}：
 * <pre>
 *   workbook = XLSX.read(buf, {type:'buffer'})        // 没开 cellDates，日期仍是序列号
 *   每张表：aoa = sheet_to_json(ws, {header:1, defval:''})   // 原始值，不是渲染值
 *           parts.push('## Sheet: ' + name + '\n' + sheet_to_csv(ws))  // 渲染值
 *   format = 'xlsx'; text = parts.join('\n\n')
 * </pre>
 * 一张表要出**两种**取值：{@code sheets[].data} 走原始值（{@code raw:true} → {@code cell.v}），
 * {@code text} 里的 CSV 走渲染值（{@code cell.w}）。两者混用会同时坏掉 ID 直连建树与前端预览。
 *
 * <h2>为什么不用 POI 的 DataFormatter</h2>
 * {@code cell.w} 由 SheetJS 的 SSF 引擎算出，与 POI {@code DataFormatter} 实测在 1558 组语料上
 * 有 40.37% 不一致、完全干净的格式数为 0（见 docs/03-parity-testing.md §7）。所以渲染改走
 * {@link com.graphbuilder.core.text.SheetJsFormat}——SSF 的逐行移植，9295 行 golden 零差异。POI 在这里只当**容器与字节解析器**。
 *
 * <h2>与 SheetJS 逐条对齐的读回细节</h2>
 * <ul>
 *   <li><b>范围</b>：xlsx 优先 {@code <dimension>}，且只有 {@code parse_ws_xml_dim} 的四条检查
 *       （{@code s.r<=e.r && s.c<=e.c && s.r>=0 && s.c>=0}）都过才采纳；否则退回「实际出现过的
 *       单元格的包围盒」（{@code refguess}）。范围<b>驱动</b>行列数：范围内的空格子照样出一列，
 *       所以行长恒等于 {@code e.c-s.c+1}。</li>
 *   <li><b>空白格</b>：{@code sheetStubs} 默认关闭 → SheetJS 根本不存空白格，读回后是
 *       {@code undefined}，AOA 落 {@code defval:''}、CSV 落空串。POI 会把它们报成
 *       {@link org.apache.poi.ss.usermodel.CellType#BLANK}，这里一律映射成「不存在」，两条出口的结果因此一致。</li>
 *   <li><b>只有 {@code <f>} 没有 {@code <v>} 的公式格</b>：SheetJS 先把 {@code p.v} 置 0，
 *       随后 {@code p.v == ""} 命中（JS 里 {@code 0 == ""} 为真）整格丢弃。POI 反而报成
 *       FORMULA + cached NUMERIC + 值 0，得直接看 CT 上有没有 {@code <v>}——
 *       否则 CSV 会多出一个 SheetJS 没有的 {@code 0}（见 {@link SheetJsCell#formulaWithoutCachedValue}）。</li>
 *   <li><b>错误格</b>：{@code t:'e'}，{@code v} 是 OOXML 错误码、{@code w} 是文件里的字面量。
 *       CSV 直接用 {@code w}；AOA 走 {@code v = (v == 0 ? null : undefined)} → 只有
 *       {@code #NULL!}（码 0）出 JSON {@code null}（路由再 {@code String(null)} 成 {@code "null"}），
 *       其余错误码落 {@code defval:''}。POI 的 {@code FormulaError} 枚举缺 {@code #GETTING_DATA}，
 *       所以 xlsx 侧取 {@code getErrorCellString()} 而不是 {@code getErrorCellValue()}。</li>
 *   <li><b>隐藏行列</b>：路由没传 {@code skipHidden} → 隐藏行列<b>照样进结果</b>。POI 恰好提供了
 *       「跳过隐藏行」的 API，这里刻意不用。</li>
 *   <li><b>numFmt</b>：文件显式声明的（styles.xml 的 {@code <numFmts>}）用声明值，
 *       否则传 {@code null} 让 {@link com.graphbuilder.core.text.SheetJsFormat} 用<b>它自己的</b>内建表——POI 的内建表与
 *       SheetJS 不完全一致（id 47：POI {@code mm:ss.0} vs SheetJS {@code mmss.0}）。</li>
 * </ul>
 *
 * <p>单元格建模（{@link SheetJsCell} / {@link SheetJsRange} / {@link SheetJsGrid}）在批次 V2b
 * 被提成同包下的独立类，与 vector-qa 的 {@link PoiWorkbookReader} 共用一份——两条出口对
 * {@code !ref} 与「只有 {@code <f>} 没有 {@code <v>}」的依赖是完全一样的，各写一遍必然分叉。
 * 本类因此只剩「装配 + date1904」两件事。
 *
 * <h2>已知简化</h2>
 * <ul>
 *   <li>BIFF8（{@code .xls}）的 1904 纪元不建模：DATEMODE 记录 POI 没有公开访问器，
 *       现实语料的 .xls 一律 1900。xlsx 的 {@code date1904} 已全链路打通。</li>
 *   <li>数组公式域（SheetJS 的 {@code cell.F}）不建模：它只影响 CSV 的
 *       {@code val.f != null && !val.F} 分支，而该分支在默认读回参数下（空白格不存）本就不可达。</li>
 *   <li>扩展名 {@code .xls} 也报 {@code format:"xlsx"}——这是 Node 侧的原样行为，不是笔误。</li>
 * </ul>
 */
public final class PoiXlsxTextExtractor implements DocumentTextExtractor {

    private static final String FORMAT = "xlsx";

    @Override
    public boolean supports(String extension) {
        return "xlsx".equals(extension) || "xls".equals(extension);
    }

    @Override
    public Extracted extract(byte[] content, String extension) {
        try (Workbook workbook = WorkbookFactory.create(new ByteArrayInputStream(content))) {
            boolean date1904 = isDate1904(workbook);
            ArrayNode sheets = Json.arr();
            StringBuilder text = new StringBuilder();
            int count = workbook.getNumberOfSheets();
            for (int index = 0; index < count; index += 1) {
                String name = workbook.getSheetName(index);
                SheetJsGrid grid = SheetJsGrid.read(workbook.getSheetAt(index), workbook);
                sheets.add(DocumentParse.sheetEntry(name, grid.arrayOfArrays()));
                if (index > 0) {
                    text.append("\n\n");
                }
                text.append("## Sheet: ").append(name).append('\n').append(grid.toCsv(date1904));
            }
            return new Extracted(text.toString(), FORMAT, sheets);
        } catch (IOException error) {
            // Node 侧是裸 throw → 路由统一渲染 500 ORG_GRAPH_ERROR；这里同样抛运行时异常即可
            throw new UncheckedIOException("工作簿解析失败", error);
        }
    }

    /** xlsx 读 {@code workbookPr/@date1904}；BIFF8 见类注释的已知简化。 */
    private static boolean isDate1904(Workbook workbook) {
        if (!(workbook instanceof XSSFWorkbook xssf)) {
            return false;
        }
        CTWorkbook properties = xssf.getCTWorkbook();
        // XmlBeans 已经把 date1904 的联合类型（boolean | "1"/"true"/"TRUE"）收敛成 boolean，
        // 与 SheetJS 的 parsexmlbool 同口径
        return properties.isSetWorkbookPr() && properties.getWorkbookPr().isSetDate1904()
                && properties.getWorkbookPr().getDate1904();
    }
}
