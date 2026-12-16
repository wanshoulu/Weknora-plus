package com.graphbuilder.server.spi;

import com.graphbuilder.core.vectorqa.VectorQaWorkbook;

/**
 * 工作簿解码 SPI（vector-qa）：xlsx / xls 字节 → {@code { sheets: [{ name, headers, rows }] }}。
 *
 * <p>对应 Node {@code tools/vector-qa/workbook.js} 的 {@code readWorkbook}。为什么要 SPI 而不是
 * 直接写死 POI：{@code readWorkbook} 的语义<b>不在 {@code workbook.js} 里</b>——那三行只是
 * {@code XLSX.read(buffer, {type:'buffer'})} + {@code sheet_to_json(ws, {header:1, defval:''})}，
 * 真正的口径（{@code !ref} 决定行列数、{@code raw} 默认 true 所以保留原类型、
 * 只有 {@code <f>} 没有 {@code <v>} 的公式格整格丢弃）全在 SheetJS 内部。
 * 按 docs/00-migration-plan.md §2.2，这类「第三方库当容器」的能力一律停在 server 模块的
 * SPI 后面，{@code graph-builder-core} 不感知，宿主也可以换成平台自己的表格服务。
 *
 * <p><b>默认实现</b>是 {@code com.graphbuilder.server.adapter.PoiWorkbookReader}，由
 * {@code WorkbookReaderConfiguration} 在 POI 存在时装配（{@code @ConditionalOnClass}），
 * Bean 名 {@code workbookReader} 就是宿主的覆盖点（{@code @ConditionalOnMissingBean} 按名判定）。
 *
 * <p>一个都没注册上时，vector-qa 的上传端点返回 501「缺少运行期能力」（V7b 落地），
 * 而不是返回一份「结构正确但内容为空」的假成功——调用方必须能立刻看出能力缺口。
 * 这与 {@link DocumentTextExtractor} 的口径一致，但两者<b>不能互换</b>：
 * 那个要的是渲染后的纯文本（{@code cell.w}，走 SSF），这个要的是<b>原始值</b>
 * （{@code cell.v}，日期还是序列号 {@code 45306.333…}）。混用会同时坏掉 ID 直连建树与文本抽取。
 *
 * @see com.graphbuilder.core.vectorqa.VectorQaBinaryFormats 首字节分发（决定要不要转交本 SPI）
 */
public interface WorkbookReader {

    /**
     * 解码字节。
     *
     * @param content 上传的原始字节，<b>非 {@code null}</b>（Node 侧 {@code null} 会在
     *                {@code firstbyte} 里抛 TypeError，Java 对位成 NPE）
     * @return 工作簿；表清单可以为空（Node 侧合法 XLML 但没有 Worksheet 时就是 {@code {sheets:[]}}）
     * @throws com.graphbuilder.core.vectorqa.VectorQaTextFormatException 首字节分发落到
     *         未移植的格式分支（DSV / HTML / XLML / UTF-16 / DIF / RTF / DBF / Lotus / 图片）
     * @throws RuntimeException 容器解析失败（坏 ZIP、缺 {@code xl/workbook.xml}）时抛任何运行时
     *         异常即可；Node 侧同样是裸 {@code throw}，路由统一渲染成「文件解析失败」
     */
    VectorQaWorkbook read(byte[] content);
}
