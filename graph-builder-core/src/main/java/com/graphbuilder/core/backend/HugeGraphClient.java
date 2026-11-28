package com.graphbuilder.core.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.http.HttpTransport;
import com.graphbuilder.core.http.HttpTransportException;
import com.graphbuilder.core.http.RemoteServiceException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.logging.AppLog;
import com.graphbuilder.core.logging.AppLogger;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.text.JsNumbers;
import com.graphbuilder.core.text.UriEncoding;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * HugeGraph REST + Gremlin 客户端。移植自 {@code tools/graph-backend/hugegraph-client.js}（601 行）。
 *
 * <p>Node 侧的实测约束（2026-10-23，HugeGraph 1.7.0）一并带过来，因为它们决定了这里的写法：
 * <ul>
 *   <li>Gremlin 必须带 {@code aliases}：{@code {graph:"DEFAULT-hugegraph", g:"__g_DEFAULT-hugegraph"}}；</li>
 *   <li>顶点/边单次批量上限 <b>500</b>；</li>
 *   <li>边 JSON 字段为 {@code label/outV/outVLabel/inV/inVLabel/properties}；</li>
 *   <li>索引创建是异步 Task，需要轮询到 success；属性查询要求对应 label 已有索引；</li>
 *   <li>边计数<b>不要</b>从边侧按 {@code graph_id} 过滤（大 id 会超 16384），改从顶点侧 {@code outE} 计数。</li>
 * </ul>
 *
 * <p>本类只做协议封装与通用操作；schema 定义/初始化/重置见 {@link HugeGraphSchema}。
 *
 * <p><b>与 Node 的传输层差异</b>：Node 用全局 {@code fetch} + {@code AbortController}，
 * Java 走 {@link HttpTransport}（server 模块给 {@code java.net.http.HttpClient} 实现）。
 * 对拍口径是「发出的 {@code (url, method, headers, body)} 序列 + 归一化后的结果 + 错误码」，
 * 不比传输层字节，见 docs/03-parity-testing.md §3.12。
 */
public final class HugeGraphClient {

    /** JS 的 {@code error.name}，用于还原 Node 侧 {@code HugeGraphError} 的身份。 */
    public static final String ERROR_NAME = "HugeGraphError";

    /** 服务端单次批量上限（{@code MAX_BATCH}），也是 {@code maxBatch} 的硬上界。 */
    public static final double MAX_BATCH = 500d;

    /** 出站调用的运维日志（模块名与 Node 的 {@code createLogger('hugegraph-client')} 同名）。 */
    private static final AppLogger LOG = AppLog.createLogger("hugegraph-client");

    /** 重试退避基数：{@code sleep(300 * 2 ** attempt)}。 */
    private static final long RETRY_BACKOFF_MS = 300L;

    /** 非 2xx 时错误文案最多截取的响应体长度（{@code text.slice(0, 500)}）。 */
    private static final int ERROR_TEXT_SLICE = 500;

    /** Node 用 {@code /abort/i} 兜底判超时（有些实现的 AbortError 名字不规范）。 */
    private static final Pattern ABORT_PATTERN = Pattern.compile("abort", Pattern.CASE_INSENSITIVE);

    /** {@code /^https?:\/\//.test(path)}：绝对 URL 直接用作请求目标，不再拼 {@code url} 前缀。 */
    private static final Pattern ABSOLUTE_URL = Pattern.compile("^https?://");

    /** {@code createSchema} 的幂等判定：{@code /already exists|已存在/i}。 */
    private static final Pattern ALREADY_EXISTS = Pattern.compile("already exists|已存在", Pattern.CASE_INSENSITIVE);

    /** {@code extractTaskId} 里「纯数字字符串」的判定。 */
    private static final Pattern NUMERIC_TEXT = Pattern.compile("^\\d+$");

    /** {@code dropVertexProperties} 的属性名白名单（Node: {@code /^[A-Za-z_][A-Za-z0-9_]*$/}）。 */
    private static final Pattern PROPERTY_NAME = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*$");

    /** {@code extractTaskId} 的对象键优先级（顺序不可换，golden 的 objectPriority 钉住它）。 */
    private static final List<String> TASK_ID_KEYS = List.of("task_id", "taskId", "taskID");

    private static final List<String> TASK_SUCCESS = List.of("success", "succeeded", "ok", "finished");

    private static final List<String> TASK_FAILURE = List.of("failed", "fail", "cancelled", "canceled");

    private final String url;
    private final String graph;
    private final String graphspace;
    private final String apiStyle;
    private final String basePath;
    private final ObjectNode aliases;
    private final String authHeader;
    private final double defaultTimeoutMs;
    private final double defaultRetries;
    private final double maxBatch;
    private final HttpTransport transport;
    private final LongSupplier clock;
    private final LongConsumer sleeper;

    /**
     * 构造参数，逐键对应 Node 的 {@code createHugeGraphClient(opts)}。
     *
     * @param url        HugeGraph 根地址；尾部斜杠会被剥掉，空则 {@code HUGEGRAPH_NOT_CONFIGURED}
     * @param graph      图名；falsy → {@code hugegraph}
     * @param graphspace 图空间；falsy → {@code DEFAULT}
     * @param apiStyle   {@code graphspace} 走 {@code /graphspaces/<gs>/graphs/<g>} 前缀，其余一律 {@code legacy}
     * @param timeoutMs  默认超时；{@code Number(x) || 60000}
     * @param retries    默认重试次数；<b>{@code Number.isFinite} 口径</b>——字符串 {@code "1"} 不算，回落 2
     * @param maxBatch   批量上限；{@code Math.min(Number(x) || 500, 500)}
     * @param transport  出站 HTTP 传输；null → {@code FETCH_UNAVAILABLE}
     * @param clock      毫秒时钟（{@code waitTask} 轮询计时用；测试注入以去掉真实等待）
     * @param sleeper    退避等待（测试注入为 no-op）
     */
    public record Options(String url, String graph, String graphspace, String user, String password,
                          String apiStyle, Double timeoutMs, Double retries, Double maxBatch,
                          HttpTransport transport, LongSupplier clock, LongConsumer sleeper) {

        public static Options of(String url, HttpTransport transport) {
            return new Options(url, null, null, null, null, null, null, null, null, transport,
                    System::currentTimeMillis, HugeGraphClient::sleepQuietly);
        }
    }

