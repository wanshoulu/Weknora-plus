package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.graphbuilder.core.json.Json;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.graphbuilder.core.vectorqa.VectorQaGolden.args;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.assertCase;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * C 段：{@code csv} 87 例 —— Node {@code tools/vector-qa/workbook.js} 的 {@code readCsv}，
 * 也就是 SheetJS 在 {@code {type:'string', raw:true}} 下的 DSV 通道。
 *
 * <p>这一段钉的<b>不是</b>「CSV 应该怎么解析」，而是「SheetJS 会怎么解析」——两者在十来个地方
 * 不一致，而且不一致的点全都在<b>用户能上传出来的输入</b>上（尾随换行、引号位置、分号/竖线、
 * {@code sep=} 前缀、BOM）。逐条对应的 golden 用例名都写在各组的 {@code @DisplayName} 里。
 *
 * <p>⚠ 两处<b>刻意不复用</b>既有件，别顺手「统一」掉：
 * <ul>
 *   <li>{@code core/text/CsvParser}（org-graph 的严格逗号解析）——它对引号位置、重复表头、
 *       行列数不齐一律<b>判错</b>，而这里是<b>尽量读出点什么</b>，同一份输入结论可以相反；</li>
 *   <li>{@code core/text/SheetJsFormat}（2D-2 的 SSF 渲染）——{@code raw:true} 让
 *       {@code finish_cell} 在类型识别之前就短路了，这条通道<b>一个数字都不会被格式化</b>
 *       （{@code readCsvNumbersStayStrings} / {@code readCsvDateTextStaysString} 钉住）。</li>
 * </ul>
 *
 * <p>两例是<b>已登记的行为分叉</b>（台账 #226，{@link #documentedDivergences()}）：
 * {@code .csv} 里装 HTML 表格或 SocialCalc 存档时 Node 会走 SheetJS 的旁路解析器，
 * Java 侧没有移植那两条通道，改为抛 {@link VectorQaTextFormatException}。
 * golden 照实记 Node 的产物，测试<b>同时</b>断言两边（#69 同法）。
 */
@DisplayName("vector-qa 工作表 C：readCsv 的 SheetJS DSV 通道（87 例）")
class VectorQaCsvTest {

    private static final String SECTION = "csv";

    /** golden 照实记 Node、Java 刻意不同的两例，走 {@link #documentedDivergences()} 单独断言。 */
    private static final List<String> DIVERGENT_CASES = List.of(
            "readCsvHtmlTableDivergesToHtmlParser", "readCsvSocialCalcPrefixDivergesToEth");

    private static final List<String> BLANK_CASES = List.of(
            "readCsvEmptyString", "readCsvSingleNewline", "readCsvTwoNewlinesKeepBothRows",
            "readCsvTrailingNewlineAddsNoRow", "readCsvNoTrailingNewline",
            "readCsvBlankRowInMiddleKept", "readCsvLeadingBlankRowsKept",
            "readCsvWhitespaceOnlyCellTrimmedInHeader");

    private static final List<String> LINE_ENDING_CASES = List.of(
            "readCsvCrlf", "readCsvLoneCrIsRowSeparator", "readCsvMixedEndings",
            "readCsvCrlfBeforeQuotedCell", "readCsvCrlfInsideQuotesNormalizedToLf");

    private static final List<String> SEPARATOR_CASES = List.of(
            "readCsvSemicolonSeparator", "readCsvPipeSeparator", "readCsvTabSeparator",
            "readCsvTieSemiBeatsPipe", "readCsvTieCommaBeatsTab", "readCsvMajoritySeparatorWins",
            "readCsvNoSeparatorFallsBackToComma", "readCsvSeparatorInsideQuotesNotCounted",
            "readCsvSemiOnlyInsideQuotesFallsBackToComma", "readCsvGuessSepOnlySniffsFirst1024",
            "readCsvGuessSepLateSeparatorsDoNotVote");

