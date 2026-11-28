package com.graphbuilder.core.vector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.http.HttpTransportException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.vector.VectorStoreGolden.FakeTransport;
import com.graphbuilder.core.vector.VectorStoreGolden.Handler;
import com.graphbuilder.core.vector.VectorStoreGolden.Outcome;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;

import static com.graphbuilder.core.vector.VectorStoreGolden.assertCase;
import static com.graphbuilder.core.vector.VectorStoreGolden.assertSectionSize;
import static com.graphbuilder.core.vector.VectorStoreGolden.ok;
import static com.graphbuilder.core.vector.VectorStoreGolden.okData;
import static com.graphbuilder.core.vector.VectorStoreGolden.repeat;
import static com.graphbuilder.core.vector.VectorStoreGolden.shapeError;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Milvus REST 客户端的四段对拍（{@code parity/dump-vectorstore.js} 的 A / B / D / E 段）。
 *
 * <p>A 段是五个响应归一化纯函数；B 段是 collection schema 与鉴权头；D 段是<b>错误码矩阵</b>
 * （{@code MV_TIMEOUT / MV_NETWORK_ERROR / MV_HTTP_&lt;s&gt; / MV_CODE_&lt;c&gt; /
 * MILVUS_DB_NOT_FOUND}）与每个方法实际发出的请求体；E 段是 {@code listPks} 的双游标翻页
 * 与 {@code deleteByPks} 的分块 filter。
 *
 * <p>D 段的 {@code calls} 比对是这一段的核心价值：Milvus 的 REST 契约里没有 SDK 兜底，
 * 请求体的<b>键序与缺键行为</b>（{@code dbName} 非空才注入且排第一、{@code limit} 未传就整键消失）
 * 直接决定服务端能否解析，靠人眼 review 一定会漏。
 */
@DisplayName("Milvus 客户端：归一化 / schema / 错误码矩阵 / 翻页")
class MilvusClientTest {

    private static final String URL = "http://mv:19530";
    private static final LongConsumer NO_SLEEP = millis -> {
    };

    /** 单调递增的假时钟：{@code ensureLoaded} 的轮询窗口靠它推进，测试里不真等。 */
    private static LongSupplier clock() {
        AtomicLong millis = new AtomicLong(1_700_000_000_000L);
        return millis::getAndIncrement;
    }

    private static ObjectNode payload(String json) {
        return json == null ? Json.obj() : (ObjectNode) Json.read(json);
    }

    // ══════════════ A. 响应归一化 ══════════════

    private void normalizeCase(String name, String input, Function<JsonNode, JsonNode> normalizer) {
        ObjectNode casePayload = Json.obj();
        JsonNode value = "null".equals(input) ? null : Json.read(input);
        casePayload.set("result", normalizer.apply(value));
        assertCase("milvusNormalize", name, casePayload);
    }

    private void countCase(String name, String input) {
        ObjectNode casePayload = Json.obj();
        JsonNode value = "null".equals(input) ? null : Json.read(input);
        Json.putNumber(casePayload, "result", MilvusClient.normalizeCount(value));
        assertCase("milvusNormalize", name, casePayload);
    }

    @AfterAll
    static void allCasesCovered() {
        VectorStoreGolden.assertSectionCovered("milvusNormalize", "milvusSchema", "milvusClient", "milvusPaging");
    }

    @Test
    @DisplayName("normalizeCount：count(*) / count / Count / 单键回落 / 标量 / 空与缺失")
    void normalizeCount() {
        Map<String, String> counts = new LinkedHashMap<>();
        counts.put("arrayCountStar", "{\"data\":[{\"count(*)\":5}]}");
        counts.put("arrayCountLower", "{\"data\":[{\"count\":7}]}");
        counts.put("arrayCountUpper", "{\"data\":[{\"Count\":8}]}");
        counts.put("arrayCountString", "{\"data\":[{\"count\":\"12\"}]}");
        counts.put("arrayCountNaN", "{\"data\":[{\"count\":\"abc\"}]}");
        counts.put("scalarNumber", "{\"data\":42}");
        counts.put("nestedArray", "{\"data\":[[3]]}");
        counts.put("twoValues", "{\"data\":[{\"a\":1,\"b\":2}]}");
        counts.put("singleUnknownKey", "{\"data\":[{\"total\":9}]}");
        counts.put("emptyArray", "{\"data\":[]}");
        counts.put("noData", "{}");
        counts.put("nullPayload", "null");
        counts.put("dataNull", "{\"data\":null}");
        counts.put("keyPriority", "{\"data\":[{\"Count\":1,\"count\":2,\"count(*)\":3}]}");
        assertThat(counts).hasSize(14);
        counts.forEach((name, input) -> countCase("count:" + name, input));
    }

