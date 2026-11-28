package com.graphbuilder.core.vector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.backend.LexiconRows;
import com.graphbuilder.core.http.HttpTransport;
import com.graphbuilder.core.http.HttpTransportException;
import com.graphbuilder.core.http.RemoteServiceException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.logging.AppLog;
import com.graphbuilder.core.logging.AppLogger;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.text.JsNumbers;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * Milvus REST v2 客户端。移植自 {@code tools/vector-store/milvus-client.js}。
 *
 * <p>实测基线（Milvus <b>2.6.0</b>，用户确认的服务端版本）：REST base 是 {@code /v2/vectordb}；collection 创建支持
 * partition key（{@code graph_id}）与 HNSW/COSINE；upsert 以确定性 pk 幂等；
 * count / listPks 需要 {@code consistencyLevel=Strong} 才能读到刚写入的数据；
 * COSINE 返回的 {@code distance} 即相似度（越大越近）。
 *
 * <p>⚠ 2.6.0 的两条实测口径（docs/07-milvus-keyword-recall.md §10.5）：
 * 向量字段 {@code dim} 的下限是 <b>2</b>（{@code dim=1} 报 {@code invalid dimension}，官方文档只写上限）；
 * VarChar / Array 元素的 {@code max_length} 按 <b>UTF-8 字节</b>校验，不是字符数。
 *
 * <p>本类只做协议封装；collection schema 与业务字段映射见 {@link MilvusStore}。
 *
 * <p><b>与 Node 的传输层差异</b>：Node 用全局 {@code fetch} + {@code AbortController}，
 * Java 走 {@link HttpTransport}（server 模块给 {@code java.net.http.HttpClient} 实现）。
 * 因此对拍口径是「发出的 {@code (url, method, headers, body)} 序列 + 归一化后的结果」，
 * 不比对传输层字节，见 docs/03-parity-testing.md §3.11。
 */
public final class MilvusClient {

    /** JS 的 {@code error.name}，用于还原 Node 侧 {@code MilvusError} 的身份。 */
    public static final String ERROR_NAME = "MilvusError";

    /** {@code Number(opts.timeoutMs) || 60000}。 */
    public static final double DEFAULT_TIMEOUT_MS = 60_000d;

    /** {@code Number.isFinite(opts.retries) ? opts.retries : 2}。 */
    public static final double DEFAULT_RETRIES = 2d;

    /** 出站调用的运维日志（模块名与 Node 的 {@code createLogger('milvus-client')} 同名）。 */
    private static final AppLogger LOG = AppLog.createLogger("milvus-client");

    /** 重试退避基数：{@code sleep(300 * 2 ** attempt)}。 */
    private static final long RETRY_BACKOFF_MS = 300L;

    /** 非 2xx 时错误文案最多截取的响应体长度（{@code String(text).slice(0, 500)}）。 */
    private static final int ERROR_TEXT_SLICE = 500;

    /** Node 用 {@code /abort/i} 兜底判超时（有些实现的 AbortError 名字不规范）。 */
    private static final Pattern ABORT_PATTERN = Pattern.compile("abort", Pattern.CASE_INSENSITIVE);

    private static final Pattern DATABASE_NOT_FOUND = Pattern.compile("database not found", Pattern.CASE_INSENSITIVE);

    /** {@code listPks} 的单页上限（Milvus 侧 {@code offset + limit <= 16384} 的保守取值）。 */
    private static final double PAGE_LIMIT_MAX = 16_000d;

    /** {@code listPks} 的窗口硬上限：超了必须换 pk 游标续读，否则报 invalid max query result window。 */
    private static final double MAX_WINDOW = 16_384d;

    /** {@code listPks} 的循环护栏，防游标不前进时死循环。 */
    private static final int LIST_PKS_GUARD = 20_000;

    private final String url;
    private final String base;
    private final String dbName;
    private final String auth;
    private final double defaultTimeoutMs;
    private final double defaultRetries;
    private final HttpTransport transport;
    private final LongSupplier clock;
    private final LongConsumer sleeper;

    /**
     * 构造参数。
     *
     * @param url         Milvus REST 根地址；尾部斜杠会被剥掉，空则 {@code MILVUS_NOT_CONFIGURED}
     * @param token       优先的鉴权凭据（{@code Bearer <token>}）
     * @param user        无 token 时与 password 拼成 {@code Bearer <user>:<password>}
     * @param password    同上
     * @param dbName      目标库；<b>留空表示不下发该字段</b>，由服务端用缺省库 default
     * @param timeoutMs   默认超时；null / NaN / 0 → 60000
     * @param retries     默认重试次数；null / NaN / 无穷 → 2（注意 {@code 0} 是合法值，表示不重试）
     * @param transport   出站 HTTP 传输
     * @param clock       毫秒时钟（{@code ensureLoaded} 轮询计时用；测试注入以去掉真实等待）
     * @param sleeper     退避等待（测试注入为 no-op）
     */
    public record Options(String url, String token, String user, String password, String dbName,
                          Double timeoutMs, Double retries, HttpTransport transport,
                          LongSupplier clock, LongConsumer sleeper) {

        public static Options of(String url, HttpTransport transport) {
            return new Options(url, null, null, null, null, null, null, transport,
                    System::currentTimeMillis, MilvusClient::sleepQuietly);
        }
    }