    public HugeGraphClient(Options options) {
        HttpTransport http = options.transport();
        if (http == null) {
            // Node 的文案原文如此（提到 fetch）：这条错误会直接透到前端，改成 Java 口径反而对不上 golden
            throw error("FETCH_UNAVAILABLE", "当前 Node 运行时不支持 fetch", null, null, null);
        }
        String raw = orEmpty(options.url()).replaceAll("/+$", "");
        if (raw.isEmpty()) {
            throw error("HUGEGRAPH_NOT_CONFIGURED", "缺少 HugeGraph URL", null, null, null);
        }
        this.transport = http;
        this.url = raw;
        this.graph = orDefaultText(options.graph(), "hugegraph");
        this.graphspace = orDefaultText(options.graphspace(), "DEFAULT");
        String user = orEmpty(options.user());
        String password = orEmpty(options.password());
        this.apiStyle = "graphspace".equals(options.apiStyle()) ? "graphspace" : "legacy";
        this.defaultTimeoutMs = orDefault(options.timeoutMs(), 60_000d);
        this.defaultRetries = options.retries() != null ? options.retries() : 2d;
        this.maxBatch = Math.min(orDefault(options.maxBatch(), MAX_BATCH), MAX_BATCH);
        this.basePath = "graphspace".equals(this.apiStyle)
                ? "/graphspaces/" + UriEncoding.encodeComponent(this.graphspace)
                + "/graphs/" + UriEncoding.encodeComponent(this.graph)
                : "/graphs/" + UriEncoding.encodeComponent(this.graph);
        // graphspace 恒非空（空串已被默认值吃掉），因此 Node 的三元表达式在这里恒走前缀分支
        String aliasGraph = this.graphspace + "-" + this.graph;
        ObjectNode aliasNode = Json.obj();
        aliasNode.put("graph", aliasGraph);
        aliasNode.put("g", "__g_" + aliasGraph);
        this.aliases = aliasNode;
        this.authHeader = !user.isEmpty() || !password.isEmpty()
                ? "Basic " + Base64.getEncoder()
                .encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8))
                : "";
        this.clock = options.clock() == null ? System::currentTimeMillis : options.clock();
        this.sleeper = options.sleeper() == null ? HugeGraphClient::sleepQuietly : options.sleeper();
    }

    /**
     * 从 Node 的 {@code createHugeGraphClient(opts)} 参数包构造。
     *
     * <p>{@code opts} 认的键：{@code url / graph / graphspace / user / password / apiStyle /
     * timeoutMs / retries / maxBatch}。{@code retries} 走 {@code Number.isFinite} 口径
     * （只认 JSON 数字），其余两个数值键走 {@code Number(x) || 默认}（字符串也认）。
     */
    public static HugeGraphClient create(JsonNode opts, HttpTransport transport,
                                        LongSupplier clock, LongConsumer sleeper) {
        JsonNode options = opts == null ? Json.obj() : opts;
        return new HugeGraphClient(new Options(
                text(options, "url"),
                text(options, "graph"),
                text(options, "graphspace"),
                text(options, "user"),
                text(options, "password"),
                rawText(options, "apiStyle"),
                number(options, "timeoutMs"),
                finiteNumber(options, "retries"),
                number(options, "maxBatch"),
                transport, clock, sleeper));
    }

    public String url() {
        return url;
    }

    public String graph() {
        return graph;
    }

    public String graphspace() {
        return graphspace;
    }

    public String apiStyle() {
        return apiStyle;
    }

    public String basePath() {
        return basePath;
    }

    public ObjectNode aliases() {
        return aliases.deepCopy();
    }

    public double maxBatch() {
        return maxBatch;
    }

    /** {@code close: async () => {}}——Node 侧就是空实现，保留以对齐契约面。 */
    public void close() {
        // 无需释放：传输层由注入方持有
    }

    // ── 模块级纯函数（Node 侧同样导出，单测直接打） ──

    /** {@code isRetryableStatus(status)}：429 / 500 / 502 / 503 / 504。 */
    public static boolean isRetryableStatus(int status) {
        return status == 429 || status == 500 || status == 502 || status == 503 || status == 504;
    }

    /** {@code quote(text) = JSON.stringify(String(text))}。 */
    public static String quote(JsonNode value) {
        return Json.quote(JsonValues.jsString(value));
    }

    /** {@code quote(text)} 的字符串入口（调用方已在 Node 侧做过 {@code String(x)}）。 */
    public static String quote(String value) {
        return Json.quote(value == null ? "null" : value);
    }

    /**
     * 从 HugeGraph 响应中提取 task id（schema create/delete、drop 可能返回 {@code [id]} 或 {@code {task_id}}）。
     *
     * <p>三条口径必须逐字保留：
     * <ul>
     *   <li>数组长度<b>必须恰好为 1</b>，元素是数字或纯数字字符串才算（{@code [[5]]} → null）；</li>
     *   <li>对象按 {@code task_id / taskId / taskID} 的顺序取<b>第一个非 null/undefined</b> 的值，
     *       且<b>原样返回</b>（不做数字化）；</li>
     *   <li>都没有才递归 {@code Object.values}（JS 对象键序：数组索引样式键按数值升序在前）。</li>
     * </ul>
     *
     * @return 命中的原始节点；未命中返回 null
     */
    public static JsonNode extractTaskId(JsonNode payload) {
        if (payload == null || payload.isNull() || payload.isMissingNode()) {
            return null;
        }
        if (payload.isArray()) {
            if (payload.size() != 1) {
                return null;
            }
            JsonNode value = payload.get(0);
            if (value.isNumber()) {
                return value;
            }
            if (value.isTextual() && NUMERIC_TEXT.matcher(value.textValue()).matches()) {
                return Json.mapper().getNodeFactory()
                        .numberNode(Double.parseDouble(value.textValue()));
            }
            return null;
        }
        if (!payload.isObject()) {
            return null;
        }
        for (String key : TASK_ID_KEYS) {
            JsonNode value = payload.get(key);
            if (value != null && !value.isNull() && !value.isMissingNode()) {
                return value;
            }
        }
        Iterator<Map.Entry<String, JsonNode>> fields = payload.fields();
        while (fields.hasNext()) {
            JsonNode found = extractTaskId(fields.next().getValue());
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    // ── 传输层 ──

    /** 一次 HTTP 调用的选项包，对应 Node 的 {@code request(path, options)} 第二参。 */
    public record Call(String method, JsonNode body, Double timeoutMs, Double retries,
                       Map<String, String> headers, boolean allowErrorBody) {

        public static Call get() {
            return new Call(null, null, null, null, null, false);
        }

        public static Call get(Double timeoutMs) {
            return new Call(null, null, timeoutMs, null, null, false);
        }

        public static Call get(Double timeoutMs, boolean allowErrorBody) {
            return new Call(null, null, timeoutMs, null, null, allowErrorBody);
        }

        public static Call post(JsonNode body) {
            return new Call("POST", body, null, null, null, false);
        }

        public static Call post(JsonNode body, Double timeoutMs, boolean allowErrorBody) {
            return new Call("POST", body, timeoutMs, null, null, allowErrorBody);
        }
    }

    /** {@code request} 的返回：{@code {status, json, text}}。{@code json} 解析失败或空响应时为 null。 */
    public record Response(int status, JsonNode json, String text) {

        public boolean ok() {
            return status >= 200 && status < 300;
        }
    }

    /**
     * {@code request(path, options)}：带重试与退避的底层调用。
     *
     * <p>{@code allowErrorBody=true} 时非 2xx <b>原样返回</b>而不抛（{@code gremlin} /
     * {@code createSchema} / {@code append*} / {@code deleteSchema} / {@code getTask} 都要自己看状态码），
     * 否则抛 {@code HG_HTTP_<status>}。可重试状态且有额度时先记 {@code HG_RETRYABLE} 再退避重试，
     * 额度耗尽后抛<b>最后一次</b>的错误（不是重新构造的）。
     */
    public Response request(String path, Call call) {
        Call options = call == null ? Call.get() : call;
        double timeoutMs = orDefault(options.timeoutMs(), defaultTimeoutMs);
        double retries = options.retries() != null ? options.retries() : defaultRetries;
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json");
        headers.put("Accept", "application/json");
        if (!authHeader.isEmpty()) {
            headers.put("Authorization", authHeader);
        }
        if (options.headers() != null) {
            headers.putAll(options.headers());
        }
        String target = ABSOLUTE_URL.matcher(path).find() ? path : url + path;
        String requestBody = options.body() == null || options.body().isMissingNode()
                ? null : Json.stringify(options.body());
        String method = options.method() == null ? "GET" : options.method();
        int attempts = (int) retries;
        RuntimeException lastError = null;

        for (int attempt = 0; attempt <= attempts; attempt++) {
            HttpTransport.Result result;
            String text;
            try {
                result = transport.exchange(new HttpTransport.Request(target)
                        .method(method)
                        .headers(headers)
                        .body(requestBody)
                        .timeoutMillis((long) timeoutMs));
                text = result.body() == null ? "" : result.body();
            } catch (HttpTransportException failure) {
                lastError = failure;
                if (attempt < attempts) {
                    LOG.debug("HugeGraph 请求失败，准备重试", AppLog.fields()
                            .put("path", path)
                            .put("attempt", (long) attempt)
                            .put("retries", retries)
                            .error("error", failure)
                            .build());
                    sleeper.accept(backoff(attempt));
                    continue;
                }
                String message = failure.getMessage() == null ? "" : failure.getMessage();
                boolean aborted = failure.abort() || ABORT_PATTERN.matcher(message).find();
                LOG.error("HugeGraph 请求失败", AppLog.fields()
                        .put("path", path)
                        .put("timeoutMs", timeoutMs)
                        .put("aborted", aborted)
                        .error("error", failure)
                        .build());
                throw error(aborted ? "HG_TIMEOUT" : "HG_NETWORK_ERROR",
                        aborted
                                ? "HugeGraph 请求超时（" + JsNumbers.toString(timeoutMs) + "ms）: " + path
                                : "HugeGraph 网络请求失败: " + message,
                        null, path, null);
            }

            JsonNode json = null;
            try {
                json = text.isEmpty() ? null : Json.read(text);
            } catch (RuntimeException ignore) {
                // 非 JSON 响应：保留原文供错误文案截取
            }

            if (result.ok()) {
                return new Response(result.status(), json, text);
            }
            if (isRetryableStatus(result.status()) && attempt < attempts) {
                lastError = error("HG_RETRYABLE", "HugeGraph 暂时不可用: HTTP " + result.status(),
                        result.status(), path, errorBody(json, text));
                LOG.debug("HugeGraph 暂时不可用，准备重试", AppLog.fields()
                        .put("path", path)
                        .put("status", (long) result.status())
                        .put("attempt", (long) attempt)
                        .build());
                sleeper.accept(backoff(attempt));
                continue;
            }
            if (options.allowErrorBody()) {
                return new Response(result.status(), json, text);
            }
            String message = httpMessage(json, text);
            LOG.error("HugeGraph 请求返回错误", AppLog.fields()
                    .put("path", path)
                    .put("status", (long) result.status())
                    .put("message", message)
                    .build());
            throw error("HG_HTTP_" + result.status(),
                    "HugeGraph HTTP " + result.status() + ": " + message,
                    result.status(), path, errorBody(json, text));
        }
        if (lastError != null) {
            throw lastError;
        }
        throw error("HG_UNKNOWN", "HugeGraph 请求失败", null, null, null);
    }

    public Response request(String path) {
        return request(path, Call.get());
    }

    /**
     * {@code gremlin(script, bindings)}：执行 Gremlin 并返回 {@code result.data}。
     *
     * <p>{@code bindings} 只在<b>非空对象</b>时才写进请求体。Node 的 {@code readVertices} /
     * {@code readEdges} / {@code dropVertices} 都写成 {@code gremlin(script, 180000)}——
     * 把超时误当第二参传了进来，而 {@code Object.keys(180000)} 是空数组，于是这个参数
     * <b>被静默忽略</b>（超时仍是 120000）。Java 侧不提供这个入口，等价于 Node 的实际行为。
     *
     * <p>两条失败出口都是 {@code HG_GREMLIN_ERROR}：非 2xx，或 2xx 但响应体带 {@code exception}
     * （HugeGraph 会把脚本错误塞进 200 的响应里）。
     */
    public JsonNode gremlin(String script, JsonNode bindings) {
        ObjectNode body = Json.obj();
        body.put("gremlin", script);
        body.set("aliases", aliases.deepCopy());
        if (bindings != null && bindings.isObject() && !bindings.isEmpty()) {
            body.set("bindings", bindings);
        }
        Response response = request("/gremlin", Call.post(body, 120_000d, true));
        if (!response.ok()) {
            throw error("HG_GREMLIN_ERROR", "Gremlin 执行失败: " + httpMessage(response.json(), response.text()),
                    response.status(), "/gremlin", errorBody(response.json(), response.text()));
        }
        JsonNode json = response.json();
        if (json != null && json.isObject() && JsonValues.truthy(json.get("exception"))) {
            JsonNode message = JsonValues.truthy(json.get("message")) ? json.get("message") : json.get("exception");
            throw error("HG_GREMLIN_ERROR", "Gremlin 执行失败: " + JsonValues.jsString(message),
                    response.status(), "/gremlin", json);
        }
        if (json != null && JsonValues.truthy(json.get("result"))) {
            JsonNode data = json.get("result").get("data");
            return data == null || data.isMissingNode() ? null : data;
        }
        return null;
    }

    public JsonNode gremlin(String script) {
        return gremlin(script, null);
    }

    /** {@code GET /versions}（超时 15s），返回原始 json（可能为 null）。 */
    public JsonNode versions() {
        return request("/versions", Call.get(15_000d)).json();
    }

    /** {@code GET <basePath>/schema/<kind>}，取 {@code json[kind]} 数组，不是数组就给空数组。 */
    public ArrayNode schema(String kind) {
        JsonNode json = request(basePath + "/schema/" + kind).json();
        JsonNode list = json == null ? null : json.get(kind);
        return JsonValues.isArray(list) ? JsonValues.asArray(list).deepCopy() : Json.arr();
    }

    // ── schema 端点 ──

    /**
     * {@code createSchema(kind, body)}。
     *
     * <p><b>只有 {@code indexlabels} 才提取 taskId</b>：property/vertex/edge 的响应里可能带
     * schema id，误当 task id 去轮询会打到不存在的 {@code /tasks/<schemaId>} 上。
     * {@code 400 + already exists|已存在} 视为幂等复用（{@code created:false}），不算失败。
     */
    public ObjectNode createSchema(String kind, JsonNode body) {
        String path = basePath + "/schema/" + kind;
        Response response = request(path, Call.post(body, 30_000d, true));
        ObjectNode result = Json.obj();
        if (response.ok()) {
            result.put("created", true);
            JsonNode taskId = "indexlabels".equals(kind) ? extractTaskId(response.json()) : null;
            if (taskId == null) {
                result.putNull("taskId");
            } else {
                result.set("taskId", taskId);
            }
            setJson(result, response.json());
            return result;
        }
        if (response.status() == 400 && ALREADY_EXISTS.matcher(orEmpty(response.text())).find()) {
            result.put("created", false);
            setJson(result, response.json());
            return result;
        }
        throw error("HG_SCHEMA_" + response.status(),
                "创建 schema " + kind + " 失败: " + httpMessage(response.json(), response.text()),
                response.status(), path, errorBody(response.json(), response.text()));
    }

    /**
     * 顶点 label 增量追加属性（schema 演进）：{@code PUT /schema/vertexlabels/<name>?action=append}。
     * 只允许新增属性；已有顶点上新增属性必须列入 {@code nullable_keys}（空数组时该键整个不出现）。
     */
    public ObjectNode appendVertexLabelProperties(String name, JsonNode properties, JsonNode nullableKeys) {
        return appendLabelProperties("vertexlabels", "追加顶点 label 属性失败", name, properties, nullableKeys);
    }

    /**
     * 追加边 label 属性（与顶点 label 同构）。端点类型 / frequency 等结构字段不可变更，
     * 由 {@link HugeGraphSchema#planSchema} 事先拦截。
     */
    public ObjectNode appendEdgeLabelProperties(String name, JsonNode properties, JsonNode nullableKeys) {
        return appendLabelProperties("edgelabels", "追加边 label 属性失败", name, properties, nullableKeys);
    }

    private ObjectNode appendLabelProperties(String kind, String failurePrefix, String name,
                                             JsonNode properties, JsonNode nullableKeys) {
        ObjectNode body = Json.obj();
        body.put("name", name);
        body.set("properties", JsonValues.isArray(properties) ? properties.deepCopy() : Json.arr());
        if (JsonValues.isArray(nullableKeys) && !nullableKeys.isEmpty()) {
            body.set("nullable_keys", nullableKeys.deepCopy());
        }
        String path = basePath + "/schema/" + kind + "/" + UriEncoding.encodeComponent(name) + "?action=append";
        Response response = request(path, new Call("PUT", body, 30_000d, null, null, true));
        ObjectNode result = Json.obj();
        if (response.ok()) {
            result.put("updated", true);
            result.putNull("taskId");
            setJson(result, response.json());
            return result;
        }
        throw error("HG_SCHEMA_APPEND_" + response.status(),
                failurePrefix + " " + name + ": " + httpMessage(response.json(), response.text()),
                response.status(), path, errorBody(response.json(), response.text()));
    }

    /**
     * {@code DELETE <basePath>/schema/<kind>/<name>}。
     *
     * <p>404 → {@code {deleted:false, taskId:null}}（<b>没有 {@code json} 键</b>）；
     * 2xx → {@code {deleted:true, taskId, json}}，其中 {@code propertykeys} 的 taskId 恒为 null
     * （property key 删除是同步完成的，响应里的 id 不是 task id）。
     */
    public ObjectNode deleteSchema(String kind, String name) {
        String path = basePath + "/schema/" + kind + "/" + UriEncoding.encodeComponent(name);
        Response response = request(path, new Call("DELETE", null, 30_000d, null, null, true));
        ObjectNode result = Json.obj();
        if (response.status() == 404) {
            result.put("deleted", false);
            result.putNull("taskId");
            return result;
        }
        if (response.ok()) {
            result.put("deleted", true);
            JsonNode taskId = "propertykeys".equals(kind) ? null : extractTaskId(response.json());
            if (taskId == null) {
                result.putNull("taskId");
            } else {
                result.set("taskId", taskId);
            }
            setJson(result, response.json());
            return result;
        }
        throw error("HG_SCHEMA_DELETE_" + response.status(),
                "删除 schema " + kind + "/" + name + " 失败: " + httpMessage(response.json(), response.text()),
                response.status(), path, errorBody(response.json(), response.text()));
    }

    // ── 异步 Task ──

    /** {@code GET <basePath>/tasks/<taskId>}（超时 15s）。404 → {@code {found:false, taskId}}。 */
    public ObjectNode getTask(JsonNode taskId) {
        // allowErrorBody：404 是「查不到」而不是失败，必须由调用方自己看状态码
        Response response = request(basePath + "/tasks/" + UriEncoding.encodeComponent(JsonValues.jsString(taskId)),
                Call.get(15_000d, true));
        ObjectNode result = Json.obj();
        if (response.status() == 404) {
            result.put("found", false);
            setTaskId(result, taskId);
            return result;
        }
        if (response.ok()) {
            result.put("found", true);
            setTaskId(result, taskId);
            result.set("task", response.json() == null ? com.fasterxml.jackson.databind.node.NullNode.getInstance()
                    : response.json());
            return result;
        }
        throw error("HG_TASK_HTTP_" + response.status(),
                "查询 Task " + JsonValues.jsString(taskId) + " 失败: HTTP " + response.status(),
                response.status(), null, errorBody(response.json(), response.text()));
    }

    public ObjectNode getTask(double taskId) {
        return getTask(Json.mapper().getNodeFactory().numberNode(taskId));
    }

    /**
     * 轮询 Task 直到终态。
     *
     * <p>五条出口的顺序不可换：{@code taskId} 为 null → {@code {status:'none',taskId:null}}；
     * 查不到 → {@code not-found}；{@code success/succeeded/ok/finished} → {@code success}；
     * {@code failed/fail/cancelled/canceled} → 抛 {@code HG_TASK_FAILED}（body 是整个 task）；
     * 时钟走完 → 抛 {@code HG_TASK_TIMEOUT}。
     *
     * <p>状态取 {@code task.task_status || task.status}，再 {@code toLowerCase()}。
     * 失败文案是 {@code task.task_result || status}（后者已是小写）。
     */
    public ObjectNode waitTask(JsonNode taskId, JsonNode options) {
        if (taskId == null || taskId.isNull() || taskId.isMissingNode()) {
            ObjectNode none = Json.obj();
            none.put("status", "none");
            none.putNull("taskId");
            return none;
        }
        JsonNode opts = options == null ? Json.obj() : options;
        double timeoutMs = orDefault(number(opts, "timeoutMs"), 180_000d);
        double intervalMs = orDefault(number(opts, "intervalMs"), 500d);
        long startedAt = clock.getAsLong();
        while (clock.getAsLong() - startedAt < timeoutMs) {
            ObjectNode current = getTask(taskId);
            if (!current.get("found").asBoolean()) {
                ObjectNode notFound = Json.obj();
                notFound.put("status", "not-found");
                setTaskId(notFound, taskId);
                return notFound;
            }
            JsonNode task = current.get("task");
            JsonNode rawStatus = JsonValues.truthy(task.get("task_status"))
                    ? task.get("task_status") : task.get("status");
            String status = JsonValues.truthy(rawStatus) ? JsonValues.jsString(rawStatus).toLowerCase() : "";
            if (TASK_SUCCESS.contains(status)) {
                ObjectNode success = Json.obj();
                success.put("status", "success");
                setTaskId(success, taskId);
                success.set("task", task);
                return success;
            }
            if (TASK_FAILURE.contains(status)) {
                JsonNode taskResult = task.get("task_result");
                String detail = JsonValues.truthy(taskResult) ? JsonValues.jsString(taskResult) : status;
                throw error("HG_TASK_FAILED",
                        "Task " + JsonValues.jsString(taskId) + " 执行失败: " + detail,
                        null, null, task);
            }
            sleeper.accept((long) intervalMs);
        }
        throw error("HG_TASK_TIMEOUT",
                "Task " + JsonValues.jsString(taskId) + " 等待超时（" + JsNumbers.toString(timeoutMs) + "ms）",
                null, null, null);
    }

    public ObjectNode waitTask(JsonNode taskId) {
        return waitTask(taskId, null);
    }

    /** {@code waitAnyTask}：null 短路，否则等价 {@link #waitTask}（Node 侧就是这么写的）。 */
    public ObjectNode waitAnyTask(JsonNode taskId, JsonNode options) {
        if (taskId == null || taskId.isNull() || taskId.isMissingNode()) {
            ObjectNode none = Json.obj();
            none.put("status", "none");
            none.putNull("taskId");
            return none;
        }
        return waitTask(taskId, options);
    }

    // ── 计数与取值（全部走 Gremlin） ──

    public double countVertices(String label) {
        return normalizeCount(gremlin("g.V().hasLabel(" + quote(label) + ").count()"));
    }

    public double countVerticesByGraph(String label, String graphId) {
        return normalizeCount(gremlin("g.V().hasLabel(" + quote(label) + ").has('graph_id', "
                + quote(graphId) + ").count()"));
    }

    /** 统计带指定属性的顶点数（属性存在即有效；空值在写入端已剔除）。 */
    public double countVerticesWithProperty(String label, String property, String graphId) {
        return normalizeCount(gremlin("g.V().hasLabel(" + quote(label) + ").has('graph_id', "
                + quote(graphId) + ").has(" + quote(property) + ").count()"));
    }

    /**
     * 边计数从顶点侧 {@code outE} 遍历，避免 {@code g.E().has('graph_id')} 触发 Big id 超限。
     * {@code graphId} 为 falsy 时整段 {@code .has('graph_id', ...)} 不出现。
     */
    public double countEdgesFromVertices(String sourceLabel, String edgeLabel, String graphId) {
        String script = graphId != null && !graphId.isEmpty()
                ? "g.V().hasLabel(" + quote(sourceLabel) + ").has('graph_id', " + quote(graphId)
                + ").outE(" + quote(edgeLabel) + ").count()"
                : "g.V().hasLabel(" + quote(sourceLabel) + ").outE(" + quote(edgeLabel) + ").count()";
        return normalizeCount(gremlin(script));
    }

    /**
     * 统计某类边上「带指定属性」的条数（属性存在即有效，与写入端空值不写的口径一致）。
     * 用于边属性闭合校验：期望值来自行构建阶段的 edgeProps 计数。
     */
    public double countEdgesWithProperty(String sourceLabel, String edgeLabel, String property, String graphId) {
        String byGraph = graphId != null && !graphId.isEmpty() ? ".has('graph_id', " + quote(graphId) + ")" : "";
        String script = "g.V().hasLabel(" + quote(sourceLabel) + ")" + byGraph
                + ".outE(" + quote(edgeLabel) + ")" + ".has(" + quote(property) + ").count()";
        return normalizeCount(gremlin(script));
    }

    public ArrayNode ids(String label, String graphId) {
        return asArray(gremlin("g.V().hasLabel(" + quote(label) + ").has('graph_id', "
                + quote(graphId) + ").id()"));
    }

    public ArrayNode values(String label, String property, String graphId) {
        return asArray(gremlin("g.V().hasLabel(" + quote(label) + ").has('graph_id', "
                + quote(graphId) + ").values(" + quote(property) + ")"));
    }

    public ArrayNode idsByProperty(String label, String property, String value) {
        return asArray(gremlin("g.V().hasLabel(" + quote(label) + ").has(" + quote(property) + ", "
                + quote(value) + ").id()"));
    }

    /**
     * 读回某 graph_id 下某 label 的全部顶点（含属性），用于「以服务器实际数据为基线」的比对。
     *
     * <p>Node 实测 {@code elementMap} 一次取 2237 个 FunctionNode 约 600ms、25381 个 SceneText
     * 也可一次取完，因此不分页。{@code orderBy} 用于稳定输出顺序：SceneText 的 materialKey
     * 序号取自「同组内出现顺序」，读取顺序不定会让同一组内的 seq 与写库时错位，
     * 从而误判大量「同 pk 改文案」。
     */
    public ArrayNode readVertices(String label, String graphId, JsonNode options) {
        JsonNode opts = options == null ? Json.obj() : options;
        JsonNode orderBy = opts.get("orderBy");
        String order = JsonValues.truthy(orderBy) ? ".order().by(" + quote(orderBy) + ")" : "";
        return asArray(gremlin("g.V().hasLabel(" + quote(label) + ").has('graph_id', "
                + quote(graphId) + ")" + order + ".elementMap()"));
    }

    public ArrayNode readVertices(String label, String graphId) {
        return readVertices(label, graphId, null);
    }

    /**
     * 只读某 graph_id 下的全部顶点 id（增量差分清理用；比 {@code elementMap} 全量读轻得多）。
     *
     * <p>Node 侧写的是 {@code gremlin(script, 180000)}，第二参被静默忽略（见 {@link #gremlin}），
     * 因此这里等价于 {@code gremlin(script)}。返回值按 {@code String(id)} 归一。
     */
    public List<String> readVertexIds(String label, String graphId) {
        JsonNode data = gremlin("g.V().hasLabel(" + quote(label) + ").has('graph_id', "
                + quote(graphId) + ").id()");
        List<String> ids = new ArrayList<>();
        if (JsonValues.isArray(data)) {
            for (JsonNode item : data) {
                ids.add(JsonValues.jsString(item));
            }
        }
        return ids;
    }

    /**
     * 按 id + 指定字段读回顶点（内容校验用）。
     *
     * <p>复用 {@link #readVertices(String, String)}（{@code elementMap}）再裁剪字段：
     * HugeGraph 1.7 对 {@code project}/{@code values} 组合的支持因版本而异，{@code elementMap}
     * 是已验证可用的形态；调用方只传实际要比对的字段，<b>避免把 embedding 带回来</b>。
     *
     * <p>字段名按 {@link #PROPERTY_NAME} 白名单过滤（防注入）；过滤后为空<b>且没要键集合</b>
     * 则直接返回空数组，连 Gremlin 都不发（与 Node 同口径）。
     *
     * @return {@code [{id, <field>…}]}；顶点上没有的字段整键不写（JS 侧是 {@code undefined}，
     *         序列化时同样被丢掉，比较端一律按空串处理）
     */
    public ArrayNode readVertexFields(String label, String graphId, JsonNode fields) {
        return readVertexFields(label, graphId, fields, null);
    }

    /**
     * 带选项的重载：{@code options.withKeys} 为真时，每行额外附 {@code __propKeys}
     * （{@code elementMap} 的全部键），供闭合校验的「多余属性检测」使用。
     *
     * <p>{@code elementMap} 本就返回全部键，附带键集合<b>不增加 IO</b>；因此 {@code fields}
     * 过滤后为空时也不能提前返回——那种组合（只要键集合、不要具体字段）仍需发查询。
     */
    public ArrayNode readVertexFields(String label, String graphId, JsonNode fields, JsonNode options) {
        List<String> wanted = new ArrayList<>();
        if (JsonValues.isArray(fields)) {
            for (JsonNode field : fields) {
                String key = JsonValues.jsString(field);
                if (PROPERTY_NAME.matcher(key).matches()) {
                    wanted.add(key);
                }
            }
        }
        boolean withKeys = JsonValues.truthy(options == null ? null : options.get("withKeys"));
        ArrayNode out = Json.arr();
        if (wanted.isEmpty() && !withKeys) {
            return out;
        }
        for (JsonNode vertex : readVertices(label, graphId)) {
            ObjectNode row = Json.obj();
            row.put("id", JsonValues.jsString(vertex.get("id")));
            for (String key : wanted) {
                JsonNode value = vertex.get(key);
                if (value != null && !value.isMissingNode()) {
                    row.set(key, value.deepCopy());
                }
            }
            if (withKeys) {
                List<String> names = new ArrayList<>();
                vertex.fieldNames().forEachRemaining(names::add);
                ArrayNode propKeys = Json.arr();
                JsonValues.jsObjectKeys(names).forEach(propKeys::add);
                row.set("__propKeys", propKeys);
            }
            out.add(row);
        }
        return out;
    }

    /**
     * 增量：清空某 graph_id 下某一类边。
     *
     * <p>边表规模小（数千条），整类 drop 后全量重写比逐条 diff 删除更稳：
     * 批量边接口只做幂等新增，不会删除目标版本已不存在的旧边。
     */
    public ObjectNode dropEdgesByLabel(String label, String graphId) {
        if (label == null || label.isEmpty()) {
            throw error("HG_EDGE_LABEL_REQUIRED", "dropEdgesByLabel 缺少 label", null, null, null);
        }
        String byGraph = graphId == null || graphId.isEmpty()
                ? "" : ".has('graph_id', " + quote(graphId) + ")";
        JsonNode data = gremlin("g.E().hasLabel(" + quote(label) + ")" + byGraph + ".drop()");
        JsonNode taskId = extractTaskId(data);
        if (taskId != null) {
            waitTask(taskId, timeoutOptions(180_000d));
        }
        ObjectNode result = Json.obj();
        result.put("label", label);
        result.put("dropped", true);
        return result;
    }

    /**
     * 增量：清理顶点上的指定属性（后续整表重写会补齐）。
     *
     * <p>属性覆盖写不会删除目标版本已移除的字段，必须先清后写。
     * 属性名按白名单校验（{@code /^[A-Za-z_][A-Za-z0-9_]*$/}），防注入。
     */
    public ObjectNode dropVertexProperties(String label, String graphId, JsonNode keys) {
        List<String> props = new ArrayList<>();
        if (JsonValues.isArray(keys)) {
            for (JsonNode key : keys) {
                if (PROPERTY_NAME.matcher(JsonValues.jsString(key)).matches()) {
                    props.add(JsonValues.jsString(key));
                }
            }
        }
        ObjectNode result = Json.obj();
        result.put("label", label);
        if (props.isEmpty()) {
            Json.putNumber(result, "dropped", 0);
            return result;
        }
        String byGraph = graphId == null || graphId.isEmpty()
                ? "" : ".has('graph_id', " + quote(graphId) + ")";
        StringBuilder names = new StringBuilder();
        for (String prop : props) {
            if (names.length() > 0) {
                names.append(',');
            }
            names.append(quote(prop));
        }
        JsonNode data = gremlin("g.V().hasLabel(" + quote(label) + ")" + byGraph
                + ".properties(" + names + ").drop()");
        JsonNode taskId = extractTaskId(data);
        if (taskId != null) {
            waitTask(taskId, timeoutOptions(180_000d));
        }
        Json.putNumber(result, "dropped", props.size());
        return result;
    }

    private static ObjectNode timeoutOptions(double timeoutMs) {
        ObjectNode options = Json.obj();
        Json.putNumber(options, "timeoutMs", timeoutMs);
        return options;
    }

    /** 读回某 graph_id 下的全部边（{@code elementMap} 含 IN/OUT 顶点 id 与属性）。空 label 列表直接返回空数组，不发请求。 */
    public ArrayNode readEdges(String graphId, JsonNode edgeLabels) {
        List<String> labels = new ArrayList<>();
        if (JsonValues.isArray(edgeLabels)) {
            for (JsonNode item : edgeLabels) {
                if (JsonValues.truthy(item)) {
                    labels.add(JsonValues.jsString(item));
                }
            }
        }
        if (labels.isEmpty()) {
            return Json.arr();
        }
        StringBuilder filter = new StringBuilder(".hasLabel(");
        for (int i = 0; i < labels.size(); i++) {
            if (i > 0) {
                filter.append(", ");
            }
            filter.append(quote(labels.get(i)));
        }
        filter.append(')');
        return asArray(gremlin("g.E()" + filter + ".has('graph_id', " + quote(graphId) + ").elementMap()"));
    }

    // ── 批量写入 ──

    /** {@code POST <basePath>/graph/vertices/batch}。空行短路；超过 500 直接拒绝，不发请求。 */
    public ObjectNode batchVertices(ArrayNode rows) {
        return batchWrite(rows, "graph/vertices/batch", "顶点批量超过服务端上限");
    }

    /** {@code POST <basePath>/graph/edges/batch}。同 {@link #batchVertices}。 */
    public ObjectNode batchEdges(ArrayNode rows) {
        return batchWrite(rows, "graph/edges/batch", "边批量超过服务端上限");
    }

    private ObjectNode batchWrite(ArrayNode rows, String suffix, String tooLargePrefix) {
        ObjectNode result = Json.obj();
        if (rows == null || rows.isEmpty()) {
            Json.putNumber(result, "written", 0);
            return result;
        }
        if (rows.size() > MAX_BATCH) {
            throw error("HG_BATCH_TOO_LARGE",
                    tooLargePrefix + " " + JsNumbers.toString(MAX_BATCH) + ": " + JsNumbers.toString(rows.size()),
                    null, null, null);
        }
        request(basePath + "/" + suffix, Call.post(rows, 120_000d, false));
        Json.putNumber(result, "written", rows.size());
        return result;
    }

    /**
     * 单条边写入（{@code POST /graph/edges}）。
     *
     * <p>为什么需要它：{@code edges/batch} 对已存在的同 {@code (label,outV,inV)} 边会幂等跳过、
     * <b>不覆盖属性</b>；而且批量接口对边属性的处理不可靠（实测写入返回成功但属性读回为空）。
     * 需要保证属性真正落库的场景（如 {@code confusable_note} 变更）必须逐条走这个接口。
     */
    public JsonNode writeEdgeOne(JsonNode row) {
        if (row == null || row.isNull() || row.isMissingNode()) {
            return null;
        }
        request(basePath + "/graph/edges", Call.post(row, 60_000d, false));
        return row;
    }

    /** 分片写顶点，返回 {@code {written, batches, effectiveBatch}}。失败时给异常挂上批次上下文。 */
    public ObjectNode writeVertices(ArrayNode rows, JsonNode options, BatchProgress onProgress) {
        return writeInBatches(rows, options, onProgress, this::batchVertices, "writeVertices");
    }

    public ObjectNode writeVertices(ArrayNode rows, JsonNode options) {
        return writeVertices(rows, options, null);
    }

    /** 分片写边，与 {@link #writeVertices} 同型。 */
    public ObjectNode writeEdges(ArrayNode rows, JsonNode options, BatchProgress onProgress) {
        return writeInBatches(rows, options, onProgress, this::batchEdges, "writeEdges");
    }

    public ObjectNode writeEdges(ArrayNode rows, JsonNode options) {
        return writeEdges(rows, options, null);
    }

    private ObjectNode writeInBatches(ArrayNode rows, JsonNode options, BatchProgress onProgress,
                                      java.util.function.Function<ArrayNode, ObjectNode> writer, String label) {
        JsonNode opts = options == null ? Json.obj() : options;
        double requested = Math.max(1d, orDefault(number(opts, "batch"), maxBatch));
        double batch = Math.min(requested, maxBatch);
        int total = rows == null ? 0 : rows.size();
        double written = 0d;
        double batches = 0d;
        BatchProgress progress = BatchProgress.orNoop(onProgress);
        for (double cursor = 0d; cursor < total; cursor += batch) {
            int from = (int) cursor;
            int to = (int) Math.min((double) total, cursor + batch);
            ArrayNode chunk = Json.arr();
            for (int i = from; i < to; i++) {
                chunk.add(rows.get(i));
            }
            try {
                writer.apply(chunk);
            } catch (RemoteServiceException failure) {
                // Node 直接往 error 对象上挂三个属性；Java 收进 details 袋子（见 RemoteServiceException）
                throw (RemoteServiceException) failure
                        .withDetail("batchIndex", batches)
                        .withDetail("batchFrom", from)
                        .withDetail("batchSize", chunk.size());
            }
            written += chunk.size();
            batches += 1d;
            progress.onProgress(written, total, batches);
        }
        ObjectNode result = Json.obj();
        Json.putNumber(result, "written", written);
        Json.putNumber(result, "batches", batches);
        Json.putNumber(result, "effectiveBatch", batch);
        return result;
    }

    // ── 删除 ──

    /**
     * 按 label（可选按 graphId）清空顶点：每轮 {@code limit(batch).drop()} + 等 Task + 重新计数，
     * 直到计数归零或轮次耗尽。
     *
     * <p>两条防御性出口：计数不下降 → {@code HG_DROP_STALLED}（drop 没生效，继续跑只会空转）；
     * 轮次耗尽仍有剩余 → {@code HG_DROP_INCOMPLETE}。成功返回
     * {@code {label, initial, dropped: initial, rounds}}——{@code dropped} 就是 {@code initial}，
     * 因为「计数归零」本身即证明全删掉了。
     *
     * <p>{@code maxRounds} 未显式给出时<b>按数据量自适应</b>：{@code ceil(initial / batch) + 20}
     * （上游 commit {@code 4c13a11}）。此前是静态 50，配小批量就会「明明还在正常下降，
     * 却因为轮次不够而报 {@code HG_DROP_INCOMPLETE}」——33k 顶点的库按 100 一批要 330 轮。
     * 因此 {@code initial} 必须在 {@code maxRounds} <b>之前</b>算出来，两者顺序不能换。
     */
    public ObjectNode dropVertices(String label, JsonNode options, BatchProgress onProgress) {
        JsonNode opts = options == null ? Json.obj() : options;
        JsonNode graphIdNode = opts.get("graphId");
        String graphId = JsonValues.truthy(graphIdNode) ? JsonValues.jsString(graphIdNode) : null;
        String byGraph = graphId != null ? "has('graph_id', " + quote(graphId) + ")." : "";
        double batch = Math.max(1d, orDefault(number(opts, "batch"), 1_000d));
        double initial = countByLabel(label, graphId);
        // 轮次上限按数据量自适应：静态 50 在小批量（如 CLEAN_BATCH=100）下会误判「未清空」
        double maxRounds = Math.max(1d, orDefault(number(opts, "maxRounds"),
                Math.ceil(initial / batch) + 20d));
        double remaining = initial;
        double rounds = 0d;
        BatchProgress progress = BatchProgress.orNoop(onProgress);
        while (remaining > 0d && rounds < maxRounds) {
            JsonNode data = gremlin("g.V().hasLabel(" + quote(label) + ")." + byGraph
                    + "limit(" + JsNumbers.toString(batch) + ").drop()");
            JsonNode taskId = extractTaskId(data);
            if (taskId != null) {
                ObjectNode waitOptions = Json.obj();
                Json.putNumber(waitOptions, "timeoutMs", 120_000d);
                waitTask(taskId, waitOptions);
            }
            sleeper.accept(300L);
            double beforeRound = remaining;
            remaining = countByLabel(label, graphId);
            if (remaining >= beforeRound) {
                throw error("HG_DROP_STALLED", "drop 未生效: " + label + " 剩余 "
                        + JsNumbers.toString(remaining) + "/" + JsNumbers.toString(beforeRound), null, null, null);
            }
            rounds += 1d;
            progress.onProgress(initial - remaining, initial, rounds);
        }
        if (remaining > 0d) {
            throw error("HG_DROP_INCOMPLETE",
                    "drop 超过最大轮次仍未清空: " + label + " 剩余 " + JsNumbers.toString(remaining),
                    null, null, null);
        }
        ObjectNode result = Json.obj();
        result.put("label", label);
        Json.putNumber(result, "initial", initial);
        Json.putNumber(result, "dropped", initial);
        Json.putNumber(result, "rounds", rounds);
        return result;
    }

    public ObjectNode dropVertices(String label, JsonNode options) {
        return dropVertices(label, options, null);
    }

    private double countByLabel(String label, String graphId) {
        return graphId != null ? countVerticesByGraph(label, graphId) : countVertices(label);
    }

    /**
     * 增量：按业务键或顶点 id 定点删除顶点（不做全库扫描）。
     * HugeGraph 的 batch 写是属性覆盖语义，消失的数据不会自动清，增量必须显式删。
     *
     * <p>两种口径分开处理（与 Neo4j 侧一致，避免误删/漏删）：
     * <ul>
     *   <li>顶点 id（含 {@code :}，如 {@code graphId:node:CATEGORY:hash}）：精确 {@code hasId} 匹配。
     *       节点在层级间移动时 id 会整体换一套，只有按旧 id 才删得到；</li>
     *   <li>业务键（纯功能号）：匹配 {@code biz_id} / {@code func_id} 属性。</li>
     * </ul>
     *
     * <p>入参先去 falsy 再按插入顺序去重（Node 侧接受数组或 {@code Set}；JSON 里没有 Set，
     * 两条路径的结果一致）。任何一条脚本失败都包成 {@code HG_DROP_BY_IDS_FAILED}，
     * 文案里嵌原始 message。
     */
    public ObjectNode dropVerticesByIds(String label, JsonNode options, BatchProgress onProgress) {
        JsonNode opts = options == null ? Json.obj() : options;
        LinkedHashSet<String> unique = new LinkedHashSet<>();
        JsonNode rawIds = opts.get("ids");
        if (JsonValues.isArray(rawIds)) {
            for (JsonNode item : rawIds) {
                if (JsonValues.truthy(item)) {
                    unique.add(JsonValues.jsString(item));
                }
            }
        }
        List<String> ids = new ArrayList<>(unique);
        ObjectNode result = Json.obj();
        result.put("label", label);
        if (ids.isEmpty()) {
            Json.putNumber(result, "dropped", 0);
            Json.putNumber(result, "batches", 0);
            return result;
        }
        JsonNode graphIdNode = opts.get("graphId");
        String graphId = JsonValues.truthy(graphIdNode) ? JsonValues.jsString(graphIdNode) : "";
        double batch = Math.max(1d, orDefault(number(opts, "batch"), 200d));
        String byGraph = graphId.isEmpty() ? "" : ".has('graph_id', " + quote(graphId) + ")";
        double dropped = 0d;
        double batches = 0d;
        BatchProgress progress = BatchProgress.orNoop(onProgress);
        int step = (int) batch;
        for (int start = 0; start < ids.size(); start += step) {
            List<String> chunk = ids.subList(start, Math.min(ids.size(), start + step));
            List<String> cypherIds = new ArrayList<>();
            List<String> bizKeys = new ArrayList<>();
            for (String key : chunk) {
                if (key.contains(":")) {
                    cypherIds.add(key);
                } else {
                    bizKeys.add(key);
                }
            }
            List<String> scripts = new ArrayList<>();
            if (!cypherIds.isEmpty()) {
                scripts.add("g.V().hasLabel(" + quote(label) + ")" + byGraph
                        + ".hasId(within(" + joinQuoted(cypherIds) + ")).drop()");
            }
            if (!bizKeys.isEmpty()) {
                String list = joinQuoted(bizKeys);
                scripts.add("g.V().hasLabel(" + quote(label) + ")" + byGraph
                        + ".or(__.has('biz_id', within(" + list + ")), __.has('func_id', within(" + list + "))).drop()");
            }
            for (String script : scripts) {
                try {
                    JsonNode taskId = extractTaskId(gremlin(script));
                    if (taskId != null) {
                        ObjectNode waitOptions = Json.obj();
                        Json.putNumber(waitOptions, "timeoutMs", 120_000d);
                        waitTask(taskId, waitOptions);
                    }
                } catch (RuntimeException failure) {
                    throw error("HG_DROP_BY_IDS_FAILED",
                            "按 id 删除失败: " + label + " " + orEmpty(failure.getMessage()), null, null, null);
                }
            }
            dropped += chunk.size();
            batches += 1d;
            sleeper.accept(100L);
            progress.onProgress(dropped, ids.size(), batches);
        }
        Json.putNumber(result, "dropped", dropped);
        Json.putNumber(result, "batches", batches);
        return result;
    }

    public ObjectNode dropVerticesByIds(String label, JsonNode options) {
        return dropVerticesByIds(label, options, null);
    }

    // ── 内部助手 ──

    /** {@code Number(Array.isArray(data) ? data[0] : 0) || 0}。 */
    private static double normalizeCount(JsonNode data) {
        if (!JsonValues.isArray(data)) {
            return 0d;
        }
        JsonNode first = data.size() == 0 ? null : data.get(0);
        double value = first == null || first.isMissingNode() ? Double.NaN : JsonValues.jsNumber(first);
        return Double.isNaN(value) || value == 0d ? 0d : value;
    }

    private static ArrayNode asArray(JsonNode data) {
        return JsonValues.isArray(data) ? JsonValues.asArray(data).deepCopy() : Json.arr();
    }

    private static String joinQuoted(List<String> values) {
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) {
                builder.append(',');
            }
            builder.append(quote(values.get(i)));
        }
        return builder.toString();
    }

    /**
     * {@code json && (json.message || json.exception)} 时的拼接文案：
     * {@code `${exception}${exception ? ': ' : ''}${message}`.trim()}；否则截 500 字符的原文。
     */
    private static String httpMessage(JsonNode json, String text) {
        if (json != null && json.isObject()) {
            JsonNode message = json.get("message");
            JsonNode exception = json.get("exception");
            if (JsonValues.truthy(message) || JsonValues.truthy(exception)) {
                String head = JsonValues.truthy(exception) ? JsonValues.jsString(exception) : "";
                String separator = JsonValues.truthy(exception) ? ": " : "";
                String tail = JsonValues.truthy(message) ? JsonValues.jsString(message) : "";
                return (head + separator + tail).trim();
            }
        }
        return slice(text, ERROR_TEXT_SLICE);
    }

    /** {@code options.body || null}：{@code json || text}，两者都 falsy 时是 null（不是空串）。 */
    private static JsonNode errorBody(JsonNode json, String text) {
        if (JsonValues.truthy(json)) {
            return json;
        }
        return text == null || text.isEmpty() ? null : TextNode.valueOf(text);
    }

    /** {@code json} 为 null 时写 NullNode，保证键在 {@code JSON.stringify} 下仍然存在。 */
    private static void setJson(ObjectNode target, JsonNode json) {
        target.set("json", json == null ? com.fasterxml.jackson.databind.node.NullNode.getInstance() : json);
    }

    private static void setTaskId(ObjectNode target, JsonNode taskId) {
        if (taskId == null || taskId.isMissingNode()) {
            target.putNull("taskId");
        } else {
            target.set("taskId", taskId);
        }
    }

    private static long backoff(int attempt) {
        return (long) (RETRY_BACKOFF_MS * Math.pow(2d, attempt));
    }

    private static RemoteServiceException error(String code, String message, Integer status, String path, JsonNode body) {
        return new RemoteServiceException(ERROR_NAME, code, message, status, path, body);
    }

    /** {@code Number(x) || fallback}：0 与 NaN 都回落，负数照透。 */
    private static double orDefault(Double value, double fallback) {
        return value == null || Double.isNaN(value) || value == 0d ? fallback : value;
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String orDefaultText(String value, String fallback) {
        return value == null || value.isEmpty() ? fallback : value;
    }

    private static String slice(String text, int max) {
        String raw = text == null ? "" : text;
        return raw.length() > max ? raw.substring(0, max) : raw;
    }

    /** {@code String(opts.x || '')}：falsy 一律空串（数字 0 也算 falsy）。 */
    private static String text(JsonNode parent, String field) {
        JsonNode value = parent == null ? null : parent.get(field);
        return JsonValues.truthy(value) ? JsonValues.jsString(value) : null;
    }

    /** 只在需要区分 {@code undefined} 与 {@code ''} 时用（{@code apiStyle} 的严格比较）。 */
    private static String rawText(JsonNode parent, String field) {
        JsonNode value = parent == null ? null : parent.get(field);
        return value == null || value.isMissingNode() || value.isNull() ? null : JsonValues.jsString(value);
    }

    /** {@code Number(opts.x)}：字符串也认（{@code '60000'} → 60000）。 */
    private static Double number(JsonNode parent, String field) {
        JsonNode value = parent == null ? null : parent.get(field);
        return value == null || value.isMissingNode() ? null : JsonValues.jsNumber(value);
    }

    /**
     * {@code Number.isFinite(opts.x) ? Number(opts.x) : null}。
     *
     * <p><b>不做字符串强转</b>：JS 的 {@code Number.isFinite('1')} 是 {@code false}
     * （与 {@code isFinite('1')} 不同），所以 {@code retries: '1'} 会回落到默认值 2。
     */
    private static Double finiteNumber(JsonNode parent, String field) {
        JsonNode value = parent == null ? null : parent.get(field);
        if (value == null || !value.isNumber()) {
            return null;
        }
        double parsed = value.doubleValue();
        return Double.isFinite(parsed) ? parsed : null;
    }

    private static void sleepQuietly(long millis) {
        if (millis <= 0) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupt) {
            Thread.currentThread().interrupt();
        }
    }
}
