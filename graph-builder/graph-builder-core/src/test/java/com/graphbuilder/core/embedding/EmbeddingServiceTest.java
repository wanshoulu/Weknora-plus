package com.graphbuilder.core.embedding;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.vector.VectorStoreGolden;
import com.graphbuilder.core.vector.VectorStoreGolden.Outcome;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.graphbuilder.core.embedding.EmbeddingGolden.assertSectionSize;
import static com.graphbuilder.core.embedding.EmbeddingGolden.env;
import static com.graphbuilder.core.embedding.EmbeddingGolden.flow;
import static com.graphbuilder.core.embedding.EmbeddingGolden.flowConcurrent;
import static com.graphbuilder.core.embedding.EmbeddingGolden.okHandler;
import static com.graphbuilder.core.embedding.EmbeddingGolden.vector;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * embedding 服务的流程对拍（{@code parity/dump-vectorstore.js} 的 I 段）。
 *
 * <p>这一段全部走真实的 {@link HttpEmbeddingClient} + 假传输，因此比对的不只是返回值，
 * 还有<b>请求次数与顺序</b>（{@code calls}）、<b>进度事件序列</b>（{@code progress}）、
 * <b>统计对象</b>（{@code stats}）与<b>磁盘缓存文件内容</b>（{@code cacheFile}）四样可观测产物。
 *
 * <p>为什么这四样都要比：{@code embedTexts} 的分组是「两两并发」，进度事件的顺序在 Node 侧靠
 * microtask FIFO 天然稳定，Java 侧则显式等两组都结束后按组序发（见 {@code EmbeddingService.runPair}）。
 * 只比返回值的话，这个语义差异永远不会被发现，而前端进度条会因此乱跳。
 *
 * <p>每个用例用一份一次性临时目录当缓存文件，用完即删——等价于 dump 脚本的
 * {@code drainEmbeddingModules()}，避免 2 秒去抖定时器把上一个用例的缓存写进下一个用例。
 */
@DisplayName("embedding 服务：embedTexts / embedFresh / 一致性自检 / 状态")
class EmbeddingServiceTest {

    private static final String SECTION = "embeddingFlow";

    /** {@code loadEmbedding({INTENT_EMBEDDING_ROUTE: 'qwen3.7-text-embedding'})}。 */
    private static final Map<String, String> TEXTS =
            env("INTENT_EMBEDDING_ROUTE", EmbeddingRoutes.QWEN_EMBEDDING);

    /** {@code loadEmbedding({INTENT_EMBEDDING_ROUTE: 'siliconflow-embedding'})}。 */
    private static final Map<String, String> OPENAI =
            env("INTENT_EMBEDDING_ROUTE", EmbeddingRoutes.SILICONFLOW);

    /** 三条凭据全空：路由不可用，必须在发请求前就报错。 */
    private static final Map<String, String> NO_KEY = env(
            "INTENT_EMBEDDING_ROUTE", EmbeddingRoutes.SILICONFLOW,
            "QWEN_KEY", "", "SILICONFLOW_KEY", "");

    /** {@code letters(count)}：{@code t-0 … t-(count-1)}。 */
    private static List<String> letters(int count) {
        List<String> texts = new ArrayList<>();
        for (int index = 0; index < count; index++) {
            texts.add("t-" + index);
        }
        return texts;
    }

    private static EmbeddingService.Options options(EmbeddingGolden.FlowContext context, String cache,
                                                    boolean withProgress, ObjectNode stats) {
        return new EmbeddingService.Options(cache,
                withProgress ? context.progressCallback() : null, stats);
    }

    private static JsonNode orNull(JsonNode value) {
        return value == null ? Json.mapper().getNodeFactory().nullNode() : value;
    }

    /** {@code Object.keys(readCacheFile() || {})}。 */
    private static ArrayNode cacheKeys(JsonNode file) {
        ArrayNode keys = Json.arr();
        if (JsonValues.isObject(file)) {
            file.fieldNames().forEachRemaining(keys::add);
        }
        return keys;
    }

    // ── embedTexts：分批、去重、缓存 ──

    @AfterAll
    static void allCasesCovered() {
        VectorStoreGolden.assertSectionCovered(SECTION);
    }

