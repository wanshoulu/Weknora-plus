package com.graphbuilder.core.extract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * C 段：回包解析（23 例）——{@code _parseExtractionResult}。
 *
 * <p>这是「模型输出」进图谱的<b>唯一入口</b>，三条出口的键序都是契约：
 * 正常 {@code {entities,relations,discardedTypeItems}}、
 * 抢救 {@code {…,discardedTypeItems:0,salvaged:true}}、
 * 失败 {@code {entities:[],relations:[],discardedTypeItems:0,parseError}}。
 * {@code salvaged} 与 {@code parseError} 会被上层拿去决定「要不要重跑这一块」，
 * 键序或多一个键都会让 {@code /extract-progress} 的口径漂掉。
 *
 * <p>golden 钉住的几处 JS 怪癖：
 * <ul>
 *   <li><b>markdown 围栏的 {@code (?:json)?} 大小写敏感</b>：{@code ```JSON} 不算语言标注，
 *       但 {@code [\s\S]*?} 照样取到内容；围栏后跟 NBSP 也能匹配（Java 的窄 {@code \s}
 *       在这里等价，因为紧跟的 {@code group(1)} 一定会被 {@code jsTrim} 一次）；</li>
 *   <li><b>无围栏时取「第一个 {@code {} 到最后一个 {@code }}」</b>，且要求 {@code endIdx > startIdx}；</li>
 *   <li><b>{@code parsed} 为 {@code null} 时 Node 抛 TypeError</b> ⇒ 落到抢救分支，
 *       不是「当空对象处理」；{@code entities} 是<b>真值但非数组</b>时 {@code .map} 不是函数
 *       ⇒ 同样抛 ⇒ 抢救；而 {@code parsed} 是数组 / 数字时 {@code entities} 是 {@code undefined}
 *       ⇒ {@code || []} ⇒ 空数组，<b>不</b>抛；</li>
 *   <li><b>{@code discardedTypeItems} 只计类型不匹配</b>：名字长度过滤（≤1 或 ≥100）与
 *       自环关系丢弃<b>都不计入</b>；</li>
 *   <li><b>{@code parseError} 只截 {@code String(e.message)}</b>（180 字符），
 *       不含前面那段固定前缀；V8 的 {@code SyntaxError} 文案不可移植 ⇒ 两侧同折成 {@code <syntax>}
 *       （台账 #166 / #175 口径），但 {@code output preview:} 之后的 200 字符预览<b>照样逐字比</b>。</li>
 * </ul>
 */
@DisplayName("GraphExtractor C 段：回包解析的 23 个用例")
class GraphExtractorParseTest {

    private static final String SECTION = "parse";

    @AfterAll
    static void guard() {
        GraphExtractorGolden.assertSectionSize(SECTION);
        GraphExtractorGolden.assertSectionCovered(SECTION);
    }

    /**
     * 解释器：按 {@code args.op} 分派。
     *
     * <p>⚠ {@code batch} 缺省时用 golden 顶层的 {@code defaultBatch}（生成器的 {@code BATCH1}）——
     * {@code sourceDoc} 回落的是<b>批次首个 doc 的 id</b>，不把默认批次记进 golden，
     * Java 侧就得自己编一个 doc id，那等于把一半契约藏进代码里。
     */
    private void assertCase(String name) {
        ObjectNode args = GraphExtractorGolden.args(SECTION, name);
        GraphExtractorGolden.Run run = GraphExtractorGolden.run(SECTION, name);
        ObjectNode parsed = run.extractor()
                .parseExtractionResult(args.path("llmOutput").asText(), GraphExtractorGolden.parseBatch(args));
        GraphExtractorGolden.eraseParseError(parsed);
        JsonNode out = "salvagedFlagKeyOrder".equals(name) ? GraphExtractorGolden.keys(parsed) : parsed;
        GraphExtractorGolden.assertCase(SECTION, name, GraphExtractorGolden.state(out), run.logs());
    }

    @Test
    @DisplayName("纯 JSON 与 markdown 围栏：json 标注大小写敏感，围栏后跟 NBSP 也能取到内容")
    void plainAndFenced() {
        List.of("plainJson", "fencedJson", "fencedWithoutLanguage", "fencedUpperLanguageTag",
                "fencedNbspAfterTag").forEach(this::assertCase);
    }

    @Test
    @DisplayName("散文包裹：取第一个 { 到最后一个 }，完全没有花括号 / 空串则走失败出口")
    void braceExtraction() {
        List.of("proseAroundJson", "firstBraceToLastBrace", "noBracesAtAll", "emptyString")
                .forEach(this::assertCase);
    }

    @Test
    @DisplayName("截断抢救：已闭合的对象仍可回收，回收不到才落失败出口，salvaged 键序固定")
    void truncationSalvage() {
        List.of("truncatedSalvageable", "truncatedUnsalvageable", "salvagedFlagKeyOrder")
                .forEach(this::assertCase);
    }

    @Test
    @DisplayName("条目过滤：discardedTypeItems 只计类型不匹配，名字长度与自环丢弃不计入")
    void itemFilters() {
        List.of("unknownTypesDiscardedAndCounted", "shortNamesFilteredNotCounted",
                "singleCharNameDropped", "hundredCharNameDropped", "selfLoopRelationDropped")
                .forEach(this::assertCase);
    }

    @Test
    @DisplayName("parsed 的三种异常形状：null / 真值非数组抛进抢救，数组 / 数字得空数组")
    void nonObjectParsed() {
        List.of("entitiesNotArrayThrowsIntoSalvage", "parsedIsNull", "parsedIsNumber", "parsedIsArray")
                .forEach(this::assertCase);
    }

    @Test
    @DisplayName("menu 透传成 fields，空批次的 sourceDoc 是空串")
    void fieldsAndBatch() {
        List.of("menuPassesThroughToFields", "emptyBatchSourceDocEmpty").forEach(this::assertCase);
    }
}