    @Test
    @DisplayName("normalizeLoadState：字符串直取、对象按 loadState &gt; load_state &gt; state")
    void normalizeLoadState() {
        Map<String, String> states = new LinkedHashMap<>();
        states.put("stringLoaded", "{\"data\":\"LoadStateLoaded\"}");
        states.put("stringLoading", "{\"data\":\"LoadStateLoading\"}");
        states.put("objectLoadState", "{\"data\":{\"loadState\":\"Loaded\"}}");
        states.put("objectLoadSnake", "{\"data\":{\"load_state\":\"NotLoad\"}}");
        states.put("objectState", "{\"data\":{\"state\":\"Whatever\"}}");
        states.put("objectPriority", "{\"data\":{\"state\":\"S\",\"load_state\":\"L\",\"loadState\":\"W\"}}");
        states.put("objectEmpty", "{\"data\":{}}");
        states.put("numberData", "{\"data\":5}");
        states.put("noData", "{}");
        states.put("nullPayload", "null");
        assertThat(states).hasSize(10);
        states.forEach((name, input) -> normalizeCase("loadState:" + name, input,
                node -> TextNode.valueOf(MilvusClient.normalizeLoadState(node))));
    }

    @Test
    @DisplayName("isLoadedState：含 loaded 且不含 not / loading")
    void isLoadedState() {
        // 键名即 golden 的键（JS 的 String(null) === 'null'），值是要喂给 isLoadedState 的实参
        Map<String, String> states = new LinkedHashMap<>();
        states.put("LoadStateLoaded", "LoadStateLoaded");
        states.put("Loaded", "Loaded");
        states.put("loaded", "loaded");
        states.put("LoadStateNotLoad", "LoadStateNotLoad");
        states.put("NotLoaded", "NotLoaded");
        states.put("LoadStateLoading", "LoadStateLoading");
        states.put("Loading", "Loading");
        states.put("", "");
        states.put("null", null);
        states.put("undefined", null);
        states.put("LOADED", "LOADED");
        assertThat(states).hasSize(11);
        states.forEach((key, value) -> {
            ObjectNode casePayload = Json.obj();
            casePayload.put("result", MilvusClient.isLoadedState(value));
            assertCase("milvusNormalize", "isLoaded:" + key, casePayload);
        });
    }

    @Test
    @DisplayName("normalizeHits：扁平 / 嵌套 entity / distance 与 score 互为别名 / 双层数组")
    void normalizeHits() {
        Map<String, String> hits = new LinkedHashMap<>();
        hits.put("flatWithDistance", "{\"data\":[{\"id\":1,\"distance\":0.87,\"text\":\"a\"}]}");
        hits.put("nestedEntity", "{\"data\":[{\"entity\":{\"pk\":\"p1\",\"text\":\"b\"},\"distance\":0.5}]}");
        hits.put("scoreInsteadOfDistance", "{\"data\":[{\"entity\":{\"pk\":\"p2\"},\"score\":0.25}]}");
        hits.put("doubleNested", "{\"data\":[[{\"entity\":{\"pk\":\"p3\"},\"distance\":1}]]}");
        hits.put("noScore", "{\"data\":[{\"entity\":{\"pk\":\"p4\"}}]}");
        hits.put("stringScore", "{\"data\":[{\"distance\":\"0.75\"}]}");
        hits.put("emptyData", "{\"data\":[]}");
        hits.put("notArray", "{\"data\":{\"x\":1}}");
        hits.put("noData", "{}");
        hits.put("nullHit", "{\"data\":[null]}");
        assertThat(hits).hasSize(10);
        hits.forEach((name, input) -> normalizeCase("hits:" + name, input, MilvusClient::normalizeHits));
    }