    private static final List<String> SEP_PRAGMA_CASES = List.of(
            "readCsvSepPragmaCrLf", "readCsvSepPragmaLoneCr", "readCsvSepPragmaLf",
            "readCsvSepPragmaWithoutNewlineKeepsWholeText", "readCsvSepPragmaAlone",
            "readCsvSepPragmaCommaThenNewlineEmptiesText", "readCsvSepPragmaOddCharFallsBackToGuess",
            "readCsvSepPragmaTab", "readCsvSepPragmaEmptyFallsBackToGuess",
            "readCsvSepPragmaSecondCharIgnored", "readCsvSepPragmaIsCaseSensitive");

    private static final List<String> QUOTE_CASES = List.of(
            "readCsvQuotedSeparatorAndEscapedQuote", "readCsvQuotedNewline",
            "readCsvQuoteNotAtCellStartIsLiteral", "readCsvQuoteTogglesOnlyAtCellStart",
            "readCsvUnclosedQuoteSwallowsRest", "readCsvLoneQuoteBecomesBlank",
            "readCsvEmptyQuotedCellsBecomeBlank", "readCsvQuotedEmptyThenValue",
            "readCsvQuotedEscapeMidRow", "readCsvOddQuoteNotAtCellStartDoesNotOpenQuote");

    private static final List<String> RECTANGLE_CASES = List.of(
            "readCsvShortRowPaddedWithEmpty", "readCsvLongRowWidensHeaderRow",
            "readCsvEmptyCellsRow", "readCsvOnlySeparators", "readCsvUnevenThreeRows");

    private static final List<String> BOM_CASES = List.of(
            "readCsvBomStripped", "readCsvBomInsideValueKept", "readCsvSecondBomEatenByHeaderTrim",
            "readCsvBomThenAngleGoesXlmlPrn", "readCsvDoubleBomThenAngleGoesXlmlPrn",
            "readCsvBomBeforeQuoteEnablesQuoting");

    private static final List<String> RAW_TYPE_CASES = List.of(
            "readCsvNumbersStayStrings", "readCsvBooleansStayStrings",
            "readCsvFormulaTextStaysString", "readCsvDateTextStaysString");

    private static final List<String> HEADER_AND_ENCODING_CASES = List.of(
            "readCsvHeadersTrimmedRowsNot", "readCsvHeaderSpacesBecomeEmpty",
            "readCsvUtf8Cjk", "readCsvSurrogatePair", "readCsvRealisticTestset",
            "readCsvBufferInputDecodesUtf8", "readCsvInvalidByteBecomesReplacement",
            "readCsvTruncatedSequenceBecomesOneReplacement",
            "readCsvOverlongSequenceBecomesTwoReplacements",
            "readCsvSurrogateSequenceBecomesThreeReplacements", "readCsvBufferWithBomStripped");

    private static final List<String> SNIFF_CASES = List.of(
            "readCsvLeadingAngleWithCommaGoesPrn", "readCsvLeadingQuoteSkipsXlmlSniff",
            "readCsvQuotedGtHiddenFromXlmlSniff", "readCsvLeadingSpacesThenAngleGoesPrn",
            "readCsvLeadingNewlinesDroppedBeforeAngleSniff", "readCsvHtmlWithoutTableThrows",
            "readCsvXmlDeclarationThrows", "readCsvAngleGtBeforeCommaGoesXlml",
            "readCsvPkHeaderNeedsLowBytesToBeZip", "readCsvSingleDigitIsNotDbf",
            "readCsvDigitWithTwoNulsIsNotDbf", "readCsvDoubleBomThenAngleGoesXlml");

    private static final List<String> COERCION_CASES = List.of(
            "readCsvNullInputCoercesToEmpty", "readCsvFalsyNumberCoercesToEmpty");

    @AfterAll
    static void guard() {
        VectorQaGolden.assertSectionSize(SECTION);
        VectorQaGolden.assertSectionCovered(SECTION);
        VectorQaGolden.assertTotal();
    }

