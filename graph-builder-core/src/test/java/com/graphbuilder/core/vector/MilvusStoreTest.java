package com.graphbuilder.core.vector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.backend.VectorProgress;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.vector.VectorStoreGolden.FakeTransport;
import com.graphbuilder.core.vector.VectorStoreGolden.Handler;
import com.graphbuilder.core.vector.VectorStoreGolden.Outcome;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;

import static com.graphbuilder.core.vector.VectorStoreGolden.assertCase;
import static com.graphbuilder.core.vector.VectorStoreGolden.assertSectionSize;
import static com.graphbuilder.core.vector.VectorStoreGolden.ok;
import static com.graphbuilder.core.vector.VectorStoreGolden.okData;
import static com.graphbuilder.core.vector.VectorStoreGolden.repeat;
import static com.graphbuilder.core.vector.VectorStoreGolden.router;
import static com.graphbuilder.core.vector.VectorStoreGolden.shapeError;
import static com.graphbuilder.core.vector.VectorStoreGolden.vector;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Milvus 向量存储的两段对拍（{@code parity/dump-vectorstore.js} 的 C / F 段）。
 *
 * <p>C 段钉住「业务向量行 → Milvus 实体」的字段映射与四类实体校验；F 段钉住 store 的
 * 全部对外行为：{@code ensure} 的 schema 一致性校验（四类 mismatch）、{@code upsert} 的
 * 408 批大小减半、{@code count / listPks / sample / pruneStale / search}。
 *
 * <p>F 段每个用例都比 {@code calls}（REST 子路径 + 请求体）：这一段是<b>写库路径</b>，
 * 请求体形状错了不会立刻报错，而是等下一次 {@code ensure} 才发现 schema 对不上，
 * 排查成本极高，所以必须逐字节钉住。
 */
@DisplayName("Milvus 存储：实体映射 / ensure 校验 / upsert 减半 / 检索与清理")
class MilvusStoreTest {

    private static final String URL = "http://mv:19530";
    private static final String COLLECTION = "graph_scene_text";
    private static final LongConsumer NO_SLEEP = millis -> {
    };

    private static LongSupplier clock() {
        AtomicLong millis = new AtomicLong(1_700_000_000_000L);
        return millis::getAndIncrement;
    }

    /** 进度记录器：golden 存的是 {@code {done, total, batches, extra}}，extra 缺省为 null。 */
    private static final class ProgressRecorder implements VectorProgress {

        private final ArrayNode events = Json.arr();

        @Override
        public void onProgress(double done, double total, double batches, JsonNode extra) {
            ObjectNode event = Json.obj();
            Json.putNumber(event, "done", done);
            Json.putNumber(event, "total", total);
            Json.putNumber(event, "batches", batches);
            event.set("extra", extra == null ? Json.mapper().getNodeFactory().nullNode() : extra);
            events.add(event);
        }

        private ArrayNode events() {
            return events;
        }
    }

    /** {@code describePayload(options)}：dump 脚本用的假 describe 响应。 */
    private static JsonNode describePayload(String optionsJson) {
        ObjectNode options = optionsJson == null ? Json.obj() : (ObjectNode) Json.read(optionsJson);
        ObjectNode body = Json.obj();
        body.put("code", 0);
        ObjectNode data = Json.obj();
        data.put("collectionName", COLLECTION);
        if (options.has("fields")) {
            data.set("fields", options.get("fields"));
        } else {
            ArrayNode fields = Json.arr();
            fields.add(Json.read("{\"name\":\"pk\",\"type\":\"VarChar\","
                    + "\"params\":[{\"key\":\"max_length\",\"value\":\"160\"}]}"));
            fields.add(Json.read("{\"name\":\"graph_id\",\"type\":\"VarChar\",\"partitionKey\":true,"
                    + "\"params\":[{\"key\":\"max_length\",\"value\":\"128\"}]}"));
            ObjectNode embedding = Json.obj();
            embedding.put("name", "embedding");
            embedding.put("type", "FloatVector");
            ArrayNode params = Json.arr();
            ObjectNode dim = Json.obj();
            dim.put("key", "dim");
            dim.put("value", options.has("dim") ? options.get("dim").asText() : "1024");
            params.add(dim);
            embedding.set("params", params);
            fields.add(embedding);
            data.set("fields", fields);
        }
        if (options.has("indexes")) {
            data.set("indexes", options.get("indexes"));
        } else {
            ArrayNode indexes = Json.arr();
            ObjectNode index = Json.obj();
            index.put("fieldName", "embedding");
            index.put("metricType", options.has("metric") ? options.get("metric").asText() : "COSINE");
            index.put("indexName", "embedding_idx");
            indexes.add(index);
            data.set("indexes", indexes);
        }
        body.set("data", data);
        return body;
    }

    /** {@code routerFetch({'collections/get_load_state': 已载入})}。 */
    private static Map<String, Handler> loaded() {
        Map<String, Handler> routes = new LinkedHashMap<>();
        routes.put("collections/get_load_state",
                (url, request, index) -> okData(Json.read("\"LoadStateLoaded\"")));
        return routes;
    }

