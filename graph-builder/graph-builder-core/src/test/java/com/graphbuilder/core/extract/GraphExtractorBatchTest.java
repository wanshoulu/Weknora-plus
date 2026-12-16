package com.graphbuilder.core.extract;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * L 段：分批抽取（8 例）——{@code _extractBatch(docs, passType)}。
 *
 * <p>整条 LLM 抽取链路里<b>唯一直接按 {@code batchSize} 切片发调用</b>的地方，
 * 也是「一块坏不至于整篇坏」这条取舍的落点：
 * <ul>
 *   <li><b>切片</b>：{@code docs.slice(i, i + batchSize)}，日志里的 {@code i} 是<b>切片起始下标</b>
 *       而不是批号（{@code splitsByBatchSize} 用 5 块 / batchSize 2 钉住 0 与 2 两个下标）；</li>
 *   <li><b>上下文累积</b>：第 N 批的 prompt 带上前 N-1 批抽到的实体清单
 *       （{@code buildExtractionPrompt} 的第三个入参），这是跨块去重的第一道弱防线；</li>
 *   <li><b>单批失败静默吞掉</b>：只 {@code console.error('[GraphExtractor] Batch i failed:', e.message)}，
 *       已抽到的批次照旧返回（{@code swallowsCallFailureAndContinues}）——可续跑通道
 *       {@code extractFromDocsResumable} 存在的理由就是把这件事改成记 {@code failedDocs}；</li>
 *   <li><b>截断抢救</b>：{@code max_tokens} 掐断输出时，已完整闭合的对象仍可回收，
 *       且 {@code discardedTypeItems} 记 <b>0</b>（抢救分支不计类型不匹配，
 *       {@code salvagedBatchCountsZeroDiscarded}）；</li>
 *   <li><b>{@code discardedTypeItems} 跨批累加</b>（{@code discardedTypeItemsAccumulate}：
 *       非法实体类型 + 非法关系类型都计数，名称长度过滤<b>不</b>计数）；</li>
 *   <li><b>{@code content} 缺失是另一条支路</b>：{@code _callLLM} resolve undefined ⇒
 *       {@code llmOutput.match(...)} 抛 <b>TypeError</b>（不是 parseError），
 *       文案 {@code Cannot read properties of undefined (reading 'match')}
 *       （{@code undefinedLlmContentFailsBatch}）。</li>
 * </ul>
 *
 * <p>{@code passType === 'glean'} 时 prompt 会多一段补抽提示（{@code gleanPassAddsHint}）；
 * 空 docs 一次调用都不发（{@code emptyDocsMakesNoCalls}）。
 */
@DisplayName("GraphExtractor L 段：_extractBatch 的 9 个用例")
class GraphExtractorBatchTest {

    private static final String SECTION = "batch";

    @AfterAll
    static void guard() {
        GraphExtractorGolden.assertSectionSize(SECTION);
        GraphExtractorGolden.assertSectionCovered(SECTION);
    }

    private void assertCase(String name) {
        ObjectNode args = GraphExtractorGolden.args(SECTION, name);
        ArrayNode calls = Json.arr();
        GraphExtractorGolden.AsyncRun run = GraphExtractorGolden.runAsync(SECTION, name,
                GraphExtractorNetwork.scripted(args, calls));
        String passType = args.path("passType").isTextual() ? args.path("passType").asText() : null;
        ObjectNode out = run.extractor().extractBatch(GraphExtractorGolden.docs(args), passType);
        ObjectNode state = Json.obj();
        state.set("out", out);
        state.set("calls", calls);
        GraphExtractorGolden.assertAsyncResult(SECTION, name, state, run);
    }

    @Test
    @DisplayName("切片与累积：单批收全、按 batchSize 切片、glean 追加提示、空 docs 不发调用")
    void batching() {
        List.of("singleBatchCollectsAll", "splitsByBatchSize", "gleanPassAddsHint", "emptyDocsMakesNoCalls")
                .forEach(this::assertCase);
    }

    @Test
    @DisplayName("失败与抢救：单批失败静默续跑、截断抢救不计 discarded、undefined 正文抛 TypeError")
    void failures() {
        List.of("swallowsCallFailureAndContinues", "discardedTypeItemsAccumulate",
                "salvagedBatchCountsZeroDiscarded", "undefinedLlmContentFailsBatch",
                "failureLogUsesSliceStartIndex")
                .forEach(this::assertCase);
    }
}