    @Test
    @DisplayName("空与边界：尾随换行不多出一行、空行照出、range 至少 1×1")
    void blankAndBoundary() {
        assertReadCsv(BLANK_CASES);
    }

    @Test
    @DisplayName("行结束符：\\n \\r \\r\\n 都算一行，引号内的 \\r\\n 先被归一成 \\n")
    void lineEndings() {
        assertReadCsv(LINE_ENDING_CASES);
    }

    @Test
    @DisplayName("guess_sep：多数票赢、打平按权重（逗号 3 > 制表 2 > 分号 1 > 竖线 0）、票只数前 1024 字符")
    void separatorSniffing() {
        assertReadCsv(SEPARATOR_CASES);
    }

    @Test
    @DisplayName("sep= 前缀：只有紧跟 \\r\\n / \\r / \\n 才生效，否则整串照旧当数据且回落嗅探")
    void separatorPragma() {
        assertReadCsv(SEP_PRAGMA_CASES);
    }

    @Test
    @DisplayName("引号：只在格子开头才翻转 instr，未闭合吞掉剩余，单个引号 slice(1,-1) 变空格子")
    void quotes() {
        assertReadCsv(QUOTE_CASES);
    }

    @Test
    @DisplayName("矩形化：空格子不进表但 range 照样生长，defval:'' 补出矩形")
    void rectangularization() {
        assertReadCsv(RECTANGLE_CASES);
    }

    @Test
    @DisplayName("BOM：只剥第一个，第二个是被表头 trim 吃掉的（JS 空白集含 U+FEFF）")
    void byteOrderMark() {
        assertReadCsv(BOM_CASES);
    }

    @Test
    @DisplayName("raw:true：数字 / 布尔 / 日期 / 公式一律是字符串，SSF 渲染整段不参与")
    void rawKeepsEverythingAsString() {
        assertReadCsv(RAW_TYPE_CASES);
    }

    @Test
    @DisplayName("表头 trim 而数据行不 trim；Buffer 通道按 WHATWG 口径把畸形字节换成 U+FFFD")
    void headersAndEncoding() {
        assertReadCsv(HEADER_AND_ENCODING_CASES);
    }

    @Test
    @DisplayName("首字节分发：read_plaintext 跳前导空白、parse_xlml 的 opening 嗅探、短输入落不进 DBF")
    void formatSniffing() {
        assertReadCsv(SNIFF_CASES);
    }

    @Test
    @DisplayName("String(buffer || '')：非 Buffer 的假值一律折成空文本")
    void nonBufferCoercion() {
        assertReadCsv(COERCION_CASES);
    }

    /**
     * 台账 #226：两条<b>已登记的行为分叉</b>。
     *
     * <p>断言分两半，缺一不可：① golden 里记的确实是 Node 的成功产物（否则「Node 也拒绝」
     * 就不叫分叉，这条断言就是把分叉钉在纸面上）；② Java 抛
     * {@link VectorQaTextFormatException} 且 {@code branch()} 是 SheetJS 那条旁路的名字
     * ——路由层要靠这个 label 决定回什么错，不能只靠「抛了」。
     *
     * <p>⚠ 这两例<b>不能</b>塞进 {@link #assertReadCsv}：那套是「Java 产物 == golden」的
     * 逐字对拍，而这里两侧产物刻意不同。
     */
    @Test
    @DisplayName("已登记分叉 #226：HTML 表格与 SocialCalc 存档，Node 走旁路解析、Java 明确拒绝")
    void documentedDivergences() {
        for (String name : DIVERGENT_CASES) {
            JsonNode goldenSheets = Json.read(VectorQaGolden.expected(SECTION, name)).path("sheets");
            assertThat(goldenSheets)
                    .as("golden.%s.%s 应记录 Node 的成功产物（不是 Java 的）", SECTION, name)
                    .hasSize(1);
            assertThat(goldenSheets.get(0).path("name").asText()).isEqualTo("Sheet1");
            Throwable thrown = catchThrowable((ThrowingCallable) () -> readCsv(args(SECTION, name)));
            assertThat(thrown)
                    .as("golden.%s.%s：Java 侧应拒绝这条未移植的旁路", SECTION, name)
                    .isInstanceOf(VectorQaTextFormatException.class);
            assertThat(((VectorQaTextFormatException) thrown).branch()).isIn("html", "eth");
            VectorQaGolden.markCovered(SECTION, name);
        }
        // HTML 那支的两个出口必须分开：找不到表时照抄 Node 的文案（会经路由回给前端），
        // 找到表时才是「未移植」——文案混用会让前端看到自相矛盾的提示
        assertThat(catchThrowable((ThrowingCallable) () -> VectorQaCsv.readCsvText("<div>x</div>,y\n")))
                .hasMessage(VectorQaCsv.HTML_NO_TABLE_MESSAGE);
    }

