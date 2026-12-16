package com.graphbuilder.server.adapter;

import com.graphbuilder.server.spi.DocumentTextExtractor;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;

import java.io.IOException;
import java.io.UncheckedIOException;

/**
 * pdf 的默认解码适配器：PDFBox 抽全文，{@code format='pdf'}、{@code sheets=null}。
 *
 * <h2>这是一处<b>刻意登记的偏离</b></h2>
 * Node 侧的 pdf 通道<b>恒返回 500</b>：{@code routes/org-graph.js:670} 按 {@code pdf-parse} 1.x 的
 * 用法写 {@code await pdfParse(buf)}，而 {@code package.json:25} 声明的是 {@code ^2.4.5}——
 * 2.x 的导出是一个对象（{@code {PDFParse, Line, Table, …}}）而不是函数，于是每次调用都抛
 * {@code TypeError: pdfParse is not a function}，被路由的统一 catch 渲染成 500
 * {@code ORG_GRAPH_ERROR}。golden 照实记录了这两个 500（见 {@code parity/dump-docparse.js} 的
 * {@code parseBinPdf} / {@code parseBinPdfScan}），Java 侧则按<b>设计意图</b>返回 200 与真实文本。
 *
 * <p>理由：这是依赖大版本漂移导致的崩溃，不是契约。照抄一个「上传任何 pdf 都 500」的行为，
 * 等于把 bug 一起移植过来，而 pdf 恰恰是 {@code /parse-document} 声明支持的三条通道之一
 * （错误信息里就写着「二进制解析仅支持 docx/pdf/xlsx」）。Node 侧的建议修法：
 * {@code new (require('pdf-parse').PDFParse)({data: buf})} 后取 {@code .getText()}。
 *
 * <h2>与 Node 一致的部分</h2>
 * 扫描件抽不出文本 → {@code text.trim()} 为空 → {@code DocumentParse.assemble} 抛 422
 * {@code ORG_GRAPH_PARSE_NO_TEXT}，这正是 Node 的设计意图（错误文案里就写着「可能是扫描件」）。
 * pdf 走 LLM 抽取通道，因此超过 {@code MAX_CHARS} 会被截断、{@code truncated} 置真——
 * 这条与 xlsx 的「永不截断」不同，也与 Node 一致。
 *
 * <h2>分隔符必须显式钉住</h2>
 * {@link PDFTextStripper} 的行分隔符默认取 {@code System.lineSeparator()}，在 Windows 上是
 * {@code \r\n}。解析结果会进 LLM 语料、也会被 {@code DocumentTriage.buildProfile} 按行切分算画像，
 * 平台相关的换行会让同一份 pdf 在两台机器上得到不同的 {@code lines} / {@code emptyLineRatio}。
 */
public final class PdfBoxTextExtractor implements DocumentTextExtractor {

    private static final String FORMAT = "pdf";

    @Override
    public boolean supports(String extension) {
        return FORMAT.equals(extension);
    }

    @Override
    public Extracted extract(byte[] content, String extension) {
        try (PDDocument document = Loader.loadPDF(content)) {
            return Extracted.text(stripper().getText(document), FORMAT);
        } catch (IOException error) {
            // Node 侧是裸 throw → 路由统一渲染 500 ORG_GRAPH_ERROR；这里同样抛运行时异常即可
            throw new UncheckedIOException("pdf 解析失败", error);
        }
    }

    private static PDFTextStripper stripper() {
        PDFTextStripper stripper = new PDFTextStripper();
        stripper.setLineSeparator("\n");
        stripper.setWordSeparator(" ");
        stripper.setParagraphStart("");
        stripper.setParagraphEnd("");
        stripper.setPageStart("");
        // pageEnd 的默认值同样取自 System.lineSeparator()，它才是页与页之间那个换行的来源
        stripper.setPageEnd("\n");
        stripper.setArticleStart("");
        stripper.setArticleEnd("");
        // 按内容流顺序取字：sortByPosition 会按坐标重排，多栏排版下与 pdf.js 的分歧更大
        stripper.setSortByPosition(false);
        stripper.setAddMoreFormatting(false);
        return stripper;
    }
}
