package com.graphbuilder.core.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.http.HttpTransport;
import com.graphbuilder.core.http.HttpTransportException;
import com.graphbuilder.core.http.RemoteServiceException;
import com.graphbuilder.core.json.Json;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批次 2C-2b 的对拍夹具：装载 {@code parity/dump-graphbackend.js} 在 Node 版实现上实跑产出的 golden。
 *
 * <p>与 {@code VectorStoreGolden} 同型（整体比对 {@code {result|error, calls, progress}} 载荷、
 * {@link Json#stringify} 口径、{@link #assertSectionCovered} 覆盖守卫），差异只有三处：
 * <ul>
 *   <li><b>事件时钟</b>：dump 脚本把 {@code Date.now()} 绑到「出站请求次数」上（每请求 +1ms），
 *       于是 {@code waitTask} 的轮询次数与 {@code HG_TASK_TIMEOUT} 的触发点都可复现。
 *       Java 侧由 {@link FakeTransport} 在 {@code exchange} 里推进同一个计数器，
 *       客户端的 {@code clock} 读它——两边<b>必须</b>同源，否则轮询次数会差。</li>
 *   <li><b>{@code shapeError} 多四个键</b>：{@code detail}（SCHEMA_MISMATCH 的定位信息）与
 *       {@code batchIndex/batchFrom/batchSize}（批量写入失败的上下文）。Node 直接往 error
 *       对象上挂属性，Java 收在 {@link RemoteServiceException#details()} 里。</li>
 *   <li><b>批量段的 calls 是紧凑形状</b>：{@code {url, method, size, body}}，且数组超过 4 行时
 *       {@code body} 置 null（500 行 × 3 批会把 golden 撑到几 MB）。</li>
 * </ul>
 *
 * <p>golden 重算方式见 docs/03-parity-testing.md §3.12。
 */
public final class GraphBackendGolden {

    /** dump 脚本的事件时钟基点（{@code CLOCK_BASE}）。 */
    public static final long CLOCK_BASE = 1_700_000_000_000L;

    /** 每次出站请求推进的毫秒数（{@code CLOCK_STEP}）。 */
    public static final long CLOCK_STEP = 1L;

    private static final String RESOURCE = "/parity/graphbackend-golden.json";

    /** dump 脚本注入的假凭据（{@code ENV_KEYS}）。 */
    public static final String HG_USER = "golden-hg-user";
    public static final String HG_PASSWORD = "golden-hg-password";

    /** section B（hgRequest）的基础配置：带 Basic 认证。 */
    public static final String REQUEST_URL = "http://hg:8080";

    private static final Map<String, Set<String>> COVERED = new LinkedHashMap<>();
    private static final Map<String, Set<String>> DEFERRED = new LinkedHashMap<>();

    private static JsonNode golden;

    private GraphBackendGolden() {
    }

    private static JsonNode loadGolden() {
        if (golden == null) {
            try (InputStream stream = GraphBackendGolden.class.getResourceAsStream(RESOURCE)) {
                assertThat(stream)
                        .as("%s 应由 parity/dump-graphbackend.js 生成并提交到 test resources", RESOURCE)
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

    public static JsonNode section(String name) {
        JsonNode node = loadGolden().path(name);
        assertThat(node.isObject()).as("golden.%s 应是对象", name).isTrue();
        return node;
    }

    public static JsonNode testCase(String section, String name) {
        JsonNode node = section(section).path(name);
        assertThat(node.isObject()).as("golden.%s.%s 应存在", section, name).isTrue();
        return node;
    }

    /** 段守卫：用例数必须与 golden 自带的 {@code caseCounts} 一致。 */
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

    public static void markCovered(String section, String name) {
        covered(section).add(name);
    }

    /**
     * 显式登记「本轮不移植、留待后续子批次」的用例。
     *
     * <p>登记后 {@link #assertSectionCovered} 不再报它缺失，但会把清单和理由钉在测试里——
     * 比「悄悄少写一个 assertCase」强，因为漏项是可见的、有归期的。
     */
    public static void defer(String section, String reason, String... names) {
        Set<String> deferred = DEFERRED.computeIfAbsent(section, key -> new LinkedHashSet<>());
        for (String name : names) {
            assertThat(section(section).has(name))
                    .as("golden.%s.%s 应存在（延期理由：%s）", section, name, reason)
                    .isTrue();
            deferred.add(name);
        }
    }

    private static Set<String> covered(String section) {
        return COVERED.computeIfAbsent(section, key -> new LinkedHashSet<>());
    }

    /** 覆盖守卫：这一段 golden 的每个用例都必须被断言过，或已被 {@link #defer} 显式登记。 */
    public static void assertSectionCovered(String... sections) {
        for (String section : sections) {
            Set<String> seen = covered(section);
            Set<String> deferred = DEFERRED.getOrDefault(section, Set.of());
            List<String> missing = new ArrayList<>();
            section(section).fieldNames().forEachRemaining(name -> {
                if (!seen.contains(name) && !deferred.contains(name)) {
                    missing.add(name);
                }
            });
            assertThat(missing).as("golden.%s 里有未对拍的用例", section).isEmpty();
        }
    }

    /** 执行 action 并把结果按 golden 的 {@code result} / {@code error} 形状写进 payload。 */
    public static void putOutcome(ObjectNode payload, Supplier<JsonNode> action) {
        try {
            JsonNode value = action.get();
            payload.set("result", value == null ? NullNode.getInstance() : value);
        } catch (RuntimeException error) {
            payload.set("error", shapeError(error));
        }
    }

    /**
     * dump 脚本的 {@code shapeError}：{@code {message, code?, name?, status?, path?, body?,
     * detail?, batchIndex?, batchFrom?, batchSize?}}，键序即契约。
     *
     * <p>{@code name} 仅在不是 {@code 'Error'} 时出现（{@code SCHEMA_MISMATCH} /
     * {@code RESET_*} 是裸 Error，不带 name；{@code HugeGraphError} 带）。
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
            ObjectNode details = remote.details();
            if (details != null) {
                for (String field : List.of("detail", "batchIndex", "batchFrom", "batchSize")) {
                    JsonNode value = details.get(field);
                    if (value != null && !value.isMissingNode()) {
                        shaped.set(field, value);
                    }
                }
            }
        }
        return shaped;
    }

    /** {@code {url, method, headers, body}} —— A/B/C 三段的 calls 形状。 */
    public static ArrayNode callsJson(FakeTransport transport) {
        return transport.callsJson();
    }

    /** {@code {url, method, size, body}} —— D 段（hgBatch）的紧凑 calls 形状。 */
    public static ArrayNode batchCallsJson(FakeTransport transport) {
        ArrayNode out = Json.arr();
        for (FakeTransport.Call call : transport.calls()) {
            ObjectNode node = Json.obj();
            node.put("url", call.url());
            node.put("method", call.method());
            JsonNode parsed = null;
            if (call.body() != null) {
                try {
                    parsed = Json.read(call.body());
                } catch (RuntimeException ignore) {
                    parsed = null;
                }
            }
            if (parsed != null && parsed.isArray()) {
                Json.putNumber(node, "size", parsed.size());
                // 超过 4 行的批量体只留长度：500 行 × 3 批会把 golden 撑到几 MB
                if (parsed.size() <= 4) {
                    node.put("body", call.body());
                } else {
                    node.putNull("body");
                }
            } else {
                node.putNull("size");
                if (call.body() == null) {
                    node.putNull("body");
                } else {
                    node.put("body", call.body());
                }
            }
            out.add(node);
        }
        return out;
    }

    // ── JSON 小工具：键序即契约，因此一律 ObjectNode / ArrayNode，绝不用 Map.of / Set.of（台账 #94）──

    /** 按「键, 值」对构造对象；值为 {@code Number} 时走 JS 数字口径，为 null 时写 {@code null}。 */
    public static ObjectNode obj(Object... pairs) {
        ObjectNode node = Json.obj();
        for (int index = 0; index < pairs.length; index += 2) {
            putValue(node, (String) pairs[index], pairs[index + 1]);
        }
        return node;
    }

    public static void putValue(ObjectNode node, String key, Object value) {
        if (value == null) {
            node.putNull(key);
        } else if (value instanceof JsonNode json) {
            node.set(key, json);
        } else if (value instanceof Number number) {
            Json.putNumber(node, key, number.doubleValue());
        } else if (value instanceof Boolean flag) {
            node.put(key, flag);
        } else {
            node.put(key, String.valueOf(value));
        }
    }

    /** 构造数组；元素口径同 {@link #putValue}。 */
    public static ArrayNode arr(Object... items) {
        ArrayNode node = Json.arr();
        for (Object item : items) {
            if (item == null) {
                node.addNull();
            } else if (item instanceof JsonNode json) {
                node.add(json);
            } else if (item instanceof Number number) {
                Json.putNumber(node, number.doubleValue());
            } else if (item instanceof Boolean flag) {
                node.add(flag);
            } else {
                node.add(String.valueOf(item));
            }
        }
        return node;
    }

    /** {@code Iterable<String>} → 数组（{@code LABEL_KINDS} / {@code SCHEMA} 的键列表用）。 */
    public static ArrayNode arr(Iterable<String> items) {
        ArrayNode node = Json.arr();
        for (String item : items) {
            node.add(item);
        }
        return node;
    }

    /** JS 的 number 没有整型/浮点之分，{@link Json#stringify} 会把 {@code 12.0} 写成 {@code 12}。 */
    public static JsonNode number(double value) {
        return Json.mapper().getNodeFactory().numberNode(value);
    }

    /** 有序路由表：{@link #gremlinRouter} 用（{@code Map.of} 的迭代顺序未定义，路由匹配会漂）。 */
    public static Map<String, Outcome> outcomes(Object... pairs) {
        Map<String, Outcome> routes = new LinkedHashMap<>();
        for (int index = 0; index < pairs.length; index += 2) {
            routes.put((String) pairs[index], (Outcome) pairs[index + 1]);
        }
        return routes;
    }

    /** 有序路由表：{@link #router} 用。 */
    public static Map<String, Handler> handlers(Object... pairs) {
        Map<String, Handler> routes = new LinkedHashMap<>();
        for (int index = 0; index < pairs.length; index += 2) {
            routes.put((String) pairs[index], (Handler) pairs[index + 1]);
        }
        return routes;
    }

    /** {@code 'x'.repeat(count)} 的等价物。 */
    public static String repeat(String unit, int count) {
        return unit.repeat(Math.max(0, count));
    }

    /** dump 脚本的 {@code rows(count, label, prefix)}：造批量写入行。 */
    public static ArrayNode rows(int count, String label, String prefix) {
        ArrayNode out = Json.arr();
        for (int index = 0; index < count; index++) {
            ObjectNode row = Json.obj();
            row.put("id", (prefix == null ? "v" : prefix) + index);
            row.put("label", label == null ? "SceneText" : label);
            ObjectNode properties = Json.obj();
            properties.put("graph_id", "g1");
            row.set("properties", properties);
            out.add(row);
        }
        return out;
    }

    /** 事件时钟：与 {@link FakeTransport} 共享计数器，每次出站请求推进 {@link #CLOCK_STEP} 毫秒。 */
    public static final class EventClock {

        private final AtomicLong ticks = new AtomicLong();

        public LongSupplier supplier() {
            return () -> CLOCK_BASE + ticks.get() * CLOCK_STEP;
        }

        /** 等价 dump 脚本每个用例开头的 {@code clockTicks = 0}。 */
        public void reset() {
            ticks.set(0L);
        }

        void tick() {
            ticks.incrementAndGet();
        }
    }

    /** 不真正等待的 sleeper（dump 脚本保留真实 sleep，但 golden 里没有它的痕迹）。 */
    public static final LongConsumer NO_SLEEP = millis -> {
    };

    // ── 假传输层 ──

    /**
     * 内存版 {@link HttpTransport}，对应 dump 脚本的 {@code recordingFetch}。
     *
     * <p>与 Node 的 fake 一样：只要 handler 不抛，就正常返回（含 4xx / 5xx），
     * 由 {@code HugeGraphClient.request} 自己判 {@code ok}；handler 抛
     * {@link HttpTransportException} 才模拟「连不上 / 超时」。
     */
    public static final class FakeTransport implements HttpTransport {

        private final Handler handler;
        private final EventClock clock;
        private final List<Call> calls = new ArrayList<>();

        public FakeTransport(Handler handler) {
            this(handler, null);
        }

        public FakeTransport(Handler handler, EventClock clock) {
            this.handler = handler;
            this.clock = clock;
        }

        @Override
        public synchronized Result exchange(Request request) {
            if (clock != null) {
                clock.tick();
            }
            calls.add(new Call(request.url(), request.method(),
                    new LinkedHashMap<>(request.headers()), request.body()));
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

        /** 一次已记录的请求。 */
        public record Call(String url, String method, Map<String, String> headers, String body) {

            public JsonNode jsonBody() {
                return body == null || body.isEmpty() ? Json.obj() : Json.read(body);
            }

            /** {@code JSON.parse(body).gremlin}，Gremlin 路由用。 */
            public String gremlin() {
                JsonNode parsed = jsonBody();
                JsonNode script = parsed.get("gremlin");
                return script == null || script.isNull() ? "" : script.asText();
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

        /** {@code {body: <json>}}：状态 200，body 是 {@code JSON.stringify(json)}。 */
        public static Outcome json(JsonNode json) {
            return new Outcome(200, json == null ? "" : Json.stringify(json), null);
        }

        /** {@code {status, body: <json>}}。 */
        public static Outcome json(int status, JsonNode json) {
            return new Outcome(status, json == null ? "" : Json.stringify(json), null);
        }

        /** {@code {status, body: '<原文>'}}：body 是字符串时 dump 脚本原样当 text 用。 */
        public static Outcome text(int status, String text) {
            return new Outcome(status, text == null ? "" : text, null);
        }

        public static Outcome ok() {
            return json(Json.obj());
        }

        /** {@code {throw: error}}：模拟传输层失败。{@code abort} 决定超时还是网络错误。 */
        public static Outcome fail(String message, boolean abort) {
            return new Outcome(0, null, new HttpTransportException(message, abort));
        }

        /** Gremlin 成功响应：{@code {result:{data:[...]}}}。 */
        public static Outcome data(JsonNode data) {
            ObjectNode result = Json.obj();
            result.set("data", data == null ? NullNode.getInstance() : data);
            ObjectNode body = Json.obj();
            body.set("result", result);
            return json(body);
        }

        public static Outcome data(double... values) {
            ArrayNode data = Json.arr();
            for (double value : values) {
                Json.putNumber(data, value);
            }
            return data(data);
        }
    }

    /** 恒定响应。 */
    public static Handler always(Outcome outcome) {
        return (url, request, index) -> outcome;
    }

    /** 按 URL 片段路由（有序），对应 dump 脚本的 {@code router()}。 */
    public static Handler router(Map<String, Handler> routes) {
        return (url, request, index) -> {
            for (Map.Entry<String, Handler> entry : routes.entrySet()) {
                if (url.contains(entry.getKey())) {
                    return entry.getValue().handle(url, request, index);
                }
            }
            return Outcome.ok();
        };
    }

    /** 按调用序号给不同响应（重试用例）。 */
    public static Handler byIndex(Outcome... outcomes) {
        return (url, request, index) -> outcomes[Math.min(index, outcomes.length - 1)];
    }

    /**
     * Gremlin 脚本路由：按脚本片段选响应，对应 dump 脚本的 {@code gremlinRouter()}。
     * 非 {@code /gremlin} 的请求一律 200 + 空对象。
     */
    public static Handler gremlinRouter(Map<String, Outcome> routes) {
        return (url, request, index) -> {
            if (!url.endsWith("/gremlin")) {
                return Outcome.ok();
            }
            String script = script(request);
            for (Map.Entry<String, Outcome> entry : routes.entrySet()) {
                if (script.contains(entry.getKey())) {
                    return entry.getValue();
                }
            }
            return Outcome.data();
        };
    }

    /** 从请求体里取 {@code gremlin} 脚本。 */
    public static String script(HttpTransport.Request request) {
        if (request.body() == null || request.body().isEmpty()) {
            return "";
        }
        JsonNode parsed = Json.read(request.body());
        JsonNode value = parsed.get("gremlin");
        return value == null || value.isNull() ? "" : value.asText();
    }

    /** 依次消费的值队列（用完后一直返回最后一个），对应 dump 脚本的 {@code seq()}。 */
    public static Supplier<Double> seq(double... values) {
        AtomicLong cursor = new AtomicLong();
        return () -> values[(int) Math.min(cursor.getAndIncrement(), values.length - 1)];
    }

    /** {@code TextNode} 或 null（golden 里字符串 body 的形状）。 */
    public static JsonNode textNode(String value) {
        return value == null ? NullNode.getInstance() : TextNode.valueOf(value);
    }
}