    private static Map<String, Handler> routes(String... pairs) {
        Map<String, Handler> routes = new LinkedHashMap<>();
        for (int index = 0; index < pairs.length; index += 2) {
            JsonNode body = Json.read(pairs[index + 1]);
            routes.put(pairs[index], (url, request, callIndex) -> Outcome.json(body));
        }
        return routes;
    }

    /** store 元信息（键序即 dump 脚本 {@code describe} 的字面量顺序）。 */
    private static ObjectNode describe(MilvusStore store) {
        ObjectNode node = Json.obj();
        node.put("provider", store.provider());
        node.put("mode", store.mode());
        node.put("external", store.external());
        node.set("capabilities", store.capabilities());
        node.put("dbName", store.dbName());
        node.put("collection", store.collection());
        Json.putNumber(node, "dim", store.dim());
        node.put("metric", store.metric());
        return node;
    }

    /**
     * 复刻 dump 脚本的 {@code run(name, storeOptions, action, handler, options)}。
     *
     * <p>载荷键序固定为 {@code result|error → progress → calls}；构造失败也要记 progress 与 calls。
     */
    private void storeCase(String name, String storeOptions, Map<String, String> env,
                           BiFunction<MilvusStore, ProgressRecorder, JsonNode> action,
                           Handler handler, boolean describeOnly) {
        FakeTransport transport = new FakeTransport(handler);
        ProgressRecorder progress = new ProgressRecorder();
        ObjectNode casePayload = Json.obj();
        try {
            ObjectNode merged = Json.obj();
            merged.put("url", URL);
            if (storeOptions != null) {
                ObjectNode extra = (ObjectNode) Json.read(storeOptions);
                extra.fieldNames().forEachRemaining(field -> merged.set(field, extra.get(field)));
            }
            MilvusStore store = MilvusStore.create(merged, env == null ? Map.of() : env,
                    transport, clock(), NO_SLEEP);
            if (describeOnly) {
                ObjectNode result = Json.obj();
                result.set("store", describe(store));
                casePayload.set("result", result);
            } else {
                JsonNode value = action.apply(store, progress);
                casePayload.set("result",
                        Json.read(Json.stringify(value == null ? Json.mapper().getNodeFactory().nullNode() : value)));
            }
        } catch (RuntimeException error) {
            casePayload.set("error", shapeError(error));
        }
        casePayload.set("progress", progress.events());
        casePayload.set("calls", transport.storeCallsJson());
        normalizeTextKindIndex(casePayload);
        assertCase("milvusStore", name, casePayload);
    }

    /**
     * 命名空间隔离成为唯一实现后，{@code ensure} 恒定补建 {@code text_kind} 的 INVERTED 标量索引，
     * 于是 result 多出 {@code textKindIndex}、calls 多出 {@code indexes/create}（复核失败时还有
     * {@code indexes/describe}）。这些都不在历史 golden 里，对拍前从载荷中剔除。
     */
    private static void normalizeTextKindIndex(ObjectNode casePayload) {
        if (casePayload.path("result").isObject()) {
            ((ObjectNode) casePayload.get("result")).remove("textKindIndex");
        }
        ArrayNode calls = (ArrayNode) casePayload.get("calls");
        for (int i = calls.size() - 1; i >= 0; i--) {
            JsonNode call = calls.get(i);
            String path = call.path("path").asText();
            JsonNode body = call.path("body");
            boolean textKind = ("indexes/create".equals(path)
                    && body.path("indexParams").toString().contains("\"text_kind\""))
                    || ("indexes/describe".equals(path)
                    && body.path("indexName").asText().endsWith("_text_kind"));
            if (textKind) {
                calls.remove(i);
            }
        }
    }

    private void describeCase(String name, String storeOptions, Map<String, String> env) {
        storeCase(name, storeOptions, env, null, (url, request, index) -> ok(), true);
    }

    // ══════════════ C. 实体映射 ══════════════

    @AfterAll
    static void allCasesCovered() {
        VectorStoreGolden.assertSectionCovered("milvusEntity", "milvusStore");
    }

    @Test
    @DisplayName("MAX_FIELD_LENGTH：十个字段的字节上限")
    void maxLengths() {
        assertThat(Json.stringify(Json.mapper().valueToTree(MilvusStore.MAX_FIELD_LENGTH)))
                .as("milvusEntity.maxLengths")
                .isEqualTo(Json.stringify(VectorStoreGolden.section("milvusEntity").get("maxLengths")));
        VectorStoreGolden.markCovered("milvusEntity", "maxLengths");
    }

    private void entityCase(String name, String graphId, String rowJson) {
        ObjectNode casePayload = Json.obj();
        try {
            casePayload.set("result", MilvusStore.toEntity(graphId, Json.read(rowJson)));
        } catch (RuntimeException error) {
            casePayload.set("error", shapeError(error));
        }
        assertCase("milvusEntity", name, casePayload);
    }

