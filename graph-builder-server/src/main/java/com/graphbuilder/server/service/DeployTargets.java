package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.server.config.GraphBuilderProperties;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 部署目标解析：配置 → {@code remote}（Neo4j）/ {@code hg-remote}（HugeGraph + Milvus）。
 *
 * <p>移植自 {@code tools/graph-deployer.js} 的 {@code DEPLOY_TARGET_META / targetFromEnv /
 * availableTargets / deployTargetsInfo}。前端的目标选择器与 {@code POST /deploy-graph} 的
 * 「所选目标是否可用」判定都以本类为唯一口径。
 *
 * <p>两处与 Node 的刻意偏离：
 * <ul>
 *   <li><b>配置来源</b>：Node 直接读 {@code process.env}，Java 读
 *       {@link GraphBuilderProperties.Deploy}（由 {@code application.yml} 绑定同名环境变量）。
 *       因此 Node 那套 {@code envRaw()}——为修 {@code node --env-file} 把值里的 {@code #}
 *       当行内注释、导致密码被截断而做的「.env 原文回退」——在 Java 侧没有对应物，
 *       Spring 的配置绑定不会截断 {@code #}。</li>
 *   <li><b>数值回落</b>：Node 是 {@code Number(env) || 默认}，即 {@code 0} 与 {@code NaN}
 *       都回落默认值；Java 侧端口 / 批量都是 {@code int}，只可能出现 {@code 0}，
 *       因此判据是 {@code != 0}（负数照原样透出，与 JS 的真值语义一致）。
 *       非数字的环境变量在 Spring 绑定阶段就会失败，而不是像 Node 那样静默回落——
 *       这是登记在案的偏离，见 docs/03-parity-testing.md §7。</li>
 * </ul>
 */
public final class DeployTargets {

    /** Neo4j 目标 id。 */
    public static final String REMOTE = "remote";

    /** HugeGraph + Milvus 目标 id。 */
    public static final String HG_REMOTE = "hg-remote";

    /**
     * 目标元信息。
     *
     * @param label   前端展示名
     * @param backend 图后端标识（{@code neo4j} / {@code hugegraph}）
     * @param vector  向量存储标识（{@code neo4j-native} / {@code milvus}）
     */
    public record TargetMeta(String label, String backend, String vector) {
    }

    /** 键序即 {@code /deploy-targets} 的输出顺序，与 Node 的 {@code DEPLOY_TARGET_META} 一致。 */
    public static final Map<String, TargetMeta> DEPLOY_TARGET_META = buildMeta();

    /** {@code availableTargets()} 的扫描顺序（Node 侧是写死的数组字面量，不是 META 的键序）。 */
    private static final List<String> TARGET_ORDER = List.of(REMOTE, HG_REMOTE);

    // Node 的 graph-deployer.js 里这些默认值是硬编码的字面量，与 *-ssh-tunnel.js 的
    // readConfig() 默认值同号但各自独立；这里同样写死，避免配置项被改成 0 时回落值跟着漂。
    private static final int NEO4J_LISTEN_PORT = 17687;
    private static final int HUGEGRAPH_LISTEN_PORT = 18080;
    private static final int MILVUS_LISTEN_PORT = 19531;
    private static final int MILVUS_DIM = 1024;
    private static final int MILVUS_BATCH = 500;
    private static final String HUGEGRAPH_GRAPH = "hugegraph";
    private static final String HUGEGRAPH_GRAPHSPACE = "DEFAULT";
    private static final String HUGEGRAPH_API_STYLE = "legacy";
    private static final String MILVUS_COLLECTION = "graph_scene_text";
    private static final String MILVUS_METRIC = "COSINE";
    private static final String MILVUS_INDEX = "HNSW";
    private static final String NEO4J_USER = "neo4j";

    private final GraphBuilderProperties.Deploy deploy;

    public DeployTargets(GraphBuilderProperties.Deploy deploy) {
        this.deploy = deploy == null ? new GraphBuilderProperties.Deploy() : deploy;
    }

    private static Map<String, TargetMeta> buildMeta() {
        Map<String, TargetMeta> meta = new LinkedHashMap<>();
        meta.put(REMOTE, new TargetMeta("远程 Neo4j", "neo4j", "neo4j-native"));
        meta.put(HG_REMOTE, new TargetMeta("远程 HugeGraph + Milvus", "hugegraph", "milvus"));
        return Collections.unmodifiableMap(meta);
    }

    /**
     * 解析一个部署目标；连接信息不足时返回 {@code null}（Node: {@code targetFromEnv(id)}）。
     *
     * <p>连接地址的优先级：<b>直连 URL 优先</b>，未配置时回落到「SSH 隧道监听地址」
     * （只要配了 SSH 主机就认为隧道可用——真正的建连在部署时发生，见 2C-2 的隧道 SPI）。
     * {@code hg-remote} 要求 HugeGraph 与 Milvus <b>两侧都解析得出地址</b>，缺一即不可用。
     */
    public ObjectNode targetFromEnv(String id) {
        if (HG_REMOTE.equals(id)) {
            return hugeGraphTarget();
        }
        if (REMOTE.equals(id)) {
            return neo4jTarget();
        }
        return null;
    }

    private ObjectNode neo4jTarget() {
        GraphBuilderProperties.Deploy.Neo4j neo4j = deploy.getNeo4j();
        GraphBuilderProperties.Deploy.SshTunnel ssh = neo4j.getSsh();
        String uri = directUrl(neo4j.getUrl());
        if (uri.isEmpty() && !trim(ssh.getHost()).isEmpty()) {
            uri = "bolt://127.0.0.1:" + orDefault(ssh.getListenPort(), NEO4J_LISTEN_PORT);
        }
        if (uri.isEmpty()) {
            return null;
        }
        ObjectNode vector = Json.obj();
        vector.put("provider", "neo4j-native");
        ObjectNode target = Json.obj();
        target.put("id", REMOTE);
        target.put("backend", "neo4j");
        target.set("vector", vector);
        target.put("uri", uri);
        target.put("user", orDefault(neo4j.getUsername(), NEO4J_USER));
        target.put("password", orEmpty(neo4j.getPassword()));
        return target;
    }

    private ObjectNode hugeGraphTarget() {
        GraphBuilderProperties.Deploy.HugeGraph hugegraph = deploy.getHugegraph();
        GraphBuilderProperties.Deploy.Milvus milvus = deploy.getMilvus();
        String url = directUrl(hugegraph.getUrl());
        if (url.isEmpty() && !trim(hugegraph.getSsh().getHost()).isEmpty()) {
            url = "http://127.0.0.1:" + orDefault(hugegraph.getSsh().getListenPort(), HUGEGRAPH_LISTEN_PORT);
        }
        String milvusUrl = directUrl(milvus.getUrl());
        if (milvusUrl.isEmpty() && !trim(milvus.getSsh().getHost()).isEmpty()) {
            milvusUrl = "http://127.0.0.1:" + orDefault(milvus.getSsh().getListenPort(), MILVUS_LISTEN_PORT);
        }
        if (url.isEmpty() || milvusUrl.isEmpty()) {
            return null;
        }
        ObjectNode vector = Json.obj();
        vector.put("provider", "milvus");
        vector.put("url", milvusUrl);
        vector.put("token", orEmpty(milvus.getToken()));
        vector.put("user", orEmpty(milvus.getUsername()));
        vector.put("password", orEmpty(milvus.getPassword()));
        // 留空 = Milvus 缺省库 default；库需预先存在（见 Node 仓库 docs/modules/graph-database-sync.md）
        vector.put("dbName", trim(milvus.getDbName()));
        vector.put("collection", orDefault(trim(milvus.getCollection()), MILVUS_COLLECTION));
        vector.put("dim", orDefault(milvus.getDimension(), MILVUS_DIM));
        vector.put("metric", orDefault(milvus.getMetric(), MILVUS_METRIC));
        vector.put("indexType", orDefault(milvus.getIndexType(), MILVUS_INDEX));
        vector.put("upsertBatch", orDefault(milvus.getUpsertBatch(), MILVUS_BATCH));
        vector.put("pruneBatch", orDefault(milvus.getPruneBatch(), MILVUS_BATCH));

        ObjectNode target = Json.obj();
        target.put("id", HG_REMOTE);
        target.put("backend", "hugegraph");
        target.put("url", url);
        target.put("graphName", orDefault(trim(hugegraph.getGraph()), HUGEGRAPH_GRAPH));
        target.put("graphspace", orDefault(trim(hugegraph.getGraphspace()), HUGEGRAPH_GRAPHSPACE));
        target.put("user", orEmpty(hugegraph.getUsername()));
        target.put("password", orEmpty(hugegraph.getPassword()));
        target.put("apiStyle", orDefault(hugegraph.getApiStyle(), HUGEGRAPH_API_STYLE));
        target.set("vector", vector);
        return target;
    }

    /** 可用部署目标（配置已就绪的）：{@code ['remote','hg-remote']} 的子集，顺序固定。 */
    public List<String> availableTargets() {
        List<String> available = new ArrayList<>();
        for (String id : TARGET_ORDER) {
            if (targetFromEnv(id) != null) {
                available.add(id);
            }
        }
        return available;
    }

    /** 前端目标选择器数据（不含任何连接密钥）。 */
    public ArrayNode deployTargetsInfo() {
        ArrayNode targets = Json.arr();
        for (Map.Entry<String, TargetMeta> entry : DEPLOY_TARGET_META.entrySet()) {
            ObjectNode item = Json.obj();
            item.put("id", entry.getKey());
            item.put("label", entry.getValue().label());
            item.put("backend", entry.getValue().backend());
            item.put("vector", entry.getValue().vector());
            item.put("available", targetFromEnv(entry.getKey()) != null);
            targets.add(item);
        }
        return targets;
    }

    // ── JS 语义小工具 ──

    /** {@code String(env.X || '').trim().replace(/\\/+$/, '')}：去空白 + 去尾部斜杠。 */
    static String directUrl(String raw) {
        return trim(raw).replaceAll("/+$", "");
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    /** {@code String(x || '')}：null 归空串，其余原样（<b>不 trim</b>，与 Node 逐字一致）。 */
    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }

    /** {@code String(x || fallback)}：null 与空串都回落，其余原样（<b>不 trim</b>）。 */
    private static String orDefault(String value, String fallback) {
        return value == null || value.isEmpty() ? fallback : value;
    }

    /** {@code Number(x) || fallback}：只有 0 需要回落（int 不可能是 NaN）。 */
    private static int orDefault(int value, int fallback) {
        return value == 0 ? fallback : value;
    }
}
