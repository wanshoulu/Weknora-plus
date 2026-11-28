package com.graphbuilder.core.extract;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * N 段：上传内容直抽（4 例）——{@code extractFromContent(docs, options)}。
 *
 * <p>{@code _runExtraction} 的薄壳（不落盘、不建缓存），组织图谱等垂直场景直接消费。
 * 这一段钉的是<b>壳本身</b>：
 * <ul>
 *   <li><b>{@code stats} 的键序与键集</b>：
 *       {@code documentsScanned, entitiesExtracted, entitiesResolved, relationsExtracted,
 *       discardedTypeItems, gleaningPass, timeMs, builtAt}——比
 *       {@code extractFromDocsResumable} 的<b>少</b> {@code crossChunkRelations} 与
 *       {@code gleanFailed} 两键。两个 stats 形状不同，<b>不要互相补齐</b>
 *       （前端与质检按固定键读，多一键少一键都会漂）；</li>
 *   <li><b>{@code entitiesExtracted} 取的是 {@code rawEntities.length}</b>（消解前），
 *       不是 {@code entities.length}（{@code rawEntityCountFeedsEntitiesExtracted}：
 *       两个 doc 各出一个同名实体 ⇒ 消解前 2、消解后 1）；</li>
 *   <li><b>{@code gleaningPass} 记的是 {@code opts.gleaning !== false}</b>，
 *       即「配置上开没开」而不是「实际跑没跑」（{@code gleaningFlagRecordedInStats}）；</li>
 *   <li><b>空 docs 抛 {@code Error('No documents provided')}</b>，且在 {@code Date.now()}
 *       <b>之后</b>抛（Node 就是这么写的：先记 startTime 再判空）；</li>
 *   <li>{@code timeMs} / {@code builtAt} 走注入的时钟，对拍钉成固定时刻 ⇒ {@code timeMs} 恒 0。</li>
 * </ul>
 */
@DisplayName("GraphExtractor N 段：extractFromContent 的 4 个用例")
class GraphExtractorContentTest {

    private static final String SECTION = "content";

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
        if (GraphExtractorGolden.record(SECTION, name).has("throws")) {
            GraphExtractorGolden.assertThrowsAsync(SECTION, name, run,
                    () -> run.extractor().extractFromContent(GraphExtractorGolden.docs(args),
                            args.get("callOptions")));
            return;
        }
        ObjectNode out = run.extractor().extractFromContent(GraphExtractorGolden.docs(args),
                args.get("callOptions"));
        ObjectNode state = Json.obj();
        state.set("out", out);
        state.set("calls", calls);
        GraphExtractorGolden.assertAsyncResult(SECTION, name, state, run);
    }

    @Test
    @DisplayName("stats 形状：键序、rawEntities 喂 entitiesExtracted、gleaningPass 记配置而非实况、空 docs 抛")
    void stats() {
        List.of("statsKeyOrderAndValues", "emptyDocsThrows", "gleaningFlagRecordedInStats",
                "rawEntityCountFeedsEntitiesExtracted").forEach(this::assertCase);
    }
}