    @Test
    @DisplayName("normalizeRows：对象浅拷贝、数组原样、非数组归零")
    void normalizeRows() {
        Map<String, String> rows = new LinkedHashMap<>();
        rows.put("objects", "{\"data\":[{\"pk\":\"a\"},{\"pk\":\"b\"}]}");
        rows.put("arrays", "{\"data\":[[\"a\"],[\"b\"]]}");
        rows.put("mixed", "{\"data\":[{\"pk\":\"a\"},[\"b\"]]}");
        rows.put("notArray", "{\"data\":5}");
        rows.put("noData", "{}");
        rows.put("nullRow", "{\"data\":[null]}");
        assertThat(rows).hasSize(6);
        rows.forEach((name, input) -> normalizeCase("rows:" + name, input, MilvusClient::normalizeRows));
    }

    @Test
    @DisplayName("A 段守卫：51 个用例一个不少")
    void normalizeSectionIsComplete() {
        assertSectionSize("milvusNormalize");
    }

    // ══════════════ B. collection schema 与鉴权头 ══════════════

    @Test
    @DisplayName("buildCollectionSchema：字段顺序、max_length/dim 的字符串形态、维度回落")
    void collectionSchemas() {
        Map<String, String> schemas = new LinkedHashMap<>();
        schemas.put("defaults", "{\"collectionName\":\"graph_scene_text\"}");
        schemas.put("explicit", "{\"collectionName\":\"c1\",\"dim\":768,\"metric\":\"L2\","
                + "\"indexType\":\"IVF_FLAT\",\"M\":8,\"efConstruction\":100,\"numPartitions\":4}");
        schemas.put("zeroDim", "{\"collectionName\":\"c2\",\"dim\":0}");
        schemas.put("stringDim", "{\"collectionName\":\"c3\",\"dim\":\"512\"}");
        schemas.put("badDim", "{\"collectionName\":\"c4\",\"dim\":\"abc\"}");
        assertThat(schemas).hasSize(5);
        schemas.forEach((name, options) -> {
            ObjectNode casePayload = Json.obj();
            casePayload.set("result", MilvusClient.buildCollectionSchema(Json.read(options)));
            assertCase("milvusSchema", "schema:" + name, casePayload);
        });
    }

    @Test
    @DisplayName("buildAuthHeader：token 优先、user:password 兜底、全空则不发 Authorization")
    void authHeaders() {
        Map<String, String> auths = new LinkedHashMap<>();
        auths.put("token", "{\"token\":\"tk\"}");
        auths.put("userAndPassword", "{\"user\":\"u\",\"password\":\"p\"}");
        auths.put("userOnly", "{\"user\":\"u\"}");
        auths.put("passwordOnly", "{\"password\":\"p\"}");
        auths.put("tokenWins", "{\"token\":\"tk\",\"user\":\"u\",\"password\":\"p\"}");
        auths.put("empty", "{}");
        auths.put("emptyStrings", "{\"token\":\"\",\"user\":\"\",\"password\":\"\"}");
        assertThat(auths).hasSize(7);
        auths.forEach((name, options) -> {
            FakeTransport transport = new FakeTransport(null);
            ObjectNode merged = payload(options);
            merged.put("url", URL);
            MilvusClient client = MilvusClient.create(merged, transport, clock(), NO_SLEEP);
            client.listCollections();
            ObjectNode casePayload = Json.obj();
            ArrayNode calls = transport.callsJson();
            casePayload.set("result", calls.isEmpty() ? NullNode.getInstance() : calls.get(0).get("headers"));
            assertCase("milvusSchema", "auth:" + name, casePayload);
        });
    }