    /**
     * 「字节不够八位」的哨兵必须是 {@code charCodeAt} 越界那种「比什么都不成立」的值。
     *
     * <p>golden 的 {@code readCsvSingleDigitIsNotDbf} 已经钉住了产物，这里钉的是<b>为什么</b>：
     * {@code 0x30} / {@code 0x31} 都在 {@code DBF_SUPPORTED_VERSIONS} 里，
     * 只要哨兵取 {@code 0} 或 {@code -1}，{@code n[2] <= 12 && n[3] <= 31} 就会成立，
     * 一个内容为 {@code "1"} 的 CSV 会被整例拒收。
     */
    @Test
    @DisplayName("firstbyte 哨兵：缺位字节既不能满足 <= 12 也不能满足 <= 31")
    void missingBytesNeverSatisfyComparisons() {
        assertThat(VectorQaCsv.readCsvText("1").sheets().get(0).headers()).containsExactly("1");
        assertThat(VectorQaCsv.readCsvText("0").sheets().get(0).headers()).containsExactly("0");
        assertThat(VectorQaCsv.readCsvText("1\u0000\u0000").sheets().get(0).headers())
                .containsExactly("1\u0000\u0000");
        // 补齐第 4 字节才真的落进 DBF 分支（Node 会去解析 DBF，Java 拒绝）
        assertThat(branchOf("1\u0000\u0000\u0000")).isEqualTo("dbf");
    }

    /**
     * 未移植分支的<b>拒绝面</b>（Java 侧独有，不进 golden）。
     *
     * <p>这些输入在 Node 侧要么被 SheetJS 的二进制解析器接走（真 xlsx 改名 {@code .csv}
     * 会被当 zip 打开），要么抛内部错误——两侧都不适合逐字对拍，所以只钉
     * 「Java 拒绝、且 {@code branch()} 说得出是哪条」。<b>zip 与 cfb 两支 V2b 会改成转交
     * POI 的 {@code WorkbookReader}</b>（那正是 Node 的实际行为），其余保持拒绝。
     */
    @Test
    @DisplayName("未移植分支：branch() 要能报出 SheetJS 的分发名（zip/cfb 两支 V2b 转交 POI）")
    void unportedBranchesAreLabelled() {
        assertThat(branchOf("PK\u0003\u0004rest,of,text\n")).isEqualTo("zip");
        assertThat(branchOf("\u0000\u0000\u0002\u0000lotus\n")).isEqualTo("lotus");
        assertThat(branchOf("{\\rtf1 a,b\n")).isEqualTo("rtf");
        assertThat(branchOf("\u0003dbf,rows\n")).isEqualTo("dbf");
        assertThat(branchOf("<x>,y\n")).isEqualTo("xlml");
        assertThat(branchOf("<table><tr><td>a</td></tr></table>")).isEqualTo("html");
        assertThat(branchOf("socialcalc:version:1.0\n")).isEqualTo("eth");
        assertThat(branchOf("TABLE\n0,1\n")).isEqualTo("dif");
    }