    @Test
    @DisplayName("embedTexts：基本路径、OpenAI 方言、同批去重、非字符串与空白归一、空输入")
    void embedTextsBasics() {
        flow(SECTION, "embedTexts:basic", TEXTS, okHandler(), context ->
                context.service().embedTexts(List.of("a", "b", "c"), options(context, null, true, context.stats())));
        flow(SECTION, "embedTexts:openaiDialect", OPENAI, okHandler(), context ->
                context.service().embedTexts(List.of("a", "b"), options(context, null, true, context.stats())));
        flow(SECTION, "embedTexts:dedupe", TEXTS, okHandler(), context ->
                context.service().embedTexts(List.of("a", "b", "a", "c", "b", ""),
                        options(context, null, true, context.stats())));
        flow(SECTION, "embedTexts:nonStrings", TEXTS, okHandler(), context ->
                context.service().embedTexts(Json.read("[\"a\",42,null,\"b\",{},[]]"),
                        options(context, null, true, context.stats())));
        flow(SECTION, "embedTexts:whitespaceTrim", TEXTS, okHandler(), context ->
                context.service().embedTexts(Json.read("[\"  a  \",\"a\",\"\\tb\\n\"]"),
                        options(context, null, true, context.stats())));
        flow(SECTION, "embedTexts:empty", TEXTS, okHandler(), context ->
                context.service().embedTexts(List.of(), options(context, null, true, context.stats())));
        flow(SECTION, "embedTexts:allBlank", TEXTS, okHandler(), context ->
                context.service().embedTexts(List.of("", "   "), options(context, null, true, context.stats())));
    }

    /**
     * 这两例的文本数超过 batchSize(10)，会产生真正并发的分组，因此用
     * {@link EmbeddingGolden#flowConcurrent} 放开两个并发请求之间的先后（进度事件仍严格按组序）。
     */
    @Test
    @DisplayName("embedTexts：两两并发的分批与进度事件顺序（偶数组 / 奇数尾组）")
    void embedTextsBatching() {
        flowConcurrent(SECTION, "embedTexts:batching", TEXTS, okHandler(), context ->
                context.service().embedTexts(letters(12), options(context, null, true, context.stats())));
        flowConcurrent(SECTION, "embedTexts:threeGroups", TEXTS, okHandler(), context ->
                context.service().embedTexts(letters(25), options(context, null, true, context.stats())));
    }

    @Test
    @DisplayName("embedTexts：第二次全命中缓存，一次请求都不发")
    void embedTextsCacheHit() {
        flow(SECTION, "embedTexts:secondRunHitsCache", TEXTS, okHandler(), context -> {
            EmbeddingService service = context.service();
            ArrayNode first = service.embedTexts(List.of("a", "b"),
                    options(context, null, true, context.stats()));
            int callsAfterFirst = context.transport().callCount();
            ObjectNode secondStats = Json.obj();
            ArrayNode second = service.embedTexts(List.of("a", "b"),
                    options(context, null, true, secondStats));
            ObjectNode result = Json.obj();
            result.set("first", first);
            result.put("callsAfterFirst", callsAfterFirst);
            result.set("second", second);
            result.set("secondStats", secondStats);
            result.put("callsAfterSecond", context.transport().callCount());
            return result;
        });
    }

    @Test
    @DisplayName("embedTexts：cache=read 只读不写、cache=off 不读不写、非法模式直接报错")
    void embedTextsCacheModes() {
        flow(SECTION, "embedTexts:cacheRead", TEXTS, okHandler(), context -> {
            context.service().embedTexts(List.of("a", "b"), options(context, null, true, null));
            context.service().flushDiskCache();
            JsonNode warm = context.readCacheFile();
            EmbeddingService reloaded = context.reload();
            ObjectNode readStats = Json.obj();
            ArrayNode result = reloaded.embedTexts(List.of("a", "b", "c"),
                    options(context, "read", true, readStats));
            reloaded.flushDiskCache();
            ObjectNode payload = Json.obj();
            payload.set("warmKeys", cacheKeys(warm));
            payload.set("result", result);
            payload.set("readStats", readStats);
            return payload;
        });
        flow(SECTION, "embedTexts:cacheOff", TEXTS, okHandler(), context -> {
            context.service().embedTexts(List.of("a"), options(context, null, true, null));
            context.service().flushDiskCache();
            JsonNode warm = context.readCacheFile();
            EmbeddingService reloaded = context.reload();
            ObjectNode offStats = Json.obj();
            ArrayNode result = reloaded.embedTexts(List.of("a", "b"),
                    options(context, "off", true, offStats));
            reloaded.flushDiskCache();
            ObjectNode payload = Json.obj();
            payload.set("warmKeys", cacheKeys(warm));
            payload.set("result", result);
            payload.set("offStats", offStats);
            return payload;
        });
        flow(SECTION, "embedTexts:badCacheMode", TEXTS, okHandler(), context ->
                context.service().embedTexts(List.of("a"), options(context, "nope", true, context.stats())));
    }