    public MilvusClient(Options options) {
        HttpTransport http = options.transport();
        if (http == null) {
            throw error("FETCH_UNAVAILABLE", "当前运行时未注入 HTTP 传输实现", null, null, null);
        }
        String raw = options.url() == null ? "" : options.url().replaceAll("/+$", "");
        if (raw.isEmpty()) {
            throw error("MILVUS_NOT_CONFIGURED", "缺少 Milvus URL", null, null, null);
        }
        this.transport = http;
        this.url = raw;
        this.base = raw + "/v2/vectordb";
        this.auth = buildAuthHeader(options.token(), options.user(), options.password());
        this.dbName = options.dbName() == null ? "" : options.dbName().trim();
        this.defaultTimeoutMs = orDefault(options.timeoutMs(), DEFAULT_TIMEOUT_MS);
        this.defaultRetries = options.retries() != null && Double.isFinite(options.retries())
                ? options.retries() : DEFAULT_RETRIES;
        this.clock = options.clock() == null ? System::currentTimeMillis : options.clock();
        this.sleeper = options.sleeper() == null ? MilvusClient::sleepQuietly : options.sleeper();
    }

    /**
     * 从 Node 的 {@code createMilvusClient(opts)} 参数包构造。
     *
     * <p>{@code opts} 认的键：{@code url / token / user / password / dbName / timeoutMs / retries}。
     */
    public static MilvusClient create(JsonNode opts, HttpTransport transport,
                                      LongSupplier clock, LongConsumer sleeper) {
        JsonNode options = opts == null ? Json.obj() : opts;
        return new MilvusClient(new Options(
                text(options, "url"),
                text(options, "token"),
                text(options, "user"),
                text(options, "password"),
                text(options, "dbName"),
                number(options, "timeoutMs"),
                number(options, "retries"),
                transport, clock, sleeper));
    }

    public String url() {
        return url;
    }

    public String base() {
        return base;
    }

    public String dbName() {
        return dbName;
    }

    // ── collection 生命周期 ──

    /** {@code collections/list}，返回 collection 名数组（响应里没有 {@code data} 数组时给空数组）。 */
    public ArrayNode listCollections() {
        JsonNode json = request("collections/list", Json.obj(), new Call(null, null, null, null));
        JsonNode data = json.get("data");
        return JsonValues.isArray(data) ? JsonValues.asArray(data) : Json.arr();
    }

    /** {@code collections/create}，超时 180s（建 collection + 建索引是重操作）。 */
    public JsonNode createCollection(JsonNode body) {
        return request("collections/create", body, new Call(null, 180_000d, null, null));
    }

    public JsonNode describeCollection(String collectionName) {
        ObjectNode body = Json.obj();
        body.put("collectionName", collectionName);
        return request("collections/describe", body, new Call(null, 30_000d, null, null));
    }

    public JsonNode dropCollection(String collectionName) {
        ObjectNode body = Json.obj();
        body.put("collectionName", collectionName);
        return request("collections/drop", body, new Call(null, 60_000d, null, null));
    }

    public JsonNode loadCollection(String collectionName) {
        ObjectNode body = Json.obj();
        body.put("collectionName", collectionName);
        return request("collections/load", body, new Call(null, 120_000d, null, null));
    }

    /** {@code collections/get_load_state} 的原始响应（{@link #normalizeLoadState} 之前的形态）。 */
    public JsonNode getLoadState(String collectionName) {
        ObjectNode body = Json.obj();
        body.put("collectionName", collectionName);
        return request("collections/get_load_state", body, new Call(null, 30_000d, null, null));
    }

    public JsonNode describeIndex(String collectionName, String indexName) {
        ObjectNode body = Json.obj();
        body.put("collectionName", collectionName);
        body.put("indexName", indexName);
        return request("indexes/describe", body, new Call(null, 30_000d, null, null));
    }

    /**
     * 标量字段索引（隔离模式下给 {@code text_kind} 建 INVERTED）。
     *
     * <p>Milvus 的 {@code graph_id} 已是 partition key（物理分区），{@code text_kind}
     * 只是普通标量：加倒排索引后「种类过滤」不必全量扫描。
     *
     * <p>请求体口径与建表时的 {@code indexParams} 一致：必须是<b>数组</b>，
     * 元素形如 {@code {fieldName, indexName, params:{index_type}}}。
     * （曾按对象提交，服务端报 {@code cannot unmarshal object into ... []IndexParam}。）
     */
    public JsonNode createScalarIndex(String collectionName, String fieldName, String indexType) {
        ObjectNode body = Json.obj();
        body.put("collectionName", collectionName);
        ArrayNode indexParams = Json.arr();
        ObjectNode index = Json.obj();
        index.put("fieldName", fieldName);
        index.put("indexName", collectionName + "_" + fieldName);
        ObjectNode params = Json.obj();
        params.put("index_type", indexType);
        index.set("params", params);
        indexParams.add(index);
        body.set("indexParams", indexParams);
        return request("indexes/create", body, new Call(null, 30_000d, null, null));
    }

