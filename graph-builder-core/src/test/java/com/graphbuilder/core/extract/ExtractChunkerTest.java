package com.graphbuilder.core.extract;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A 段：长文分块 {@code chunkContent}（57 例）。
 *
 * <p>这是抽取链路里<b>唯一决定「模型一次看到多少上下文」</b>的函数，切错一刀就会让一条数据行的
 * 行首路径落在上一块、描述残段落在下一块，两侧都建不出关系——所以 golden 把它的每一条降级路径
 * 都单独钉了一例：
 * <ul>
 *   <li><b>假值回落</b>（{@code falsyZeroParams} / {@code falsyEmptyStringMaxLen}）：
 *       {@code maxLen || 2400} 是 JS 真值判定，{@code 0 / '' / null} 一律回默认值。
 *       Java 侧最容易写成「0 就是 0」，那样 {@code maxLen=0} 会切出 0 长块死循环；</li>
 *   <li><b>句子边界 → 逗号降级 → 纯硬切</b>三级（{@code sentenceBoundary} / {@code commaFallback} /
 *       {@code hardCutNoPunctuation}）：只有纯硬切才回退 {@code overlap} 步长，
 *       自然分界处切割时从边界继续（{@code foundBoundary ? bestCut : max(1, bestCut-overlap)}）；</li>
 *   <li><b>行边界优先</b>（{@code preferLineBreaks*} 三例）：CSV / 表格内容先扫 {@code \n}，
 *       扫不到再落回句子边界，开关为假时连扫都不扫；</li>
 *   <li><b>表格 / 列表原子性</b>（{@code tableAtomic} … {@code blankLineResetsFlags} 八例）：
 *       同类行聚成一段不拆，形态切换时先 flush；</li>
 *   <li><b>JS 数值口径</b>（{@code stringMaxLen} / {@code floatMaxLen} / {@code negativeOverlap} 五例）：
 *       {@code maxLen} 是字符串 {@code '40'} 时行为与数字 {@code 40} 相同；是 {@code 40.7} 时
 *       游标恒为小数、一个边界字符都取不到，于是恒走纯硬切；{@code overlap} 为负时
 *       {@code prev.slice(-overlap)} 变成 {@code slice(|overlap|)}。</li>
 * </ul>
 *
 * <p>{@code exactBoundaryNotFlushed} 单独钉住 {@code overlap === 0} 时
 * {@code prev.slice(-0) === prev.slice(0)}——<b>整个 prev</b>，不是空串。
 */
@DisplayName("长文分块：chunkContent 的 57 个用例")
class ExtractChunkerTest {

    @AfterAll
    static void guard() {
        ExtractGolden.assertSectionSize("chunk");
        ExtractGolden.assertSectionCovered("chunk");
    }

    private void assertCase(String name) {
        JsonNode record = ExtractGolden.record("chunk", name);
        List<String> actual = ExtractChunker.chunk(
                ExtractGolden.arg(record, "content"),
                ExtractGolden.arg(record, "maxLen"),
                ExtractGolden.arg(record, "overlap"),
                ExtractGolden.arg(record, "maxBlocks"),
                ExtractGolden.arg(record, "preferLineBreaks"));
        assertThat(actual).as("chunk.%s：块内容逐字对拍", name)
                .containsExactlyElementsOf(ExtractGolden.stringList(record.path("blocks").asText()));
        assertThat(actual.size()).as("chunk.%s：块数", name).isEqualTo(record.path("count").asInt());
        // 长度单独再比一次：块内容是 UTF-16 码元序列，代理对被从中间切开时
        // 「内容相等」与「长度相等」是两条独立的断言（emoji 那例靠这条才看得出差别）
        assertThat(actual.stream().map(String::length).toList())
                .as("chunk.%s：每块的 String.length()（UTF-16 码元数）", name)
                .containsExactlyElementsOf(ExtractGolden.intList(record.path("lengths").asText()));
        ExtractGolden.markCovered("chunk", name);
    }

    @Test
    @DisplayName("空内容与标量内容：全空白回空表（不是单块空串），数字走 String()")
    void emptyAndScalarContent() {
        List.of("emptyString", "whitespaceOnly", "nullContent", "undefinedContent",
                "numberContent", "shortSingle").forEach(this::assertCase);
    }