    @Test
    @DisplayName("toEntity：camelCase / snake_case / 别名回落 / 字节截断与 text 超长报错 / 四类实体校验")
    void toEntity() {
        Map<String, String[]> rows = new LinkedHashMap<>();
        rows.put("camelCase", new String[]{"g1", "{\"textId\":\"pk-1\",\"sceneId\":\"sc-1\",\"leafRef\":\"lf-1\","
                + "\"leafTitle\":\"标题\",\"funcId\":\"F001\",\"menu\":\"菜单\",\"sceneType\":\"LEAF\","
                + "\"kind\":\"alias\",\"text\":\"文本\",\"embedding\":[0.5,1,-0.25]}"});
        rows.put("snakeCase", new String[]{"g1", "{\"pk\":\"pk-2\",\"scene_id\":\"sc-2\",\"leaf_id\":\"lf-2\","
                + "\"leaf_title\":\"t2\",\"func_id\":\"F002\",\"scene_type\":\"CATEGORY\","
                + "\"text_kind\":\"title_description\",\"text\":\"x\",\"embedding\":[1]}"});
        rows.put("fallbacks", new String[]{"g1", "{\"pk\":\"pk-3\",\"leafId\":\"lf-3\","
                + "\"textKind\":\"recall_term_set\",\"embedding\":[\"1\",2]}"});
        rows.put("emptyOptionals", new String[]{"g1", "{\"textId\":\"pk-4\",\"embedding\":[0]}"});
        rows.put("clipMenu", new String[]{"g1",
                "{\"textId\":\"pk-5\",\"menu\":" + Json.quote(repeat("M", 1100)) + ",\"embedding\":[0]}"});
        rows.put("clipText", new String[]{"g1",
                "{\"textId\":\"pk-6\",\"text\":" + Json.quote(repeat("字", 70000)) + ",\"embedding\":[0]}"});
        rows.put("noEmbedding", new String[]{"g1", "{\"textId\":\"pk-7\"}"});
        rows.put("emptyEmbedding", new String[]{"g1", "{\"textId\":\"pk-8\",\"embedding\":[]}"});
        rows.put("nanEmbedding", new String[]{"g1", "{\"textId\":\"pk-9\",\"embedding\":[1,\"abc\"]}"});
        // JS 怪癖：Number(null) === 0 是有限值，因此 [null] 不报错而是变成 [0]
        rows.put("nullEmbeddingItem", new String[]{"g1", "{\"textId\":\"pk-10\",\"embedding\":[null]}"});
        rows.put("noPk", new String[]{"g1", "{\"embedding\":[1]}"});
        rows.put("longPk", new String[]{"g1",
                "{\"textId\":" + Json.quote(repeat("p", 161)) + ",\"embedding\":[1]}"});
        rows.put("longGraphId", new String[]{repeat("g", 129), "{\"textId\":\"pk-11\",\"embedding\":[1]}"});
        rows.put("emptyGraphId", new String[]{"", "{\"textId\":\"pk-12\",\"embedding\":[1]}"});
        rows.put("numericPk", new String[]{"g1", "{\"textId\":12,\"embedding\":[1]}"});
        rows.put("zeroPk", new String[]{"g1", "{\"textId\":0,\"pk\":\"pk-13\",\"embedding\":[1]}"});
        rows.put("unicodeClip", new String[]{"g1",
                "{\"textId\":\"pk-14\",\"leafTitle\":" + Json.quote(repeat("汉", 600)) + ",\"embedding\":[1]}"});
        assertThat(rows).hasSize(17);
        rows.forEach((name, input) -> entityCase("toEntity:" + name, input[0], input[1]));
    }

    @Test
    @DisplayName("clip：null / 数字 / 对象 / 数组 / 0 / false 到字符串的转换口径与边界截断")
    void clipThroughMenu() {
        // clip / required 没有单独导出，全部经 toEntity 的可选字段（menu，上限 1024）观测
        Map<String, String> clips = new LinkedHashMap<>();
        clips.put("null", "null");
        clips.put("short", "\"abc\"");
        clips.put("number", "12345678");
        clips.put("object", "{\"a\":1}");
        clips.put("array", "[\"a\",\"b\"]");
        clips.put("zero", "0");
        clips.put("false", "false");
        clips.put("emptyString", "\"\"");
        clips.put("exactBoundary", Json.quote(repeat("M", 1024)));
        clips.put("overBoundary", Json.quote(repeat("M", 1025)));
        assertThat(clips).hasSize(10);
        clips.forEach((name, value) -> entityCase("clipMenu:" + name, "g1",
                "{\"textId\":\"pk-clip\",\"menu\":" + value + ",\"embedding\":[1]}"));
        assertSectionSize("milvusEntity");
    }

    // ══════════════ F. store 元信息 ══════════════

    @Test
    @DisplayName("store 元信息：显式值 &gt; 环境变量 &gt; 默认值，非法数字回落 NaN")
    void storeMeta() {
        describeCase("meta:defaults", null, null);
        describeCase("meta:explicit",
                "{\"dbName\":\"db1\",\"collection\":\"c1\",\"dim\":768,\"metric\":\"l2\","
                        + "\"indexType\":\"ivf_flat\",\"upsertBatch\":50,\"pruneBatch\":25,\"numPartitions\":8}",
                null);
        Map<String, String> env = new LinkedHashMap<>();
        env.put("MILVUS_DB", "envdb");
        env.put("MILVUS_COLLECTION", "envcol");
        env.put("MILVUS_DIM", "512");
        env.put("MILVUS_METRIC", "ip");
        env.put("MILVUS_INDEX", "flat");
        env.put("MILVUS_UPSERT_BATCH", "7");
        env.put("MILVUS_PRUNE_BATCH", "3");
        describeCase("meta:fromEnv", null, env);
        describeCase("meta:badNumbers", "{\"dim\":\"abc\",\"upsertBatch\":0,\"numPartitions\":-4}", null);
    }