    /**
     * 轮询直到 collection 载入完成。
     *
     * <p>首次发现未载入时<b>才</b>发一次 {@code collections/load}（{@code loadRequested} 闸门），
     * 且它的失败被吞掉——载入请求可能因为「已经在载入中」而报错，这不影响后续轮询。
     * 返回 {@code {loaded:true, state, polls}}；超时抛 {@code MV_LOAD_TIMEOUT}。
     */
    public ObjectNode ensureLoaded(String collectionName, JsonNode options) {
        JsonNode opts = options == null ? Json.obj() : options;
        double timeoutMs = orDefault(number(opts, "timeoutMs"), 60_000d);
        double intervalMs = orDefault(number(opts, "intervalMs"), 1_000d);
        long startedAt = clock.getAsLong();
        boolean loadRequested = false;
        double polls = 0;
        while (clock.getAsLong() - startedAt < timeoutMs) {
            polls++;
            String state = normalizeLoadState(getLoadState(collectionName));
            if (isLoadedState(state)) {
                ObjectNode result = Json.obj();
                result.put("loaded", true);
                result.put("state", state);
                Json.putNumber(result, "polls", polls);
                return result;
            }
            if (!loadRequested) {
                try {
                    loadCollection(collectionName);
                } catch (RuntimeException ignore) {
                    // 载入请求失败不阻断轮询：可能已经在载入中
                }
                loadRequested = true;
            }
            sleeper.accept((long) intervalMs);
        }
        throw error("MV_LOAD_TIMEOUT", "Milvus collection load 超时: " + collectionName, null, null, null);
    }

    public ObjectNode ensureLoaded(String collectionName) {
        return ensureLoaded(collectionName, null);
    }

    // ── 数据面 ──

    /** {@code entities/upsert}；空行直接短路，不发请求（Node 同款，省一次往返）。 */
    public JsonNode upsertRows(String collectionName, ArrayNode rows) {
        if (rows == null || rows.isEmpty()) {
            ObjectNode result = Json.obj();
            Json.putNumber(result, "upserted", 0);
            return result;
        }
        ObjectNode body = Json.obj();
        body.put("collectionName", collectionName);
        body.set("data", rows);
        return request("entities/upsert", body, new Call(null, 180_000d, null, null));
    }

    /**
     * {@code entities/query}。
     *
     * <p>body 的键序与「缺键」行为必须逐字对齐 Node：{@code limit} / {@code offset} 未传时
     * 键在 {@code JSON.stringify} 下整个消失（不是写成 null），因此走 {@link #putRaw}。
     */
    public JsonNode query(JsonNode options) {
        JsonNode opts = options == null ? Json.obj() : options;
        ObjectNode body = Json.obj();
        putRaw(body, "collectionName", opts.get("collectionName"));
        putRaw(body, "filter", opts.get("filter"));
        putRaw(body, "outputFields", opts.get("outputFields"));
        putRaw(body, "limit", opts.get("limit"));
        putRaw(body, "offset", opts.get("offset"));
        JsonNode level = opts.get("consistencyLevel");
        if (JsonValues.truthy(level)) {
            body.set("consistencyLevel", level);
        } else {
            body.put("consistencyLevel", "Bounded");
        }
        double timeout = orDefault(number(opts, "timeoutMs"), 60_000d);
        return request("entities/query", body, new Call(null, timeout, null, null));
    }

    /** {@code count(*)} 查询，强制 Strong 一致性（否则读不到刚写入的行）。 */
    public double count(String collectionName, String filter) {
        ObjectNode options = Json.obj();
        options.put("collectionName", collectionName);
        options.put("filter", filter);
        ArrayNode fields = Json.arr();
        fields.add("count(*)");
        options.set("outputFields", fields);
        options.put("consistencyLevel", "Strong");
        return normalizeCount(query(options));
    }

    /**
     * 列出某 graph_id 下的全部 pk（prune 陈旧向量的读取端）。
     *
     * <p><b>必须能覆盖任意规模</b>。Milvus 的硬约束是 {@code offset + limit} 落在
     * {@code [1, 16384]}，超了直接报 {@code invalid max query result window}，所以不能只靠
     * offset 翻页。Node 早期实现把循环上限写死 16000（注释还写着「本图谱规模 &lt;=1 万足够」），
     * 数据涨到 33143 条后超出部分永远读不到，prune 清不干净，闭合校验就报
     * 「向量=33143/24492」。
     *
     * <p>解法与 Node 一致：段内用 offset 翻页，本段窗口将要越界时以「本段最大 pk」为游标、
     * offset 归零，用 {@code pk > cursor} 续读。pk 是字符串，字典序稳定，配合 filter 天然可续。
     */
    public ArrayNode listPks(String collectionName, String graphId, double pageSize) {
        ArrayNode out = Json.arr();
        double limit = Math.min(Math.max(1, orDefault(pageSize, 1_000d)), PAGE_LIMIT_MAX);
        String filterBase = "graph_id == " + Json.quote(graphId);
        double offset = 0;
        String cursor = null;
        boolean hasCursor = false;
        Set<String> seen = new LinkedHashSet<>();
        for (int guard = 0; guard < LIST_PKS_GUARD; guard++) {
            String filter = hasCursor ? filterBase + " and pk > " + Json.quote(cursor) : filterBase;
            ObjectNode options = Json.obj();
            options.put("collectionName", collectionName);
            options.put("filter", filter);
            ArrayNode fields = Json.arr();
            fields.add("pk");
            options.set("outputFields", fields);
            Json.putNumber(options, "limit", limit);
            Json.putNumber(options, "offset", offset);
            options.put("consistencyLevel", "Strong");
            ArrayNode rows = normalizeRows(query(options));
            List<JsonNode> pks = new ArrayList<>();
            for (JsonNode row : rows) {
                JsonNode pk = row.isObject() && row.get("pk") != null
                        ? row.get("pk")
                        : (row.isArray() && !row.isEmpty() ? row.get(0) : row);
                pks.add(pk);
            }
            for (JsonNode pk : pks) {
                String key = JsonValues.jsString(pk);
                if (seen.add(key)) {
                    out.add(pk);
                }
            }
            if (pks.size() < limit) {
                break;
            }
            offset += limit;
            if (offset + limit > MAX_WINDOW) {
                JsonNode max = pks.get(0);
                for (JsonNode candidate : pks) {
                    if (JsonValues.jsString(candidate).compareTo(JsonValues.jsString(max)) > 0) {
                        max = candidate;
                    }
                }
                cursor = JsonValues.jsString(max);
                hasCursor = true;
                offset = 0;
            }
        }
        return out;
    }

