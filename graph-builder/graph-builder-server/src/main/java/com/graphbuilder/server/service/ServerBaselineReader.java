package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.backend.DeployManifest;
import com.graphbuilder.core.backend.GraphServerBaseline;
import com.graphbuilder.core.backend.HugeGraphClient;
import com.graphbuilder.core.backend.Neo4jBackend;
import com.graphbuilder.core.backend.Neo4jHttpDriver;
import com.graphbuilder.core.http.HttpTransport;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.logging.AppLog;
import com.graphbuilder.core.logging.AppLogger;
import com.graphbuilder.server.config.GraphBuilderProperties;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * 回读服务器上的实际图数据，还原成「文档 + 素材」当作增量基线。
 *
 * <p>移植自 {@code routes/org-graph.js} 的 {@code readServerBaseline(targetId, graphId, ctx)}。
 *
 * <p><b>为什么需要</b>（Node 侧原文）：按版本文件比对只能回答「v1 → v2 改了什么」，回答不了
 * 「库里现在到底是什么 → 目标版本该改什么」。当库里被手工改过、装过别的数据、或某次部署部分失败时，
 * 两者会分叉，此时按文件算出的差集写进库，会让库长期偏离目标版本，而计数型闭合校验又看不出来。
 *
 * <p>两个通道：{@code hg-remote}（HugeGraph，走 Gremlin {@code elementMap}）与
 * {@code remote}（Neo4j，走 Cypher 逐字段查询）。<b>读不到一律返回 null</b>，调用方按
 * 「无基线 → 全量」处理，绝不因读失败而中断部署——这是本类最重要的契约。
 *
 * <p>{@code remote} 通道走 {@code Neo4jBackend.readGraphState}（批次 2C-2b-2b 已落地），
 * 读回来的 {@code {nodes, edges, sceneTexts, scenes}} 与 HugeGraph 侧同形，
 * 因此<b>两条通道共用同一个还原适配器</b>（{@link GraphServerBaseline#documentFromHugeGraph}）。
 * 读取器抽成 {@link Neo4jStateReader} 注入而不是直接 new：对拍测试要能脚本化
 * 「读失败 / 读到空 / 读到数据」三态（{@code parity/dump-deployer.js} 的 E 段正是这么打的）。
 * {@code readGraphState} 抛错时<b>不在此处兜</b>——与 Node 一致，由两个调用方
 * （{@code POST /deploy-graph} 的增量基线、{@code GET /deploy-preview} 的逐目标预演）
 * catch 成「无基线」。
 */
public final class ServerBaselineReader {

    private static final AppLogger LOG = AppLog.createLogger("org-graph");

    /** {@code readEdges} 的标签白名单，Node 侧写死的数组字面量（顺序即 Gremlin 的 union 顺序）。 */
    public static final List<String> BASELINE_EDGE_LABELS =
            List.of("HAS_CHILD", "SAME_AS", "CONFUSABLE_WITH", "HAS_SCENE");

    /** 基线要回读的三类顶点标签（{@code FunctionNode} 之外还有场景两层）。 */
    public static final List<String> BASELINE_VERTEX_LABELS = List.of("FunctionNode", "SceneText", "Scene");

    private final GraphBuilderProperties.Deploy deploy;
    private final DeployTargets targets;
    private final SshTunnels tunnels;
    private final BaselineSourceFactory factory;
    private final Neo4jStateReader neo4j;

    /**
     * 生产装配：用真的 {@link HugeGraphClient} 走 {@link HttpTransport}。
     *
     * <p>做成静态工厂而不是重载构造器：{@code HttpTransport} 与 {@link BaselineSourceFactory}
     * 都是单方法接口，两个同元数的构造器会让 lambda 实参产生歧义。
     */
    public static ServerBaselineReader withTransport(GraphBuilderProperties.Deploy deploy, DeployTargets targets,
                                                     SshTunnels tunnels, HttpTransport transport) {
        Neo4jBackend neo4jBackend = new Neo4jBackend(transport, neo4jEnv(deploy),
                defaultClock(), defaultSleeper(), null);
        return new ServerBaselineReader(deploy, targets, tunnels,
                (BaselineSourceFactory) opts -> new HugeGraphBaselineSource(
                        HugeGraphClient.create(opts, transport, defaultClock(), defaultSleeper())),
                neo4jBackend::readGraphState);
    }

    /** 测试注入点：换掉真正的 HugeGraph 客户端（沙箱禁 socket，连不上任何图库）。 */
    public ServerBaselineReader(GraphBuilderProperties.Deploy deploy, DeployTargets targets,
                                SshTunnels tunnels, BaselineSourceFactory factory) {
        this(deploy, targets, tunnels, factory, null);
    }

    /**
     * @param neo4j {@code remote} 通道的读取器；null 表示宿主没装配 Neo4j，
     *              此时按「读不到基线」返回 null（与库为空 / 连接失败同一路径）
     */
    public ServerBaselineReader(GraphBuilderProperties.Deploy deploy, DeployTargets targets,
                                SshTunnels tunnels, BaselineSourceFactory factory,
                                Neo4jStateReader neo4j) {
        this.deploy = deploy == null ? new GraphBuilderProperties.Deploy() : deploy;
        this.targets = targets;
        this.tunnels = tunnels;
        this.factory = factory;
        this.neo4j = neo4j;
    }

    /** Neo4j 的 HTTP tx 通道只认这一个键：库名（连接地址与账号由 target 提供）。 */
    private static Map<String, String> neo4jEnv(GraphBuilderProperties.Deploy deploy) {
        String database = deploy == null || deploy.getNeo4j() == null ? null : deploy.getNeo4j().getDatabase();
        return database == null || database.trim().isEmpty()
                ? Map.of() : Map.of(Neo4jHttpDriver.DATABASE_ENV, database.trim());
    }

    /**
     * 基线读取的最小面：只需要 Node 侧用到的两个读方法。
     *
     * <p>刻意不复用 {@link HugeGraphClient}：它是 {@code core} 的协议层实现，方法非虚、
     * 又带着一整套重试 / 超时逻辑，测试里替换不掉。窄接口让 fake 只写四行。
     */
    public interface BaselineSource {

        ArrayNode readVertices(String label, String graphId);

        ArrayNode readEdges(String graphId, JsonNode edgeLabels);

        /**
         * 底层 HugeGraph 客户端：清单与基线共用同一条连接（Node 同口径）。
         * 默认 null，测试里的 fake 源不需要实现。
         */
        default HugeGraphClient rawClient() {
            return null;
        }
    }

    /** {@code createHugeGraphClient(opts)} 的等价物；{@code opts} 的键序进 golden。 */
    public interface BaselineSourceFactory {

        BaselineSource open(JsonNode opts);
    }

    /**
     * {@code neo4j-backend.readGraphState(opts)} 的最小面。
     *
     * <p>{@code opts} 的键序 {@code uri, user, password, graphId} 与 Node 的对象字面量一致；
     * 返回值是 {@code {nodes, edges, scenes, sceneTexts}}。刻意不直接依赖
     * {@code Neo4jBackend}：那会让「Neo4j 读失败」这条分支在测试里无法复现
     * （沙箱禁 socket，真客户端只会一路超时）。
     */
    @FunctionalInterface
    public interface Neo4jStateReader {

        JsonNode readGraphState(JsonNode opts);
    }

    /**
     * 调用上下文，对应 Node 的 {@code ctx}。
     *
     * @param hugegraphUrl 路由层建好隧道后拿到的 HugeGraph 地址；null / 空则回落到配置里的直连地址
     * @param milvusUrl    同上（Milvus）；本方法只在 {@code remote} 通道用到 {@code targets}，
     *                     Milvus 地址由 {@code deployGraph} 自己经 {@code target.vector.url} 拿
     * @param targets      路由层已解析好的目标表；缺省时现算 {@code targetFromEnv(id)}
     * @param manifestKey  可选的部署清单键：带着它读基线时，顺手用同一条连接把 DeployMeta
     *                     读出来（预演没有可持续连接，不在这里带出就只能退回本地缓存）
     */
    public record Context(String hugegraphUrl, String milvusUrl, Map<String, ObjectNode> targets,
                          String manifestKey) {

        /** 不带清单键的便捷构造（{@code POST /deploy-graph} 的增量基线）。 */
        public Context(String hugegraphUrl, String milvusUrl, Map<String, ObjectNode> targets) {
            this(hugegraphUrl, milvusUrl, targets, null);
        }

        public static Context of(String hugegraphUrl) {
            return new Context(hugegraphUrl, null, null, null);
        }

        /** 预演用：顺带在同一连接里读部署清单。 */
        public static Context of(String hugegraphUrl, String manifestKey) {
            return new Context(hugegraphUrl, null, null, manifestKey);
        }
    }

    /**
     * @param targetId {@code hg-remote} / {@code remote}；其余一律 null
     * @param graphId  图 id（属性过滤条件）
     * @return {@code {document, materials}}；读不到（库为空 / 连接失败 / 目标未配置）时 null
     */
    public ObjectNode read(String targetId, String graphId, Context ctx) {
        Context context = ctx == null ? new Context(null, null, null) : ctx;
        if (DeployTargets.HG_REMOTE.equals(targetId)) {
            return readHugeGraph(graphId, context);
        }
        if (DeployTargets.REMOTE.equals(targetId)) {
            return readNeo4j(graphId, context);
        }
        return null;
    }

    private ObjectNode readHugeGraph(String graphId, Context ctx) {
        GraphBuilderProperties.Deploy.HugeGraph hugegraph = deploy.getHugegraph();
        // ctx.hugegraphUrl || process.env.HUGEGRAPH_DEPLOY_URL —— 隧道地址优先，其次直连配置
        ObjectNode opts = Json.obj();
        // Node: url: ctx.hugegraphUrl || process.env.HUGEGRAPH_DEPLOY_URL —— 这是六个键里
        // **唯一没有 `|| ''` 兜底**的一个，所以环境变量没配时它是 undefined，
        // JSON.stringify 会把整个键丢掉（对拍 golden 记的就是「没有 url 键」）。
        // Spring 侧「没配」被 application.yml 的 ${HUGEGRAPH_DEPLOY_URL:} 绑定成空串，
        // 空串即 Java 世界里的 undefined，同样不进 opts；其余五个键都有兜底，恒在。
        String url = JsonValues.truthy(text(ctx.hugegraphUrl())) ? ctx.hugegraphUrl() : hugegraph.getUrl();
        if (url != null && !url.isEmpty()) {
            opts.put("url", url);
        }
        opts.put("graph", orDefault(hugegraph.getGraph(), "hugegraph"));
        opts.put("graphspace", orDefault(hugegraph.getGraphspace(), "DEFAULT"));
        opts.put("user", nullToEmpty(hugegraph.getUsername()));
        opts.put("password", nullToEmpty(hugegraph.getPassword()));
        opts.put("apiStyle", orDefault(hugegraph.getApiStyle(), "legacy"));

        BaselineSource client = factory.open(opts);
        // Node 是 Promise.all([四读])：数组字面量在 Promise.all 之前就把四个请求**全部发起**了，
        // 所以即便第一个就失败，四次调用也已经打到服务器上（对拍 golden 记的正是这个口径）。
        // Java 侧没有可借的并发语义，改成「按源码顺序依次全部发起，记住第一个失败，最后再抛」。
        List<Supplier<ArrayNode>> reads = List.of(
                () -> client.readVertices("FunctionNode", graphId),
                () -> client.readEdges(graphId, edgeLabels()),
                () -> client.readVertices("SceneText", graphId),
                () -> client.readVertices("Scene", graphId));
        List<ArrayNode> rows = new ArrayList<>(reads.size());
        RuntimeException first = null;
        for (Supplier<ArrayNode> read : reads) {
            try {
                rows.add(read.get());
            } catch (RuntimeException failure) {
                rows.add(null);
                if (first == null) {
                    first = failure;
                }
            }
        }
        if (first != null) {
            throw first;
        }
        ArrayNode vertices = rows.get(0);
        ArrayNode edges = rows.get(1);
        ArrayNode sceneTexts = rows.get(2);
        ArrayNode scenes = rows.get(3);
        if (vertices == null || vertices.isEmpty()) {
            return null;   // 库是空的：等于没有基线，交给全量
        }
        ObjectNode input = Json.obj();
        input.set("vertices", vertices);
        input.set("edges", edges == null ? Json.arr() : edges);
        input.set("sceneTexts", sceneTexts == null ? Json.arr() : sceneTexts);
        input.set("scenes", scenes == null ? Json.arr() : scenes);
        ObjectNode restored = GraphServerBaseline.documentFromHugeGraph(input);
        ObjectNode result = Json.obj();
        result.set("document", restored.get("document"));
        result.set("materials", restored.get("materials"));
        // raw 供预演做内容体检（标题/场景字段/文本/HAS_SCENE 端点），不参与 diff
        ObjectNode raw = Json.obj();
        raw.set("vertices", vertices);
        raw.set("edges", edges == null ? Json.arr() : edges);
        raw.set("sceneTexts", sceneTexts == null ? Json.arr() : sceneTexts);
        raw.set("scenes", scenes == null ? Json.arr() : scenes);
        result.set("raw", raw);
        // 清单与基线共用同一个 client：预演的连接读完即弃，不在这里读就再也没有 L2
        Object manifestPayload = null;
        if (JsonValues.truthy(text(ctx.manifestKey()))) {
            HugeGraphClient metaClient = client.rawClient();
            if (metaClient != null) {
                try {
                    manifestPayload = DeployManifest.readGraphMeta(
                            new DeployManifest.MetaArgs("hugegraph", ctx.manifestKey(), metaClient, null));
                } catch (RuntimeException failure) {
                    LOG.warn("DeployMeta 回读失败，基线不受影响", AppLog.fields()
                            .put("target", "hg-remote")
                            .put("key", ctx.manifestKey())
                            .put("error", failure.getMessage())
                            .build());
                }
            }
        }
        result.set("manifestPayload", toJsonNode(manifestPayload));
        return result;
    }

    private ObjectNode readNeo4j(String graphId, Context ctx) {
        // 目标解析复用 targetFromEnv：URI 可能是直连地址，也可能是隧道监听端口推导的 bolt://127.0.0.1:<port>
        ObjectNode target = ctx.targets() == null ? null : ctx.targets().get(DeployTargets.REMOTE);
        if (target == null) {
            target = targets == null ? null : targets.targetFromEnv(DeployTargets.REMOTE);
        }
        if (target == null || !JsonValues.truthy(target.get("uri"))) {
            return null;
        }
        // 直连 URL 时 ensureNeo4jTunnel 原样返回；否则先确保隧道就绪。失败不报错，静默 null。
        String tunnelUrl;
        try {
            tunnelUrl = tunnels == null ? null : tunnels.ensureNeo4jTunnel();
        } catch (RuntimeException failure) {
            return null;
        }
        if (!JsonValues.truthy(text(tunnelUrl))) {
            return null;
        }
        if (neo4j == null) {
            return null;
        }
        // Node: t.uri = tunnelUrl —— 隧道地址覆盖目标里的直连地址（直连时两者相等）
        target.put("uri", tunnelUrl);
        ObjectNode opts = Json.obj();
        opts.put("uri", tunnelUrl);
        opts.put("user", nullToEmpty(textOf(target.get("user"))));
        opts.put("password", nullToEmpty(textOf(target.get("password"))));
        opts.put("graphId", nullToEmpty(graphId));
        if (JsonValues.truthy(text(ctx.manifestKey()))) {
            opts.put("metaKey", ctx.manifestKey());
        }
        JsonNode state = neo4j.readGraphState(opts);
        JsonNode nodes = state == null ? null : state.get("nodes");
        if (!JsonValues.isArray(nodes) || nodes.isEmpty()) {
            return null;   // 库是空的：等于没有基线，交给全量
        }
        ObjectNode input = Json.obj();
        input.set("vertices", nodes);
        input.set("edges", arrayOf(state, "edges"));
        input.set("sceneTexts", arrayOf(state, "sceneTexts"));
        input.set("scenes", arrayOf(state, "scenes"));
        ObjectNode restored = GraphServerBaseline.documentFromHugeGraph(input);
        ObjectNode result = Json.obj();
        result.set("document", restored.get("document"));
        result.set("materials", restored.get("materials"));
        // raw 供预演做内容体检；键序与 Node 的对象字面量一致（vertices 取 state.nodes）
        ObjectNode raw = Json.obj();
        raw.set("vertices", nodes);
        raw.set("edges", arrayOf(state, "edges"));
        raw.set("sceneTexts", arrayOf(state, "sceneTexts"));
        raw.set("scenes", arrayOf(state, "scenes"));
        result.set("raw", raw);
        result.set("manifestPayload", state == null ? NullNode.getInstance()
                : toJsonNode(state.get("manifestPayload")));
        return result;
    }

    /** 清单载荷统一转成 JSON 节点：null → NullNode，字符串（Neo4j 的 m.payload）→ TextNode。 */
    private static JsonNode toJsonNode(Object payload) {
        if (payload == null) {
            return NullNode.getInstance();
        }
        return payload instanceof JsonNode node ? node : Json.mapper().getNodeFactory().textNode(String.valueOf(payload));
    }

    private static ArrayNode arrayOf(JsonNode state, String field) {
        JsonNode rows = state.get(field);
        return JsonValues.isArray(rows) ? (ArrayNode) rows : Json.arr();
    }

    private static String textOf(JsonNode value) {
        return value == null || value.isNull() ? null : JsonValues.jsString(value);
    }

    private static ArrayNode edgeLabels() {
        ArrayNode labels = Json.arr();
        BASELINE_EDGE_LABELS.forEach(labels::add);
        return labels;
    }

    private static JsonNode text(String value) {
        return value == null ? null : Json.mapper().getNodeFactory().textNode(value);
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String orDefault(String value, String fallback) {
        return value == null || value.isEmpty() ? fallback : value;
    }

    /** {@link HugeGraphClient} → {@link BaselineSource} 的适配。 */
    private record HugeGraphBaselineSource(HugeGraphClient client) implements BaselineSource {

        @Override
        public ArrayNode readVertices(String label, String graphId) {
            return client.readVertices(label, graphId);
        }

        @Override
        public ArrayNode readEdges(String graphId, JsonNode edgeLabels) {
            return client.readEdges(graphId, edgeLabels);
        }

        @Override
        public HugeGraphClient rawClient() {
            return client;
        }
    }

    /** 重试退避的等待实现（{@code HugeGraphClient} 的 sleeper 口径）。 */
    static LongConsumer defaultSleeper() {
        return millis -> {
            try {
                Thread.sleep(millis);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        };
    }

    /** 重试退避的计时口径。 */
    static LongSupplier defaultClock() {
        return System::currentTimeMillis;
    }
}