    @Test
    @DisplayName("fromTarget：target.vector 优先，其次 target.vectorUrl 与环境变量")
    void fromTarget() {
        ObjectNode casePayload = Json.obj();
        try {
            MilvusStore store = MilvusStore.fromTarget(Json.read("""
                    {"id":"hg-remote","backend":"hugegraph","url":"http://hg:8080",
                     "vector":{"provider":"milvus","url":"http://mv:19530","collection":"c2","dim":768,
                               "metric":"l2","indexType":"hnsw","upsertBatch":33,"pruneBatch":11,
                               "numPartitions":6,"dbName":"tdb","token":"target-token",
                               "user":"target-user","password":"target-pass"}}
                    """), Map.of(), new FakeTransport(null), clock(), NO_SLEEP);
            ObjectNode result = Json.obj();
            result.put("provider", store.provider());
            result.put("mode", store.mode());
            result.put("external", store.external());
            result.set("capabilities", store.capabilities());
            result.put("dbName", store.dbName());
            result.put("collection", store.collection());
            Json.putNumber(result, "dim", store.dim());
            result.put("metric", store.metric());
            casePayload.set("result", result);
        } catch (RuntimeException error) {
            casePayload.set("error", shapeError(error));
        }
        assertCase("milvusStore", "meta:fromTarget", casePayload);

        ObjectNode empty = Json.obj();
        try {
            MilvusStore.fromTarget(Json.obj(), Map.of(), new FakeTransport(null), clock(), NO_SLEEP);
            empty.set("result", Json.mapper().getNodeFactory().nullNode());
        } catch (RuntimeException error) {
            empty.set("error", shapeError(error));
        }
        assertCase("milvusStore", "meta:fromTargetEmpty", empty);

        ObjectNode fallbacks = Json.obj();
        try {
            MilvusStore store = MilvusStore.fromTarget(
                    Json.read("{\"vectorUrl\":\"http://fallback:19530\",\"vector\":{\"provider\":\"milvus\"}}"),
                    Map.of(), new FakeTransport(null), clock(), NO_SLEEP);
            ObjectNode result = Json.obj();
            result.put("collection", store.collection());
            Json.putNumber(result, "dim", store.dim());
            result.put("metric", store.metric());
            result.put("dbName", store.dbName());
            fallbacks.set("result", result);
        } catch (RuntimeException error) {
            fallbacks.set("error", shapeError(error));
        }
        assertCase("milvusStore", "meta:fromTargetFallbacks", fallbacks);
    }

    // ══════════════ F. ensure ══════════════

    private static final BiFunction<MilvusStore, ProgressRecorder, JsonNode> ENSURE_G1 =
            (store, progress) -> store.ensure((ObjectNode) Json.read("{\"graphId\":\"g1\"}"));

    private static final BiFunction<MilvusStore, ProgressRecorder, JsonNode> ENSURE_G1_DIM =
            (store, progress) -> store.ensure((ObjectNode) Json.read("{\"graphId\":\"g1\",\"dim\":1024}"));