    /**
     * 按 pk 批量删除。
     *
     * <p>入参先按 JS 真值过滤（{@code filter(Boolean)}）：空串、0、null、false 都会被剔掉，
     * 因此 {@code deleted} 计的是<b>过滤后</b>的条数，不是调用方传进来的条数。
     */
    public ObjectNode deleteByPks(String collectionName, JsonNode pks, double batchSize) {
        List<JsonNode> list = new ArrayList<>();
        if (JsonValues.isArray(pks)) {
            for (JsonNode pk : pks) {
                if (JsonValues.truthy(pk)) {
                    list.add(pk);
                }
            }
        }
        ObjectNode result = Json.obj();
        if (list.isEmpty()) {
            Json.putNumber(result, "deleted", 0);
            Json.putNumber(result, "batches", 0);
            return result;
        }
        double batch = Math.max(1, orDefault(batchSize, 200d));
        double batches = 0;
        for (int i = 0; i < list.size(); i += (int) batch) {
            List<JsonNode> chunk = list.subList(i, Math.min(list.size(), i + (int) batch));
            StringBuilder filter = new StringBuilder("pk in [");
            for (int index = 0; index < chunk.size(); index++) {
                if (index > 0) {
                    filter.append(", ");
                }
                filter.append(Json.quote(JsonValues.jsString(chunk.get(index))));
            }
            filter.append(']');
            ObjectNode body = Json.obj();
            body.put("collectionName", collectionName);
            body.put("filter", filter.toString());
            request("entities/delete", body, new Call(null, 60_000d, null, null));
            batches++;
        }
        Json.putNumber(result, "deleted", list.size());
        Json.putNumber(result, "batches", batches);
        return result;
    }

    /**
     * {@code entities/search}，返回归一化命中 {@code [{entity, score, raw}]}。
     *
     * <p>有 {@code groupByField} 时才追加 {@code groupByField} + {@code groupSize}——
     * 「每个场景只取最相似的一条」靠它，Milvus 对没有 groupBy 的请求带上 groupSize 会报错。
     */
    public ArrayNode search(JsonNode options) {
        JsonNode opts = options == null ? Json.obj() : options;
        ObjectNode body = Json.obj();
        putRaw(body, "collectionName", opts.get("collectionName"));
        ArrayNode data = Json.arr();
        JsonNode vector = opts.get("vector");
        data.add(vector == null || vector.isMissingNode() ? NullNode.getInstance() : vector);
        body.set("data", data);
        body.put("annsField", "embedding");
        JsonNode limit = opts.get("limit");
        if (JsonValues.truthy(limit)) {
            body.set("limit", limit);
        } else {
            Json.putNumber(body, "limit", 20);
        }
        putRaw(body, "filter", opts.get("filter"));
        putRaw(body, "outputFields", opts.get("outputFields"));
        JsonNode searchParams = opts.get("searchParams");
        if (JsonValues.truthy(searchParams)) {
            body.set("searchParams", searchParams);
        } else {
            body.set("searchParams", defaultSearchParams());
        }
        JsonNode level = opts.get("consistencyLevel");
        if (JsonValues.truthy(level)) {
            body.set("consistencyLevel", level);
        } else {
            body.put("consistencyLevel", "Bounded");
        }
        JsonNode groupBy = opts.get("groupByField");
        if (JsonValues.truthy(groupBy)) {
            body.set("groupByField", groupBy);
            JsonNode groupSize = opts.get("groupSize");
            if (JsonValues.truthy(groupSize)) {
                body.set("groupSize", groupSize);
            } else {
                Json.putNumber(body, "groupSize", 1);
            }
        }
        return normalizeHits(request("entities/search", body, new Call(null, 60_000d, null, null)));
    }

    public void close() {
        // Node 是 close: async () => {}：REST 客户端没有长连接可关
    }

    // ── 传输 ──

    /** 单次调用的可选项，对应 Node 的 {@code request(path, body, options)} 第三个参数。 */
    private record Call(String method, Double timeoutMs, Double retries, Map<String, String> headers) {
    }