    @Test
    @DisplayName("embedTexts：内存缓存按 EMBEDDING_CACHE_MAX_ENTRIES 淘汰最旧，落盘只留尾部")
    void embedTextsEviction() {
        Map<String, String> env = env("EMBEDDING_CACHE_MAX_ENTRIES", "3",
                "INTENT_EMBEDDING_ROUTE", EmbeddingRoutes.QWEN_EMBEDDING);
        flow(SECTION, "embedTexts:eviction", env, okHandler(), context -> {
            EmbeddingService service = context.service();
            ArrayNode result = service.embedTexts(List.of("a", "b", "c", "d", "e"),
                    options(context, null, true, context.stats()));
            service.flushDiskCache();
            ObjectNode payload = Json.obj();
            payload.set("result", result);
            payload.set("limits", service.limits());
            payload.set("status", service.embeddingStatus());
            payload.set("cacheKeys", cacheKeys(context.readCacheFile()));
            return payload;
        });
    }

    @Test
    @DisplayName("磁盘缓存：往返一致、损坏文件静默当空、非数组值被忽略")
    void diskCache() {
        flow(SECTION, "embedTexts:diskRoundTrip", TEXTS, okHandler(), context -> {
            EmbeddingService service = context.service();
            ArrayNode first = service.embedTexts(List.of("a", "b"),
                    options(context, null, true, context.stats()));
            service.flushDiskCache();
            JsonNode onDisk = context.readCacheFile();
            EmbeddingService reloaded = context.reload();
            ObjectNode coldStats = Json.obj();
            ArrayNode result = reloaded.embedTexts(List.of("a", "b"), options(context, null, false, coldStats));
            ObjectNode payload = Json.obj();
            payload.set("onDisk", orNull(onDisk));
            payload.set("reloadedStatus", reloaded.embeddingStatus());
            payload.set("result", result);
            payload.set("coldStats", coldStats);
            return payload;
        });
        flow(SECTION, "embedTexts:corruptCacheFile", TEXTS, okHandler(), context -> {
            Path cachePath = context.cachePath();
            Files.createDirectories(cachePath.getParent());
            Files.write(cachePath, "{ not json".getBytes(StandardCharsets.UTF_8));
            EmbeddingService reloaded = context.reload();
            ArrayNode result = reloaded.embedTexts(List.of("a"), options(context, null, false, context.stats()));
            ObjectNode payload = Json.obj();
            payload.set("result", result);
            payload.set("status", reloaded.embeddingStatus());
            return payload;
        });
        flow(SECTION, "embedTexts:nonArrayCacheValues", TEXTS, okHandler(), context -> {
            Path cachePath = context.cachePath();
            Files.createDirectories(cachePath.getParent());
            Files.write(cachePath, Json.stringify(
                    Json.read("{\"notAVector\":{\"a\":1},\"okVector\":[0.5,0.25]}"))
                    .getBytes(StandardCharsets.UTF_8));
            EmbeddingService reloaded = context.reload();
            ObjectNode payload = Json.obj();
            payload.set("status", reloaded.embeddingStatus());
            return payload;
        });
        flow(SECTION, "embedTexts:noKey", NO_KEY, okHandler(), context ->
                context.service().embedTexts(List.of("a"), options(context, null, true, context.stats())));
    }

    @Test
    @DisplayName("embedTexts：单次重试（网络抖动成功 / 5xx 耗尽 / 超时耗尽）")
    void embedTextsRetry() {
        flow(SECTION, "embedTexts:retryOnce", TEXTS,
                (url, request, index) -> index == 0
                        ? EmbeddingGolden.networkError("socket hang up")
                        : Outcome.json(EmbeddingGolden.embeddingResponse(
                                request.body() == null ? null : Json.read(request.body()), 4, true)),
                context -> context.service().embedTexts(List.of("a", "b"),
                        options(context, null, true, context.stats())));
        flow(SECTION, "embedTexts:retryFails", TEXTS,
                (url, request, index) -> Outcome.text(500, "boom"),
                context -> context.service().embedTexts(List.of("a"),
                        options(context, null, true, context.stats())));
        flow(SECTION, "embedTexts:timeout", TEXTS,
                (url, request, index) -> EmbeddingGolden.timeout(),
                context -> context.service().embedTexts(List.of("a"),
                        options(context, null, true, context.stats())));
    }