    @Test
    @DisplayName("ensure：不存在则建、存在则校验 schema，四类 mismatch 各自报错")
    void ensureSchemaChecks() {
        Map<String, Handler> created = routes("collections/list", "{\"code\":0,\"data\":[]}",
                "collections/create", "{\"code\":0,\"data\":{}}");
        created.putAll(loaded());
        storeCase("ensure:create", null, null, (store, progress) ->
                store.ensure((ObjectNode) Json.read("{\"graphId\":\"g1\",\"dim\":1024}")), router(created), false);

        Map<String, Handler> exists = routes("collections/list",
                "{\"code\":0,\"data\":[\"" + COLLECTION + "\"]}",
                "collections/describe", Json.write(describePayload(null)));
        exists.putAll(loaded());
        storeCase("ensure:existsOk", null, null, ENSURE_G1, router(exists), false);

        Map<String, Handler> override = routes("collections/list",
                "{\"code\":0,\"data\":[\"" + COLLECTION + "\"]}",
                "collections/describe", Json.write(describePayload("{\"dim\":768,\"metric\":\"L2\"}")));
        override.putAll(loaded());
        storeCase("ensure:argsOverride", null, null, (store, progress) ->
                store.ensure((ObjectNode) Json.read("{\"graphId\":\"g1\",\"dim\":768,\"metric\":\"L2\"}")),
                router(override), false);

        Map<String, Handler> dialect = routes("collections/list",
                "{\"code\":0,\"data\":[\"" + COLLECTION + "\"]}",
                "collections/describe", "{\"code\":0,\"data\":{\"fields\":["
                        + "{\"name\":\"graph_id\",\"partitionKey\":true},"
                        + "{\"name\":\"embedding\",\"elementTypeParams\":{\"dim\":\"1024\"}}],"
                        + "\"indexes\":[{\"fieldName\":\"embedding\",\"metricType\":\"cosine\"}]}}");
        dialect.putAll(loaded());
        storeCase("ensure:elementTypeParamsDialect", null, null, ENSURE_G1, router(dialect), false);

        storeCase("ensure:missingEmbeddingField", null, null, ENSURE_G1,
                router(routes("collections/list", "{\"code\":0,\"data\":[\"" + COLLECTION + "\"]}",
                        "collections/describe", Json.write(describePayload("{\"fields\":[{\"name\":\"pk\"}]}")))),
                false);

        Map<String, Handler> dimMismatch = routes("collections/list",
                "{\"code\":0,\"data\":[\"" + COLLECTION + "\"]}",
                "collections/describe", Json.write(describePayload("{\"dim\":768}")));
        storeCase("ensure:dimMismatch", null, null, ENSURE_G1_DIM, router(dimMismatch), false);

        Map<String, Handler> dimUnknown = routes("collections/list",
                "{\"code\":0,\"data\":[\"" + COLLECTION + "\"]}",
                "collections/describe", Json.write(describePayload(
                        "{\"fields\":[{\"name\":\"graph_id\",\"partitionKey\":true},{\"name\":\"embedding\"}]}")));
        dimUnknown.putAll(loaded());
        storeCase("ensure:dimUnknownSkipsCheck", null, null, ENSURE_G1, router(dimUnknown), false);

        storeCase("ensure:partitionKeyMissing", null, null, ENSURE_G1,
                router(routes("collections/list", "{\"code\":0,\"data\":[\"" + COLLECTION + "\"]}",
                        "collections/describe", Json.write(describePayload("{\"fields\":["
                                + "{\"name\":\"graph_id\",\"partitionKey\":false},"
                                + "{\"name\":\"embedding\",\"params\":[{\"key\":\"dim\",\"value\":\"1024\"}]}]}")))),
                false);

        storeCase("ensure:graphFieldAbsent", null, null, ENSURE_G1,
                router(routes("collections/list", "{\"code\":0,\"data\":[\"" + COLLECTION + "\"]}",
                        "collections/describe", Json.write(describePayload("{\"fields\":["
                                + "{\"name\":\"embedding\",\"params\":[{\"key\":\"dim\",\"value\":\"1024\"}]}]}")))),
                false);

        storeCase("ensure:maxLengthTooSmall", null, null, ENSURE_G1,
                router(routes("collections/list", "{\"code\":0,\"data\":[\"" + COLLECTION + "\"]}",
                        "collections/describe", Json.write(describePayload("{\"fields\":["
                                + "{\"name\":\"graph_id\",\"partitionKey\":true,"
                                + "\"params\":[{\"key\":\"max_length\",\"value\":\"128\"}]},"
                                + "{\"name\":\"text\",\"params\":[{\"key\":\"max_length\",\"value\":\"1024\"}]},"
                                + "{\"name\":\"embedding\",\"params\":[{\"key\":\"dim\",\"value\":\"1024\"}]}]}")))),
                false);

        storeCase("ensure:metricMismatch", null, null, ENSURE_G1,
                router(routes("collections/list", "{\"code\":0,\"data\":[\"" + COLLECTION + "\"]}",
                        "collections/describe", Json.write(describePayload("{\"metric\":\"L2\"}")))),
                false);

        Map<String, Handler> noIndex = routes("collections/list",
                "{\"code\":0,\"data\":[\"" + COLLECTION + "\"]}",
                "collections/describe", Json.write(describePayload("{\"indexes\":[]}")));
        noIndex.putAll(loaded());
        storeCase("ensure:noEmbeddingIndex", null, null, ENSURE_G1, router(noIndex), false);

        ObjectNode unwrapped = (ObjectNode) describePayload(null);
        ObjectNode flat = Json.obj();
        flat.put("code", 0);
        flat.setAll((ObjectNode) unwrapped.get("data"));
        Map<String, Handler> withoutWrapper = routes("collections/list",
                "{\"code\":0,\"data\":[\"" + COLLECTION + "\"]}",
                "collections/describe", Json.write(flat));
        withoutWrapper.putAll(loaded());
        storeCase("ensure:describedWithoutDataWrapper", null, null, ENSURE_G1, router(withoutWrapper), false);
    }

