package com.graphbuilder.core.embedding;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.http.HttpTransport;
import com.graphbuilder.core.http.HttpTransportException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.vector.VectorStoreGolden;
import com.graphbuilder.core.vector.VectorStoreGolden.FakeTransport;
import com.graphbuilder.core.vector.VectorStoreGolden.Handler;
import com.graphbuilder.core.vector.VectorStoreGolden.Outcome;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * embedding 段（{@code parity/dump-vectorstore.js} 的 H / I 段）的对拍夹具。
 *
 * <p>golden 与 {@code vector} 包共用同一份文件（同一个 dump 脚本产出），因此这里复用
 * {@link VectorStoreGolden} 的装载与断言入口，只补 embedding 独有的三样东西：
 * <ul>
 *   <li><b>假凭据 env</b>：Node 侧在 require {@code config/api-keys.js} 之前把
 *       {@code QWEN_KEY / SILICONFLOW_KEY / QWEN_EMBEDDING_API_KEY} 换成 golden-* 假值，
 *       Java 侧照抄同一组，golden 里的 {@code Authorization} 头才对得上；</li>
 *   <li><b>双向言假响应</b>：Node 的 {@code embeddingResponse} 一次同时给出
 *       {@code output.embeddings}（百炼 texts 方言）与 {@code data}（OpenAI 方言）两支载荷，
 *       且<b>顺序反转</b>——这样 {@code parseVectors} 的重排序逻辑才真的被测到；</li>
 *   <li><b>flow 上下文</b>：复刻 dump 脚本 {@code flow(name, env, handler, action)} 的
 *       {@code {progress, stats, calls, cacheFile, result|error}} 载荷，含「同一个缓存文件上
 *       重新 load 一次模块」的 {@link FlowContext#reload} 能力。</li>
 * </ul>
 */
public final class EmbeddingGolden {

    /** dump 脚本的 {@code TEXTS} / {@code OPENAI} 两组 env 覆盖。 */
    public static final String TEXTS_ROUTE_KEY = "INTENT_EMBEDDING_ROUTE";

    private static int caseCounter;

    private EmbeddingGolden() {
    }

    public static JsonNode testCase(String section, String name) {
        return VectorStoreGolden.testCase(section, name);
    }

    public static void assertCase(String section, String name, JsonNode actual) {
        VectorStoreGolden.assertCase(section, name, actual);
    }

    public static void assertSectionSize(String section) {
        VectorStoreGolden.assertSectionSize(section);
    }

    public static ObjectNode shapeError(Throwable error) {
        return VectorStoreGolden.shapeError(error);
    }

    /**
     * 基准 env：四个假凭据，顺序与 dump 脚本的 {@code ENV_KEYS} 一致。
     *
     * <p>{@code loadEmbedding} 会先删掉所有 {@code EMBEDDING_* / QWEN_* / SILICONFLOW_* /
     * INTENT_EMBEDDING_ROUTE}（原列表里的 {@code MODEL_MODE} 随离线模块删除），再叠上这四个
     * 与用例覆盖，因此用例覆盖永远赢。
     */
    public static Map<String, String> baseEnv() {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("QWEN_KEY", VectorStoreGolden.QWEN_KEY);
        env.put("SILICONFLOW_KEY", VectorStoreGolden.SILICONFLOW_KEY);
        env.put("QWEN_EMBEDDING_API_KEY", VectorStoreGolden.QWEN_EMBEDDING_API_KEY);
        env.put("MILVUS_TOKEN", VectorStoreGolden.MILVUS_TOKEN);
        return env;
    }

    /** {@code Object.assign(ENV_KEYS, overrides)}。 */
    public static Map<String, String> env(String... overrides) {
        Map<String, String> env = baseEnv();
        for (int index = 0; index < overrides.length; index += 2) {
            env.put(overrides[index], overrides[index + 1]);
        }
        return env;
    }

    /** 显式路由 env：{@code loadEmbedding({INTENT_EMBEDDING_ROUTE: key, ...})}。 */
    public static Map<String, String> routeEnv(String routeKey, String... overrides) {
        Map<String, String> env = env(overrides);
        env.put(TEXTS_ROUTE_KEY, routeKey);
        return env;
    }

    /** {@code vector(dim, seed)}。 */
    public static ArrayNode vector(int dim, int seed) {
        return VectorStoreGolden.vector(dim, seed);
    }

    /**
     * {@code embeddingResponse(record, style, options)}：按请求体里的 input 造响应。
     *
     * <p>同时给出两种方言的载荷且向量值完全一致，因此同一份假响应能服务 texts 路由与
     * OpenAI 兼容路由，流程类用例不必先猜当前路由是哪种方言。默认<b>反转顺序</b>，
     * 逼 {@code parseVectors} 真去按 {@code text_index} / {@code index} 重排。
     */
    public static ObjectNode embeddingResponse(JsonNode requestBody, int dim, boolean shuffle) {
        JsonNode body = requestBody == null ? Json.obj() : requestBody;
        JsonNode input = body.get("input");
        JsonNode texts = JsonValues.isObject(input) && JsonValues.isArray(input.get("texts"))
                ? input.get("texts")
                : JsonValues.isArray(input) ? input : Json.arr();
        int[] order = new int[texts.size()];
        for (int index = 0; index < order.length; index++) {
            order[index] = index;
        }
        if (shuffle && order.length > 1) {
            for (int left = 0, right = order.length - 1; left < right; left++, right--) {
                int swap = order[left];
                order[left] = order[right];
                order[right] = swap;
            }
        }
        ObjectNode response = Json.obj();
        ObjectNode output = Json.obj();
        ArrayNode embeddings = Json.arr();
        for (int index : order) {
            ObjectNode item = Json.obj();
            item.put("text_index", index);
            item.set("embedding", vector(dim, index + 1));
            embeddings.add(item);
        }
        output.set("embeddings", embeddings);
        response.set("output", output);
        ArrayNode data = Json.arr();
        for (int index : order) {
            ObjectNode item = Json.obj();
            item.put("index", index);
            item.set("embedding", vector(dim, index + 1));
            data.add(item);
        }
        response.set("data", data);
        return response;
    }

    /** {@code fixedVectorHandler(vec, style)}：恒返回同一条向量，verify 系列用它。 */
    public static ObjectNode fixedVectorResponse(JsonNode vector, boolean texts) {
        ObjectNode response = Json.obj();
        if (texts) {
            ObjectNode output = Json.obj();
            ArrayNode embeddings = Json.arr();
            ObjectNode item = Json.obj();
            item.put("text_index", 0);
            item.set("embedding", vector);
            embeddings.add(item);
            output.set("embeddings", embeddings);
            response.set("output", output);
        } else {
            ArrayNode data = Json.arr();
            ObjectNode item = Json.obj();
            item.put("index", 0);
            item.set("embedding", vector);
            data.add(item);
            response.set("data", data);
        }
        return response;
    }

    /** {@code okHandler}：按请求体造双向言响应的 handler。 */
    public static Handler okHandler() {
        return (url, request, index) -> Outcome.json(
                embeddingResponse(request.body() == null ? null : Json.read(request.body()), 4, true));
    }

    /** {@code fixedVectorHandler(vector(4,1), 'texts')}。 */
    public static Handler fixedVectorHandler(JsonNode vector) {
        return (url, request, index) -> Outcome.json(fixedVectorResponse(vector, true));
    }

    /** 传输层报错（Node 的 {@code {error: new Error(msg)}}）。 */
    public static Outcome networkError(String message) {
        return Outcome.fail(new HttpTransportException(message, false));
    }

    /** 超时（Node 的 {@code {timeout: true}} → {@code req.emit('timeout')}）。 */
    public static Outcome timeout() {
        return Outcome.fail(new HttpTransportException("向量化请求超时", true));
    }

    /** 一次性缓存文件目录：每个 flow 一份，用完删掉，等价于 dump 脚本的 work-dir。 */
    public static Path freshCacheDir() {
        try {
            Path directory = Files.createTempDirectory("gb-embedding-" + (caseCounter++) + "-");
            return directory;
        } catch (IOException error) {
            throw new IllegalStateException(error);
        }
    }

    public static void deleteQuietly(Path directory) {
        if (directory == null) {
            return;
        }
        try {
            if (Files.exists(directory)) {
                Files.walk(directory)
                        .sorted((left, right) -> right.getNameCount() - left.getNameCount())
                        .forEach(path -> {
                            try {
                                Files.deleteIfExists(path);
                            } catch (IOException ignore) {
                                // 临时目录清理失败不影响用例结论
                            }
                        });
            }
        } catch (IOException ignore) {
            // 同上
        }
    }

    /** 建一个服务：{@link HttpEmbeddingClient} 挂在假传输上，缓存文件落在给定目录。 */
    public static EmbeddingService service(Path cacheDir, Map<String, String> env, HttpTransport transport) {
        return new EmbeddingService(cacheDir == null ? null : cacheDir.resolve("embeddings-cache.json"),
                env, new HttpEmbeddingClient(transport), null);
    }

    /**
     * 一个 flow 用例的执行上下文，对应 dump 脚本 {@code flow} 的四个 action 参数
     * （{@code mod / progress / stats / ctx}）加上缓存文件的可观测入口。
     */
    public static final class FlowContext {

        private final Path cacheDir;
        private final FakeTransport transport;
        private final Map<String, String> env;
        private final ArrayNode progress = Json.arr();
        private final ObjectNode stats = Json.obj();
        private final java.util.List<EmbeddingService> services = new java.util.ArrayList<>();
        private EmbeddingService primary;

        FlowContext(Path cacheDir, FakeTransport transport, Map<String, String> env) {
            this.cacheDir = cacheDir;
            this.transport = transport;
            this.env = env;
        }

        /** 被测服务（Node 的 {@code mod}）。 */
        public EmbeddingService service() {
            if (primary == null) {
                primary = newService(env);
            }
            return primary;
        }

        /** {@code loadEmbedding(env, {keepCache: true})}：同一个缓存文件上重新构造一份服务。 */
        public EmbeddingService reload(String... overrides) {
            Map<String, String> reloaded = new LinkedHashMap<>(env);
            for (int index = 0; index < overrides.length; index += 2) {
                reloaded.put(overrides[index], overrides[index + 1]);
            }
            return newService(reloaded);
        }

        private EmbeddingService newService(Map<String, String> environment) {
            EmbeddingService created = EmbeddingGolden.service(cacheDir, environment, transport);
            services.add(created);
            return created;
        }

        /** {@code (done, total) => progress.push({done, total})}。 */
        public EmbeddingProgress progressCallback() {
            return (done, total) -> {
                ObjectNode event = Json.obj();
                Json.putNumber(event, "done", done);
                Json.putNumber(event, "total", total);
                progress.add(event);
            };
        }

        public ObjectNode stats() {
            return stats;
        }

        public ArrayNode progressArray() {
            return progress;
        }

        public FakeTransport transport() {
            return transport;
        }

        public Path cachePath() {
            return cacheDir == null ? null : cacheDir.resolve("embeddings-cache.json");
        }

        /** {@code readCacheFile()}：读不到或解析失败一律 null。 */
        public JsonNode readCacheFile() {
            Path path = cachePath();
            if (path == null || !Files.isRegularFile(path)) {
                return null;
            }
            try {
                return Json.read(path);
            } catch (RuntimeException error) {
                return null;
            }
        }

        /** 把缓存文件的键列出来（{@code Object.keys(readCacheFile() || {})}）。 */
        public ArrayNode cacheKeys() {
            ArrayNode keys = Json.arr();
            JsonNode file = readCacheFile();
            if (JsonValues.isObject(file)) {
                file.fieldNames().forEachRemaining(keys::add);
            }
            return keys;
        }

        void shutdown() {
            services.forEach(EmbeddingService::shutdown);
        }
    }

    /** flow 用例体，对应 dump 脚本 {@code action(mod, progress, stats, ctx)}。 */
    public interface FlowAction {

        JsonNode run(FlowContext context) throws Exception;
    }

    /**
     * 跑一个 flow 用例并整体对拍。
     *
     * <p>载荷键序固定为 {@code progress → stats → calls → cacheFile → error|result}，
     * 与 dump 脚本组装 payload 的顺序一致。快照取完之后才 {@code shutdown()}
     * （等价于 Node 的 {@code drainEmbeddingModules()}），避免去抖定时器把缓存写进快照之后。
     */
    public static void flow(String section, String name, Map<String, String> env,
                            Handler handler, FlowAction action) {
        runFlow(section, name, env, handler, action, false);
    }

    /**
     * 与 {@link #flow} 相同，但 {@code calls} 按内容排序后再比对。
     *
     * <p><b>只用于「一次 embedTexts 会产生并发分组」的用例</b>（文本数 &gt; batchSize，
     * 即 {@code embedTexts:batching} 与 {@code embedTexts:threeGroups}）。理由：
     * Node 的 {@code Promise.all} 里 {@code http.request} 是<b>同步入队</b>的，
     * 因此 calls 的顺序恒等于组序——那是事件循环的副产物，不是契约。Java 侧
     * {@code EmbeddingService.runPair} 真的用两个线程并发发起请求，谁先落到传输层
     * 由调度决定。可观测契约里真正必须钉住的是「发了哪几个请求、每个的 url/header/body、
     * 进度事件按组序」，这些本方法全部照旧严格比对；只有两个并发请求之间的先后被放开。
     *
     * <p>登记为刻意偏离，见 docs/01-module-mapping.md §6。
     */
    public static void flowConcurrent(String section, String name, Map<String, String> env,
                                      Handler handler, FlowAction action) {
        runFlow(section, name, env, handler, action, true);
    }

    private static void runFlow(String section, String name, Map<String, String> env,
                                Handler handler, FlowAction action, boolean unorderedCalls) {
        Path cacheDir = freshCacheDir();
        FakeTransport transport = new FakeTransport(handler);
        FlowContext context = new FlowContext(cacheDir, transport, env);
        ObjectNode payload = Json.obj();
        try {
            JsonNode result;
            try {
                result = action.run(context);
            } catch (RuntimeException error) {
                result = null;
                payload.set("progress", context.progressArray());
                payload.set("stats", statsOrNull(context));
                payload.set("calls", transport.callsJson());
                payload.set("cacheFile", orNull(context.readCacheFile()));
                payload.set("error", shapeError(error));
                assertFlow(section, name, payload, unorderedCalls);
                return;
            } catch (Exception error) {
                throw new IllegalStateException(error);
            }
            payload.set("progress", context.progressArray());
            payload.set("stats", statsOrNull(context));
            payload.set("calls", transport.callsJson());
            payload.set("cacheFile", orNull(context.readCacheFile()));
            payload.set("result", orNull(result));
            assertFlow(section, name, payload, unorderedCalls);
        } finally {
            context.shutdown();
            deleteQuietly(cacheDir);
        }
    }

    /** 组装完成后统一比对；{@code unorderedCalls} 时两侧的 calls 都按内容排序。 */
    private static void assertFlow(String section, String name, ObjectNode payload, boolean unorderedCalls) {
        if (!unorderedCalls) {
            assertCase(section, name, payload);
            return;
        }
        ObjectNode expected = (ObjectNode) VectorStoreGolden.testCase(section, name).deepCopy();
        payload.set("calls", sortedCalls(payload.get("calls")));
        expected.set("calls", sortedCalls(expected.get("calls")));
        assertThat(Json.stringify(payload))
                .as("%s.%s（calls 无序比对，见 flowConcurrent）", section, name)
                .isEqualTo(Json.stringify(expected));
        VectorStoreGolden.markCovered(section, name);
    }

    private static ArrayNode sortedCalls(JsonNode calls) {
        java.util.List<JsonNode> items = new java.util.ArrayList<>();
        if (calls != null && calls.isArray()) {
            calls.forEach(items::add);
        }
        items.sort(java.util.Comparator.comparing(Json::canonicalize));
        ArrayNode sorted = Json.arr();
        items.forEach(sorted::add);
        return sorted;
    }

    private static JsonNode statsOrNull(FlowContext context) {
        ObjectNode stats = context.stats();
        return stats.isEmpty() ? null : stats;
    }

    private static JsonNode orNull(JsonNode value) {
        return value == null ? com.fasterxml.jackson.databind.node.NullNode.getInstance() : value;
    }

    /** 执行 action 并把结果按 {@code {result}} / {@code {error}} 写进载荷（H 段的 capture 形状）。 */
    public static void captureCase(String section, String name, Supplier<JsonNode> action) {
        ObjectNode payload = Json.obj();
        VectorStoreGolden.putOutcome(payload, action);
        assertCase(section, name, payload);
    }
}
