package com.graphbuilder.core.extract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * O 段：可断点续跑的逐块抽取（17 例）——{@code extractFromDocsResumable(docs, options)}。
 *
 * <p>{@code POST /extract} 的真正实现体：长文档按块抽取、每块成功即回调落 checkpoint、
 * 进程重启后从断点继续。与 {@code _extractBatch} 的<b>关键差异</b>是失败不再静默：
 * <ul>
 *   <li><b>两条失败支路，文案不同，别合流</b>：
 *       回包能拿到但解析不出实体 JSON ⇒ {@code parseError} 支路，歇 2s 重试一次，
 *       仍失败记 {@code "解析失败(已重试): " + parseError}
 *       （{@code parseErrorRetriesOnceThenFailsDoc} / {@code parseErrorRetrySucceeds}）；
 *       抛异常（路由 / 超时 / 传输 / {@code content} 缺失的 TypeError，
 *       <b>甚至 {@code onDocDone} 回调自己抛</b>）⇒ {@code catch (e)} 支路，歇 2s 重试一次，
 *       仍失败记 {@code String((e2 && e2.message) || e2).slice(0, 200)}
 *       （{@code thrownCallRetriesOnce} / {@code thrownTwiceGoesToFailedDocs} /
 *       {@code undefinedLlmContentGoesToFailedDocs}）。两种情况都<b>不落 checkpoint</b>；</li>
 *   <li><b>{@code completed} 命中直接 concat</b>：不烧 LLM、{@code resumed += 1}、
 *       <b>不触发 {@code onDocDone}</b>（{@code completedCheckpointSkipsLlm}：两块里一块命中，
 *       只发出 2 次调用而不是 3 次）；</li>
 *   <li><b>gleaning 走受限并发 + 逐块 {@code onGleanDone}</b>；{@code gleaned} 命中的块
 *       <b>先 merge 再触发</b>回调（{@code gleanCheckpointReusedWithoutLlm}）；</li>
 *   <li><b>单块 gleaning 失败只计 {@code stats.gleanFailed}</b>，不进 {@code failedDocs}、不重试
 *       （首抽已成功，gleaning 是增益扫描）——抛错与解析失败同样只计数
 *       （{@code gleanFailureOnlyCounts} / {@code gleanParseErrorOnlyCounts}）；</li>
 *   <li><b>{@code concurrency} 的夹法是 {@code Math.max(1, Math.min(Number(x) || 3, 8))}</b>：
 *       ⚠ {@code Number(0) || 3} 是 <b>3</b>（0 是假值）⇒ 传 0 拿到的是<b>默认 3</b>，
 *       不是「夹到 1」；{@code max(1, …)} 只兜住负数（{@code concurrencyZeroFallsBackToDefaultThree} /
 *       {@code concurrencyAboveOneKeepsCallOrder} / {@code concurrencyClampedToEight}）；</li>
 *   <li><b>{@code stats} 比 {@code extractFromContent} 多两键</b>：{@code crossChunkRelations}
 *       与 {@code gleanFailed}，键序
 *       {@code documentsScanned, entitiesExtracted, entitiesResolved, relationsExtracted,
 *       crossChunkRelations, discardedTypeItems, gleaningPass, gleanFailed, timeMs, builtAt}
 *       （{@code statsCarryCrossChunkAndGleanFailed} 让两者都真的大于 0）。</li>
 * </ul>
 *
 * <p>⚠ <b>并发口径</b>：Node 的 worker 池在「假 {@code _callLLM} 立即 resolve」时先由 C 个 worker
 * 各发起一次调用再按序合并，Java 的直接执行器则是一个 worker 跑完全部块。两侧的<b>调用顺序都是
 * doc 下标序</b>、{@code rawEntities} 累积序也相同，但 prompt 里那段「已抽取实体」上下文在
 * C &gt; 1 时不同（Node 滞后 C 块、Java 滞后 1 块）。该上下文在 Node 生产路径上本就依赖真实网络
 * 时序 ⇒ <b>不是契约</b>：golden 只对 {@code concurrency = 1} 的用例记 prompt 全文。
 */
@DisplayName("GraphExtractor O 段：extractFromDocsResumable 的 19 个用例")
class GraphExtractorResumableTest {

    private static final String SECTION = "resumable";

    @AfterAll
    static void guard() {
        GraphExtractorGolden.assertSectionSize(SECTION);
        GraphExtractorGolden.assertSectionCovered(SECTION);
    }