    @Test
    @DisplayName("ensure：建表撞车（并发部署）容忍，真失败则透出；载入需要两轮轮询")
    void ensureCreateAndLoad() {
        AtomicInteger listCalls = new AtomicInteger();
        Map<String, Handler> race = new LinkedHashMap<>();
        race.put("collections/list", (url, request, index) -> okData(
                listCalls.incrementAndGet() == 1 ? Json.arr() : Json.read("[\"" + COLLECTION + "\"]")));
        race.put("collections/create", (url, request, index) ->
                Outcome.json(500, Json.read("{\"message\":\"already exists\"}")));
        race.put("collections/describe", (url, request, index) -> Outcome.json(describePayload(null)));
        race.putAll(loaded());
        storeCase("ensure:createRaceLost", null, null, ENSURE_G1, router(race), false);

        Map<String, Handler> reallyFails = new LinkedHashMap<>();
        reallyFails.put("collections/list", (url, request, index) -> okData(Json.arr()));
        reallyFails.put("collections/create",
                (url, request, index) -> Outcome.json(400, Json.read("{\"message\":\"schema invalid\"}")));
        storeCase("ensure:createReallyFails", null, null, ENSURE_G1, router(reallyFails), false);

        AtomicInteger polls = new AtomicInteger();
        Map<String, Handler> loadPolls = routes("collections/list",
                "{\"code\":0,\"data\":[\"" + COLLECTION + "\"]}",
                "collections/describe", Json.write(describePayload(null)));
        loadPolls.put("collections/get_load_state", (url, request, index) -> okData(
                Json.read(polls.incrementAndGet() >= 2 ? "\"LoadStateLoaded\"" : "\"LoadStateLoading\"")));
        storeCase("ensure:loadPolls", null, null, ENSURE_G1, router(loadPolls), false);
    }

    // ══════════════ F. upsert ══════════════

    /** 向量固定 4 维，因此这些用例的 store 也必须按 dim=4 建（默认 1024 会全部撞维度校验）。 */
    private static final String DIM4 = "{\"dim\":4}";

    private static ArrayNode rows(int count) {
        ArrayNode rows = Json.arr();
        for (int index = 0; index < count; index++) {
            ObjectNode row = Json.obj();
            row.put("textId", "pk-" + index);
            row.put("text", "t" + index);
            row.set("embedding", vector(4, index + 1));
            rows.add(row);
        }
        return rows;
    }

    /** {@code upsertHandler(failPlan)}：按调用序号决定第 n 次 upsert 是否失败。 */
    private static Handler upsertHandler(Outcome... failPlan) {
        Map<String, Handler> routes = new LinkedHashMap<>();
        routes.put("entities/upsert", (url, request, index) -> {
            if (index < failPlan.length && failPlan[index] != null) {
                return failPlan[index];
            }
            return okData(Json.read("{\"upsertCount\":1}"));
        });
        routes.putAll(loaded());
        return router(routes);
    }

    private static Outcome timeout408() {
        return Outcome.json(408, Json.read("{\"message\":\"Request Timeout\"}"));
    }

    /**
     * Node 的 {@code store.upsert(args)} 从 {@code args.onProgress} 取回调，
     * 而 Java 侧是第二个参数；dump 脚本里只有一部分用例传了 onProgress，
     * 没传的那些 golden 里 {@code progress} 就是空数组，因此这里必须能传 null。
     */
    private BiFunction<MilvusStore, ProgressRecorder, JsonNode> upsert(String argsJson, ArrayNode rows,
                                                                       boolean withProgress) {
        return (store, progress) -> {
            ObjectNode args = (ObjectNode) Json.read(argsJson);
            if (rows != null) {
                args.set("rows", rows);
            }
            return store.upsert(args, withProgress ? progress : null);
        };
    }

    @Test
    @DisplayName("upsert：正常分批、408 批大小减半、减半到 1 仍失败则透出、不可重试立即失败")
    void upsertBatching() {
        String args = "{\"graphId\":\"g1\",\"batch\":4}";
        storeCase("upsert:ok", DIM4, null, upsert(args, rows(6), true), upsertHandler(), false);
        storeCase("upsert:408Halving", DIM4, null, upsert(args, rows(6), true), upsertHandler(timeout408()), false);
        storeCase("upsert:deadlineMessageRetriable", "{\"dim\":4}", null,
                upsert("{\"graphId\":\"g1\",\"batch\":2}", rows(2), true),
                upsertHandler(Outcome.json(400, Json.read("{\"message\":\"context deadline exceeded\"}"))), false);
        Outcome[] always408 = new Outcome[8];
        for (int index = 0; index < always408.length; index++) {
            always408[index] = timeout408();
        }
        storeCase("upsert:halvingFloorRethrows", DIM4, null,
                upsert("{\"graphId\":\"g1\",\"batch\":2}", rows(2), true), upsertHandler(always408), false);
        storeCase("upsert:nonRetriable", DIM4, null,
                upsert("{\"graphId\":\"g1\",\"batch\":2}", rows(2), true),
                upsertHandler(Outcome.json(400, Json.read("{\"message\":\"field pk not exist\"}"))), false);
    }