    @Test
    @DisplayName("客户端构造：空 URL 报 MILVUS_NOT_CONFIGURED，尾部斜杠被剥掉")
    void clientConstruction() {
        ObjectNode notConfigured = Json.obj();
        try {
            MilvusClient.create(Json.read("{\"url\":\"\"}"), new FakeTransport(null), clock(), NO_SLEEP);
            notConfigured.set("result", NullNode.getInstance());
        } catch (RuntimeException error) {
            notConfigured.set("error", shapeError(error));
        }
        assertCase("milvusSchema", "client:notConfigured", notConfigured);

        MilvusClient client = MilvusClient.create(Json.read("{\"url\":\"" + URL + "///\"}"),
                new FakeTransport(null), clock(), NO_SLEEP);
        ObjectNode slashes = Json.obj();
        ObjectNode result = Json.obj();
        result.put("url", client.url());
        result.put("base", client.base());
        result.put("dbName", client.dbName());
        slashes.set("result", result);
        assertCase("milvusSchema", "client:trailingSlashes", slashes);
        assertSectionSize("milvusSchema");
    }

    // ══════════════ D. 客户端请求与错误码矩阵 ══════════════

    /**
     * 复刻 dump 脚本的 {@code run(name, options, action, handler)}：
     * 构造失败也要记 calls，且载荷键序是「result/error 在前、calls 在后」。
     */
    private void clientCase(String name, String options, Function<MilvusClient, JsonNode> action, Handler handler) {
        FakeTransport transport = new FakeTransport(handler);
        ObjectNode casePayload = Json.obj();
        try {
            ObjectNode merged = Json.obj();
            merged.put("url", URL);
            merged.put("retries", 0);
            if (options != null) {
                ObjectNode extra = payload(options);
                extra.fieldNames().forEachRemaining(field -> merged.set(field, extra.get(field)));
            }
            MilvusClient client = MilvusClient.create(merged, transport, clock(), NO_SLEEP);
            JsonNode value = action.apply(client);
            casePayload.set("result", Json.read(Json.stringify(value == null ? NullNode.getInstance() : value)));
        } catch (RuntimeException error) {
            casePayload.set("error", shapeError(error));
        }
        casePayload.set("calls", transport.callsJson());
        assertCase("milvusClient", name, casePayload);
    }

    private static JsonNode describeUrl(String collectionName) {
        ObjectNode body = Json.obj();
        body.put("collectionName", collectionName);
        return body;
    }

