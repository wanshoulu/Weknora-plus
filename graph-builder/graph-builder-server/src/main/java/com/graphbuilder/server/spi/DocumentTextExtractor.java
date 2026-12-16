package com.graphbuilder.server.spi;

import com.fasterxml.jackson.databind.node.ArrayNode;

/**
 * 二进制文档解码 SPI：docx / pdf / xlsx 字节 → 纯文本（表格类另附工作表结构）。
 *
 * <p>为什么要隔离：Node 版直接用 {@code mammoth} / {@code pdf-parse} / {@code xlsx} 三个库，
 * Java 侧对应的是 Apache POI 与 PDFBox——体积大、CVE 多、升级节奏与宿主平台不一致。
 * 按 docs/00-migration-plan.md §2.2，这类依赖一律停在 server 模块的 SPI 后面，
 * {@code graph-builder-core} 不感知（表格整形规则 {@code DocumentParse.sheetEntry} 除外，
 * 那是 API 契约、与解码库无关），宿主也可以自带实现。
 *
 * <p><b>默认实现</b>在 {@code com.graphbuilder.server.adapter} 下，按依赖存在与否分别由
 * {@code PoiDocumentExtractorConfiguration}（xlsx / xls / docx）与
 * {@code PdfBoxDocumentExtractorConfiguration}（pdf）装配：POI 与 PDFBox 都是本模块
 * {@code <optional>true</optional>} 的编译依赖，宿主没引时对应配置整体跳过。
 *
 * <p>宿主想换成平台自己的文档转换服务，注册<b>同名 Bean</b>
 * （{@code xlsxTextExtractor} / {@code docxTextExtractor} / {@code pdfTextExtractor}）即可顶掉默认实现。
 *
 * <p>一个适配器都注册不上时，二进制通道返回 501 {@code ORG_GRAPH_NOT_PORTED}，
 * 而不是返回一份「结构正确但内容为空」的假成功——调用方必须能立刻看出能力缺口。
 * 文本通道（{@code body.content}）不受影响，照常 200。
 *
 * <p>实现方应当用 {@code DocumentParse.sheetEntry} 组装 {@link Extracted#sheets()}，
 * 那是 API 契约的一部分（行数上限、单元格截断、{@code dataTruncated} 标记），
 * 每个适配器各写一遍必然分叉。
 */
public interface DocumentTextExtractor {

    /**
     * 是否处理该扩展名。扩展名已按 {@code path.extname} 口径归一（小写、无前导点）。
     *
     * <p>只有 {@code docx} / {@code pdf} / {@code xlsx} / {@code xls} 会被问到：
     * 其余扩展名在派发之前就已被 400 {@code ORG_GRAPH_PARSE_UNSUPPORTED} 拦下。
     */
    boolean supports(String extension);

    /**
     * 解码字节。
     *
     * @param content   已解码且非空的字节（空字节在调用前就被 400 {@code ORG_GRAPH_PARSE_EMPTY} 拦下）
     * @param extension 归一后的扩展名
     * @throws RuntimeException 解码失败时抛任何运行时异常即可，REST 层统一渲染成
     *                          500 {@code ORG_GRAPH_ERROR}（与 Node 侧裸 {@code throw} 同口径）
     */
    Extracted extract(byte[] content, String extension);

    /**
     * 解码结果。
     *
     * @param text   纯文本；表格类是各工作表 CSV 用 {@code ## Sheet: <名>} 分段拼接的结果
     * @param format 响应里的 {@code format} 字段（{@code docx} / {@code pdf} / {@code xlsx}）
     * @param sheets 工作表结构（{@code DocumentParse.sheetEntry} 的列表）；非表格类传 null
     */
    record Extracted(String text, String format, ArrayNode sheets) {

        /** 非表格类文档的便捷构造。 */
        public static Extracted text(String text, String format) {
            return new Extracted(text, format, null);
        }
    }
}
