package com.graphbuilder.server.adapter;

import com.graphbuilder.core.vectorqa.VectorQaBinaryFormats;
import com.graphbuilder.core.vectorqa.VectorQaSheet;
import com.graphbuilder.core.vectorqa.VectorQaTextFormatException;
import com.graphbuilder.core.vectorqa.VectorQaWorkbook;
import com.graphbuilder.server.spi.WorkbookReader;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * {@link WorkbookReader} 的默认实现：Apache POI 读字节，取值口径<b>完全照 SheetJS 的
 * {@code sheet_to_json(ws, {header:1, defval:''})}</b>（{@code raw} 走默认 ⇒ true）。
 *
 * <p>对应 Node {@code tools/vector-qa/workbook.js:11-18}：
 * <pre>
 *   const wb = XLSX.read(buffer, { type: 'buffer' });          // 没开 cellDates，日期仍是序列号
 *   wb.SheetNames.map(name =&gt; {
 *     const aoa = XLSX.utils.sheet_to_json(wb.Sheets[name], { header: 1, defval: '' });
 *     return { name, headers: (aoa[0] || []).map(v =&gt; String(v).trim()), rows: aoa.slice(1) };
 *   })
 * </pre>
 *
 * <h2>与 {@link PoiXlsxTextExtractor} 的分工</h2>
 * 两者共用 {@link SheetJsGrid}（范围解析 + 单元建模），但<b>取值口径相反</b>：
 * <ul>
 *   <li>{@code /parse-document} 要<b>渲染值</b>（{@code sheet_to_csv} 的 {@code cell.w}，走 SSF），
 *       因为那是给人看的预览文本；</li>
 *   <li>{@code readWorkbook} 要<b>原始值</b>（{@code cell.v}），因为 vector-qa 要按
 *       {@code typeof} 判「数值型 ID 可能已丢前导零」，也要让日期保持序列号
 *       （{@code 45306.33383101852}）以便后续按数值比较。</li>
 * </ul>
 * 于是 {@code numFmt} 在本类<b>完全不参与</b>：{@code date1904}、显式 {@code z}、内建格式号
 * 一律不影响产物（golden 的 {@code readWorkbookDateSerialNotFormatted} /
 * {@code readWorkbookSampleDate1904KeepsSerial} 钉住）。这也是本类<b>不需要</b>
 * {@code SheetJsFormat} 的原因。
 *
 * <h2>首字节分发</h2>
 * Node 的 {@code XLSX.read(buffer, …)} 会按<b>原始字节</b>把输入分发给十几个格式解析器
 * （{@link VectorQaBinaryFormats}）。其中三支是「POI 能接手」的：
 * {@code zip}（xlsx）/ {@code cfb}（老 .xls）/ {@code biff}（裸 BIFF 流）。
 *
 * <p>其余支 SheetJS 会回落到 DSV / HTML / XLML / UTF-16 并<b>成功返回</b>（而且带类型猜测：
 * {@code "1"} → 数字、{@code "TRUE"} → 布尔），Java 侧刻意<b>没有</b>移植，改为抛
 * {@link VectorQaTextFormatException}。这不是漏移植：{@code routes/vector-qa.js} 的
 * {@code parseTable} 在调 {@code readWorkbook} 之前就用 {@code XLSX_MAGIC}（{@code 50 4B 03 04}）
 * 把非 zip 字节挡掉了 ⇒ 那些支在生产上不可达。golden 的 B3 组照实记了 Node 的产物，
 * 两侧同时断言（台账 #230，与 #226 同法）。
 *
 * <h2>已知简化</h2>
 * <ul>
 *   <li>只保证 xlsx / xls：{@code zip} 支里若装的是 xlsb / ods，POI 自己会抛，
 *       与 Node 抛 {@code Could not find workbook} 同位（都是「容器不对」）。</li>
 *   <li>数组公式域（SheetJS 的 {@code cell.F}）不建模：它只影响 CSV 出口的
 *       {@code val.f != null && !val.F} 分支，而该分支在默认读回参数下本就不可达。</li>
 * </ul>
 */
public final class PoiWorkbookReader implements WorkbookReader {

    @Override
    public VectorQaWorkbook read(byte[] content) {
        // Node: XLSX.read(null) 在 firstbyte 里读 null[0] ⇒ TypeError，Java 对位成 NPE
        Objects.requireNonNull(content, "content");
        String label = VectorQaBinaryFormats.labelOf(content);
        if (!VectorQaBinaryFormats.isPoiReadable(label)) {
            throw new VectorQaTextFormatException(label,
                    "上传的文件不是 xlsx（按内容它属于 " + label + " 格式，这条通道没有移植）");
        }
        try (Workbook workbook = WorkbookFactory.create(new ByteArrayInputStream(content))) {
            List<VectorQaSheet> sheets = new ArrayList<>();
            int count = workbook.getNumberOfSheets();
            for (int index = 0; index < count; index += 1) {
                SheetJsGrid grid = SheetJsGrid.read(workbook.getSheetAt(index), workbook);
                // 表名原样：SheetJS 不 trim、不去空格（golden readWorkbookMultiSheetOrderAndNames）
                sheets.add(VectorQaSheet.of(workbook.getSheetName(index),
                        grid.headerStrings(), grid.rawRows()));
            }
            return new VectorQaWorkbook(sheets);
        } catch (IOException error) {
            // Node 侧是裸 throw（「Unsupported ZIP file」/「Could not find workbook」都是库措辞）
            // ⇒ 路由统一渲染成「文件解析失败：<message>」，这里同样抛运行时异常即可
            throw new UncheckedIOException("工作簿解析失败", error);
        }
    }
}