    @Test
    @DisplayName("每个方法发出的请求体：dbName 非空才注入且排第一，未传的 limit/offset 整键消失")
    void requestShapes() {
        clientCase("listCollections", "{\"dbName\":\"db1\"}", MilvusClient::listCollections,
                (url, request, index) -> okData(Json.read("[\"a\",\"b\"]")));
        clientCase("listCollectionsNoData", null, MilvusClient::listCollections,
                (url, request, index) -> ok());
        clientCase("createCollection", "{\"dbName\":\"db1\"}",
                client -> client.createCollection(Json.read("{\"collectionName\":\"x\",\"schema\":{\"autoID\":false}}")),
                (url, request, index) -> okData(Json.obj()));
        clientCase("describeCollection", null, client -> client.describeCollection("x"),
                (url, request, index) -> okData(Json.read("{\"fields\":[]}")));
        clientCase("dropCollection", null, client -> client.dropCollection("x"),
                (url, request, index) -> ok());
        clientCase("loadCollection", null, client -> client.loadCollection("x"),
                (url, request, index) -> ok());
        clientCase("getLoadState", null, client -> client.getLoadState("x"),
                (url, request, index) -> okData(TextNode.valueOf("LoadStateLoaded")));
        clientCase("describeIndex", null, client -> client.describeIndex("x", "embedding_idx"),
                (url, request, index) -> okData(Json.obj()));
        clientCase("upsertRowsEmpty", null, client -> client.upsertRows("x", Json.arr()),
                (url, request, index) -> ok());
        clientCase("upsertRows", "{\"dbName\":\"db1\"}",
                client -> client.upsertRows("x", (ArrayNode) Json.read("[{\"pk\":\"a\"},{\"pk\":\"b\"}]")),
                (url, request, index) -> okData(Json.read("{\"upsertCount\":2}")));
        clientCase("queryFull", null,
                client -> client.query(Json.read("{\"collectionName\":\"x\",\"filter\":\"graph_id == \\\"g\\\"\","
                        + "\"outputFields\":[\"pk\"],\"limit\":10,\"offset\":5,\"consistencyLevel\":\"Strong\","
                        + "\"timeoutMs\":1234}")),
                (url, request, index) -> okData(Json.read("[{\"pk\":\"a\"}]")));
        clientCase("querySparse", null, client -> client.query(describeUrl("x")),
                (url, request, index) -> okData(Json.arr()));
        clientCase("count", null, client -> {
            ObjectNode result = Json.obj();
            Json.putNumber(result, "value", client.count("x", "graph_id == \"g\""));
            return result.get("value");
        }, (url, request, index) -> okData(Json.read("[{\"count(*)\":17}]")));
        clientCase("searchPlain", null,
                client -> client.search(Json.read("{\"collectionName\":\"x\",\"vector\":[0.1,0.2],"
                        + "\"filter\":\"graph_id == \\\"g\\\"\",\"outputFields\":[\"pk\"],\"limit\":5}")),
                (url, request, index) -> okData(Json.read("[{\"entity\":{\"pk\":\"a\"},\"distance\":0.9}]")));
        clientCase("searchGrouped", null,
                client -> client.search(Json.read("{\"collectionName\":\"x\",\"vector\":[0.1],\"limit\":3,"
                        + "\"groupByField\":\"scene_id\",\"groupSize\":2,"
                        + "\"searchParams\":{\"metricType\":\"COSINE\",\"params\":{\"ef\":64}}}")),
                (url, request, index) -> okData(Json.arr()));
        clientCase("searchDefaults", null,
                client -> client.search(Json.read("{\"collectionName\":\"x\",\"vector\":[0.1]}")),
                (url, request, index) -> okData(Json.arr()));
    }

    @Test
    @DisplayName("错误码矩阵：HTTP 非 2xx、业务码非 0、传输层失败与中断")
    void errorMatrix() {
        clientCase("httpErrorJsonMessage", null, client -> client.describeCollection("x"),
                (url, request, index) -> Outcome.json(400, Json.read("{\"code\":1,\"message\":\"collection not found\"}")));
        clientCase("httpErrorPlainText", null, client -> client.describeCollection("x"),
                (url, request, index) -> Outcome.text(500, repeat("boom ", 200)));
        clientCase("httpErrorEmptyBody", null, client -> client.describeCollection("x"),
                (url, request, index) -> Outcome.text(404, ""));
        clientCase("retryableExhausted", "{\"retries\":1}", client -> client.describeCollection("x"),
                (url, request, index) -> Outcome.json(503, Json.read("{\"message\":\"unavailable\"}")));
        clientCase("retryableRecovers", "{\"retries\":2}", client -> client.describeCollection("x"),
                (url, request, index) -> index == 0 ? Outcome.json(503, Json.obj())
                        : okData(Json.obj()));
        clientCase("businessCode", null, client -> client.describeCollection("x"),
                (url, request, index) -> Outcome.json(Json.read("{\"code\":1801,\"message\":\"collection not loaded\"}")));
        clientCase("businessCodeDatabaseNotFound", null, client -> client.describeCollection("x"),
                (url, request, index) -> Outcome.json(
                        Json.read("{\"code\":800,\"message\":\"database not found[database=nope]\"}")));
        clientCase("businessCodeZero", null, client -> client.describeCollection("x"),
                (url, request, index) -> Outcome.json(Json.read("{\"code\":0,\"data\":{\"ok\":1}}")));
        clientCase("businessCodeStringZero", null, client -> client.describeCollection("x"),
                (url, request, index) -> Outcome.json(Json.read("{\"code\":\"0\",\"data\":{}}")));
        clientCase("businessCodeNull", null, client -> client.describeCollection("x"),
                (url, request, index) -> Outcome.json(Json.read("{\"code\":null,\"data\":{}}")));
        clientCase("nonJsonBody200", null, client -> client.describeCollection("x"),
                (url, request, index) -> Outcome.text("not json at all"));
        clientCase("emptyBody200", null, client -> client.describeCollection("x"),
                (url, request, index) -> Outcome.text(""));
        clientCase("networkError", null, client -> client.describeCollection("x"),
                (url, request, index) -> Outcome.fail(new HttpTransportException("connect ECONNREFUSED", false)));
        clientCase("aborted", null, client -> client.describeCollection("x"),
                (url, request, index) -> Outcome.fail(
                        new HttpTransportException("This operation was aborted", true)));
        clientCase("networkThenRecover", "{\"retries\":1}", client -> client.describeCollection("x"),
                (url, request, index) -> index == 0
                        ? Outcome.fail(new HttpTransportException("socket hang up", false))
                        : okData(Json.read("{\"fields\":[]}")));
    }