    /**
     * 表头 trim 用的是 JS 的宽空白集，不是 {@code String.trim()}。
     *
     * <p>单独拎出来是因为这条<b>不在 golden 里也不该在</b>：宽空白集本身已由
     * {@code JsonValues.jsTrim} 的对拍钉住（台账 #177），这里只钉「{@code readCsv}
     * 确实走了它」——否则把 {@code jsTrim} 换成 {@code String.trim()}，
     * C 段的 81 例<b>一个都不会红</b>（语料里没有 NBSP 表头）。
     */
    @Test
    @DisplayName("表头 trim 走 JS 宽空白集（NBSP / U+3000 也吃），不是 String.trim()")
    void headersUseJsTrim() {
        VectorQaWorkbook workbook = VectorQaCsv.readCsvText("\u00a0ID\u3000,\u2028名称\u2029\n1,2\n");
        assertThat(workbook.sheets().get(0).headers()).containsExactly("ID", "名称");
        // 数据行不 trim：同样的宽空白原样留着
        VectorQaWorkbook rows = VectorQaCsv.readCsvText("a,b\n\u00a01\u00a0,2\n");
        assertThat(rows.sheets().get(0).rows().get(0).get(0).asText()).isEqualTo("\u00a01\u00a0");
    }

    /**
     * {@code name || 'csv'} 那条回落取不到：{@code sheet_to_workbook} 恒把单表命名成
     * {@code Sheet1}。钉住它是为了日后有人「顺手把默认名改成 csv」时能红。
     */
    @Test
    @DisplayName("表名恒为 Sheet1，workbook.js 里 name || 'csv' 的回落是死代码")
    void sheetNameIsAlwaysSheet1() {
        for (String text : List.of("", "a,b\n", "\n\n\n", "<a,b\n", "sep=;\na;b\n")) {
            assertThat(VectorQaCsv.readCsvText(text).sheets().get(0).name())
                    .as("输入 %s", Json.quote(text))
                    .isEqualTo(VectorQaCsv.DEFAULT_SHEET_NAME);
        }
    }

    /** 分隔符嗅探的单点断言：golden 记的是产物，这里直接钉「选了哪个分隔符」。 */
    @Test
    @DisplayName("guessSep：四种分隔符、打平的权重裁决、一个都没有时回落逗号")
    void guessSepPicksByCountThenWeight() {
        assertThat(VectorQaCsv.guessSep("a,b")).isEqualTo(',');
        assertThat(VectorQaCsv.guessSep("a;b;c")).isEqualTo(';');
        assertThat(VectorQaCsv.guessSep("a\tb")).isEqualTo('\t');
        assertThat(VectorQaCsv.guessSep("a|b")).isEqualTo('|');
        assertThat(VectorQaCsv.guessSep("a;b|c")).as("分号 1 > 竖线 1，权重 1 > 0").isEqualTo(';');
        assertThat(VectorQaCsv.guessSep("a,b\tc")).as("逗号 1 = 制表 1，权重 3 > 2").isEqualTo(',');
        assertThat(VectorQaCsv.guessSep("abc")).as("一个都没数到 ⇒ 按权重排 ⇒ 逗号").isEqualTo(',');
        assertThat(VectorQaCsv.guessSep("\"a;b;c\",d")).as("引号内不数票").isEqualTo(',');
    }