    @Test
    @DisplayName("upsert：空行短路、缺 graphId、维度不一致（含 ensure 之后）、实体非法、批大小上下限")
    void upsertGuards() {
        storeCase("upsert:emptyRows", DIM4, null, upsert("{\"graphId\":\"g1\"}", Json.arr(), false),
                upsertHandler(), false);
        storeCase("upsert:noRows", DIM4, null, upsert("{\"graphId\":\"g1\"}", null, false), upsertHandler(), false);
        storeCase("upsert:noGraphId", DIM4, null, upsert("{}", rows(6), false), upsertHandler(), false);
        storeCase("upsert:blankGraphId", DIM4, null, upsert("{\"graphId\":\"   \"}", rows(6), false),
                upsertHandler(), false);
        storeCase("upsert:dimMismatch", "{\"dim\":8}", null, upsert("{\"graphId\":\"g1\"}", rows(1), false),
                upsertHandler(), false);

        Map<String, Handler> afterEnsure = routes("collections/list",
                "{\"code\":0,\"data\":[\"" + COLLECTION + "\"]}",
                "collections/describe", Json.write(describePayload("{\"dim\":4}")),
                "entities/upsert", "{\"code\":0}");
        afterEnsure.putAll(loaded());
        storeCase("upsert:dimMismatchAfterEnsure", DIM4, null, (store, progress) -> {
            store.ensure((ObjectNode) Json.read("{\"graphId\":\"g1\",\"dim\":4}"));
            ObjectNode args = Json.obj();
            args.put("graphId", "g1");
            ArrayNode late = Json.arr();
            ObjectNode row = Json.obj();
            row.put("textId", "x");
            row.set("embedding", vector(8, 1));
            late.add(row);
            args.set("rows", late);
            return store.upsert(args, progress);
        }, router(afterEnsure), false);

        storeCase("upsert:entityInvalid", DIM4, null,
                upsert("{\"graphId\":\"g1\"}", (ArrayNode) Json.read("[{\"text\":\"x\"}]"), false),
                upsertHandler(), false);
        storeCase("upsert:batchCapOver2000", DIM4, null, upsert("{\"graphId\":\"g1\",\"batch\":99999}", rows(6), false),
                upsertHandler(), false);
        storeCase("upsert:batchZeroFallsBack", "{\"dim\":4,\"upsertBatch\":2}", null,
                upsert("{\"graphId\":\"g1\",\"batch\":0}", rows(6), false), upsertHandler(), false);
    }

    // ══════════════ F. count / listPks / sample / pruneStale / search / close ══════════════

    private static JsonNode numberResult(double value) {
        ObjectNode holder = Json.obj();
        Json.putNumber(holder, "value", value);
        return holder.get("value");
    }

    @Test
    @DisplayName("count 与 listPks：filter 拼装、缺 graphId 一律 MILVUS_GRAPH_ID_REQUIRED")
    void countAndListPks() {
        storeCase("count:ok", null, null, (store, progress) -> numberResult(store.count(
                        (ObjectNode) Json.read("{\"graphId\":\"g1\"}"))),
                router(routes("entities/query", "{\"code\":0,\"data\":[{\"count(*)\":42}]}")), false);
        storeCase("count:noGraphId", null, null, (store, progress) -> numberResult(store.count(Json.obj())),
                router(new LinkedHashMap<>()), false);
        storeCase("listPks:ok", null, null, (store, progress) -> store.listPks(
                        (ObjectNode) Json.read("{\"graphId\":\"g1\",\"pageSize\":10}")),
                router(routes("entities/query", "{\"code\":0,\"data\":[{\"pk\":\"a\"},{\"pk\":\"b\"}]}")), false);
        storeCase("listPks:noGraphId", null, null, (store, progress) -> store.listPks(Json.obj()),
                router(new LinkedHashMap<>()), false);
    }

    @Test
    @DisplayName("sample：取一条 SceneText 供部署前的模型一致性自检")
    void sample() {
        storeCase("sample:row", null, null, (store, progress) -> store.sample(
                        (ObjectNode) Json.read("{\"graphId\":\"g1\"}")),
                router(routes("entities/query", "{\"code\":0,\"data\":[{\"text\":\"hello\",\"embedding\":[0.1,0.2]}]}")),
                false);
        storeCase("sample:missingFields", null, null, (store, progress) -> store.sample(
                        (ObjectNode) Json.read("{\"graphId\":\"g1\"}")),
                router(routes("entities/query", "{\"code\":0,\"data\":[{\"text\":\"hello\"}]}")), false);
        storeCase("sample:arrayRow", null, null, (store, progress) -> store.sample(
                        (ObjectNode) Json.read("{\"graphId\":\"g1\"}")),
                router(routes("entities/query", "{\"code\":0,\"data\":[[\"hello\",[1]]]}")), false);
        storeCase("sample:empty", null, null, (store, progress) -> store.sample(
                        (ObjectNode) Json.read("{\"graphId\":\"g1\"}")),
                router(routes("entities/query", "{\"code\":0,\"data\":[]}")), false);
        storeCase("sample:noGraphId", null, null, (store, progress) -> store.sample(Json.obj()),
                router(new LinkedHashMap<>()), false);
    }