    @Test
    @DisplayName("JS 真值回落：0 / '' / null / undefined 一律回到 2400 / 200 / 10")
    void falsyParamsFallBackToDefaults() {
        List.of("defaultsApplied", "defaultsAppliedShort", "falsyZeroParams",
                "falsyEmptyStringMaxLen", "falsyZeroParamsSentinel").forEach(this::assertCase);
    }

    @Test
    @DisplayName("段落拼接与 overlap 尾带：装不下才 flush，尾带会超长时不重叠")
    void paragraphJoinAndOverlap() {
        List.of("twoParagraphsJoin", "overlapTailCarried", "overlapSkippedWhenTooLong",
                "exactBoundaryNotFlushed").forEach(this::assertCase);
    }

    @Test
    @DisplayName("超长段落硬切：句子边界 → 逗号降级 → 无标点纯硬切 + overlap 回退")
    void hardCutBoundaryLadder() {
        List.of("sentenceBoundary", "commaFallback", "hardCutNoPunctuation",
                "newlineInsideLongParagraph",
                // 句子边界集与降级边界集里的**每一个字符**都单独钉一例：
                // 首轮反向验证把 '；' 从集合里删掉是绿的，因为原有 42 例只出现过 '。' 与 '，'
                "sentenceFullWidthSemicolon", "sentenceFullWidthExclamation",
                "sentenceFullWidthQuestion", "sentenceAsciiSemicolon", "sentenceAsciiPeriod",
                "softBoundaryAsciiComma", "softBoundaryDun", "softBoundarySpace")
                .forEach(this::assertCase);
    }

    @Test
    @DisplayName("preferLineBreaks：行边界优先于句子边界，开关为假时连扫都不扫")
    void preferLineBreaks() {
        List.of("preferLineBreaksRows", "preferLineBreaksNoNewlineInRange",
                "preferLineBreaksFalsy").forEach(this::assertCase);
    }

    @Test
    @DisplayName("表格 / 列表原子性：同类行聚成一段，形态切换与空行都会先 flush")
    void atomicTableAndList() {
        List.of("tableAtomic", "listAtomic", "tableThenTextTransition", "tableSplitFromNeighbours",
                "oversizeTablePreferLineBreaks", "oversizeListHardCut", "listMarkerVariants",
                "blankLineResetsFlags",
                // /^[-*•]|\d+[.)）]/ 的第二个分支**没有 ^ 锚**：行内出现「数字 + . ) ）」整行就算列表项
                "listMarkerDigitsMidLine", "listMarkerFullWidthParenMidLine")
                .forEach(this::assertCase);
    }

    @Test
    @DisplayName("maxBlocks 上限：段落循环、硬切循环、末尾 slice 三处都要卡住")
    void maxBlocksCap() {
        List.of("maxBlocksCap", "maxBlocksStopsHardCut", "maxBlocksOneWithShortText",
                "defaultMaxBlocksCaps").forEach(this::assertCase);
    }

    @Test
    @DisplayName("UTF-16、行尾与宽空白：代理对按码元切、CRLF 的 \\r 被吃掉、NBSP / 全角空格")
    void unicodeAndLineEndings() {
        List.of("unicodeAndSurrogate", "crlfLineEndings", "trailingBlankParagraphs",
                "indentedLines",
                // JS 的 trim() 认 U+00A0 / U+3000，Java 的 String.trim() 不认（只剥 <= U+0020）：
                // 反向验证把 JsonValues.jsTrim 换成 String.trim() 原本是绿的，补这两例才红
                "nbspIsTrimmed", "ideographicSpaceSplitsParagraph").forEach(this::assertCase);
    }

    @Test
    @DisplayName("JS 数值口径：字符串 / 小数 maxLen、小数 maxBlocks、负 overlap")
    void jsNumericCoercion() {
        List.of("stringMaxLen", "stringMaxLenSameAsNumber", "floatMaxLen", "floatMaxLenFloored",
                "negativeOverlap",
                // 这两例把小数 / 字符串 maxLen 真的送进 pushHard：游标恒为小数时
                // remaining[j] 一律 undefined（一个边界都找不到）；游标是字符串 '40' 且
                // 下标 40 处正好是边界时 bestCut = '40' + 1 = **'401'**（字符串拼接）
                "floatMaxLenHardCutNoIndex", "stringMaxLenBoundaryConcat").forEach(this::assertCase);
    }
}
