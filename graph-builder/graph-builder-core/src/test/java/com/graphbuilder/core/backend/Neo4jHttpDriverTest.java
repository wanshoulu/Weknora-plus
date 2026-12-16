package com.graphbuilder.core.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.http.HttpTransport;
import com.graphbuilder.core.http.HttpTransportException;
import com.graphbuilder.core.http.RemoteServiceException;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link Neo4jHttpDriver} 的传输层自检（<b>非 golden</b>）。
 *
 * <p>Node 侧走真 Bolt driver，HTTP tx 通道是 Java 的<b>实现选择</b>而不是移植产物，
 * 因此这一段没有对拍语料——它锁的是「选择本身要稳」：
 * <ul>
 *   <li><b>地址重写</b>：{@code bolt://host:7687} → {@code http://host:7474}，
 *       {@code +s} / {@code +ssc} → {@code https}，{@code http(s)} 原样透传。
 *       写错了会连到一个没人听的端口，报错信息还极难联想到端口；</li>
 *   <li><b>事务映射</b>：自动提交 / 开事务 / 跑语句 / commit / rollback 各自的
 *       URL、method 与 {@code {statements:[{statement,parameters}]}} 体形状；</li>
 *   <li><b>参数类型</b>：整数必须以整型落 JSON——Cypher 的 {@code LIMIT} 收到
 *       {@code 2000.0} 会直接拒绝，这是分批读写最容易踩的坑；</li>
 *   <li><b>错误映射</b>：响应壳的 {@code errors} 非空即失败，带上服务端 code / status / path。</li>
 * </ul>
 *
 * <p>写入主体的语句序列对拍在 {@link Neo4jBackendDeployTest}（接缝是 {@link Neo4jDriver}，
 * 不是本类）。
 */
@DisplayName("Neo4j HTTP 通道：地址重写 / 事务映射 / 参数与错误形状")
class Neo4jHttpDriverTest {

    private static final String USER = "neo4j";
    private static final String PASSWORD = "secret-pw";
    private static final String BASIC = "Basic " + Base64.getEncoder()
            .encodeToString((USER + ":" + PASSWORD).getBytes(StandardCharsets.UTF_8));

    // ══════════════ 地址重写 ══════════════

    @Test
    @DisplayName("httpBaseUrl：Bolt 系协议换成 HTTP 通道，端口 7687 换成 7474")
    void rewritesBoltSchemes() {
        assertThat(Neo4jHttpDriver.httpBaseUrl("bolt://db.example.com:7687"))
                .isEqualTo("http://db.example.com:7474");
        assertThat(Neo4jHttpDriver.httpBaseUrl("neo4j://db.example.com:7687"))
                .isEqualTo("http://db.example.com:7474");
        // 没写端口时也要补 7474：Bolt 的缺省端口正是 7687，不补会连到 80
        assertThat(Neo4jHttpDriver.httpBaseUrl("bolt://db.example.com"))
                .isEqualTo("http://db.example.com:7474");
        assertThat(Neo4jHttpDriver.httpBaseUrl("neo4j://db.example.com"))
                .isEqualTo("http://db.example.com:7474");
        assertThat(Neo4jHttpDriver.httpBaseUrl("BOLT://db.example.com:7687"))
                .isEqualTo("http://db.example.com:7474");
    }

    @Test
    @DisplayName("httpBaseUrl：带 +s / +ssc 的 Bolt 走 https，自定义端口不被覆盖")
    void rewritesEncryptedBoltSchemes() {
        assertThat(Neo4jHttpDriver.httpBaseUrl("bolt+s://db.example.com:7687"))
                .isEqualTo("https://db.example.com:7474");
        assertThat(Neo4jHttpDriver.httpBaseUrl("neo4j+ssc://db.example.com:7687"))
                .isEqualTo("https://db.example.com:7474");
        // 反代把 HTTP 挂在别的端口上时，重写必须让路
        assertThat(Neo4jHttpDriver.httpBaseUrl("bolt://db.example.com:27474"))
                .isEqualTo("http://db.example.com:27474");
    }

    @Test
    @DisplayName("httpBaseUrl：http(s) 原样透传，含反向代理的子路径与尾斜杠")
    void keepsHttpSchemesVerbatim() {
        assertThat(Neo4jHttpDriver.httpBaseUrl("http://db.example.com:7474"))
                .isEqualTo("http://db.example.com:7474");
        assertThat(Neo4jHttpDriver.httpBaseUrl("https://db.example.com:7473"))
                .isEqualTo("https://db.example.com:7473");
        assertThat(Neo4jHttpDriver.httpBaseUrl("https://gw.example.com/db/neo4j"))
                .isEqualTo("https://gw.example.com/db/neo4j");
        assertThat(Neo4jHttpDriver.httpBaseUrl("  http://db.example.com:7474/  "))
                .isEqualTo("http://db.example.com:7474");
    }

    @Test
    @DisplayName("httpBaseUrl：IPv6 字面量只换最后一个冒号后面的端口")
    void rewritesIpv6Authority() {
        assertThat(Neo4jHttpDriver.httpBaseUrl("bolt://[::1]:7687")).isEqualTo("http://[::1]:7474");
        assertThat(Neo4jHttpDriver.httpBaseUrl("bolt://[2001:db8::7]")).isEqualTo("http://[2001:db8::7]:7474");
    }

    @Test
    @DisplayName("httpBaseUrl：空地址与未知协议各自报可定位的错误码")
    void rejectsUnusableUrls() {
        assertThatThrownBy(() -> Neo4jHttpDriver.httpBaseUrl(null))
                .isInstanceOfSatisfying(RemoteServiceException.class,
                        error -> assertThat(error.code()).isEqualTo("NEO4J_URL_REQUIRED"));
        assertThatThrownBy(() -> Neo4jHttpDriver.httpBaseUrl("   "))
                .isInstanceOfSatisfying(RemoteServiceException.class,
                        error -> assertThat(error.code()).isEqualTo("NEO4J_URL_REQUIRED"));
        assertThatThrownBy(() -> Neo4jHttpDriver.httpBaseUrl("bolt://"))
                .isInstanceOfSatisfying(RemoteServiceException.class,
                        error -> assertThat(error.code()).isEqualTo("NEO4J_URL_REQUIRED"));
        assertThatThrownBy(() -> Neo4jHttpDriver.httpBaseUrl("ftp://db.example.com:7687"))
                .isInstanceOfSatisfying(RemoteServiceException.class, error -> {
                    assertThat(error.code()).isEqualTo("NEO4J_URL_UNSUPPORTED");
                    assertThat(error.getMessage()).contains("ftp");
                });
    }

    // ══════════════ 自动提交事务 ══════════════

    @Test
    @DisplayName("session.run：POST /db/{db}/tx/commit，带 Basic 头与 {statements:[…]} 体")
    void autoCommitRun() {
        Recorded recorded = new Recorded(ok("""
                {"results":[{"columns":["n"],"data":[{"row":[7],"meta":[null]}]}],"errors":[]}"""));
        Neo4jHttpDriver driver = driver(recorded, Map.of());

        Neo4jDriver.Result result = driver.session().run("RETURN $limit AS n", params("limit", 7L));

        HttpTransport.Request request = recorded.only();
        assertThat(request.url()).isEqualTo("http://db.example.com:7474/db/neo4j/tx/commit");
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.headers())
                .containsEntry("Content-Type", "application/json")
                .containsEntry("Accept", "application/json")
                .containsEntry("Authorization", BASIC);
        assertThat(request.timeoutMillis()).isEqualTo(600_000L);
        assertThat(Json.read(request.body())).isEqualTo(Json.read(
                "{\"statements\":[{\"statement\":\"RETURN $limit AS n\",\"parameters\":{\"limit\":7}}]}"));
        // 整数走整型节点：Cypher 的 LIMIT 不接受 7.0
        assertThat(request.body()).contains("\"limit\":7}").doesNotContain("7.0");
        assertThat(result.records()).hasSize(1);
        assertThat(result.first().get("n")).isEqualTo(7L);
    }

    @Test
    @DisplayName("库名可由 NEO4J_DEPLOY_DATABASE 覆盖，空白值回落到 neo4j")
    void honoursDatabaseEnv() {
        Recorded custom = new Recorded(ok("{\"results\":[],\"errors\":[]}"));
        driver(custom, Map.of(Neo4jHttpDriver.DATABASE_ENV, "  graphs  ")).session().run("RETURN 1");
        assertThat(custom.only().url()).isEqualTo("http://db.example.com:7474/db/graphs/tx/commit");

        Recorded blank = new Recorded(ok("{\"results\":[],\"errors\":[]}"));
        Neo4jHttpDriver driver = driver(blank, Map.of(Neo4jHttpDriver.DATABASE_ENV, "   "));
        assertThat(driver.database()).isEqualTo(Neo4jHttpDriver.DEFAULT_DATABASE);
        driver.session().run("RETURN 1");
        assertThat(blank.only().url()).isEqualTo("http://db.example.com:7474/db/neo4j/tx/commit");
    }

    @Test
    @DisplayName("没配用户名时不发 Authorization 头；writeSession 与 session 同形")
    void omitsAuthorizationWithoutUser() {
        Recorded recorded = new Recorded(ok("{\"results\":[],\"errors\":[]}"));
        Neo4jHttpDriver driver = new Neo4jHttpDriver(recorded, Map.of(),
                "bolt://db.example.com:7687", "", PASSWORD);
        driver.writeSession().run("RETURN 1");
        assertThat(recorded.only().headers()).doesNotContainKey("Authorization");
        driver.close();
        assertThat(recorded.requests).hasSize(1);
    }

    @Test
    @DisplayName("单参 run 与 run(cypher, null) 等价：parameters 是空对象而不是 null")
    void statementWithoutParams() {
        Recorded recorded = new Recorded(ok("{\"results\":[],\"errors\":[]}"));
        driver(recorded, Map.of()).session().run("CREATE INDEX x IF NOT EXISTS FOR (n:A) ON (n.id)");
        assertThat(Json.read(recorded.only().body()))
                .isEqualTo(Json.read("{\"statements\":[{\"statement\":"
                        + "\"CREATE INDEX x IF NOT EXISTS FOR (n:A) ON (n.id)\",\"parameters\":{}}]}"));
    }

    // ══════════════ 显式事务 ══════════════

    @Test
    @DisplayName("beginTransaction：POST /tx 拿 commit URI，语句与提交都落在 /tx/{id} 上")
    void explicitTransactionCommit() {
        Recorded recorded = new Recorded(
                ok("{\"commit\":\"http://db.example.com:7474/db/neo4j/tx/42/commit\",\"errors\":[]}"),
                ok("{\"results\":[{\"columns\":[\"c\"],\"data\":[{\"row\":[3],\"meta\":[null]}]}],\"errors\":[]}"),
                ok("{\"results\":[],\"errors\":[]}"));
        Neo4jDriver.Transaction tx = driver(recorded, Map.of()).session().beginTransaction();

        assertThat(recorded.requests).hasSize(1);
        assertThat(recorded.requests.get(0).url()).isEqualTo("http://db.example.com:7474/db/neo4j/tx");
        assertThat(recorded.requests.get(0).method()).isEqualTo("POST");
        assertThat(Json.read(recorded.requests.get(0).body()))
                .isEqualTo(Json.read("{\"statements\":[]}"));

        assertThat(tx.run("RETURN count(*) AS c").first().get("c")).isEqualTo(3L);
        assertThat(recorded.requests.get(1).url()).isEqualTo("http://db.example.com:7474/db/neo4j/tx/42");

        tx.commit();
        assertThat(recorded.requests.get(2).url()).isEqualTo("http://db.example.com:7474/db/neo4j/tx/42/commit");
        assertThat(recorded.requests.get(2).method()).isEqualTo("POST");

        // 已结束的事务上再 commit / rollback 都是空操作（Node 侧靠 try/catch 吞掉同样的重复收尾）
        tx.commit();
        tx.rollback();
        assertThat(recorded.requests).hasSize(3);
    }

    @Test
    @DisplayName("rollback：DELETE /tx/{id}，且同样只发一次")
    void explicitTransactionRollback() {
        Recorded recorded = new Recorded(
                ok("{\"commit\":\"http://db.example.com:7474/db/neo4j/tx/7/commit\",\"errors\":[]}"),
                ok("{\"results\":[],\"errors\":[]}"));
        Neo4jDriver.Transaction tx = driver(recorded, Map.of()).session().beginTransaction();
        tx.rollback();
        tx.rollback();

        assertThat(recorded.requests).hasSize(2);
        assertThat(recorded.requests.get(1).url()).isEqualTo("http://db.example.com:7474/db/neo4j/tx/7");
        assertThat(recorded.requests.get(1).method()).isEqualTo("DELETE");
    }

    @Test
    @DisplayName("commit URI 来自别的节点（集群路由）时只取路径拼回基址；缺 commit 时回落 /tx/commit")
    void normalizesForeignCommitUri() {
        Recorded foreign = new Recorded(
                ok("{\"commit\":\"http://other-node.internal:7474/db/neo4j/tx/9/commit\",\"errors\":[]}"),
                ok("{\"results\":[],\"errors\":[]}"),
                ok("{\"results\":[],\"errors\":[]}"));
        Neo4jDriver.Transaction routed = driver(foreign, Map.of()).session().beginTransaction();
        routed.run("RETURN 1");
        routed.commit();
        assertThat(foreign.requests.get(1).url()).isEqualTo("http://db.example.com:7474/db/neo4j/tx/9");
        assertThat(foreign.requests.get(2).url()).isEqualTo("http://db.example.com:7474/db/neo4j/tx/9/commit");

        Recorded missing = new Recorded(ok("{\"errors\":[]}"), ok("{\"results\":[],\"errors\":[]}"));
        driver(missing, Map.of()).session().beginTransaction().run("RETURN 1");
        assertThat(missing.requests.get(1).url()).isEqualTo("http://db.example.com:7474/db/neo4j/tx");
    }

    // ══════════════ 结果与参数映射 ══════════════

    @Test
    @DisplayName("结果映射：列名 → 字段名，整数留 Long、小数留 Double、数组与对象保持结构")
    void mapsRowsToRecords() {
        Recorded recorded = new Recorded(ok("""
                {"results":[{"columns":["id","score","name","embedding","meta","flag","nothing"],
                  "data":[{"row":[12,0.25,"叶节点",[0.1,2],{"a":1},true,null],
                           "meta":[null,null,null,null,null,null,null]}]}],"errors":[]}"""));
        Neo4jDriver.Record record = driver(recorded, Map.of()).session().run("MATCH (n) RETURN n").first();

        assertThat(record.keys())
                .containsExactly("id", "score", "name", "embedding", "meta", "flag", "nothing");
        assertThat(record.get("id")).isEqualTo(12L);
        assertThat(record.get("score")).isEqualTo(0.25d);
        assertThat(record.get("name")).isEqualTo("叶节点");
        assertThat(record.get("flag")).isEqualTo(Boolean.TRUE);
        assertThat(record.get("nothing")).isNull();
        assertThat(record.get("embedding")).isEqualTo(List.of(0.1d, 2L));
        assertThat(record.get("meta")).isEqualTo(Map.of("a", 1L));
        assertThat(record.size()).isEqualTo(7);
        // 位置读取与 Bolt 同序；越界给 null，未知字段抛错
        assertThat(record.get(0)).isEqualTo(12L);
        assertThat(record.get(99)).isNull();
        assertThat(record.has("name")).isTrue();
        assertThatThrownBy(() -> record.get("nope")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("真机响应壳（Neo4j 5.26.32 community 抓包）：行数组在 data 键下，不是 rows")
    void readsRowsFromRealServerEnvelope() {
        // 抓包原文（截去一行 LOOKUP 索引）：键是 data，每行除 row 还带 meta，壳尾另有 lastBookmarks。
        // 读成 rows 的后果是静默的：CREATE INDEX 其实已经成功（下面第 2 行就是它，状态 ONLINE），
        // 但 SHOW INDEXES 读回 0 行 ⇒ waitIndexOnline 报「索引 X 不存在」，部署卡在 indexing。
        Recorded recorded = new Recorded(ok("""
                {"results":[{"columns":["id","name","state","populationPercent","type","entityType",
                              "labelsOrTypes","properties","indexProvider","owningConstraint",
                              "lastRead","readCount"],
                  "data":[{"row":[1,"index_343aff4e","ONLINE",100.0,"LOOKUP","NODE",null,null,
                            "token-lookup-1.0",null,null,0],
                           "meta":[null,null,null,null,null,null,null,null,null,null,null,null]},
                          {"row":[3,"scene_text_id_ccb_intent","ONLINE",100.0,"RANGE","NODE",
                            ["SceneText"],["id"],"range-1.0",null,null,0],
                           "meta":[null,null,null,null,null,null,null,null,null,null,null,null]}]}],
                 "errors":[],"lastBookmarks":["FB:kcwQlripKPL3RVGRuRsnFEeldAaQ"]}"""));

        List<Neo4jDriver.Record> records = driver(recorded, Map.of()).session().run("SHOW INDEXES").records();

        assertThat(records).hasSize(2);
        Neo4jDriver.Record created = records.get(1);
        assertThat(created.get("name")).isEqualTo("scene_text_id_ccb_intent");
        assertThat(created.get("state")).isEqualTo("ONLINE");
        assertThat(created.get("populationPercent")).isEqualTo(100d);
        assertThat(created.get("labelsOrTypes")).isEqualTo(List.of("SceneText"));
        assertThat(created.get("properties")).isEqualTo(List.of("id"));
    }

    @Test
    @DisplayName("没有 results 时给空结果而不是抛错（first() == null）")
    void emptyResultWhenNoResults() {
        Recorded recorded = new Recorded(ok("{\"errors\":[]}"));
        assertThat(driver(recorded, Map.of()).session().run("RETURN 1").first()).isNull();
    }

    @Test
    @DisplayName("参数序列化：整数不带小数点、浮点保原值、JsonNode 原样、null 落成 JSON null")
    void serializesParameters() {
        Recorded recorded = new Recorded(ok("{\"results\":[],\"errors\":[]}"));
        ArrayNode vector = Json.arr();
        Json.putNumber(vector, 0.5d);
        Json.putNumber(vector, 1d);
        ObjectNode row = Json.obj();
        row.put("id", "leaf-1");
        row.set("vector", vector);
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("limit", 2000L);
        parameters.put("ratio", 0.75d);
        parameters.put("text", "场景");
        parameters.put("rows", List.of(row));
        parameters.put("missing", null);
        parameters.put("nested", Map.of("k", List.of(1L, "v")));

        driver(recorded, Map.of()).session().run("UNWIND $rows AS row RETURN row", parameters);

        JsonNode sent = Json.read(recorded.only().body()).path("statements").path(0).path("parameters");
        assertThat(Json.stringify(sent)).isEqualTo("{\"limit\":2000,\"ratio\":0.75,\"text\":\"场景\","
                + "\"rows\":[{\"id\":\"leaf-1\",\"vector\":[0.5,1]}],\"missing\":null,"
                + "\"nested\":{\"k\":[1,\"v\"]}}");
    }

    // ══════════════ 错误映射 ══════════════

    @Test
    @DisplayName("errors 非空即失败：带上服务端 code / message / status / path 与原始响应壳")
    void mapsServerErrors() {
        Recorded recorded = new Recorded(new HttpTransport.Result(200, """
                {"results":[],"errors":[{"code":"Neo.ClientError.Statement.SyntaxError",
                  "message":"Invalid input 'MERGE'"}]}"""));
        assertThatThrownBy(() -> driver(recorded, Map.of()).session().run("MERGE"))
                .isInstanceOfSatisfying(RemoteServiceException.class, error -> {
                    assertThat(error.errorName()).isEqualTo("Neo4jError");
                    assertThat(error.code()).isEqualTo("Neo.ClientError.Statement.SyntaxError");
                    assertThat(error.getMessage()).isEqualTo("Invalid input 'MERGE'");
                    assertThat(error.status()).isEqualTo(200);
                    assertThat(error.path()).isEqualTo("/db/neo4j/tx/commit");
                    assertThat(error.body().path("errors")).hasSize(1);
                });
    }

    @Test
    @DisplayName("errors 项缺 message 时回落到状态行文案")
    void fallsBackWhenServerMessageMissing() {
        Recorded recorded = new Recorded(new HttpTransport.Result(200, "{\"results\":[],\"errors\":[{\"code\":\"X\"}]}"));
        assertThatThrownBy(() -> driver(recorded, Map.of()).session().run("RETURN 1"))
                .isInstanceOfSatisfying(RemoteServiceException.class, error -> {
                    assertThat(error.code()).isEqualTo("X");
                    assertThat(error.getMessage()).isEqualTo("Neo4j 查询失败");
                });
    }

    @Test
    @DisplayName("非 2xx：状态码与 path 进异常，响应壳没有 errors 时用状态行兜底")
    void mapsNon2xxStatus() {
        Recorded recorded = new Recorded(new HttpTransport.Result(401, "{\"errors\":[]}"));
        assertThatThrownBy(() -> driver(recorded, Map.of()).session().run("RETURN 1"))
                .isInstanceOfSatisfying(RemoteServiceException.class, error -> {
                    assertThat(error.status()).isEqualTo(401);
                    assertThat(error.path()).isEqualTo("/db/neo4j/tx/commit");
                    assertThat(error.getMessage()).isEqualTo("Neo4j HTTP 401");
                });
    }

    @Test
    @DisplayName("连不上（传输层异常）与响应不是 JSON 各自有独立错误码")
    void mapsTransportAndParseFailures() {
        Recorded unreachable = new Recorded(new HttpTransportException("connect refused", false));
        assertThatThrownBy(() -> driver(unreachable, Map.of()).session().run("RETURN 1"))
                .isInstanceOfSatisfying(RemoteServiceException.class, error -> {
                    assertThat(error.code()).isEqualTo("NEO4J_HTTP_FAILED");
                    assertThat(error.getMessage()).contains("connect refused");
                });

        Recorded html = new Recorded(new HttpTransport.Result(502, "<html>bad gateway</html>"));
        assertThatThrownBy(() -> driver(html, Map.of()).session().run("RETURN 1"))
                .isInstanceOfSatisfying(RemoteServiceException.class, error -> {
                    assertThat(error.getMessage()).isEqualTo("Neo4j HTTP 响应不是 JSON");
                    assertThat(error.status()).isNull();
                });
    }

    @Test
    @DisplayName("宿主没注入 HttpTransport 时报 NEO4J_HTTP_UNAVAILABLE，而不是 NPE")
    void requiresTransport() {
        Neo4jHttpDriver driver = new Neo4jHttpDriver(null, Map.of(),
                "bolt://db.example.com:7687", USER, PASSWORD);
        assertThatThrownBy(() -> driver.session().run("RETURN 1"))
                .isInstanceOfSatisfying(RemoteServiceException.class,
                        error -> assertThat(error.code()).isEqualTo("NEO4J_HTTP_UNAVAILABLE"));
    }

    @Test
    @DisplayName("factory()：按 (uri, user, password) 现开一条 driver，供 Neo4jBackend 注入")
    void factoryOpensDrivers() {
        Recorded recorded = new Recorded(ok("{\"results\":[],\"errors\":[]}"));
        Neo4jDriver.Factory factory = Neo4jHttpDriver.factory(recorded, Map.of());
        Neo4jDriver driver = factory.open("bolt://db.example.com:7687", USER, PASSWORD);
        assertThat(driver).isInstanceOf(Neo4jHttpDriver.class);
        driver.session().run("RETURN 1");
        assertThat(recorded.only().headers()).containsEntry("Authorization", BASIC);
    }

    // ══════════════ 夹具 ══════════════

    private static Neo4jHttpDriver driver(HttpTransport transport, Map<String, String> env) {
        return new Neo4jHttpDriver(transport, env, "bolt://db.example.com:7687", USER, PASSWORD);
    }

    private static HttpTransport.Result ok(String body) {
        return new HttpTransport.Result(200, body);
    }

    private static Map<String, Object> params(Object... pairs) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int index = 0; index < pairs.length; index += 2) {
            map.put((String) pairs[index], pairs[index + 1]);
        }
        return map;
    }

    /** 记录型 transport：按序回预置响应（或抛预置异常），请求全部留档供断言。 */
    private static final class Recorded implements HttpTransport {

        private final List<HttpTransport.Request> requests = new ArrayList<>();
        private final List<Object> responses;
        private int index;

        private Recorded(Object... responses) {
            this.responses = List.of(responses);
        }

        @Override
        public Result exchange(Request request) {
            requests.add(request);
            Object response = index < responses.size() ? responses.get(index++) : responses.get(responses.size() - 1);
            if (response instanceof HttpTransportException failure) {
                throw failure;
            }
            return (Result) response;
        }

        private Request only() {
            assertThat(requests).hasSize(1);
            return requests.get(0);
        }
    }
}
