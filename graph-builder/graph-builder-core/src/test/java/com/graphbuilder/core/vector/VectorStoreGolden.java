package com.graphbuilder.core.vector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.http.HttpTransport;
import com.graphbuilder.core.http.RemoteServiceException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.logging.AppLog;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批次 2C-2a 的对拍夹具：装载 {@code parity/dump-vectorstore.js} 在 Node 版实现上实跑产出的 golden，
 * 并提供与之逐一对应的假传输层与断言入口。
 *
 * <p>做成 public 是因为这一段 golden 横跨两个包：{@code vector}（MilvusClient / MilvusStore /
 * VectorStores）与 {@code embedding}（EmbeddingRoutes / EmbeddingService）。两边共用同一个
 * {@link FakeTransport}，否则「同一个 HTTP 抽象在两条链路上的记录形状」会被各自的 fake 差异掩盖。
 *
 * <p><b>整体比对而不是逐字段断言</b>：golden 的每个用例存的就是 Node 侧
 * {@code {result|error, calls, progress, cacheFile}} 这个对象本身，键序即契约
 * （{@code calls} 的顺序钉住重试与轮询次数，{@code progress} 的顺序钉住分批语义）。
 * 因此 Java 侧按同形状组装一个 {@link ObjectNode} 再整体比对，比对用 {@link Json#stringify}
 * 而不是 {@link Json#write}，好让两侧的浮点字面量口径一致。
 *
 * <p>golden 重算方式见 docs/03-parity-testing.md §3.11。
 */
public final class VectorStoreGolden {

    public static final String FIXED_NOW = "2026-11-08T09:10:11.123Z";

    private static final String RESOURCE = "/parity/vectorstore-golden.json";

    /** dump 脚本注入的假凭据（{@code ENV_KEYS}）；golden 里出现的 Authorization 头就是它们。 */
    public static final String QWEN_KEY = "golden-qwen-key";
    public static final String SILICONFLOW_KEY = "golden-siliconflow-key";
    public static final String QWEN_EMBEDDING_API_KEY = "golden-maas-key";
    public static final String MILVUS_TOKEN = "golden-milvus-token";

    /** 私有 MaaS 端点：{@code QWEN_EMBEDDING_ENDPOINT} 缺省或解析失败时的回落目标。 */
    public static final String MAAS_ORIGIN = "https://ws-ylarwhawonif5ihr.cn-beijing.maas.aliyuncs.com";
    public static final String MAAS_PATH = "/api/v1/services/embeddings/text-embedding/text-embedding";

    public static final String TEXTS_ROUTE = "qwen3.7-text-embedding";
    public static final String OPENAI_ROUTE = "siliconflow-embedding";

    private static final Map<String, Set<String>> COVERED = new LinkedHashMap<>();

    private static JsonNode golden;

    private VectorStoreGolden() {
    }

    private static JsonNode loadGolden() {
        if (golden == null) {
            try (InputStream stream = VectorStoreGolden.class.getResourceAsStream(RESOURCE)) {
                assertThat(stream)
                        .as("%s 应由 parity/dump-vectorstore.js 生成并提交到 test resources", RESOURCE)
                        .isNotNull();
                golden = Json.mapper().readTree(stream);
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }
        return golden;
    }

    public static JsonNode root() {
        return loadGolden();
    }

    /**
     * golden 的 {@code fixedNow}：{@code parity/dump-vectorstore.js} 把 {@code Date} 钉成的那一刻。
     *
     * <p>统一日志改造后 {@code EmbeddingService.configWarning()} 交出的是<b>整行日志</b>，
     * 行首就是 ISO 时间戳；生成器钉了 {@code Date}，Java 侧必须同样钉住 {@code AppLog} 的时钟，
     * 否则每次跑测试的时间戳都不一样，golden 无从比对。
     */
    public static String fixedNow() {
        return loadGolden().path("fixedNow").asText();
    }

    /** 把 {@code AppLog} 的时钟钉到 {@link #fixedNow()}（级别取默认的 {@code info}）。 */
    public static void pinLogClock() {
        long millis = java.time.Instant.parse(fixedNow()).toEpochMilli();
        AppLog.install(new AppLog.Runtime(Map.of(), () -> millis, null));
    }

    /** 复位 {@code AppLog} 的运行时；与 {@link #pinLogClock()} 成对使用。 */
    public static void releaseLogClock() {
        AppLog.install(null);
    }

    /** 一段 golden（如 {@code milvusNormalize}）。 */
    public static JsonNode section(String name) {
        JsonNode node = loadGolden().path(name);
        assertThat(node.isObject()).as("golden.%s 应是对象", name).isTrue();
        return node;
    }

    /** 一个用例（如 {@code milvusClient.listCollections}）。 */
    public static JsonNode testCase(String section, String name) {
        JsonNode node = section(section).path(name);
        assertThat(node.isObject()).as("golden.%s.%s 应存在", section, name).isTrue();
        return node;
    }

    /**
     * 段守卫：用例数必须与 golden 自带的 {@code caseCounts} 一致。
     *
     * <p>没有这行的话，「测试里少写了一个用例」会静默通过——空表 / 错序表在
     * forEach 对拍下都是绿的（台账 #94 的同型坑）。
     */
    public static void assertSectionSize(String section) {
        double expected = loadGolden().path("caseCounts").path(section).asDouble();
        assertThat(section(section).size())
                .as("golden.%s 的用例数应与 caseCounts 一致", section)
                .isEqualTo((int) expected);
    }

    /** 整体对拍一个用例载荷，并登记「这个用例已覆盖」。 */
    public static void assertCase(String section, String name, JsonNode actual) {
        assertThat(Json.stringify(actual))
                .as("%s.%s", section, name)
                .isEqualTo(Json.stringify(testCase(section, name)));
        markCovered(section, name);
    }

    /**
     * 登记一个「不经 {@link #assertCase} 走」的用例（golden 里存的是裸值而不是
     * {@code {result}} 包装，例如 {@code milvusEntity.maxLengths}）。
     */
    public static void markCovered(String section, String name) {
        covered(section).add(name);
    }

    private static Set<String> covered(String section) {
        return COVERED.computeIfAbsent(section, key -> new LinkedHashSet<>());
    }

    /**
     * 覆盖守卫：这一段 golden 的<b>每个</b>用例都必须被断言过。
     *
     * <p>{@link #assertSectionSize} 只能证明 golden 自身完整，证明不了测试没漏用例——
     * 少写一个 {@code assertCase} 时两边都还是绿的。因此每个测试类在 {@code @AfterAll}
     * 里调一次本方法，把「已断言的名字集合」与 golden 的键集合对差。
     */
    public static void assertSectionCovered(String... sections) {
        for (String section : sections) {
            Set<String> seen = covered(section);
            List<String> missing = new ArrayList<>();
            section(section).fieldNames().forEachRemaining(name -> {
                if (!seen.contains(name)) {
                    missing.add(name);
                }
            });
            assertThat(missing).as("golden.%s 里有未对拍的用例", section).isEmpty();
        }
    }

    /**
     * 执行 action 并把结果按 golden 的 {@code result} / {@code error} 形状写进 payload。
     *
     * <p>键序固定为「先 result/error」，与 dump 脚本的对象字面量一致。
     */
    public static void putOutcome(ObjectNode payload, Supplier<JsonNode> action) {
        try {
            JsonNode value = action.get();
            payload.set("result", value == null ? NullNode.getInstance() : value);
        } catch (RuntimeException error) {
            payload.set("error", shapeError(error));
        }
    }

    /**
     * Node 的 {@code shapeError}：{@code {message, code?, name?, status?, path?, body?}}。
     *
     * <p>{@code name} 仅在不是 {@code 'Error'} 时出现；Java 侧的裸
     * {@link IllegalStateException}（对应 Node 的 {@code new Error(msg)}）没有 code/name，
     * 只有 {@link RemoteServiceException}（MilvusError / HugeGraphError）才带全五个字段。
     */
    public static ObjectNode shapeError(Throwable error) {
        ObjectNode shaped = Json.obj();
        shaped.put("message", error.getMessage() == null ? "" : error.getMessage());
        if (error instanceof RemoteServiceException remote) {
            if (remote.code() != null) {
                shaped.put("code", remote.code());
            }
            if (remote.errorName() != null && !"Error".equals(remote.errorName())) {
                shaped.put("name", remote.errorName());
            }
            if (remote.status() != null) {
                Json.putNumber(shaped, "status", remote.status());
            }
            if (remote.path() != null) {
                shaped.put("path", remote.path());
            }
            if (remote.body() != null && !remote.body().isNull()) {
                shaped.set("body", remote.body());
            }
        }
        return shaped;
    }

    /** {@code vector(dim, seed)}：假响应用的确定性向量，逐字对齐 dump 脚本。 */
    public static ArrayNode vector(int dim, int seed) {
        ArrayNode out = Json.arr();
        int factor = seed == 0 ? 1 : seed;
        for (int index = 0; index < dim; index++) {
            Json.putNumber(out, ((index + 1) * factor % 7) / 8d);
        }
        return out;
    }

    /** {@code 'x'.repeat(count)} 的等价物。 */
    public static String repeat(String unit, int count) {
        return unit.repeat(Math.max(0, count));
    }

    /** 读一个对象数组里的某个字符串字段，缺省给空串。 */
    public static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value == null || value.isNull() ? "" : value.asText();
    }

    // ── 假传输层 ──

    /**
     * 内存版 {@link HttpTransport}，对应 dump 脚本的 {@code recordingFetch}。
     *
     * <p>记录 {@code {url, method, headers, body}} 并按 {@link Handler} 决定返回什么。
     * 与 Node 的 fake 一样：只要 handler 不抛，就正常返回（含 4xx / 5xx），
     * 由 {@code MilvusClient.request} 自己判 {@code ok}；handler 抛
     * {@link com.graphbuilder.core.http.HttpTransportException} 才模拟「连不上 / 超时」。
     */
    public static final class FakeTransport implements HttpTransport {

        private final Handler handler;
        private final List<Call> calls = new ArrayList<>();

        public FakeTransport(Handler handler) {
            this.handler = handler;
        }

        /**
         * {@code synchronized}：embedding 的两两并发分组会从两个线程同时进来，
         * 而 {@code calls} 与「本次调用的序号」必须是一致的一对，否则按序号编排的
         * handler（重试类用例）会拿到别人的序号。
         */
        @Override
        public synchronized Result exchange(Request request) {
            Call call = new Call(request.url(), request.method(),
                    new LinkedHashMap<>(request.headers()), request.body());
            calls.add(call);
            Outcome outcome = handler == null ? null : handler.handle(request.url(), request, calls.size() - 1);
            if (outcome == null) {
                outcome = Outcome.json(Json.obj());
            }
            if (outcome.failure != null) {
                throw outcome.failure;
            }
            return new Result(outcome.status, outcome.body == null ? "" : outcome.body);
        }

        public synchronized List<Call> calls() {
            return new ArrayList<>(calls);
        }

        public synchronized int callCount() {
            return calls.size();
        }

        /** golden 的 {@code calls}（milvusClient / embedding 段用的完整形状）。 */
        public synchronized ArrayNode callsJson() {
            ArrayNode out = Json.arr();
            for (Call call : calls) {
                ObjectNode node = Json.obj();
                node.put("url", call.url);
                node.put("method", call.method);
                ObjectNode headers = Json.obj();
                call.headers.forEach(headers::put);
                node.set("headers", headers);
                if (call.body == null) {
                    node.putNull("body");
                } else {
                    node.put("body", call.body);
                }
                out.add(node);
            }
            return out;
        }

        /**
         * golden 的 {@code calls}（milvusStore 段用的紧凑形状）：
         * {@code {path: url.split('/vectordb/')[1], body: JSON.parse(body)}}。
         */
        public synchronized ArrayNode storeCallsJson() {
            ArrayNode out = Json.arr();
            for (Call call : calls) {
                ObjectNode node = Json.obj();
                int cut = call.url.indexOf("/vectordb/");
                node.put("path", cut < 0 ? call.url : call.url.substring(cut + "/vectordb/".length()));
                if (call.body == null) {
                    node.putNull("body");
                } else {
                    node.set("body", Json.read(call.body));
                }
                out.add(node);
            }
            return out;
        }

        /** 一次已记录的请求。 */
        public record Call(String url, String method, Map<String, String> headers, String body) {

            public JsonNode jsonBody() {
                return body == null || body.isEmpty() ? Json.obj() : Json.read(body);
            }
        }
    }

    /** 响应决定器，对应 dump 脚本里 {@code (url, init, index) => outcome} 的 handler。 */
    public interface Handler {

        Outcome handle(String url, HttpTransport.Request request, int index);
    }

    /** 一次假响应。 */
    public static final class Outcome {

        private final int status;
        private final String body;
        private final RuntimeException failure;

        private Outcome(int status, String body, RuntimeException failure) {
            this.status = status;
            this.body = body;
            this.failure = failure;
        }

        public static Outcome json(JsonNode body) {
            return new Outcome(200, Json.write(body), null);
        }

        public static Outcome json(int status, JsonNode body) {
            return new Outcome(status, Json.write(body), null);
        }

        public static Outcome text(String raw) {
            return new Outcome(200, raw, null);
        }

        public static Outcome text(int status, String raw) {
            return new Outcome(status, raw, null);
        }

        public static Outcome fail(RuntimeException failure) {
            return new Outcome(0, null, failure);
        }
    }

    /** 恒定响应的 handler。 */
    public static Handler always(Outcome outcome) {
        return (url, request, index) -> outcome;
    }

    /**
     * 按 URL 片段路由的 handler，对应 dump 脚本的 {@code routerFetch(routes, fallback)}。
     *
     * <p>必须用 {@link LinkedHashMap}：Node 的 {@code Object.entries} 按插入序匹配，
     * 而 {@code collections/list} 与 {@code collections/get_load_state} 这类前缀会互相干扰。
     */
    public static Handler router(Map<String, Handler> routes) {
        return (url, request, index) -> {
            for (Map.Entry<String, Handler> entry : routes.entrySet()) {
                if (url.contains(entry.getKey())) {
                    return entry.getValue().handle(url, request, index);
                }
            }
            return null;
        };
    }

    /** 把一个恒定响应包成 handler。 */
    public static Handler handler(Outcome outcome) {
        return always(outcome);
    }

    /** 按调用序号选响应（Node 的 {@code index === 0 ? A : B}）。 */
    public static Handler byIndex(Outcome... outcomes) {
        return (url, request, index) -> index < outcomes.length ? outcomes[index]
                : outcomes[outcomes.length - 1];
    }

    /** {@code {code: 0}}：Milvus 侧的通用成功响应。 */
    public static Outcome ok() {
        return Outcome.json(Json.read("{\"code\":0}"));
    }

    /** {@code {code: 0, data: ...}}。 */
    public static Outcome okData(JsonNode data) {
        ObjectNode body = Json.obj();
        body.put("code", 0);
        body.set("data", data);
        return Outcome.json(body);
    }

    /** {@code collections/get_load_state} 恒返回已载入。 */
    public static Handler loadedState() {
        return always(okData(TextNode.valueOf("LoadStateLoaded")));
    }
}