    @Test
    @DisplayName("dbName 注入：非空才下发且排在第一位，纯空白视为未配置")
    void dbNameInjection() {
        clientCase("dbNameInjection", "{\"dbName\":\"graphdb\"}",
                client -> numberNode(client.count("x", "graph_id == \"g\"")),
                (url, request, index) -> okData(Json.read("[{\"count\":1}]")));
        clientCase("noDbName", "{\"dbName\":\"   \"}",
                client -> numberNode(client.count("x", "graph_id == \"g\"")),
                (url, request, index) -> okData(Json.read("[{\"count\":1}]")));
    }

    private static JsonNode numberNode(double value) {
        ObjectNode holder = Json.obj();
        Json.putNumber(holder, "value", value);
        return holder.get("value");
    }

    @Test
    @DisplayName("ensureLoaded：首次未载入才发一次 load，load 失败被吞掉不影响轮询")
    void ensureLoaded() {
        AtomicInteger stateCalls = new AtomicInteger();
        AtomicInteger loadCalls = new AtomicInteger();
        FakeTransport transport = new FakeTransport((url, request, index) -> {
            if (url.contains("get_load_state")) {
                int polls = stateCalls.incrementAndGet();
                return okData(TextNode.valueOf(polls >= 3 ? "LoadStateLoaded" : "LoadStateNotLoad"));
            }
            if (url.contains("collections/load")) {
                loadCalls.incrementAndGet();
                return ok();
            }
            return ok();
        });
        MilvusClient client = MilvusClient.create(Json.read("{\"url\":\"" + URL + "\",\"retries\":0}"),
                transport, clock(), NO_SLEEP);
        ObjectNode casePayload = Json.obj();
        ObjectNode result = Json.obj();
        result.set("result", client.ensureLoaded("x", Json.read("{\"timeoutMs\":60000,\"intervalMs\":1}")));
        result.put("loadCalls", loadCalls.get());
        result.put("stateCalls", stateCalls.get());
        ArrayNode urls = Json.arr();
        for (FakeTransport.Call call : transport.calls()) {
            String url = call.url();
            urls.add(url.substring(url.indexOf("/vectordb/") + "/vectordb/".length()));
        }
        result.set("urls", urls);
        casePayload.set("result", result);
        assertCase("milvusClient", "ensureLoaded:polls", casePayload);

        ObjectNode loadFails = Json.obj();
        FakeTransport failing = new FakeTransport((url, request, index) -> url.contains("collections/load")
                ? Outcome.json(500, Json.read("{\"message\":\"already loading\"}"))
                : okData(TextNode.valueOf("Loaded")));
        MilvusClient failingClient = MilvusClient.create(Json.read("{\"url\":\"" + URL + "\",\"retries\":0}"),
                failing, clock(), NO_SLEEP);
        loadFails.set("result", failingClient.ensureLoaded("x", Json.read("{\"intervalMs\":1}")));
        assertCase("milvusClient", "ensureLoaded:loadFails", loadFails);
        assertSectionSize("milvusClient");
    }

    // ══════════════ E. 翻页与批量删除 ══════════════

