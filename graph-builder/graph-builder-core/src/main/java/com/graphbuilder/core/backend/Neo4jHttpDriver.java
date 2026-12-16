package com.graphbuilder.core.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.http.HttpTransport;
import com.graphbuilder.core.http.HttpTransportException;
import com.graphbuilder.core.http.RemoteServiceException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * {@link Neo4jDriver} 的默认实现：走 Neo4j 的 <b>HTTP transactional API</b>。
 *
 * <p><b>为什么不用官方 Bolt driver</b>：按既定选型（docs/00-migration-plan.md §2.2），
 * Java 侧不引入 {@code neo4j-driver}，避免与宿主平台已有的 driver 版本 / Netty 传递依赖冲突。
 * 出站一律经 {@link HttpTransport}，与 Milvus / HugeGraph 两条链路共用同一套超时、
 * 代理与「内网信封」适配点。宿主若确实要 Bolt，注入自己的 {@link Neo4jDriver.Factory} 即可
 * （{@code Neo4jBackend} 的六参构造器）。
 *
 * <p><b>端口与协议重写</b>：Node 侧的连接串是 {@code bolt://host:7687}，而 HTTP 通道听的是
 * 7474。构造时把 {@code bolt://} / {@code bolt+s://} / {@code neo4j://} 重写成
 * {@code http://}（带 {@code +s} / {@code +ssc} 的写成 {@code https://}），并把缺省或 7687
 * 的端口换成 7474，同时打一条 WARNING——<b>SSH 隧道默认转发的是 Bolt 端口</b>，
 * 走本实现时必须把 {@code NEO4J_SSH_FORWARD_PORT} 配成 7474、{@code NEO4J_DEPLOY_URL}
 * 配成 http(s) 地址，否则隧道建好了也连不上（见 docs/04-integration-guide.md §7）。
 *
 * <p><b>事务映射</b>：
 * <ul>
 *   <li>{@code Session.run} → {@code POST {base}/db/{db}/tx/commit}（自动提交，一条语句一个事务）；</li>
 *   <li>{@code Session.beginTransaction} → {@code POST {base}/db/{db}/tx}（拿 {@code commit} URI），
 *       语句走 {@code POST {base}/db/{db}/tx/{id}}，{@code commit()} → {@code POST …/tx/{id}/commit}，
 *       {@code rollback()} → {@code DELETE …/tx/{id}}；</li>
 *   <li>响应壳 {@code {results:[{columns, data:[{row:[…], meta:[…]}]}], errors:[{code, message}]}}，
 *       {@code errors} 非空即失败，映射成带服务端 code 的 {@link RemoteServiceException}。
 *       ⚠ 行数组的键是 <b>{@code data}</b>，不是 {@code rows}（见 {@link #DATA_KEY}）。</li>
 * </ul>
 *
 * <p>HTTP 通道没有「读 / 写 session」之分（路由由服务端集群决定），因此
 * {@link #session()} 与 {@link #writeSession()} 返回同一种实现；{@link #close()} 是空操作
 * ——没有连接池可关，每次请求都是一条独立的短连接。
 */
public final class Neo4jHttpDriver implements Neo4jDriver {

    /** 库名环境变量；缺省 {@code neo4j}（Neo4j 4.x 起的默认库）。 */
    public static final String DATABASE_ENV = "NEO4J_DEPLOY_DATABASE";

    public static final String DEFAULT_DATABASE = "neo4j";

    /** Bolt 端口 → HTTP 端口的重写（含「没写端口」的情况）。 */
    static final String BOLT_PORT = "7687";

    static final String HTTP_PORT = "7474";

    /** 单请求超时：批量写 300 行 × 1024 维向量在远端可能几十秒，给足余量。 */
    private static final long REQUEST_TIMEOUT_MILLIS = 600_000L;

    /** 事务提交 URI 的固定后缀：从 {@code commit} 反推出事务 URI 时要用。 */
    private static final String COMMIT_SUFFIX = "/commit";

    /**
     * 响应壳里行数组的键名：Neo4j 的 HTTP transactional API 用的是 {@code data}
     * （{@code {"results":[{"columns":[…],"data":[{"row":[…],"meta":[…]}]}],"errors":[…]}}），
     * <b>不是</b> {@code rows}。
     *
     * <p>读错键的后果是<b>静默的</b>：每条查询都返回 0 行，写入照发不误，只有「必须读到一行才能往下走」
     * 的地方才炸——真机 Neo4j 5.26.32 上的表现是 {@code CREATE INDEX} 明明成功（索引已 ONLINE），
     * {@code SHOW INDEXES} 却读不回任何行，{@code waitIndexOnline} 报「索引 X 不存在」，
     * 部署卡在 {@code indexing}（前端显示「创建 id 索引」）。同理会让预清理判定「删了 0 个」、
     * 基线回读恒为空、闭合校验计数全 0。
     */
    static final String DATA_KEY = "data";

    private static final System.Logger LOG = System.getLogger(Neo4jHttpDriver.class.getName());

    private final HttpTransport transport;
    private final String baseUrl;
    private final String database;
    private final String authorization;

    public static Neo4jDriver.Factory factory(HttpTransport transport, Map<String, String> env) {
        Map<String, String> environment = env == null ? Map.of() : env;
        return (uri, user, password) -> new Neo4jHttpDriver(transport, environment, uri, user, password);
    }

    public Neo4jHttpDriver(HttpTransport transport, Map<String, String> env, String uri,
                           String user, String password) {
        Map<String, String> environment = env == null ? Map.of() : env;
        this.transport = transport;
        this.baseUrl = httpBaseUrl(uri);
        String configured = environment.get(DATABASE_ENV);
        this.database = configured == null || configured.trim().isEmpty()
                ? DEFAULT_DATABASE : configured.trim();
        this.authorization = user == null || user.isEmpty() ? null : basic(user, password == null ? "" : password);
    }

    /** 重写后的 HTTP 基址（不含尾斜杠），如 {@code http://host:7474}。 */
    public String baseUrl() {
        return baseUrl;
    }

    public String database() {
        return database;
    }

    @Override
    public Session session() {
        return new HttpSession();
    }

    @Override
    public Session writeSession() {
        return new HttpSession();
    }

    @Override
    public void close() {
        // 短连接实现，没有连接池需要释放
    }

    /**
     * {@code bolt://host:7687} → {@code http://host:7474}；{@code http(s)://} 原样保留。
     *
     * <p>只重写协议与端口，不动 host / path：宿主可能把 Neo4j 挂在反向代理的子路径下
     * （{@code https://gw/db/neo4j}），那种情况下应当直接配 http(s) 地址，不走重写。
     */
    static String httpBaseUrl(String uri) {
        String raw = uri == null ? "" : uri.trim();
        if (raw.isEmpty()) {
            throw failure("NEO4J_URL_REQUIRED", "缺少 Neo4j 连接地址（uri）");
        }
        String scheme = "http://";
        String rest = raw;
        int split = raw.indexOf("://");
        if (split > 0) {
            String declared = raw.substring(0, split).toLowerCase(Locale.ROOT);
            rest = raw.substring(split + 3);
            if (declared.startsWith("http")) {
                scheme = declared + "://";
            } else if (declared.startsWith("bolt") || declared.startsWith("neo4j")) {
                scheme = declared.contains("+s") ? "https://" : "http://";
                String rewritten = rewritePort(rest);
                if (!rewritten.equals(rest)) {
                    LOG.log(System.Logger.Level.WARNING, "[neo4j-http-driver] Bolt 地址 " + raw
                            + " 已重写为 HTTP 通道 " + scheme + rewritten
                            + "；SSH 隧道请把 NEO4J_SSH_FORWARD_PORT 配成 " + HTTP_PORT);
                }
                rest = rewritten;
            } else {
                throw failure("NEO4J_URL_UNSUPPORTED", "不支持的 Neo4j 连接协议: " + declared);
            }
        }
        while (rest.endsWith("/")) {
            rest = rest.substring(0, rest.length() - 1);
        }
        if (rest.isEmpty()) {
            throw failure("NEO4J_URL_REQUIRED", "缺少 Neo4j 连接地址（uri）");
        }
        return scheme + rest;
    }

    /** 把 authority 里的 Bolt 端口换成 HTTP 端口（没写端口时补上），path 原样保留。 */
    private static String rewritePort(String rest) {
        int slash = rest.indexOf('/');
        String authority = slash < 0 ? rest : rest.substring(0, slash);
        String path = slash < 0 ? "" : rest.substring(slash);
        int colon = authority.lastIndexOf(':');
        // IPv6 字面量（[::1]:7687）里也有冒号，只在最后一个冒号位于 ']' 之后才当端口
        if (colon > authority.lastIndexOf(']')) {
            String host = authority.substring(0, colon);
            String port = authority.substring(colon + 1);
            if (BOLT_PORT.equals(port) || port.isEmpty()) {
                return host + ":" + HTTP_PORT + path;
            }
            return authority + path;
        }
        if (authority.isEmpty()) {
            return path;
        }
        return authority + ":" + HTTP_PORT + path;
    }

    private static String basic(String user, String password) {
        String token = Base64.getEncoder()
                .encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
        return "Basic " + token;
    }

    private String txPath() {
        return "/db/" + database + "/tx";
    }

    private HttpTransport.Request request(String path, String method) {
        HttpTransport.Request request = new HttpTransport.Request(baseUrl + path)
                .method(method)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .timeoutMillis(REQUEST_TIMEOUT_MILLIS);
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return request;
    }

    /** 发一次请求并把 {@code results[0]} 转成 {@link Result}；{@code errors} 非空即抛。 */
    private Result post(String path, String method, List<Map<String, Object>> statements) {
        return toResult(postRaw(path, method, statements));
    }

    /** 原始响应壳（{@code HttpTransaction} 要从里面取 {@code commit} URI）。 */
    private JsonNode postRaw(String path, String method, List<Map<String, Object>> statements) {
        if (transport == null) {
            throw failure("NEO4J_HTTP_UNAVAILABLE", "Neo4j HTTP 通道需要 HttpTransport（宿主未注入）");
        }
        ArrayNode body = Json.arr();
        for (Map<String, Object> statement : statements) {
            ObjectNode item = Json.obj();
            item.put("statement", String.valueOf(statement.get("statement")));
            ObjectNode parameters = Json.obj();
            Object params = statement.get("parameters");
            if (params instanceof Map<?, ?> map) {
                map.forEach((key, value) -> parameters.set(String.valueOf(key), jsonValue(value)));
            }
            item.set("parameters", parameters);
            body.add(item);
        }
        ObjectNode payload = Json.obj();
        payload.set("statements", body);
        HttpTransport.Result response;
        try {
            response = transport.exchange(request(path, method).body(Json.stringify(payload)));
        } catch (HttpTransportException failure) {
            throw failure("NEO4J_HTTP_FAILED", "Neo4j HTTP 请求失败: " + failure.getMessage());
        }
        JsonNode parsed = parse(response.body());
        if (!response.ok()) {
            throw serverFailure(parsed, response.status(), path,
                    "Neo4j HTTP " + response.status());
        }
        JsonNode errors = parsed.get("errors");
        if (JsonValues.isArray(errors) && !errors.isEmpty()) {
            throw serverFailure(parsed, response.status(), path, null);
        }
        return parsed;
    }

    private static JsonNode parse(String body) {
        if (body == null || body.trim().isEmpty()) {
            return Json.obj();
        }
        try {
            return Json.read(body);
        } catch (RuntimeException failure) {
            throw serverFailure(null, 0, null, "Neo4j HTTP 响应不是 JSON");
        }
    }

    private static Result toResult(JsonNode payload) {
        JsonNode results = payload == null ? null : payload.get("results");
        JsonNode first = JsonValues.isArray(results) && !results.isEmpty() ? results.get(0) : null;
        if (first == null) {
            return Result.empty();
        }
        List<String> columns = new ArrayList<>();
        for (JsonNode column : first.path("columns")) {
            columns.add(JsonValues.jsString(column));
        }
        List<Record> records = new ArrayList<>();
        for (JsonNode row : first.path(DATA_KEY)) {
            List<Object> values = new ArrayList<>();
            for (JsonNode value : row.path("row")) {
                values.add(nativeOf(value));
            }
            records.add(new Record(columns, values));
        }
        return new Result(records);
    }

    private static RemoteServiceException serverFailure(JsonNode payload, int status, String path, String fallback) {
        JsonNode errors = payload == null ? null : payload.get("errors");
        JsonNode first = JsonValues.isArray(errors) && !errors.isEmpty() ? errors.get(0) : null;
        String code = first == null ? null : textOf(first.get("code"));
        String message = first == null ? null : textOf(first.get("message"));
        if (message == null || message.isEmpty()) {
            message = fallback == null ? "Neo4j 查询失败" : fallback;
        }
        return new RemoteServiceException("Neo4jError", code, message,
                status == 0 ? null : status, path, payload);
    }

    private static String textOf(JsonNode value) {
        return value == null || value.isNull() ? null : JsonValues.jsString(value);
    }

    /** JSON → Java 原生值：整数留 {@code Long}，其余数字 {@code Double}，节点属性保持 Map / List。 */
    private static Object nativeOf(JsonNode value) {
        if (value == null || value.isNull() || value.isMissingNode()) {
            return null;
        }
        if (value.isTextual()) {
            return value.textValue();
        }
        if (value.isBoolean()) {
            return value.booleanValue();
        }
        if (value.isIntegralNumber()) {
            return value.longValue();
        }
        if (value.isNumber()) {
            return value.doubleValue();
        }
        if (value.isArray()) {
            List<Object> list = new ArrayList<>();
            value.forEach(item -> list.add(nativeOf(item)));
            return list;
        }
        Map<String, Object> map = new LinkedHashMap<>();
        value.fields().forEachRemaining(entry -> map.put(entry.getKey(), nativeOf(entry.getValue())));
        return map;
    }

    /** 参数值 → JSON：整数用整型节点（{@code LIMIT} 不接受 {@code 2000.0}）。 */
    private static JsonNode jsonValue(Object value) {
        if (value == null) {
            return com.fasterxml.jackson.databind.node.NullNode.getInstance();
        }
        if (value instanceof JsonNode node) {
            return node;
        }
        if (value instanceof String text) {
            return Json.mapper().getNodeFactory().textNode(text);
        }
        if (value instanceof Boolean flag) {
            return Json.mapper().getNodeFactory().booleanNode(flag);
        }
        if (value instanceof Long integral) {
            return Json.mapper().getNodeFactory().numberNode(integral);
        }
        if (value instanceof Integer integral) {
            return Json.mapper().getNodeFactory().numberNode(integral);
        }
        if (value instanceof Number number) {
            ObjectNode box = Json.obj();
            Json.putNumber(box, "v", number.doubleValue());
            return box.get("v");
        }
        if (value instanceof List<?> list) {
            ArrayNode out = Json.arr();
            list.forEach(item -> out.add(jsonValue(item)));
            return out;
        }
        if (value instanceof Map<?, ?> map) {
            ObjectNode out = Json.obj();
            map.forEach((key, item) -> out.set(String.valueOf(key), jsonValue(item)));
            return out;
        }
        return Json.mapper().getNodeFactory().textNode(String.valueOf(value));
    }

    private static Map<String, Object> statement(String cypher, Map<String, Object> params) {
        Map<String, Object> statement = new LinkedHashMap<>();
        statement.put("statement", cypher);
        statement.put("parameters", params == null ? Map.of() : params);
        return statement;
    }

    private static RemoteServiceException failure(String code, String message) {
        return new RemoteServiceException("Neo4jError", code, message);
    }

    /** 自动提交会话：每条语句一个 {@code tx/commit} 请求。 */
    private final class HttpSession implements Session {

        @Override
        public Result run(String cypher, Map<String, Object> params) {
            return post(txPath() + "/commit", "POST", List.of(statement(cypher, params)));
        }

        @Override
        public Transaction beginTransaction() {
            return new HttpTransaction();
        }

        @Override
        public void close() {
            // 短连接实现：没有会话级资源
        }
    }

    /** 显式事务：{@code POST /tx} 开事务，{@code POST /tx/{id}} 跑语句，{@code POST …/commit} 收尾。 */
    private final class HttpTransaction implements Transaction {

        private final String txUrl;
        private final String commitUrl;
        private boolean finished;

        private HttpTransaction() {
            JsonNode opened = postRaw(txPath(), "POST", List.of());
            String commit = textOf(opened == null ? null : opened.get("commit"));
            this.commitUrl = commit == null || commit.isEmpty() ? txPath() + "/commit" : relative(commit);
            this.txUrl = this.commitUrl.endsWith(COMMIT_SUFFIX)
                    ? this.commitUrl.substring(0, this.commitUrl.length() - COMMIT_SUFFIX.length())
                    : txPath();
        }

        /** 服务端返回的是绝对 URI，可能与基址不同（集群路由）；只取路径部分拼回基址。 */
        private String relative(String url) {
            if (url.startsWith(baseUrl)) {
                return url.substring(baseUrl.length());
            }
            int scheme = url.indexOf("://");
            if (scheme < 0) {
                return url.startsWith("/") ? url : "/" + url;
            }
            int slash = url.indexOf('/', scheme + 3);
            return slash < 0 ? "/" : url.substring(slash);
        }

        @Override
        public Result run(String cypher, Map<String, Object> params) {
            return post(txUrl, "POST", List.of(statement(cypher, params)));
        }

        @Override
        public void commit() {
            if (finished) {
                return;
            }
            finished = true;
            post(commitUrl, "POST", List.of());
        }

        @Override
        public void rollback() {
            if (finished) {
                return;
            }
            finished = true;
            post(txUrl, "DELETE", List.of());
        }
    }
}