    /** {@code opening.replace(/".*?"/g, "")} 的手写实现：JS 的 {@code .} 不吃四个行终止符。 */
    @Test
    @DisplayName("stripQuotedSpans：非贪婪、匹配失败就从下一字符重试、跨行的引号对不算")
    void stripQuotedSpansMatchesJsRegex() {
        assertThat(VectorQaCsv.stripQuotedSpans("<a>,b")).isEqualTo("<a>,b");
        assertThat(VectorQaCsv.stripQuotedSpans("<\"a>b\",c")).isEqualTo("<,c");
        assertThat(VectorQaCsv.stripQuotedSpans("<\"a\nb\">,c")).as("引号对跨行 ⇒ 不匹配").isEqualTo("<\"a\nb\">,c");
        assertThat(VectorQaCsv.stripQuotedSpans("<\"a\u2028b\">,c")).as("U+2028 也是行终止符").isEqualTo("<\"a\u2028b\">,c");
        assertThat(VectorQaCsv.stripQuotedSpans("<\"a\u0085b\">,c"))
                .as("⚠ U+0085 在 JS 里**不是**行终止符（Java 的正则默认当它是）⇒ 引号对照样抹掉")
                .isEqualTo("<>,c");
        assertThat(VectorQaCsv.stripQuotedSpans("\"")).isEqualTo("\"");
    }

    /** WHATWG 与 JDK 的 UTF-8 解码在代理区上分叉，{@code JsUtf8} 存在的唯一理由。 */
    @Test
    @DisplayName("JsUtf8：畸形字节按 WHATWG 逐字节重试（ED A0 80 给 3 个 U+FFFD，JDK 只给 1 个）")
    void jsUtf8MatchesNodeReplacementGranularity() {
        assertThat(com.graphbuilder.core.text.JsUtf8.decode(new byte[] {0x61, (byte) 0xFF, 0x62}))
                .isEqualTo("a\uFFFDb");
        assertThat(com.graphbuilder.core.text.JsUtf8.decode(new byte[] {(byte) 0xE5, (byte) 0x9F, 0x0A}))
                .isEqualTo("\uFFFD\n");
        assertThat(com.graphbuilder.core.text.JsUtf8.decode(new byte[] {(byte) 0xC0, (byte) 0xAF}))
                .isEqualTo("\uFFFD\uFFFD");
        assertThat(com.graphbuilder.core.text.JsUtf8.decode(
                new byte[] {(byte) 0xED, (byte) 0xA0, (byte) 0x80, 0x0A}))
                .as("JDK 的 new String 这里只给 1 个 U+FFFD")
                .isEqualTo("\uFFFD\uFFFD\uFFFD\n");
        assertThat(com.graphbuilder.core.text.JsUtf8.decode("功能".getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                .isEqualTo("功能");
        assertThat(com.graphbuilder.core.text.JsUtf8.decode(null)).isEmpty();
    }

    private static void assertReadCsv(List<String> names) {
        for (String name : names) {
            JsonNode caseArgs = args(SECTION, name);
            assertThat(DIVERGENT_CASES).as("%s 不该同时出现在两组里", name).doesNotContain(name);
            if (VectorQaGolden.record(SECTION, name).has("throws")) {
                VectorQaGolden.assertThrows(SECTION, name, () -> readCsv(caseArgs));
            } else {
                assertCase(SECTION, name, readCsv(caseArgs).toJson());
            }
        }
    }

    /** {@code args} 的三选一 → 对应的 Java 入口（Buffer 通道 / 字符串通道 / 非 Buffer 假值）。 */
    private static VectorQaWorkbook readCsv(JsonNode caseArgs) {
        byte[] bytes = VectorQaGolden.csvBytes(caseArgs);
        if (bytes != null) {
            return VectorQaCsv.readCsv(bytes);
        }
        if (caseArgs.has("nonString")) {
            return VectorQaCsv.readCsvText(VectorQaGolden.csvNonString(caseArgs));
        }
        return VectorQaCsv.readCsvText(VectorQaGolden.csvText(caseArgs));
    }

    private static String branchOf(String text) {
        Throwable thrown = catchThrowable((ThrowingCallable) () -> VectorQaCsv.readCsvText(text));
        assertThat(thrown).as("输入 %s 应被拒绝", Json.quote(text)).isInstanceOf(VectorQaTextFormatException.class);
        return ((VectorQaTextFormatException) thrown).branch();
    }
}