    @Test
    @DisplayName("pruneStale：只删库里多出来的 pk，按 pruneBatch 分块")
    void pruneStale() {
        storeCase("pruneStale:none", null, null, (store, progress) -> store.pruneStale(
                        (ObjectNode) Json.read("{\"graphId\":\"g1\",\"expectedPks\":[\"a\",\"b\"]}")),
                router(routes("entities/query", "{\"code\":0,\"data\":[{\"pk\":\"a\"},{\"pk\":\"b\"}]}")), false);
        storeCase("pruneStale:some", "{\"pruneBatch\":1}", null, (store, progress) -> store.pruneStale(
                        (ObjectNode) Json.read("{\"graphId\":\"g1\",\"expectedPks\":[\"a\"],\"batch\":1}")),
                router(routes("entities/query", "{\"code\":0,\"data\":[{\"pk\":\"a\"},{\"pk\":\"b\"},{\"pk\":\"c\"}]}",
                        "entities/delete", "{\"code\":0}")),
                false);
        storeCase("pruneStale:numericExpected", null, null, (store, progress) -> store.pruneStale(
                        (ObjectNode) Json.read("{\"graphId\":\"g1\",\"expectedPks\":[1]}")),
                router(routes("entities/query", "{\"code\":0,\"data\":[{\"pk\":\"1\"},{\"pk\":2}]}",
                        "entities/delete", "{\"code\":0}")),
                false);
        storeCase("pruneStale:noGraphId", null, null,
                (store, progress) -> store.pruneStale((ObjectNode) Json.read("{\"expectedPks\":[]}")),
                router(new LinkedHashMap<>()), false);
    }

    @Test
    @DisplayName("search：ef 抬到 max(base.ef, limit+32)、额外 filter 用括号包住、输出字段映射回驼峰")
    void search() {
        String hit = "{\"code\":0,\"data\":[{\"entity\":{\"pk\":\"a\",\"graph_id\":\"g1\",\"scene_id\":\"s1\","
                + "\"leaf_id\":\"l1\",\"leaf_title\":\"标题\",\"func_id\":\"F1\",\"menu\":\"菜单\","
                + "\"scene_type\":\"LEAF\",\"text_kind\":\"alias\",\"text\":\"文本\"},\"distance\":0.91}]}";
        storeCase("search:default", null, null, (store, progress) -> store.search(
                        (ObjectNode) Json.read("{\"graphId\":\"g1\",\"vector\":[0.1,0.2],\"topK\":5}")),
                router(routes("entities/search", hit)), false);
        storeCase("search:efBump", null, null, (store, progress) -> store.search(
                        (ObjectNode) Json.read("{\"graphId\":\"g1\",\"vector\":[0.1],\"limit\":200}")),
                router(routes("entities/search", "{\"code\":0,\"data\":[]}")), false);
        storeCase("search:efFromBase", null, null, (store, progress) -> store.search(
                        (ObjectNode) Json.read("{\"graphId\":\"g1\",\"vector\":[0.1],\"topK\":3,"
                                + "\"searchParams\":{\"metricType\":\"COSINE\",\"params\":{\"ef\":512,\"extra\":1}}}")),
                router(routes("entities/search", "{\"code\":0,\"data\":[]}")), false);
        storeCase("search:extraFilter", null, null, (store, progress) -> store.search(
                        (ObjectNode) Json.read("{\"graphId\":\"g1\",\"vector\":[0.1],"
                                + "\"filter\":\"scene_type == \\\"LEAF\\\"\"}")),
                router(routes("entities/search", "{\"code\":0,\"data\":[]}")), false);
        storeCase("search:grouped", null, null, (store, progress) -> store.search(
                        (ObjectNode) Json.read("{\"graphId\":\"g1\",\"vector\":[0.1],\"topK\":4,"
                                + "\"groupByField\":\"scene_id\",\"groupSize\":2,"
                                + "\"outputFields\":[\"pk\",\"text\"],\"consistencyLevel\":\"Strong\"}")),
                router(routes("entities/search", "{\"code\":0,\"data\":[]}")), false);
        storeCase("search:fallbackGraphId", null, null, (store, progress) -> store.search(
                        (ObjectNode) Json.read("{\"graphId\":\"g1\",\"vector\":[0.1]}")),
                router(routes("entities/search", "{\"code\":0,\"data\":[{\"entity\":{\"pk\":\"a\"},\"distance\":0.5}]}")),
                false);
        storeCase("search:noGraphId", null, null,
                (store, progress) -> store.search((ObjectNode) Json.read("{\"vector\":[0.1]}")),
                router(new LinkedHashMap<>()), false);

        storeCase("close:noop", null, null, (store, progress) -> {
            store.close();
            return Json.read("{\"closed\":true}");
        }, router(new LinkedHashMap<>()), false);
        assertSectionSize("milvusStore");
    }

    @Test
    @DisplayName("DEFAULT_OUTPUT_FIELDS 与 fieldDim 的两种方言")
    void constants() {
        assertThat(MilvusStore.DEFAULT_OUTPUT_FIELDS).containsExactly("pk", "graph_id", "scene_id",
                "leaf_id", "leaf_title", "func_id", "menu", "scene_type", "text_kind", "text");
        assertThat(MilvusStore.fieldDim(Json.read("{\"params\":[{\"key\":\"dim\",\"value\":\"768\"}]}")))
                .isEqualTo(768d);
        assertThat(MilvusStore.fieldDim(Json.read("{\"elementTypeParams\":{\"dim\":\"512\"}}")))
                .isEqualTo(512d);
        assertThat(MilvusStore.fieldDim(Json.read("{\"name\":\"embedding\"}"))).isNull();
        assertThat(MilvusStore.MAX_FIELD_LENGTH.keySet()).hasSize(10);
    }
}