    /**
     * 造一个「按 (filter, limit, offset) 返回连续 pk」的假 Milvus，对应 dump 脚本的 {@code paged}。
     *
     * <p>换段之后 offset 归零重新累加，因此真实起点 = 游标 + 本段内的 offset。
     */
    private static Handler paged(int total, String prefix) {
        return (url, request, index) -> {
            JsonNode body = request.body() == null ? Json.obj() : Json.read(request.body());
            int limit = (int) body.path("limit").asDouble(0);
            int offset = (int) body.path("offset").asDouble(0);
            int start = offset;
            String filter = body.path("filter").asText("");
            if (filter.contains(" and pk > ")) {
                String cursor = filter.split(" and pk > ", 2)[1].replaceAll("^\"|\"$", "");
                int cursorIndex = Integer.parseInt(cursor.substring(prefix.length()));
                start = cursorIndex + 1 + offset;
            }
            ArrayNode data = Json.arr();
            for (int position = start; position < Math.min(start + limit, total); position++) {
                ObjectNode row = Json.obj();
                row.put("pk", prefix + String.format("%06d", position));
                data.add(row);
            }
            return okData(data);
        };
    }

    private static MilvusClient pagingClient(FakeTransport transport) {
        return MilvusClient.create(Json.read("{\"url\":\"" + URL + "\",\"retries\":0}"),
                transport, clock(), NO_SLEEP);
    }

    private void listPksCase(String name, int total, double pageSize, String prefix) {
        FakeTransport transport = new FakeTransport(paged(total, prefix));
        MilvusClient client = pagingClient(transport);
        ObjectNode casePayload = Json.obj();
        try {
            ArrayNode pks = client.listPks("x", "g-1", pageSize);
            List<String> values = new ArrayList<>();
            pks.forEach(item -> values.add(item.asText()));
            ObjectNode result = Json.obj();
            result.put("total", values.size());
            result.put("first", values.isEmpty() ? null : values.get(0));
            result.put("last", values.isEmpty() ? null : values.get(values.size() - 1));
            result.put("unique", new LinkedHashSet<>(values).size());
            result.put("digest", Json.sha1Hex(String.join("|", values)).substring(0, 16));
            ArrayNode pages = Json.arr();
            for (FakeTransport.Call call : transport.calls()) {
                JsonNode body = Json.read(call.body());
                ObjectNode page = Json.obj();
                page.set("limit", body.get("limit"));
                page.set("offset", body.get("offset"));
                String filter = body.path("filter").asText("");
                if (filter.contains(" and pk > ")) {
                    page.put("cursor", filter.split(" and pk > ", 2)[1]);
                } else {
                    page.putNull("cursor");
                }
                pages.add(page);
            }
            result.set("pages", pages);
            casePayload.set("result", result);
        } catch (RuntimeException error) {
            casePayload.set("error", shapeError(error));
        }
        assertCase("milvusPaging", name, casePayload);
    }

    @Test
    @DisplayName("listPks：单页 / 整页边界 / 多页 / 越过 16384 窗口换 pk 游标 / 页大小归一")
    void listPksPaging() {
        listPksCase("listPks:small", 37, 1000, "pk-");
        listPksCase("listPks:exactPage", 1000, 1000, "pk-");
        listPksCase("listPks:multiPage", 2500, 1000, "pk-");
        // 越过 Milvus 的 16384 窗口：必须换 pk 游标续读，否则读不全（Node 侧真实事故：33143 条只读到 16000）
        listPksCase("listPks:beyondWindow", 20000, 1000, "pk-");
        listPksCase("listPks:pageSizeZero", 5, 0, "pk-");
        listPksCase("listPks:pageSizeHuge", 5, 99999, "pk-");
    }

