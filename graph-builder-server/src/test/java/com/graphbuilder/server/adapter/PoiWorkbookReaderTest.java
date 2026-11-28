package com.graphbuilder.server.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.vectorqa.VectorQaBinaryFormats;
import com.graphbuilder.core.vectorqa.VectorQaCsv;
import com.graphbuilder.core.vectorqa.VectorQaSheet;
import com.graphbuilder.core.vectorqa.VectorQaTextFormatException;
import com.graphbuilder.core.vectorqa.VectorQaWorkbook;
import com.graphbuilder.server.parity.VectorQaWorkbookGolden;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.CTSheetDimension;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.CTWorksheet;

import java.util.List;

import static com.graphbuilder.server.parity.VectorQaWorkbookGolden.args;
import static com.graphbuilder.server.parity.VectorQaWorkbookGolden.assertCase;
import static com.graphbuilder.server.parity.VectorQaWorkbookGolden.assertDivergent;
import static com.graphbuilder.server.parity.VectorQaWorkbookGolden.assertThrowsAny;
import static com.graphbuilder.server.parity.VectorQaWorkbookGolden.bytes;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * B 段：{@code xlsx} 40 例 —— Node {@code tools/vector-qa/workbook.js} 的 {@code readWorkbook}，
 * 也就是 SheetJS 在 {@code {type:'buffer'}} + {@code sheet_to_json(header:1, defval:'')}
 * （{@code raw} 走默认 ⇒ true）下的 xlsx 通道。
 *
 * <p>这一段钉的<b>不是</b>「xlsx 应该怎么读」，而是「SheetJS 会怎么读」——两者在六个地方不一致，
 * 而且不一致的点全都在<b>用户能上传出来的工作簿</b>上：
 * <ul>
 *   <li>{@code !ref} <b>决定</b>输出形状：指到空区域 ⇒ 整表全 {@code ''}；没有 {@code !ref}
 *       ⇒ {@code headers:[]} / {@code rows:[]}；短行 ⇒ {@code defval:''} 补齐；</li>
 *   <li>数值<b>保留原类型</b>（{@code 1e21} 写 {@code 1e+21}、{@code -0} 写 {@code 0}、
 *       {@code NaN} 写 {@code null}），日期<b>不</b>转成日期而是留序列号
 *       {@code 45306.33383101852}，{@code date1904} 与显式 {@code numFmt} 一律不可观察；</li>
 *   <li>表头是 {@code String(rawV).trim()}：{@code #NULL!} 的 {@code null} 得到字面量
 *       {@code "null"} 而不是空串，{@code NaN} 得到 {@code "NaN"}，JS 的 trim 吃 U+00A0；</li>
 *   <li>数据行<b>不 trim</b>（这条不对称是 Node 的原文）；</li>
 *   <li>只有 {@code <f>} 没有 {@code <v>} 的公式格<b>整格丢弃</b>（POI 反而报成
 *       FORMULA + cached NUMERIC + 值 0）；</li>
 *   <li>隐藏行列<b>照样进结果</b>（路由没传 {@code skipHidden}，POI 提供了跳过的 API，这里刻意不用）。</li>
 * </ul>
 *
 * <p>⚠ 与 C 段（{@link VectorQaCsv}，{@code readCsv}）的<b>根本差别</b>：{@code raw} 这个词在
 * 两条通道上指的是<b>不同的参数</b>。{@code readCsv} 的 {@code raw:true} 是给 {@code XLSX.read} 的
 * （让 DSV 解析器把每格存成 {@code t:'s'}），它给 {@code sheet_to_json} 传的是 {@code raw:false}；
 * {@code readWorkbook} 两处都不传 ⇒ {@code sheet_to_json} 的 {@code raw} 走默认 true。
 * 于是「xlsx 走 SSF、csv 不走」这句话是<b>反的</b>（台账 #229，docs/05 §4.1 已订正）。
 *
 * <p>⚠ 也<b>不能</b>与 {@link PoiXlsxTextExtractor} 混：那个要<b>渲染值</b>（{@code cell.w}，
 * 走 SSF，因为那是给人看的预览文本），这个要<b>原始值</b>（{@code cell.v}，因为前端要按
 * {@code typeof} 判「数值型 ID 可能已丢前导零」）。两者共用 {@link SheetJsGrid} 的单元建模，
 * 但取值口径相反——同一份 {@code sample-formats.xlsx} 在两边的产物完全不同，这是刻意的。
 *
 * <p>B3 组八例是<b>已登记的分叉</b>（台账 #230，{@link #divergentBranches()}）：
 * {@code readWorkbook} 拿到非表格字节时，SheetJS 会回落到 DSV / HTML / XLML / UTF-16
 * 并<b>成功返回</b>（而且带类型猜测：{@code "1"} → 数字、{@code "TRUE"} → 布尔），
 * Java 侧一律抛 {@link VectorQaTextFormatException}。之所以能接受：
 * {@code routes/vector-qa.js} 的 {@code parseTable} 在调 {@code readWorkbook} <b>之前</b>就用
 * {@code XLSX_MAGIC}（{@code 50 4B 03 04}）把非 zip 字节挡掉了 ⇒ 那些支在生产上不可达
 * （机械抽取串 {@code routeMagicGuardSource} 钉的就是这个前提）。
 * golden 照实记 Node 的产物，测试<b>同时</b>断言两边（#226 / #69 同法）。
 */
@DisplayName("vector-qa 工作表 B：readWorkbook 的 SheetJS xlsx 通道（40 例）")
class PoiWorkbookReaderTest {

    private final PoiWorkbookReader reader = new PoiWorkbookReader();

    /** B1：仓库里已有的二进制夹具（2D-2 建的，一个字节都没改）。 */
    private static final List<String> FIXTURE_CASES = List.of(
            "readWorkbookSampleTree", "readWorkbookSampleFormats", "readWorkbookSampleEdge",
            "readWorkbookSampleNoDim", "readWorkbookSampleDate1904KeepsSerial",
            "readWorkbookSampleLegacyXls");

    /** B2：V2b 追加的 18 个 vq-* 夹具（每个只改一个变量，反向验证时能定位到单条口径）。 */
    private static final List<String> SYNTHETIC_CASES = List.of(
            "readWorkbookNumericKindsKeepsRawTypes", "readWorkbookHeaderRowStringifiedAndTrimmed",
            "readWorkbookHeaderRawValuesStringified", "readWorkbookDataRowNotTrimmed",
            "readWorkbookShortRowsPaddedToRangeWidth", "readWorkbookBlankRowInsideRangeKept",
            "readWorkbookRefWithoutCellsIsAllEmpty", "readWorkbookRefPointingAwayFromCells",
            "readWorkbookSheetWithoutRefHasNoHeaders", "readWorkbookFormulaCachedValueWins",
            "readWorkbookErrorCodeCells", "readWorkbookNanCellBecomesJsonNull",
            "readWorkbookDateSerialNotFormatted", "readWorkbookTextLikeCellsStayStrings",
            "readWorkbookMultiSheetOrderAndNames", "readWorkbookHiddenRowsAndColumnsKept",
            "readWorkbookBiff8SameShape");

    /**
     * B3：Node <b>成功返回</b>、Java 刻意拒绝的八条分叉，值是 SheetJS 首字节分发落到的分支名
     * （{@link VectorQaBinaryFormats}）。
     */
    private static final java.util.Map<String, String> DIVERGENT = java.util.Map.ofEntries(
            java.util.Map.entry("readWorkbookCsvBytesFallsBackToDsvWithTypes", VectorQaBinaryFormats.PRN),
            java.util.Map.entry("readWorkbookTsvBytesSniffsTab", VectorQaBinaryFormats.PRN),
            java.util.Map.entry("readWorkbookBomCsvBytesStripsBom", VectorQaBinaryFormats.PRN),
            java.util.Map.entry("readWorkbookPdfBytesReadAsPrn", VectorQaBinaryFormats.PRN),
            java.util.Map.entry("readWorkbookEmptyBufferSingleEmptyHeader", VectorQaBinaryFormats.PRN),
            java.util.Map.entry("readWorkbookHtmlBytesParsesTable", VectorQaBinaryFormats.XLML),
            java.util.Map.entry("readWorkbookXlmlBytesYieldsNoSheets", VectorQaBinaryFormats.XLML),
            java.util.Map.entry("readWorkbookUtf16BytesDecoded", VectorQaBinaryFormats.UTF16));

    @AfterAll
    static void everyGoldenCaseIsAsserted() {
        VectorQaWorkbookGolden.assertTotal();
        VectorQaWorkbookGolden.assertSources();
        VectorQaWorkbookGolden.assertCovered();
    }

    // ══════════════════════════ 守卫与静态面 ══════════════════════════

    @Test
    @DisplayName("golden 的计数 / 生成器名 / 批次号 / 16 条机械抽取串逐字相同")
    void goldenMetadataAndExtractedSources() {
        VectorQaWorkbookGolden.assertTotal();
        VectorQaWorkbookGolden.assertSources();
    }

    @Test
    @DisplayName("三组用例名互不重叠，合起来正好覆盖 golden 的 40 例（漏一组这里就红）")
    void caseGroupsPartitionTheGolden() {
        java.util.Set<String> all = new java.util.LinkedHashSet<>();
        all.addAll(FIXTURE_CASES);
        all.addAll(SYNTHETIC_CASES);
        all.addAll(DIVERGENT.keySet());
        // 两个投影用例 + 六个 throws 用例 + readCsv 那四例，都是单独一个 @Test
        all.add("readWorkbookSampleLargeProjection");
        all.add("readWorkbookChainWithSummarizeAndGetSheet");
        all.add("readWorkbookSampleCorruptXlsxThrows");
        all.add("readWorkbookDocxBytesThrows");
        all.add("readWorkbookNullThrows");
        all.add("readCsvOnXlsxBytesThrows");
        all.add("readCsvOnCorruptXlsxBytesThrows");
        all.add("readCsvOnDocxBytesThrows");
        all.add("readCsvOnLegacyXlsBytesProjection");
        assertThat(all)
                .as("三组 + 九个单独用例应正好是 golden 的全部键")
                .containsExactlyInAnyOrderElementsOf(VectorQaWorkbookGolden.names());
    }

    /** 八条分叉的分支名必须真的是「POI 接不了」的那些，否则分叉就不成立（会退化成漏移植）。 */
    @Test
    @DisplayName("分叉的八条都落在 POI 接不了的分支上")
    void divergentBranches() {
        DIVERGENT.forEach((name, branch) -> {
            assertThat(VectorQaBinaryFormats.isPoiReadable(branch))
                    .as("%s 的分支 %s 不该是 POI 能接的", name, branch)
                    .isFalse();
            assertThat(VectorQaBinaryFormats.labelOf(bytes(name)))
                    .as("%s 的首字节分发结果", name)
                    .isEqualTo(branch);
        });
        // 反过来：POI 能接的三支必须真的能读出东西，否则「转交 POI」就是空话
        assertThat(VectorQaBinaryFormats.isPoiReadable(VectorQaBinaryFormats.ZIP)).isTrue();
        assertThat(VectorQaBinaryFormats.isPoiReadable(VectorQaBinaryFormats.CFB)).isTrue();
        assertThat(VectorQaBinaryFormats.isPoiReadable(VectorQaBinaryFormats.BIFF)).isTrue();
        assertThat(VectorQaBinaryFormats.labelOf(bytes("readWorkbookSampleTree")))
                .isEqualTo(VectorQaBinaryFormats.ZIP);
        assertThat(VectorQaBinaryFormats.labelOf(bytes("readWorkbookSampleLegacyXls")))
                .isEqualTo(VectorQaBinaryFormats.CFB);
    }

    // ══════════════════════════ B1：真实夹具 ══════════════════════════

    @Test
    @DisplayName("B1：2D-2 那批 sample-* 夹具走 readWorkbook，产物逐字相同（6 例）")
    void existingBinaryFixtures() {
        FIXTURE_CASES.forEach(name -> assertCase(name, reader.read(bytes(name)).toJson()));
    }

    @Test
    @DisplayName("B1：截断的 ZIP 两侧都抛（message 是 jszip / POI 各自的措辞，只比「抛了没有」）")
    void corruptXlsxThrows() {
        String name = "readWorkbookSampleCorruptXlsxThrows";
        assertThrowsAny(name, () -> reader.read(bytes(name)));
        // 加强一层：Java 侧必须是**试过 POI** 之后才炸，而不是在首字节分发就被拒
        assertThat(catchThrowable(() -> reader.read(bytes(name))))
                .isNotInstanceOf(VectorQaTextFormatException.class);
        assertThat(VectorQaBinaryFormats.labelOf(bytes(name))).isEqualTo(VectorQaBinaryFormats.ZIP);
    }

    @Test
    @DisplayName("B1：2005 行大表按投影对拍（表名 / 表头 / 行数 / 首末行 / summarizeSheets 摘要）")
    void largeFixtureProjection() {
        String name = "readWorkbookSampleLargeProjection";
        VectorQaWorkbook workbook = reader.read(bytes(name));
        VectorQaSheet sheet = workbook.sheets().get(0);
        List<List<JsonNode>> rows = sheet.rows();
        ObjectNode projection = Json.obj();
        projection.put("sheetCount", workbook.sheets().size());
        ArrayNode names = projection.putArray("names");
        workbook.sheets().forEach(item -> names.add(item.name()));
        projection.set("headers", Json.mapper().valueToTree(sheet.headers()));
        projection.put("rowCount", rows.size());
        projection.set("firstRow", rowNode(rows.get(0)));
        projection.set("secondRow", rowNode(rows.get(1)));
        projection.set("lastRow", rowNode(rows.get(rows.size() - 1)));
        projection.set("summary", VectorQaWorkbook.summarizeSheets(workbook));
        assertCase(name, projection);
    }

    // ══════════════════════════ B2：vq-* 夹具 ══════════════════════════

    @Test
    @DisplayName("B2：数值原类型 / 表头 trim / 形状 / 公式 / 错误码 / 日期序列号（17 例）")
    void syntheticFixtures() {
        SYNTHETIC_CASES.forEach(name -> assertCase(name, reader.read(bytes(name)).toJson()));
    }

    @Test
    @DisplayName("B2：readWorkbook → summarizeSheets → getSheet 的三段链路一次钉住")
    void chainWithSummarizeAndGetSheet() {
        String name = "readWorkbookChainWithSummarizeAndGetSheet";
        VectorQaWorkbook workbook = reader.read(bytes(name));
        VectorQaSheet found = VectorQaWorkbook.getSheet(workbook, "关系表");
        ObjectNode out = Json.obj();
        out.set("summary", VectorQaWorkbook.summarizeSheets(workbook));
        out.set("found", found == null ? null : found.toJson());
        out.put("missingIsNull", VectorQaWorkbook.getSheet(workbook, "不存在") == null);
        assertCase(name, out);
    }

    /** 数值原类型那一例单独再钉三条「Java 侧最容易写错」的字面量。 */
    @Test
    @DisplayName("Java-only：1e21 / 1e-7 / -0 的 JSON 字面量必须是 JS 写法（#222 同一条口径）")
    void numericLiteralsUseJsSpelling() {
        String json = Json.write(reader.read(bytes("readWorkbookNumericKindsKeepsRawTypes")).toJson());
        assertThat(json).contains("1e+21").doesNotContain("1.0E21");
        assertThat(json).contains("1e-7").doesNotContain("1.0E-7");
        assertThat(json).contains("1.2345678901234568e+29").doesNotContain("E29");
        // -0 丢符号位；9007199254740993 在写盘时就已丢精度成 2^53
        assertThat(json).contains("[0,1e+21").contains("9007199254740992");
        assertThat(json).doesNotContain("-0").doesNotContain("9007199254740993");
        assertThat(json).contains("1.7976931348623157e+308").contains("5e-324");
        // 整值不带小数点（Jackson 的 DoubleNode 会把 1 写成 1.0）：换一个含小整数的夹具来钉
        String padded = Json.write(reader.read(bytes("readWorkbookShortRowsPaddedToRangeWidth")).toJson());
        assertThat(padded).contains("[1,2,3]").contains("[1,\"\",\"\"]");
        assertThat(padded).doesNotContain("1.0").doesNotContain("2.0").doesNotContain("3.0");
    }

    /** NaN 那一例单独钉：表头是 "NaN"、数据行是 JSON null —— 同一格两个出口不同形。 */
    @Test
    @DisplayName("Java-only：NaN 在表头是 \"NaN\"、在数据行是 null（两条路不能合并实现）")
    void nanDiffersBetweenHeaderAndRow() {
        VectorQaWorkbook workbook = reader.read(bytes("readWorkbookNanCellBecomesJsonNull"));
        VectorQaSheet sheet = workbook.sheets().get(0);
        assertThat(sheet.headers()).containsExactly("a", "b");
        assertThat(Json.write(sheet.toJson())).contains("[null,1]");
        // 表头本身是 NaN 的那张表（vq-headerraw）才钉得到 String(NaN) === "NaN"
        VectorQaSheet raw = reader.read(bytes("readWorkbookHeaderRawValuesStringified")).sheets().get(0);
        assertThat(raw.headers()).containsExactly("null", "", "NaN", "true", "1e+21", "0", "0.5");
    }

    /** 数据行不 trim 这条不对称，靠一个 Java-only 断言钉死（golden 里它只是普通字符串）。 */
    @Test
    @DisplayName("Java-only：表头 trim、数据行不 trim 的不对称")
    void headersTrimmedButRowsAreNot() {
        VectorQaSheet sheet = reader.read(bytes("readWorkbookDataRowNotTrimmed")).sheets().get(0);
        assertThat(sheet.headers()).containsExactly("h");
        assertThat(sheet.rows().get(0).get(0).asText()).isEqualTo("  spaced  ");
        assertThat(sheet.rows().get(1).get(0).asText()).isEqualTo("\u00a0nbsp\u00a0");
        assertThat(sheet.rows().get(2).get(0).asText()).isEqualTo("line\nbreak");
        VectorQaSheet headers = reader.read(bytes("readWorkbookHeaderRowStringifiedAndTrimmed"))
                .sheets().get(0);
        // 同一段空白在**表头**里被吃掉了：'  pad  ' → 'pad'、U+00A0 包住 → 'nbsp'
        assertThat(headers.headers()).contains("pad", "nbsp");
        // 而数据行的 '  spaced  ' 原样保留（上一条已断言）
        assertThat(headers.headers()).doesNotContain("  pad  ");
    }

    // ══════════════════════════ B3：非表格字节（已登记的分叉）══════════════════════════

    @Test
    @DisplayName("B3：八条非表格字节 —— golden 记 Node 的成功产物，Java 抛 VectorQaTextFormatException")
    void nonSpreadsheetBytesAreRejected() {
        DIVERGENT.forEach((name, branch) ->
                assertDivergent(name, branch, () -> reader.read(bytes(name))));
    }

    /** 分叉的**内容**也要看一眼：Node 那条 DSV 回落是带类型猜测的，不是全字符串。 */
    @Test
    @DisplayName("Java-only：分叉的 Node 产物确实带类型猜测（否则这条分叉就没意义了）")
    void divergentNodeResultsReallyDoGuessTypes() {
        assertThat(VectorQaWorkbookGolden.expected("readWorkbookCsvBytesFallsBackToDsvWithTypes"))
                .isEqualTo("{\"sheets\":[{\"name\":\"Sheet1\",\"headers\":[\"a\",\"b\",\"c\"],"
                        + "\"rows\":[[1,true,\"x\"]]}]}");
        assertThat(VectorQaWorkbookGolden.expected("readWorkbookTsvBytesSniffsTab"))
                .contains("[[1,2]]");
        assertThat(VectorQaWorkbookGolden.expected("readWorkbookHtmlBytesParsesTable"))
                .contains("[[1]]");
        // XLML 那一支 Node 给的是**空数组**（合法 XLML 但没有 Worksheet），不是抛
        assertThat(VectorQaWorkbookGolden.expected("readWorkbookXlmlBytesYieldsNoSheets"))
                .isEqualTo("{\"sheets\":[]}");
        assertThat(VectorQaWorkbookGolden.expected("readWorkbookEmptyBufferSingleEmptyHeader"))
                .isEqualTo("{\"sheets\":[{\"name\":\"Sheet1\",\"headers\":[\"\"],\"rows\":[]}]}");
        // 每条 args 里的 note 都要在（它是「为什么这一例存在」的现场说明，删了就查不回来）
        DIVERGENT.keySet().forEach(name ->
                assertThat(args(name).path("note").asText()).as("%s 的 note", name).isNotEmpty());
    }

    @Test
    @DisplayName("B3：docx 字节两侧都抛（Node「Could not find workbook」/ POI 自己的措辞）")
    void docxBytesThrowOnBothSides() {
        String name = "readWorkbookDocxBytesThrows";
        assertThrowsAny(name, () -> reader.read(bytes(name)));
        // zip 支是 POI 能接的 ⇒ 必须是**试过 POI** 之后才炸，不是在首字节分发被拒
        assertThat(VectorQaBinaryFormats.labelOf(bytes(name))).isEqualTo(VectorQaBinaryFormats.ZIP);
        assertThat(catchThrowable(() -> reader.read(bytes(name))))
                .isNotInstanceOf(VectorQaTextFormatException.class);
    }

    @Test
    @DisplayName("B3：null 入参 —— Node 抛 TypeError，Java 对位成 NPE")
    void nullContentThrows() {
        assertThrowsAny("readWorkbookNullThrows", () -> reader.read(null));
        // ⚠ assertThrowsAny 只比「抛了没有」⇒ 必须再钉**抛的是哪一种**。Node 是 TypeError
        //   （firstbyte 读 null[0]），对位成 NPE；若退化成 VectorQaTextFormatException(prn)，
        //   就等于把「入参是 null」当成了「这不是 xlsx」——V7b 的路由靠异常类型分 400 / 500，
        //   分类错了会回错状态码（反向验证第 18 条只有这半句能抓红）。
        assertThat(catchThrowable(() -> reader.read(null)))
                .isInstanceOf(NullPointerException.class)
                .isNotInstanceOf(VectorQaTextFormatException.class);
    }

    // ══════════════════════════ B4：readCsv 的二进制支 ══════════════════════════

    @Test
    @DisplayName("B4：readCsv 拿到 xlsx / 坏 xlsx / docx 字节，Node 也抛 ⇒ V2a 的明确拒绝是对的")
    void readCsvOnBinaryBytesThrowsLikeNode() {
        for (String name : List.of("readCsvOnXlsxBytesThrows", "readCsvOnCorruptXlsxBytesThrows",
                "readCsvOnDocxBytesThrows")) {
            assertThrowsAny(name, () -> VectorQaCsv.readCsv(bytes(name)));
        }
        // 三条都是 zip 支 ⇒ Java 侧抛的是 VectorQaTextFormatException("zip")，V7b 的路由要靠它分流
        for (String name : List.of("readCsvOnXlsxBytesThrows", "readCsvOnCorruptXlsxBytesThrows",
                "readCsvOnDocxBytesThrows")) {
            assertThat(catchThrowable(() -> VectorQaCsv.readCsv(bytes(name))))
                    .as("%s 的分支名", name)
                    .isInstanceOf(VectorQaTextFormatException.class)
                    .extracting(error -> ((VectorQaTextFormatException) error).branch())
                    .isEqualTo(VectorQaBinaryFormats.ZIP);
        }
    }

    /**
     * B4 里唯一一条 Node <b>成功</b>的，而且它把「V2b 把 {@code readCsv} 的 zip/cfb 两支改成
     * 转交 POI」这条原计划<b>彻底证伪</b>（台账 #231）。
     *
     * <p>原计划的前提是「.xls 字节会走 CFB 支」，实测<b>不成立</b>：{@code readCsv} 先把 Buffer
     * 解成字符串，{@code XLSX.read} 再 {@code bstrify} 回去——而 {@code bstrify} 的实现是
     * {@code !data.match(/[^\x00-\x7F]/) ? data : utf8write(data)}，{@code D0} 解出来的 U+FFFD
     * 是非 ASCII ⇒ 重新按 UTF-8 编码 ⇒ 首字节变成 {@code EF BF BD} ⇒ 分发落到
     * {@code case 0xEF} 的 {@code read_prn}，<b>跟 CFB 一点关系都没有</b>。
     *
     * <p>于是 Node 的产物是「把 .xls 字节当乱码 CSV 读」，而 V2a 已经逐字移植了那条 DSV 通道
     * ⇒ 两侧产物<b>相同</b>（投影逐字相等）。转交 POI 反而会得到一份<b>干净</b>的解析结果，
     * 那才是凭空造出来的新分叉。所以 {@code readCsv} 的 zip/cfb 两支<b>保持</b> V2a 的明确拒绝。
     */
    @Test
    @DisplayName("B4：readCsv 拿到 .xls 字节 —— Node 也落到 DSV 支，两侧投影逐字相同（#231）")
    void readCsvOnLegacyXlsBytesStaysOnTheDsvBranch() {
        String name = "readCsvOnLegacyXlsBytesProjection";
        VectorQaWorkbook workbook = VectorQaCsv.readCsv(bytes(name));
        VectorQaSheet sheet = workbook.sheets().get(0);
        ObjectNode projection = Json.obj();
        projection.put("sheetCount", workbook.sheets().size());
        projection.put("name", sheet.name());
        projection.put("headerCount", sheet.headers().size());
        projection.put("rowCount", sheet.rows().size());
        projection.put("firstHeaderLength", sheet.headers().get(0).length());
        projection.put("asciiOnly", sheet.headers().stream()
                .allMatch(header -> header.codePoints().allMatch(point -> point < 0x80)));
        assertCase(name, projection);
        // DSV 支的表名恒为 SheetJS 的 'Sheet1'，而且**不是** CFB 支（那会给出真实表名）
        assertThat(sheet.name()).isEqualTo("Sheet1");
        assertThat(projection.get("sheetCount").asInt()).isEqualTo(1);
        assertThat(projection.get("asciiOnly").asBoolean())
                .as("乱码表头里有 U+FFFD，正好证明走的是 DSV 而不是 BIFF 解析")
                .isFalse();
    }

    /**
     * Java-only：{@code <dimension>} 的 ref <b>倒序</b>时 {@code parse_ws_xml_dim} 不采纳它
     * （合法性检查是 {@code s.r<=e.r && s.c<=e.c && s.r>=0 && s.c>=0}），于是 {@code !ref}
     * 保持 {@code undefined} ⇒ {@code sheet_to_json} 第一行短路返回 {@code []}
     * ⇒ {@code headers:[]} / {@code rows:[]}，与「整个 {@code <dimension>} 缺失」同形。
     *
     * <p>为什么这一例进不了 golden：{@code XLSX.write} 写出的 ref <b>恒为升序</b>，
     * 造不出倒序 ref 的夹具（手写 ZIP 又会让夹具失去确定性）⇒ 属 #224 三分法的 ⓐ
     * （产物根本没进 golden），改成 Java-only 直接钉 {@link SheetJsGrid}
     * （与 V2a 的 {@code nullSheetsWorkbookOmitsKeyFromJson} 同法，#228 ⑤）。
     *
     * <p>⚠ 这一例是反向验证第 02 条（{@code SheetJsRange.accept} 去掉 {@code s<=e} 检查）
     * <b>唯一</b>能抓红的地方：少了检查时 {@code B1:A2} 会解出「2 行 × 0 列」的矩形，
     * {@code headerStrings()} 仍是 {@code []}（列循环一次都不进），但 {@code rawRows()}
     * 给出 {@code [[]]} 而不是 {@code []}——<b>行数为 0 与列数为 0 在两个出口上不同形</b>。
     */
    @Test
    @DisplayName("Java-only：倒序 <dimension ref> 不被采纳 ⇒ 与「没有 !ref」同形")
    void reversedDimensionReferenceIsRejected() throws Exception {
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            XSSFSheet sheet = workbook.createSheet("S");
            CTWorksheet worksheet = sheet.getCTWorksheet();
            CTSheetDimension dimension =
                    worksheet.isSetDimension() ? worksheet.getDimension() : worksheet.addNewDimension();
            dimension.setRef("B1:A2");
            SheetJsGrid grid = SheetJsGrid.read(sheet, workbook);
            assertThat(grid.headerStrings()).isEmpty();
            assertThat(grid.rawRows()).isEmpty();
        }
    }

    private static ArrayNode rowNode(List<JsonNode> row) {
        ArrayNode node = Json.arr();
        row.forEach(node::add);
        return node;
    }
}
