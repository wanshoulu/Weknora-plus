package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.ErrorCodes;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.source.DocumentParse;
import com.graphbuilder.server.spi.DocumentTextExtractor;
import com.graphbuilder.server.web.Api;
import com.graphbuilder.server.web.GlobalExceptionHandler;
import com.graphbuilder.server.web.NotPorted;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.ResponseEntity;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code POST /api/org-graph/parse-document} 路由面，逐场景对齐 {@code parity/dump-docparse.js}
 * F1 段在 Node 版 {@code routes/org-graph.js} 上实跑产出的 golden（19 个场景）。
 *
 * <p>F1 段的 19 个场景与 Node 完全一致；G 段（{@code parseBin*}，14 个场景）覆盖二进制通道，
 * 其中 pdf 两个场景是<b>刻意登记的偏离</b>：Node 侧 {@code pdf-parse} 已升到 2.x（导出对象而非函数）
 * 而路由仍按 1.x 调用，任何 pdf 都恒 500，Java 侧按设计意图返回 200 / 422。
 * 三个 corrupt 场景两侧的 {@code message} 分别是底层库的措辞，只比 status 与 code。
 *
 * <p>{@link #xlsxWithoutExtractor} 与 {@link #extractorSpiIsWiredIntoTheEnvelope} 走的是
 * <b>不带</b>适配器的默认装配：宿主没引 POI/PDFBox 时二进制通道退化成 501
 * {@code ORG_GRAPH_NOT_PORTED}，而不是「结构对但内容为空」的假成功。
 */
@DisplayName("文档解析路由：POST /parse-document")
class ParseDocumentEndpointTest {

    private static final GlobalExceptionHandler HANDLER = new GlobalExceptionHandler();

    @TempDir
    Path dataDir;

    private DocParseRoutes.Harness harness;

    private DocParseRoutes.Harness binaryHarness;

    @BeforeEach
    void setUp() throws IOException {
        harness = DocParseRoutes.harness(dataDir);
    }

    // ── 校验出口 ──

    @Test
    @DisplayName("缺 fileName → 400；空白串 fileName 是真值，照常解析（String(x || '') 语义）")
    void fileNameValidation() {
        assertError("parseMissingFileName", () -> parse(body().put("content", "hello")));
        assertOk("parseEmptyFileName", body().put("fileName", "   ").put("content", "hello"));
    }

    @Test
    @DisplayName("base64 与 content 双缺 → 400；content 是纯空白也算缺（校验用 trim 后的值）")
    void contentValidation() {
        assertError("parseMissingContent", () -> parse(body().put("fileName", "a.txt")));
        assertError("parseBlankContent", () -> parse(body().put("fileName", "a.txt").put("content", "   \n  ")));
        assertError("parseBlankBase64", () -> parse(body().put("fileName", "e.txt").put("base64", "")));
    }

    @Test
    @DisplayName("base64 是真值但解码得零字节 → 400 PARSE_EMPTY（宽松解码，与 Buffer.from 同口径）")
    void emptyBase64() {
        assertError("parseEmptyBase64", () -> parse(body().put("fileName", "e.xlsx").put("base64", "!")));
    }

    @Test
    @DisplayName("二进制通道的扩展名白名单：docx/pdf/xlsx/xls 之外一律 400，无扩展名报「无」")
    void unsupportedBinaryExtension() {
        String payload = base64("x");
        assertError("parseUnsupportedExt", () -> parse(body().put("fileName", "f.pptx").put("base64", payload)));
        assertError("parseNoExtBase64", () -> parse(body().put("fileName", "README").put("base64", payload)));
        // base64 优先于 content：.txt 带上 base64 也走二进制通道，于是撞扩展名白名单
        assertError("parseBase64Wins", () -> parse(body().put("fileName", "g.txt")
                .put("content", "ignored").put("base64", payload)));
        assertThat(DocParseRoutes.goldenError("parseBase64Wins")).contains("扩展名：txt");
    }

    @Test
    @DisplayName("清洗后无文本 → 422 PARSE_NO_TEXT（整篇都是标签的 html/md）")
    void noTextAfterClean() {
        assertError("parseNoTextAfterClean",
                () -> parse(body().put("fileName", "h.txt").put("content", "<p></p><br/>")));
    }

    // ── 文本通道 ──

    @Test
    @DisplayName("文本通道：扩展名大小写与缺失都归到 format=text，响应键序固定")
    void textChannel() {
        assertOk("parseTxt", body().put("fileName", "a.txt").put("content", "第一行\n第二行"));
        assertOk("parseUpperCaseExt", body().put("fileName", "A.TXT").put("content", "hello"));
        assertOk("parseNoExt", body().put("fileName", "README").put("content", "hello"));
    }

    @Test
    @DisplayName("清洗三件套：剥 HTML 标签、去控制字符（保留 \\t \\n）、压缩连续空行")
    void textCleaning() {
        assertOk("parseHtmlStripped", body().put("fileName", "b.md")
                .put("content", "<p>标题</p><script>x</script>正文<br/>换行"));
        assertOk("parseControlChars", body().put("fileName", "c.txt")
                .put("content", "a\u0000b\u0007c\u001Fd\u007Fe\tf\n\u000B\u000Cg"));
        assertOk("parseCollapseNewlines", body().put("fileName", "d.txt").put("content", "一\n\n\n\n\n二\n\n\n三"));
    }

    @Test
    @DisplayName("截断：19 万字符是闭区间下界，totalLength 记截断前长度")
    void truncation() {
        assertOk("parseTruncated", body().put("fileName", "long.txt").put("content", "A".repeat(190001)));
        assertOk("parseNotTruncated", body().put("fileName", "long.txt").put("content", "A".repeat(190000)));
    }

    // ── 二进制通道 ──

    @Test
    @DisplayName("宿主没引 POI/PDFBox（未注册适配器）→ 501 ORG_GRAPH_NOT_PORTED，能力缺口显式可见")
    void xlsxWithoutExtractor() {
        String scenario = "parseXlsx";
        assertThatThrownBy(() -> parse(body().put("fileName", "功能树.xlsx").put("base64", base64("anything"))))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    ResponseEntity<ObjectNode> response = HANDLER.onGraphBuilderError(error);
                    assertThat(response.getStatusCode().value()).isEqualTo(501);
                    assertThat(response.getBody().path("error").path("code").asText())
                            .isEqualTo(NotPorted.CODE);
                    assertThat(response.getBody().path("error").path("message").asText())
                            .contains("xlsx 二进制解析");
                });
        // golden 记的是 Node 侧（装了 SheetJS）的 200，这里显式记录偏离而不是偷偷对齐
        assertThat(DocParseRoutes.goldenStatus(scenario)).isEqualTo(200);
        assertThat(DocParseRoutes.goldenData(scenario)).contains("\"format\":\"xlsx\"");
    }

    @Test
    @DisplayName("适配器就位后：sheets 走 DocumentParse.sheetEntry，format/text 由适配器决定，信封与 Node 同形")
    void extractorSpiIsWiredIntoTheEnvelope() throws IOException {
        ArrayNode aoa = Json.arr();
        aoa.add(row("功能ID", "功能名称"));
        aoa.add(row("10001", "余额查询"));
        ObjectNode sheet = DocumentParse.sheetEntry("功能树", aoa);
        ArrayNode sheets = Json.arr();
        sheets.add(sheet);
        DocumentTextExtractor stub = new DocumentTextExtractor() {
            @Override
            public boolean supports(String extension) {
                return "xlsx".equals(extension);
            }

            @Override
            public Extracted extract(byte[] content, String extension) {
                assertThat(content).isNotEmpty();
                return new Extracted("## Sheet: 功能树\n功能ID,功能名称\n10001,余额查询", "xlsx", sheets);
            }
        };
        DocParseRoutes.Harness wired = DocParseRoutes.harness(dataDir, List.of(stub));
        ObjectNode envelope = Api.ok(wired.documents().parseDocument(
                body().put("fileName", "功能树.xlsx").put("base64", base64("payload"))));

        ObjectNode data = (ObjectNode) envelope.get("data");
        assertThat(data.get("format").asText()).isEqualTo("xlsx");
        assertThat(data.get("fileName").asText()).isEqualTo("功能树.xlsx");
        assertThat(data.get("totalLength").asInt()).isEqualTo(data.get("text").asText().length());
        assertThat(data.get("truncated").asBoolean()).isFalse();
        assertThat(Json.write(data.get("sheets").get(0).get("headers"))).isEqualTo("[\"功能ID\",\"功能名称\"]");
        assertThat(data.get("sheets").get(0).get("rows").asInt()).isEqualTo(1);
        // xlsx 永不截断：ID 直连建树要全量行，截断会把末行切在引号中间
        ObjectNode huge = Api.ok(wired.documents().parseDocument(
                body().put("fileName", "big.xlsx").put("base64", base64("payload"))));
        assertThat(huge.path("data").path("truncated").asBoolean()).isFalse();
    }

    // ── 二进制通道：POI / PDFBox 默认适配器（G 段）──

    @Test
    @DisplayName("xlsx 通道：多表 / 41 种数字格式 / 1904 纪元 / 错误码与公式 / 隐藏行列 / xls")
    void xlsxBinaryChannel() {
        assertBinaryOk("parseBinXlsxTree", "sample-tree.xlsx");
        // SSF 全量移植的主战场：cell.w 必须与 SheetJS 逐字一致（POI 的 DataFormatter 实测 40% 不一致）
        assertBinaryOk("parseBinXlsxFormats", "sample-formats.xlsx");
        assertBinaryOk("parseBinXlsxDate1904", "sample-date1904.xlsx");
        assertBinaryOk("parseBinXlsxEdge", "sample-edge.xlsx");
        // 没有 <dimension> → 走 SheetJS 的 refguess（实际格子的包围盒），起点 B3 不能整体平移到 A1
        assertBinaryOk("parseBinXlsxNoDimension", "sample-nodim.xlsx");
        // 扩展名 .xls 也报 format:"xlsx" —— Node 的原样行为，不是笔误
        assertBinaryOk("parseBinXlsLegacy", "sample-legacy.xls");
    }

    @Test
    @DisplayName("xlsx 通道：2005 行越过 TABULAR_SHEET_MAX_ROWS → data 只带 2000 行、dataTruncated 真、rows 报真实值")
    void xlsxBinaryChannelTruncatesRowData() {
        assertBinaryOk("parseBinXlsxLarge", "sample-large.xlsx");
        assertThat(DocParseRoutes.goldenData("parseBinXlsxLarge")).contains("\"dataTruncated\":true");
    }

    @Test
    @DisplayName("docx 通道：mammoth 的 raw text 口径（段落 \\n\\n、制表位、空段、修订、域、文本框冒泡）")
    void docxBinaryChannel() {
        assertBinaryOk("parseBinDocx", "sample.docx");
        // 二进制通道不过 cleanTextContent：只有文本通道在路由里被预先清洗过，
        // 所以空段落产生的连续四个换行原样留在响应里
        assertThat(DocParseRoutes.goldenData("parseBinDocx")).contains("\\n\\n\\n\\n");
    }

    @Test
    @DisplayName("docx 通道：只有一个空段落 → 清洗后无文本 → 422 PARSE_NO_TEXT")
    void docxWithoutText() {
        assertError("parseBinDocxNoText",
                () -> binary().documents().parseDocument(DocParseRoutes.fixtureBody("sample-empty.docx")));
    }

    @Test
    @DisplayName("pdf 通道：与 Node 的刻意偏离——Node 侧 pdf-parse 2.x 不再导出函数，任何 pdf 都恒 500")
    void pdfBinaryChannelDeviatesOnPurpose() {
        // golden 照实记录了 Node 的崩溃：这是依赖大版本漂移导致的 bug，不是契约
        assertThat(DocParseRoutes.goldenStatus("parseBinPdf")).isEqualTo(500);
        assertThat(DocParseRoutes.goldenError("parseBinPdf")).contains("pdfParse is not a function");
        assertThat(DocParseRoutes.goldenStatus("parseBinPdfScan")).isEqualTo(500);

        ObjectNode data = (ObjectNode) Api.ok(binary().documents()
                .parseDocument(DocParseRoutes.fixtureBody("sample.pdf"))).get("data");
        assertThat(data.get("format").asText()).isEqualTo("pdf");
        assertThat(data.get("sheets").isNull()).isTrue();
        assertThat(data.get("truncated").asBoolean()).isFalse();
        assertThat(data.get("totalLength").asInt()).isEqualTo(data.get("text").asText().length());
        // 页内按 \n 分行、页间由 pageEnd 补一个 \n：两个分隔符都显式钉住，不跟 System.lineSeparator()
        assertThat(data.get("text").asText()).isEqualTo("Chapter 1 Overview\n"
                + "The customer can query the account balance.\n"
                + "Line with a comma, a quote and 10001 numbers.\n"
                + "Second page: transfer feature 10002.\n");

        // 扫描件抽不出文本 → 422：这一条与 Node 的设计意图一致（错误文案里就写着「可能是扫描件」）
        assertThatThrownBy(() -> binary().documents()
                .parseDocument(DocParseRoutes.fixtureBody("sample-scan.pdf")))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo(ErrorCodes.PARSE_NO_TEXT);
                    assertThat(HANDLER.onGraphBuilderError(error).getStatusCode().value()).isEqualTo(422);
                });
    }

    @Test
    @DisplayName("损坏字节：三条通道都 500 ORG_GRAPH_ERROR；message 是底层库的措辞，只比 status 与 code")
    void corruptBinaryFailsAsUnexpected() {
        assertDecodeFailure("parseBinCorruptXlsx", "sample-corrupt.xlsx");
        assertDecodeFailure("parseBinCorruptDocx", "sample-corrupt.docx");
        assertDecodeFailure("parseBinCorruptPdf", "sample-corrupt.pdf");
    }

    @Test
    @DisplayName("base64 宽松解码：非法字符静默跳过、末尾不足 8 位的余量丢弃，与 Buffer.from 一致")
    void lenientBase64Decoding() {
        assertThat(DocumentParseService.decodeBase64("!")).isEmpty();
        assertThat(DocumentParseService.decodeBase64("")).isEmpty();
        assertThat(DocumentParseService.decodeBase64("eA==")).isEqualTo("x".getBytes(StandardCharsets.UTF_8));
        assertThat(DocumentParseService.decodeBase64("eA")).isEqualTo("x".getBytes(StandardCharsets.UTF_8));
        assertThat(DocumentParseService.decodeBase64("aGk!")).isEqualTo("hi".getBytes(StandardCharsets.UTF_8));
        assertThat(DocumentParseService.decodeBase64("YWJj")).isEqualTo("abc".getBytes(StandardCharsets.UTF_8));
        assertThat(DocumentParseService.decodeBase64("abc")).isEqualTo(new byte[]{(byte) 0x69, (byte) 0xB7});
    }

    // ── 断言助手 ──

    /** 带三个默认二进制适配器的装配（懒建：多数用例用不到，不必为它铺夹具树）。 */
    private DocParseRoutes.Harness binary() {
        if (binaryHarness == null) {
            try {
                binaryHarness = DocParseRoutes.binaryHarness(dataDir);
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }
        return binaryHarness;
    }

    private void assertBinaryOk(String scenario, String fixture) {
        assertThat(DocParseRoutes.goldenStatus(scenario)).as("%s golden status", scenario).isEqualTo(200);
        ObjectNode envelope = Api.ok(binary().documents().parseDocument(DocParseRoutes.fixtureBody(fixture)));
        ArrayNode keys = Json.arr();
        envelope.fieldNames().forEachRemaining(keys::add);
        assertThat(Json.write(keys)).as("%s envelopeKeys", scenario)
                .isEqualTo(DocParseRoutes.goldenEnvelopeKeys(scenario));
        assertThat(EnhanceRoutes.normalized(envelope.get("data"))).as("golden.routes.%s.data", scenario)
                .isEqualTo(DocParseRoutes.goldenData(scenario));
    }

    /**
     * 解码失败 → 500 {@code ORG_GRAPH_ERROR}。golden 里的 {@code message} 是 SheetJS / jszip /
     * pdf-parse 自己的措辞，与 POI / PDFBox 不可能逐字对齐，所以只比 status 与 code——
     * 契约在「500 且是 ORG_GRAPH_ERROR」上，具体原因文案两侧各自保留。
     */
    private void assertDecodeFailure(String scenario, String fixture) {
        assertThat(DocParseRoutes.goldenStatus(scenario)).as("%s golden status", scenario).isEqualTo(500);
        assertThat(DocParseRoutes.goldenError(scenario)).as("%s golden code", scenario)
                .contains("\"code\":\"ORG_GRAPH_ERROR\"");
        assertThatThrownBy(() -> binary().documents().parseDocument(DocParseRoutes.fixtureBody(fixture)))
                .as("%s java", scenario)
                .isInstanceOfSatisfying(Exception.class, error -> {
                    ResponseEntity<ObjectNode> response = render(error);
                    assertThat(response.getStatusCode().value()).isEqualTo(500);
                    assertThat(response.getBody().path("error").path("code").asText())
                            .isEqualTo("ORG_GRAPH_ERROR");
                });
    }

    private static ObjectNode body() {
        return Json.obj();
    }

    private static ArrayNode row(String... cells) {
        ArrayNode row = Json.arr();
        for (String cell : cells) {
            row.add(cell);
        }
        return row;
    }

    private static String base64(String value) {
        return Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private ObjectNode parse(ObjectNode body) {
        return Api.ok(harness.documents().parseDocument(body));
    }

    private void assertOk(String scenario, ObjectNode body) {
        ObjectNode envelope = parse(body);
        ArrayNode keys = Json.arr();
        envelope.fieldNames().forEachRemaining(keys::add);
        assertThat(Json.write(keys)).as("%s envelopeKeys", scenario)
                .isEqualTo(DocParseRoutes.goldenEnvelopeKeys(scenario));
        assertThat(EnhanceRoutes.normalized(envelope.get("data"))).as("golden.routes.%s.data", scenario)
                .isEqualTo(DocParseRoutes.goldenData(scenario));
        assertThat(DocParseRoutes.goldenStatus(scenario)).isEqualTo(200);
    }

    private void assertError(String scenario, ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(Exception.class, error -> {
            ResponseEntity<ObjectNode> response = render(error);
            assertThat(response.getStatusCode().value()).as("%s status", scenario)
                    .isEqualTo(DocParseRoutes.goldenStatus(scenario));
            ObjectNode envelope = response.getBody();
            ArrayNode keys = Json.arr();
            envelope.fieldNames().forEachRemaining(keys::add);
            assertThat(Json.write(keys)).as("%s envelopeKeys", scenario)
                    .isEqualTo(DocParseRoutes.goldenEnvelopeKeys(scenario));
            assertThat(EnhanceRoutes.normalized(envelope.get("error"))).as("golden.routes.%s.error", scenario)
                    .isEqualTo(DocParseRoutes.goldenError(scenario));
        });
    }

    private static ResponseEntity<ObjectNode> render(Exception error) {
        if (error instanceof GraphBuilderException domain) {
            return HANDLER.onGraphBuilderError(domain);
        }
        if (error instanceof IllegalArgumentException argument) {
            return HANDLER.onIllegalArgument(argument);
        }
        return HANDLER.onUnexpected(error);
    }
}