    /**
     * 发一次 REST 调用并做错误归一。
     *
     * <p>错误码矩阵（与 Node 逐字对齐）：
     * <ul>
     *   <li>{@code MV_TIMEOUT} —— 传输层中断/超时：{@code Milvus 请求超时（<ms>ms）: <path>}</li>
     *   <li>{@code MV_NETWORK_ERROR} —— 其它传输层失败：{@code Milvus 网络请求失败: <message>}</li>
     *   <li>{@code MV_RETRYABLE} —— 429/5xx 且还有重试额度（只是 lastError，不外抛）</li>
     *   <li>{@code MV_HTTP_<status>} —— 非 2xx 且重试耗尽：{@code Milvus HTTP <status>: <message>}</li>
     *   <li>{@code MILVUS_DB_NOT_FOUND} / {@code MV_CODE_<code>} —— HTTP 200 但业务码非 0</li>
     *   <li>{@code MV_UNKNOWN} —— 循环耗尽且没有 lastError（理论不可达，与 Node 同留兜底）</li>
     * </ul>
     */
    private JsonNode request(String path, JsonNode body, Call call) {
        double timeoutMs = orDefault(call.timeoutMs(), defaultTimeoutMs);
        double retries = call.retries() != null && Double.isFinite(call.retries()) ? call.retries() : defaultRetries;
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json");
        if (!auth.isEmpty()) {
            headers.put("Authorization", auth);
        }
        if (call.headers() != null) {
            headers.putAll(call.headers());
        }
        String target = base + "/" + path;
        // db 为空则不下发 dbName：Milvus 会把空串静默当作 default，配错时无从察觉
        JsonNode payload = body;
        if (body != null && !body.isMissingNode() && !body.isNull() && !dbName.isEmpty()) {
            ObjectNode withDb = Json.obj();
            withDb.put("dbName", dbName);
            if (body.isObject()) {
                withDb.setAll((ObjectNode) body);
            }
            payload = withDb;
        }
        String requestBody = payload == null || payload.isMissingNode() ? null : Json.stringify(payload);
        String method = call.method() == null ? "POST" : call.method();
        RuntimeException lastError = null;

        for (int attempt = 0; attempt <= (int) retries; attempt++) {
            HttpTransport.Result response;
            String text;
            try {
                response = transport.exchange(new HttpTransport.Request(target)
                        .method(method)
                        .headers(headers)
                        .body(requestBody)
                        .timeoutMillis((long) timeoutMs));
                text = response.body() == null ? "" : response.body();
            } catch (HttpTransportException failure) {
                lastError = failure;
                if (attempt < (int) retries) {
                    LOG.debug("Milvus 请求失败，准备重试", AppLog.fields()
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
                LOG.error("Milvus 请求失败", AppLog.fields()
                        .put("path", path)
                        .put("timeoutMs", timeoutMs)
                        .put("aborted", aborted)
                        .error("error", failure)
                        .build());
                throw error(aborted ? "MV_TIMEOUT" : "MV_NETWORK_ERROR",
                        aborted
                                ? "Milvus 请求超时（" + JsNumbers.toString(timeoutMs) + "ms）: " + path
                                : "Milvus 网络请求失败: " + message,
                        null, path, null);
            }

            JsonNode json = null;
            try {
                json = text.isEmpty() ? null : Json.read(text);
            } catch (RuntimeException ignore) {
                // 非 JSON 响应：保留原文供错误文案截取
            }

            if (!response.ok()) {
                if (isRetryableStatus(response.status()) && attempt < (int) retries) {
                    lastError = error("MV_RETRYABLE", "Milvus 暂时不可用: HTTP " + response.status(),
                            response.status(), path, errorBody(json, text));
                    sleeper.accept(backoff(attempt));
                    continue;
                }
                JsonNode messageNode = json != null && json.isObject() ? json.get("message") : null;
                String message = JsonValues.truthy(messageNode)
                        ? JsonValues.jsString(messageNode)
                        : slice(text, ERROR_TEXT_SLICE);
                LOG.error("Milvus 请求返回错误", AppLog.fields()
                        .put("path", path)
                        .put("status", (long) response.status())
                        .put("message", message)
                        .build());
                throw error("MV_HTTP_" + response.status(),
                        "Milvus HTTP " + response.status() + ": " + message,
                        response.status(), path, errorBody(json, text));
            }

            if (json != null && json.isObject() && json.get("code") != null && !isNumericZero(json.get("code"))) {
                JsonNode code = json.get("code");
                String message = JsonValues.truthy(json.get("message")) ? JsonValues.jsString(json.get("message")) : "";
                // 库名写错/库不存在：Milvus 2.6 返回 code=800 "database not found[database=xxx]"
                String errorCode = DATABASE_NOT_FOUND.matcher(message).find()
                        ? "MILVUS_DB_NOT_FOUND"
                        : "MV_CODE_" + JsonValues.jsString(code);
                LOG.error("Milvus 返回业务错误码", AppLog.fields()
                        .put("path", path)
                        .put("code", code)
                        .put("message", message)
                        .build());
                throw error(errorCode,
                        "Milvus " + path + " code=" + JsonValues.jsString(code) + ": " + message,
                        response.status(), path, json);
            }
            return JsonValues.truthy(json) ? json : Json.obj();
        }
        if (lastError != null) {
            throw lastError;
        }
        throw error("MV_UNKNOWN", "Milvus 请求失败", null, null, null);
    }

    // ── 响应归一化（Node 侧同名导出，golden 直接对拍这五个纯函数）──

    /**
     * count 响应归一化：支持 {@code [{"count(*)":n}]} / {@code [{count:n}]} / {@code [n]}。
     *
     * <p>最后那条「单值回落」在 JS 里对<b>数组同样生效</b>（{@code typeof [] === 'object'}，
     * {@code Object.values([3]) === [3]}），所以 {@code {data:[[3]}} 也要读出 3——
     * 有些 Milvus 版本把 count 包成嵌套数组返回，只按对象处理会静默读成 0，
     * 进而让 prune 误判「库里一条都没有」。
     */
    public static double normalizeCount(JsonNode payload) {
        JsonNode data = payload == null ? null : payload.get("data");
        JsonNode first = JsonValues.isArray(data) ? (data.isEmpty() ? null : data.get(0)) : data;
        if (first != null && first.isNumber()) {
            return first.doubleValue();
        }
        if (!JsonValues.isObject(first) && !JsonValues.isArray(first)) {
            return 0;
        }
        if (JsonValues.isObject(first)) {
            for (String key : new String[]{"count(*)", "count", "Count"}) {
                JsonNode value = first.get(key);
                if (value != null) {
                    return orZero(JsonValues.jsNumber(value));
                }
            }
        }
        List<JsonNode> values = new ArrayList<>();
        if (first.isArray()) {
            first.forEach(values::add);
        } else {
            first.fields().forEachRemaining(entry -> values.add(entry.getValue()));
        }
        if (values.size() == 1) {
            return orZero(JsonValues.jsNumber(values.get(0)));
        }
        return 0;
    }

    /** load state 归一化：{@code LoadStateLoaded} / {@code Loaded} / {@code {loadState}}。 */
    public static String normalizeLoadState(JsonNode payload) {
        JsonNode data = payload == null ? null : payload.get("data");
        if (data != null && data.isTextual()) {
            return data.textValue();
        }
        if (JsonValues.isObject(data)) {
            for (String key : new String[]{"loadState", "load_state", "state"}) {
                JsonNode value = data.get(key);
                if (JsonValues.truthy(value)) {
                    return JsonValues.jsString(value);
                }
            }
            return "";
        }
        return "";
    }

    /** {@code loaded} 判定：含 loaded、且不含 not / loading（{@code LoadStateNotLoad}、{@code Loading} 都算未就绪）。 */
    public static boolean isLoadedState(String state) {
        String text = (state == null ? "" : state).toLowerCase();
        return text.contains("loaded") && !text.contains("not") && !text.contains("loading");
    }

    /** search 命中归一化：{@code data} 可能是 {@code [[hit]]} 或 {@code [hit]}；命中可能扁平或包在 {@code entity} 里。 */
    public static ArrayNode normalizeHits(JsonNode payload) {
        ArrayNode out = Json.arr();
        JsonNode data = payload == null ? null : payload.get("data");
        if (!JsonValues.isArray(data)) {
            return out;
        }
        JsonNode rows = !data.isEmpty() && JsonValues.isArray(data.get(0)) ? data.get(0) : data;
        for (JsonNode hit : rows) {
            ObjectNode item = Json.obj();
            JsonNode entitySource = JsonValues.isObject(hit) && JsonValues.truthy(hit.get("entity"))
                    ? hit.get("entity")
                    : hit;
            ObjectNode entity = Json.obj();
            if (JsonValues.isObject(entitySource)) {
                entity.setAll((ObjectNode) entitySource);
            }
            item.set("entity", entity);
            // Node: const score = hit && (hit.distance !== undefined ? hit.distance : hit.score);
            //       score === undefined ? null : Number(score)
            // hit 为 falsy（null / 0 / ''）时短路结果是 null 而不是 undefined，
            // 而 Number(null) === 0 —— 这个差别会直接写进检索结果，必须照抄。
            JsonNode score = null;
            boolean scoreIsNull = false;
            if (JsonValues.truthy(hit)) {
                JsonNode distance = hit.path("distance");
                score = !distance.isMissingNode() ? distance : hit.path("score");
                if (score.isMissingNode()) {
                    score = null;
                }
            } else {
                scoreIsNull = true;
            }
            if (score == null && !scoreIsNull) {
                item.putNull("score");
            } else {
                Json.putNumber(item, "score",
                        orZero(JsonValues.jsNumber(score == null ? NullNode.getInstance() : score)));
            }
            putRaw(item, "raw", hit);
            out.add(item);
        }
        return out;
    }

    /** query 行归一化：行可能是对象（浅拷贝）或数组（原样）。 */
    public static ArrayNode normalizeRows(JsonNode payload) {
        ArrayNode out = Json.arr();
        JsonNode data = payload == null ? null : payload.get("data");
        if (!JsonValues.isArray(data)) {
            return out;
        }
        for (JsonNode row : data) {
            if (row.isArray()) {
                out.add(row);
            } else {
                ObjectNode copy = Json.obj();
                if (JsonValues.isObject(row)) {
                    copy.setAll((ObjectNode) row);
                }
                out.add(copy);
            }
        }
        return out;
    }

    /** 429 与 5xx 视为可重试（服务端过载 / 网关抖动），其余状态码立即失败。 */
    public static boolean isRetryableStatus(int status) {
        return status == 429 || status == 500 || status == 502 || status == 503 || status == 504;
    }

    /** {@code buildAuthHeader}：token 优先，其次 {@code user:password}，都没有则不发 Authorization 头。 */
    public static String buildAuthHeader(String token, String user, String password) {
        if (notEmpty(token)) {
            return "Bearer " + token;
        }
        if (notEmpty(user) || notEmpty(password)) {
            return "Bearer " + (user == null ? "" : user) + ":" + (password == null ? "" : password);
        }
        return "";
    }

    /**
     * collection 创建载荷（与设计文档 §4.3 对齐）。
     *
     * <p>字段顺序、{@code max_length} 的<b>字符串</b>形态（Milvus REST 要求字符串）、
     * {@code dim} 同样是字符串，都必须逐字一致，否则服务端建出来的 schema 与 Node 版不同，
     * 后续 describe 校验会误判 schema mismatch。
     */
    public static ObjectNode buildCollectionSchema(JsonNode options) {
        JsonNode opts = options == null ? Json.obj() : options;
        String collectionName = JsonValues.jsString(opts.get("collectionName"));
        double dim = orDefault(number(opts, "dim"), 1_024d);
        String metric = orText(text(opts, "metric"), "COSINE");
        String indexType = orText(text(opts, "indexType"), "HNSW");
        double graphM = orDefault(number(opts, "M"), 16d);
        double efConstruction = orDefault(number(opts, "efConstruction"), 200d);
        double numPartitions = orDefault(number(opts, "numPartitions"), 16d);

        ObjectNode root = Json.obj();
        root.put("collectionName", collectionName);
        ObjectNode schema = Json.obj();
        schema.put("autoID", false);
        schema.put("enableDynamicField", false);
        ArrayNode fields = Json.arr();
        fields.add(varCharField("pk", "160", true, false));
        fields.add(varCharField("graph_id", "128", false, true));
        fields.add(varCharField("scene_id", "200", false, false));
        fields.add(varCharField("leaf_id", "200", false, false));
        fields.add(varCharField("leaf_title", "512", false, false));
        fields.add(varCharField("func_id", "64", false, false));
        fields.add(varCharField("menu", "1024", false, false));
        fields.add(varCharField("scene_type", "64", false, false));
        fields.add(varCharField("text_kind", "32", false, false));
        fields.add(varCharField("text", "65535", false, false));
        ObjectNode embedding = Json.obj();
        embedding.put("fieldName", "embedding");
        embedding.put("dataType", "FloatVector");
        ObjectNode embeddingParams = Json.obj();
        embeddingParams.put("dim", JsNumbers.toString(dim));
        embedding.set("elementTypeParams", embeddingParams);
        fields.add(embedding);
        schema.set("fields", fields);
        root.set("schema", schema);

        ArrayNode indexParams = Json.arr();
        ObjectNode index = Json.obj();
        index.put("metricType", metric);
        index.put("fieldName", "embedding");
        index.put("indexName", "embedding_idx");
        ObjectNode indexArgs = Json.obj();
        indexArgs.put("index_type", indexType);
        Json.putNumber(indexArgs, "M", graphM);
        Json.putNumber(indexArgs, "efConstruction", efConstruction);
        index.set("params", indexArgs);
        indexParams.add(index);
        root.set("indexParams", indexParams);

        ObjectNode params = Json.obj();
        Json.putNumber(params, "numPartitions", numPartitions);
        root.set("params", params);
        return root;
    }

    /**
     * 关键词词表 collection 的创建载荷（docs/07-milvus-keyword-recall.md §3.6）。
     *
     * <p>与 {@link #buildCollectionSchema} 的区别：那边是主 collection {@code graph_scene_text}
     * 的 11 个 SceneText 字段 + HNSW/COSINE 稠密向量索引，是主链路的<b>冻结契约</b>（golden 逐字节比对），
     * 因此这里<b>新增方法</b>而不是把它参数化。两边共用的口径逐字对齐：{@code max_length} 与 {@code dim}
     * 都是<b>字符串</b>（Milvus REST 要求）、{@code autoID=false}、{@code enableDynamicField=false}、
     * 索引随建表一次提交。
     *
     * <p>⚠ 占位向量 {@code dim} 缺省 {@value com.graphbuilder.core.backend.LexiconRows#DEFAULT_PLACEHOLDER_DIM}：
     * Milvus 2.6.0 实测拒绝 {@code dim=1}（{@code invalid dimension: 1. should be in range 2 ~ 32768}）。
     *
     * @param options {@code {collectionName, dim, numPartitions}}
     */
    public static ObjectNode buildLexiconCollectionSchema(JsonNode options) {
        JsonNode opts = options == null ? Json.obj() : options;
        String collectionName = JsonValues.jsString(opts.get("collectionName"));
        double dim = orDefault(number(opts, "dim"), LexiconRows.DEFAULT_PLACEHOLDER_DIM);
        double numPartitions = orDefault(number(opts, "numPartitions"), 16d);

        ObjectNode root = Json.obj();
        root.put("collectionName", collectionName);
        ObjectNode schema = Json.obj();
        schema.put("autoID", false);
        schema.put("enableDynamicField", false);
        ArrayNode fields = Json.arr();
        fields.add(varCharField("pk", lengthParam("pk"), true, false));
        fields.add(varCharField("graph_id", lengthParam("graph_id"), false, true));
        fields.add(varCharField("leaf_ref", lengthParam("leaf_ref"), false, false));
        ObjectNode sceneIndex = Json.obj();
        sceneIndex.put("fieldName", "scene_index");
        sceneIndex.put("dataType", "Int32");
        fields.add(sceneIndex);
        for (String name : new String[]{"title", "func_id", "menu", "scene_type", "desc"}) {
            fields.add(varCharField(name, lengthParam(name), false, false));
        }
        for (String name : LexiconRows.LEXICON_ARRAY_FIELDS) {
            fields.add(arrayField(name, LexiconRows.ARRAY_MAX_CAPACITY, LexiconRows.ARRAY_ELEMENT_MAX_LENGTH));
        }
        ObjectNode vector = Json.obj();
        vector.put("fieldName", LexiconRows.PLACEHOLDER_VECTOR_FIELD);
        vector.put("dataType", "FloatVector");
        ObjectNode vectorParams = Json.obj();
        vectorParams.put("dim", JsNumbers.toString(dim));
        vector.set("elementTypeParams", vectorParams);
        fields.add(vector);
        schema.set("fields", fields);
        root.set("schema", schema);

        ArrayNode indexParams = Json.arr();
        ObjectNode index = Json.obj();
        index.put("metricType", LexiconRows.PLACEHOLDER_METRIC);
        index.put("fieldName", LexiconRows.PLACEHOLDER_VECTOR_FIELD);
        index.put("indexName", LexiconRows.PLACEHOLDER_INDEX_NAME);
        ObjectNode indexArgs = Json.obj();
        indexArgs.put("index_type", LexiconRows.PLACEHOLDER_INDEX_TYPE);
        index.set("params", indexArgs);
        indexParams.add(index);
        root.set("indexParams", indexParams);

        ObjectNode params = Json.obj();
        Json.putNumber(params, "numPartitions", numPartitions);
        root.set("params", params);
        return root;
    }

    /** {@code {metricType:'COSINE', params:{ef:128}}} —— 未显式传 searchParams 时的缺省值。 */
    public static ObjectNode defaultSearchParams() {
        ObjectNode params = Json.obj();
        params.put("metricType", "COSINE");
        ObjectNode inner = Json.obj();
        Json.putNumber(inner, "ef", 128);
        params.set("params", inner);
        return params;
    }

    // ── 内部工具 ──

    private static ObjectNode varCharField(String name, String maxLength, boolean primary, boolean partitionKey) {
        ObjectNode field = Json.obj();
        field.put("fieldName", name);
        field.put("dataType", "VarChar");
        if (primary) {
            field.put("isPrimary", true);
        }
        if (partitionKey) {
            field.put("isPartitionKey", true);
        }
        ObjectNode params = Json.obj();
        params.put("max_length", maxLength);
        field.set("elementTypeParams", params);
        return field;
    }

    /** 词表字段的 {@code max_length} 字符串形态（与 {@link LexiconRows#LEXICON_MAX_LENGTH} 共用一份常量）。 */
    private static String lengthParam(String field) {
        return JsNumbers.toString(LexiconRows.LEXICON_MAX_LENGTH.get(field));
    }

    /**
     * {@code Array<VarChar>} 字段。
     *
     * <p>⚠ 建表用 {@code elementDataType}；只有 {@code collections/fields/add} 才用 {@code elementType}
     * （本方案不做 AddField，schema 不符时直接 drop 重建）。
     * <p>⚠ {@code max_capacity} 是<b>元素个数</b>、{@code max_length} 是<b>元素的 UTF-8 字节数</b>，
     * 两者单位不同（Milvus 2.6.0 实测）。
     */
    private static ObjectNode arrayField(String name, int maxCapacity, int maxLength) {
        ObjectNode field = Json.obj();
        field.put("fieldName", name);
        field.put("dataType", "Array");
        field.put("elementDataType", "VarChar");
        ObjectNode params = Json.obj();
        params.put("max_capacity", JsNumbers.toString(maxCapacity));
        params.put("max_length", JsNumbers.toString(maxLength));
        field.set("elementTypeParams", params);
        return field;
    }

    private static long backoff(int attempt) {
        return (long) (RETRY_BACKOFF_MS * Math.pow(2, attempt));
    }

    private static JsonNode errorBody(JsonNode json, String text) {
        if (JsonValues.truthy(json)) {
            return json;
        }
        return text == null || text.isEmpty() ? null : Json.obj().textNode(text);
    }

    private static RemoteServiceException error(String code, String message, Integer status, String path, JsonNode body) {
        return new RemoteServiceException(ERROR_NAME, code, message, status, path, body);
    }

    private static boolean isNumericZero(JsonNode value) {
        return value.isNumber() && value.doubleValue() == 0d;
    }

    private static double orZero(double value) {
        return Double.isNaN(value) || value == 0d ? 0d : value;
    }

    private static double orDefault(Double value, double fallback) {
        return value == null || Double.isNaN(value) || value == 0d ? fallback : value;
    }

    private static String orText(String value, String fallback) {
        return value == null || value.isEmpty() ? fallback : value;
    }

    private static boolean notEmpty(String value) {
        return value != null && !value.isEmpty();
    }

    private static String slice(String text, int max) {
        String raw = text == null ? "" : text;
        return raw.length() > max ? raw.substring(0, max) : raw;
    }

    private static String text(JsonNode parent, String field) {
        JsonNode value = parent == null ? null : parent.get(field);
        return JsonValues.truthy(value) ? JsonValues.jsString(value) : null;
    }

    private static Double number(JsonNode parent, String field) {
        JsonNode value = parent == null ? null : parent.get(field);
        return value == null || value.isMissingNode() ? null : JsonValues.jsNumber(value);
    }

    private static void putRaw(ObjectNode target, String field, JsonNode value) {
        if (value != null && !value.isMissingNode()) {
            target.set(field, value);
        }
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
