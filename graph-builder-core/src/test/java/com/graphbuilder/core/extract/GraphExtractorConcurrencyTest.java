package com.graphbuilder.core.extract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.IntNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * R 段：并发夹法与 gleaning 开关（25 例）——{@code clampConcurrency} / {@code gleaningEnabled}。
 *
 * <p>这一段是反向验证照出来的<b>观测盲区</b>：{@code extractFromDocsResumable} 的并发口径在
 * K–Q 七段的任何断言面上都不可观测——worker 池的宽度既不改变调用序（两侧都是 doc 下标序）、
 * 也不改变产物，而 O 段对拍注入的还是单线程 FIFO executor。于是变异
 * {@code Number(opts.concurrency) || 3} 的 0 分支（O1）与上限 {@code 8 → 4}（O2）双双跑绿。
 *
 * <p>golden 的口径<b>不是</b>「生成器再抄一遍 JS 表达式」（那是循环自证），而是从
 * {@code tools/graph-extractor.js} 里<b>机械抽取那一行</b>再 eval：
 * <ul>
 *   <li>{@code var concurrency = Math.max(1, Math.min(Number(opts.concurrency) || 3, 8));}
 *       —— Node 改了这行，生成器的正则失配并直接报错；</li>
 *   <li>记的是 {@code for (w = 0; w < concurrency; w++)} 真正起到的 <b>worker 数</b>，
 *       即 <b>ceil 之后</b>的整数（{@code 2.5} 起 3 个）——与 {@link GraphExtractor#clampConcurrency}
 *       直接返回 ceil 后的整数对齐；</li>
 *   <li>{@code if (opts.gleaning !== false)} 是<b>严格比较</b> ⇒ 只有字面量 {@code false}
 *       能关掉补捞，{@code 0} / {@code ''} / {@code null} / {@code 'false'} 都算开。</li>
 * </ul>
 *
 * <p>抽到的两段原文同时写进 golden 顶层的 {@code concurrencyExpr} / {@code gleaningExpr}，
 * 由 {@link GraphExtractorGolden#assertExtractedExpressions()} 逐字对拍 ⇒
 * 「Java 的转录」与「Node 的原文」两端都被钉住。
 */
@DisplayName("GraphExtractor R 段：并发夹法与 gleaning 开关的 25 个用例")
class GraphExtractorConcurrencyTest {

    private static final String SECTION = "concurrency";

    @AfterAll
    static void guard() {
        GraphExtractorGolden.assertSectionSize(SECTION);
        GraphExtractorGolden.assertSectionCovered(SECTION);
        GraphExtractorGolden.assertExtractedExpressions();
    }

    /**
     * 解释器：按 {@code args.op} 分派。两个方法都是<b>纯静态</b>的（不碰实例、不出网、
     * 不读时钟），所以这一段既不需要 {@code opts} 构造被测对象，也不会产生 {@code logs}。
     */
    private void assertCase(String name) {
        ObjectNode args = GraphExtractorGolden.args(SECTION, name);
        JsonNode opts = args.path("opts");
        JsonNode out;
        if ("clampConcurrency".equals(args.path("op").asText())) {
            out = IntNode.valueOf(GraphExtractor.clampConcurrency(opts.get("concurrency")));
        } else {
            out = BooleanNode.valueOf(GraphExtractor.gleaningEnabled(opts.get("gleaning")));
        }
        GraphExtractorGolden.assertCase(SECTION, name, GraphExtractorGolden.state(out), List.of());
    }

    @Test
    @DisplayName("Number(x) || 3 的全部假值口径：缺键 / null / 0 / '' / false / NaN / [] / {}")
    void falsyFallsBackToDefaultThree() {
        List.of("absentFallsBackToThree", "nullFallsBackToThree", "zeroFallsBackToThree",
                "emptyStringFallsBackToThree", "falseFallsBackToThree", "nanStringFallsBackToThree",
                "plainObjectFallsBackToThree", "emptyArrayFallsBackToThree").forEach(this::assertCase);
    }

    @Test
    @DisplayName("上下限与取整：负数夹到 1、小数向上取整、8 是上限")
    void clampsAndRounds() {
        List.of("negativeClampsToOne", "trueCoercesToOne", "fractionBelowOneClampsToOne",
                "oneStaysOne", "fractionTwoAndHalfRoundsUpToThree", "numericStringFour",
                "singleElementArraySeven", "eightIsTheCeiling", "nineClampsToEight",
                "hundredClampsToEight").forEach(this::assertCase);
    }

    @Test
    @DisplayName("gleaning !== false 是严格比较：只有字面量 false 能关掉补捞")
    void gleaningIsStrictComparison() {
        List.of("gleaningAbsentEnablesPass", "gleaningFalseDisablesPass", "gleaningTrueEnablesPass",
                "gleaningZeroStillEnablesPass", "gleaningEmptyStringStillEnablesPass",
                "gleaningNullStillEnablesPass", "gleaningStringFalseStillEnablesPass")
                .forEach(this::assertCase);
    }
}