    @Test
    @DisplayName("listPks：重复 pk 去重、数组行取首列、filter 里的引号与反斜杠转义")
    void listPksEdgeShapes() {
        FakeTransport duplicates = new FakeTransport((url, request, index) -> {
            JsonNode body = request.body() == null ? Json.obj() : Json.read(request.body());
            if (body.path("offset").asDouble(0) > 0) {
                return okData(Json.arr());
            }
            ArrayNode data = Json.arr();
            for (int position = 0; position < 4; position++) {
                ObjectNode row = Json.obj();
                row.put("pk", position % 2 == 0 ? "dup" : "pk-" + position);
                data.add(row);
            }
            return okData(data);
        });
        ObjectNode duplicatePayload = Json.obj();
        ObjectNode duplicateResult = Json.obj();
        ArrayNode pks = pagingClient(duplicates).listPks("x", "g", 4);
        duplicateResult.set("pks", pks);
        duplicateResult.put("pages", duplicates.callCount());
        duplicatePayload.set("result", duplicateResult);
        assertCase("milvusPaging", "listPks:duplicateRows", duplicatePayload);

        FakeTransport arrays = new FakeTransport((url, request, index) -> {
            JsonNode body = request.body() == null ? Json.obj() : Json.read(request.body());
            return okData(body.path("offset").asDouble(0) > 0 ? Json.arr() : Json.read("[[\"arr-1\"],[\"arr-2\"]]"));
        });
        ObjectNode arrayPayload = Json.obj();
        arrayPayload.set("result", pagingClient(arrays).listPks("x", "g", 2));
        assertCase("milvusPaging", "listPks:arrayRows", arrayPayload);

        FakeTransport quoting = new FakeTransport((url, request, index) -> okData(Json.arr()));
        pagingClient(quoting).listPks("x", "org/custom/a\"b\\c", 10);
        ObjectNode quotingPayload = Json.obj();
        ObjectNode quotingResult = Json.obj();
        quotingResult.put("filter", Json.read(quoting.calls().get(0).body()).get("filter").asText());
        quotingPayload.set("result", quotingResult);
        assertCase("milvusPaging", "listPks:filterQuoting", quotingPayload);
    }

    @Test
    @DisplayName("deleteByPks：空列表短路、falsy 过滤、数字 pk 转字符串、批大小下限 1")
    void deleteByPks() {
        Map<String, String> cases = new LinkedHashMap<>();
        cases.put("empty", "[]");
        cases.put("single", "[\"a\"]");
        cases.put("falsyFiltered", "[\"a\",\"\",null,0,false,\"b\"]");
        cases.put("numeric", "[1,2,3]");
        assertThat(cases).hasSize(4);
        cases.forEach((name, pks) -> {
            FakeTransport transport = new FakeTransport((url, request, index) -> ok());
            MilvusClient client = pagingClient(transport);
            ObjectNode casePayload = Json.obj();
            ObjectNode result = Json.obj();
            result.set("result", client.deleteByPks("x", Json.read(pks), 2));
            ArrayNode filters = Json.arr();
            for (FakeTransport.Call call : transport.calls()) {
                filters.add(Json.read(call.body()).get("filter").asText());
            }
            result.set("filters", filters);
            casePayload.set("result", result);
            assertCase("milvusPaging", "deleteByPks:" + name, casePayload);
        });

        FakeTransport transport = new FakeTransport((url, request, index) -> ok());
        ObjectNode casePayload = Json.obj();
        ObjectNode result = Json.obj();
        result.set("result", pagingClient(transport).deleteByPks("x", Json.read("[\"a\",\"b\",\"c\"]"), 0));
        result.put("batches", transport.callCount());
        casePayload.set("result", result);
        assertCase("milvusPaging", "deleteByPks:batchZero", casePayload);
        assertSectionSize("milvusPaging");
    }

    @Test
    @DisplayName("defaultSearchParams 与 isRetryableStatus 的常量口径")
    void constants() {
        assertThat(Json.stringify(MilvusClient.defaultSearchParams()))
                .isEqualTo("{\"metricType\":\"COSINE\",\"params\":{\"ef\":128}}");
        assertThat(MilvusClient.isRetryableStatus(429)).isTrue();
        assertThat(MilvusClient.isRetryableStatus(500)).isTrue();
        assertThat(MilvusClient.isRetryableStatus(503)).isTrue();
        assertThat(MilvusClient.isRetryableStatus(408)).isFalse();
        assertThat(MilvusClient.isRetryableStatus(400)).isFalse();
    }
}