    private void assertCase(String name) {
        ObjectNode args = GraphExtractorGolden.args(SECTION, name);
        ArrayNode calls = Json.arr();
        ArrayNode hooks = Json.arr();
        GraphExtractorGolden.AsyncRun run = GraphExtractorGolden.runAsync(SECTION, name,
                GraphExtractorNetwork.scripted(args, calls));
        GraphExtractor.ResumableOptions options = options(args, hooks);
        if (GraphExtractorGolden.record(SECTION, name).has("throws")) {
            GraphExtractorGolden.assertThrowsAsync(SECTION, name, run,
                    () -> run.extractor().extractFromDocsResumable(GraphExtractorGolden.docs(args), options));
            return;
        }
        ObjectNode out = run.extractor()
                .extractFromDocsResumable(GraphExtractorGolden.docs(args), options);
        ObjectNode state = Json.obj();
        state.set("out", out);
        state.set("calls", calls);
        state.set("hooks", hooks);
        GraphExtractorGolden.assertAsyncResult(SECTION, name, state, run);
    }

    /** {@code callOptions.hooks} 是回调名清单：按它装回调，把触发序记进 {@code hooks} 数组。 */
    private static GraphExtractor.ResumableOptions options(ObjectNode args, ArrayNode hooks) {
        GraphExtractor.ResumableOptions options =
                GraphExtractor.ResumableOptions.from(args.get("callOptions"));
        JsonNode wanted = args.path("callOptions").path("hooks");
        if (wanted.isArray()) {
            for (JsonNode hook : wanted) {
                switch (hook.asText()) {
                    case "docDone" -> options.onDocDone((id, entities, relations) ->
                            hooks.add(hookEntry("docDone", id, entities.size(), relations.size())));
                    case "gleanStart" -> options.onGleanStart(total -> {
                        ObjectNode entry = Json.obj();
                        entry.put("hook", "gleanStart");
                        entry.put("total", total);
                        hooks.add(entry);
                    });
                    case "gleanDone" -> options.onGleanDone((id, entities, relations) ->
                            hooks.add(hookEntry("gleanDone", id, entities.size(), relations.size())));
                    default -> throw new IllegalStateException("未知的 hook 名: " + hook.asText());
                }
            }
        }
        return options;
    }

    private static ObjectNode hookEntry(String hook, String doc, int entities, int relations) {
        ObjectNode entry = Json.obj();
        entry.put("hook", hook);
        entry.put("doc", doc);
        entry.put("e", entities);
        entry.put("r", relations);
        return entry;
    }

    @Test
    @DisplayName("首抽与 checkpoint：逐块回调、completed 命中不烧 LLM 也不回调、空 docs 抛")
    void firstPass() {
        List.of("sequentialFirstPassWithHooks", "completedCheckpointSkipsLlm", "emptyDocsThrows")
                .forEach(this::assertCase);
    }

    @Test
    @DisplayName("两条失败支路：parseError 与抛异常各重试一次，仍失败才落 failedDocs（文案不同）")
    void retries() {
        List.of("parseErrorRetriesOnceThenFailsDoc", "parseErrorRetrySucceeds", "thrownCallRetriesOnce",
                "thrownThenParseErrorCarriesRetryPrefix", "thrownTwiceGoesToFailedDocs",
                "undefinedLlmContentGoesToFailedDocs", "failedDocErrorTruncatedToTwoHundred")
                .forEach(this::assertCase);
    }

    @Test
    @DisplayName("gleaning：阈值触发、checkpoint 复用、失败只计数、可整段关闭")
    void gleaning() {
        List.of("gleaningForDocsBelowThreeEntities", "gleanCheckpointReusedWithoutLlm",
                "gleanFailureOnlyCounts", "gleanParseErrorOnlyCounts", "gleaningDisabledSkipsSecondPass")
                .forEach(this::assertCase);
    }

    @Test
    @DisplayName("并发夹法与 stats：0 落回默认 3、99 夹到 8、调用序仍是 doc 下标序、两个 stats 专属键")
    void concurrencyAndStats() {
        List.of("concurrencyZeroFallsBackToDefaultThree", "concurrencyAboveOneKeepsCallOrder",
                "concurrencyClampedToEight", "statsCarryCrossChunkAndGleanFailed")
                .forEach(this::assertCase);
    }
}