    // ── embedFresh ──

    @Test
    @DisplayName("embedFresh：绕过缓存，单条字符串 / 数组 / 空数组 / 空白项 / 无凭据 / 重试")
    void embedFresh() {
        flow(SECTION, "embedFresh:single", TEXTS, okHandler(), context ->
                context.service().embedFresh(Json.read("\"solo\"")));
        flow(SECTION, "embedFresh:array", OPENAI, okHandler(), context ->
                context.service().embedFresh(List.of("a", "b")));
        flow(SECTION, "embedFresh:emptyArray", TEXTS, okHandler(), context ->
                context.service().embedFresh(List.of()));
        flow(SECTION, "embedFresh:blankItem", TEXTS, okHandler(), context ->
                context.service().embedFresh(List.of("a", "  ")));
        flow(SECTION, "embedFresh:noKey", NO_KEY, okHandler(), context ->
                context.service().embedFresh(List.of("a")));
        flow(SECTION, "embedFresh:retryOnce", TEXTS,
                (url, request, index) -> index == 0
                        ? EmbeddingGolden.networkError("ECONNREFUSED")
                        : Outcome.json(EmbeddingGolden.embeddingResponse(
                                request.body() == null ? null : Json.read(request.body()), 4, true)),
                context -> context.service().embedFresh(List.of("a")));
    }

    // ── verifyEmbeddingConsistency ──

    @Test
    @DisplayName("一致性自检：四条出口与余弦相似度的实际取值（含浮点边界 0.9999999999999999）")
    void verify() {
        ArrayNode fresh = vector(4, 1);
        Map<String, JsonNode> cases = new LinkedHashMap<>();
        cases.put("blankText", fresh);
        cases.put("emptyVector", Json.arr());
        cases.put("notArrayVector", Json.mapper().getNodeFactory().textNode("nope"));
        cases.put("nullVector", Json.mapper().getNodeFactory().nullNode());
        cases.put("dimMismatch", Json.read("[0.125,0.25,0.375]"));
        cases.put("exactMatch", fresh);
        cases.put("scaled", scaled(fresh, 2));
        cases.put("orthogonal", Json.read("[1,0,0,0]"));
        cases.put("opposite", scaled(fresh, -1));
        cases.put("zeroVector", Json.read("[0,0,0,0]"));
        cases.put("fractional", Json.read("[0.1,0.2,0.3,0.4]"));
        assertThat(cases).hasSize(11);
        cases.forEach((name, expected) -> flow(SECTION, "verify:" + name, TEXTS,
                EmbeddingGolden.fixedVectorHandler(fresh), context -> context.service()
                        .verifyEmbeddingConsistency("blankText".equals(name) ? "   " : "文本", expected)));

        flow(SECTION, "verify:noKey", env("QWEN_KEY", "", "SILICONFLOW_KEY", "", "QWEN_EMBEDDING_API_KEY", "",
                        "INTENT_EMBEDDING_ROUTE", EmbeddingRoutes.QWEN_EMBEDDING),
                EmbeddingGolden.fixedVectorHandler(fresh), context ->
                        context.service().verifyEmbeddingConsistency("文本", fresh));
    }

    private static ArrayNode scaled(ArrayNode source, double factor) {
        ArrayNode scaled = Json.arr();
        source.forEach(item -> Json.putNumber(scaled, item.asDouble() * factor));
        return scaled;
    }

    // ── embeddingStatus ──

    @Test
    @DisplayName("embeddingStatus：可用性与 provider、默认路由回落、无凭据、缓存重载后的条数")
    void status() {
        flow(SECTION, "status:enabled", TEXTS, okHandler(), context -> context.service().embeddingStatus());
        flow(SECTION, "status:defaultRoute", env(), okHandler(), context -> context.service().embeddingStatus());
        flow(SECTION, "status:noKey", NO_KEY, okHandler(), context -> context.service().embeddingStatus());
        flow(SECTION, "status:afterCacheLoad", TEXTS, okHandler(), context -> {
            context.service().embedTexts(List.of("a", "b"), options(context, null, false, null));
            context.service().flushDiskCache();
            return context.reload().embeddingStatus();
        });
        assertSectionSize(SECTION);
    }
}
