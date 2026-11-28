package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.server.config.GraphBuilderProperties;
import com.graphbuilder.server.web.OrgGraphController;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批次 2C-1 路由面对拍的夹具：装载 {@code parity/dump-deploy.js} G 段在 Node 版
 * {@code routes/org-graph.js} 上实跑产出的 golden，并把同一批<b>环境变量组合</b>翻译成
 * {@link GraphBuilderProperties}。
 *
 * <p>Node 侧直接读 {@code process.env}，Java 侧读 Spring 配置——因此这里有一份
 * 「env → properties」的翻译表（{@link #properties}），默认值与 {@code application.yml} 逐项对齐。
 * 这份表本身就是资产：它把 yml 里那几十个 {@code ${VAR:default}} 的默认值钉在了测试上，
 * yml 改错默认值会立刻在这里炸。
 *
 * <p>一处刻意偏离：Node 的 {@code Number('abc') || 17687} 会静默回落默认端口，
 * 而 Spring 绑定非数字端口会在<b>启动阶段</b>直接失败。翻译表把非数字端口归一成 {@code 0}，
 * 由 {@link DeployTargets} 的 {@code Number(x) || 默认} 分支回落——可观察结果与 Node 一致，
 * 但「配置写错时的暴露时机」不同，已登记在 docs/03-parity-testing.md §7。
 */
final class DeployRoutes {

    private static final String RESOURCE = "/parity/deploy-routes-golden.json";

    // 刻意用有序 Map 而不是 Map.of：golden 的 env 字段是 JS 对象字面量的键序串化出来的，
    // Map.of 的迭代顺序未定义，会让「整段逐字节比对」随机失败。
    private static final Map<String, String> NEO4J_CREDS = ordered(
            "NEO4J_DEPLOY_USER", "golden-user",
            "NEO4J_DEPLOY_PASSWORD", "golden-password");

    private static final Map<String, String> HG_CREDS = ordered(
            "HUGEGRAPH_DEPLOY_USER", "hg-user",
            "HUGEGRAPH_DEPLOY_PASSWORD", "hg-password");

    private static final Map<String, String> MILVUS_CREDS = ordered(
            "MILVUS_TOKEN", "mv-token",
            "MILVUS_USER", "mv-user",
            "MILVUS_PASSWORD", "mv-password");

    private static JsonNode golden;

    private DeployRoutes() {
    }

    // ── golden 装载 ──

    static JsonNode golden() {
        if (golden == null) {
            try (InputStream stream = DeployRoutes.class.getResourceAsStream(RESOURCE)) {
                assertThat(stream)
                        .as("%s 应由 parity/dump-deploy.js 生成并提交到 test resources", RESOURCE)
                        .isNotNull();
                golden = Json.mapper().readTree(stream);
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }
        return golden;
    }

    /**
     * 一个 env 组合下的目标解析结果：{@code {env, info, available, remote, hgRemote, unknownId, meta}}。
     * golden 里存的是 {@code JSON.stringify} 的紧凑原文，这里解析回来供逐字段断言。
     */
    static ObjectNode targetCase(String name) {
        return (ObjectNode) Json.read(targetCaseText(name));
    }

    /** {@code golden.targets.<name>} 的紧凑原文：整段逐字节比对的基准。 */
    static String targetCaseText(String name) {
        JsonNode node = golden().path("targets").path(name);
        assertThat(node.isTextual()).as("golden.targets.%s 应是字符串", name).isTrue();
        return node.asText();
    }

    /** 一个路由场景：{@code {method, url, env, status, envelopeKeys, data, error}}。 */
    static ObjectNode route(String name) {
        JsonNode node = golden().path("routes").path(name);
        assertThat(node.isObject()).as("golden.routes.%s 应存在", name).isTrue();
        return (ObjectNode) node;
    }

    static int routeStatus(String name) {
        return route(name).get("status").asInt();
    }

    static String routeEnvelopeKeys(String name) {
        JsonNode keys = route(name).get("envelopeKeys");
        return keys == null || keys.isNull() ? null : keys.asText();
    }

    static String routeData(String name) {
        JsonNode data = route(name).get("data");
        return data == null || data.isNull() ? null : data.asText();
    }

    static String routeError(String name) {
        JsonNode error = route(name).get("error");
        return error == null || error.isNull() ? null : error.asText();
    }

    /** golden 里记录的 env 组合（用来核对 Java 侧的翻译表没有漏键）。 */
    static Map<String, String> routeEnv(String name) {
        Map<String, String> env = new LinkedHashMap<>();
        route(name).path("env").fields().forEachRemaining(entry -> env.put(entry.getKey(), entry.getValue().asText()));
        return env;
    }

    // ── env 组合（与 dump-deploy.js 的 ENV_CASES 一一对应）──

    static Map<String, Map<String, String>> envCases() {
        Map<String, Map<String, String>> cases = new LinkedHashMap<>();
        cases.put("nothing", env(null));
        cases.put("neo4jDirect", env(NEO4J_CREDS, "NEO4J_DEPLOY_URL", "  bolt://10.0.0.1:7687//  "));
        cases.put("neo4jDirectNoCreds", env(null, "NEO4J_DEPLOY_URL", "bolt://10.0.0.1:7687"));
        cases.put("neo4jSsh", env(NEO4J_CREDS, "NEO4J_SSH_HOST", "10.0.0.9", "NEO4J_SSH_LISTEN_PORT", "17999"));
        cases.put("neo4jSshDefaultPort", env(null, "NEO4J_SSH_HOST", "10.0.0.9"));
        cases.put("neo4jSshBadPort", env(null, "NEO4J_SSH_HOST", "10.0.0.9", "NEO4J_SSH_LISTEN_PORT", "abc"));
        cases.put("neo4jSshZeroPort", env(null, "NEO4J_SSH_HOST", "10.0.0.9", "NEO4J_SSH_LISTEN_PORT", "0"));
        cases.put("neo4jDirectWins", env(NEO4J_CREDS,
                "NEO4J_DEPLOY_URL", "bolt://direct:7687", "NEO4J_SSH_HOST", "10.0.0.9"));
        cases.put("neo4jBlankHost", env(null, "NEO4J_SSH_HOST", "   "));
        cases.put("hugeDirect", env(merged(HG_CREDS, MILVUS_CREDS),
                "HUGEGRAPH_DEPLOY_URL", "http://hg:8080",
                "MILVUS_URL", "http://mv:19530",
                "HUGEGRAPH_DEPLOY_GRAPH", "mygraph",
                "HUGEGRAPH_DEPLOY_GRAPHSPACE", "myspace",
                "HUGEGRAPH_API_STYLE", "modern",
                "MILVUS_DB", "mydb",
                "MILVUS_COLLECTION", "my_coll",
                "MILVUS_DIM", "768",
                "MILVUS_METRIC", "L2",
                "MILVUS_INDEX", "IVF_FLAT",
                "MILVUS_UPSERT_BATCH", "128",
                "MILVUS_PRUNE_BATCH", "64"));
        cases.put("hugeSshDefaults", env(null, "HUGEGRAPH_SSH_HOST", "10.0.0.9", "MILVUS_SSH_HOST", "10.0.0.9"));
        cases.put("hugeSshPorts", env(null,
                "HUGEGRAPH_SSH_HOST", "10.0.0.9", "HUGEGRAPH_SSH_LISTEN_PORT", "28080",
                "MILVUS_SSH_HOST", "10.0.0.10", "MILVUS_SSH_LISTEN_PORT", "29531"));
        cases.put("hugeMissingMilvus", env(null, "HUGEGRAPH_DEPLOY_URL", "http://hg:8080"));
        cases.put("hugeMissingGraph", env(null, "MILVUS_URL", "http://mv:19530"));
        cases.put("hugeBlankOverrides", env(null,
                "HUGEGRAPH_DEPLOY_URL", "http://hg:8080/", "MILVUS_URL", "http://mv:19530/",
                "HUGEGRAPH_DEPLOY_GRAPH", "   ", "HUGEGRAPH_DEPLOY_GRAPHSPACE", "  ",
                "MILVUS_COLLECTION", "   ", "MILVUS_DB", "   "));
        cases.put("hugeZeroNumbers", env(null,
                "HUGEGRAPH_DEPLOY_URL", "http://hg:8080", "MILVUS_URL", "http://mv:19530",
                "MILVUS_DIM", "0", "MILVUS_UPSERT_BATCH", "abc", "MILVUS_PRUNE_BATCH", "0"));
        cases.put("both", env(merged(NEO4J_CREDS, HG_CREDS, MILVUS_CREDS),
                "NEO4J_DEPLOY_URL", "bolt://direct:7687",
                "HUGEGRAPH_DEPLOY_URL", "http://hg:8080",
                "MILVUS_URL", "http://mv:19530"));
        return cases;
    }

    /** dump 脚本 G 段里 {@code targetsSshHostOnly} 那组（与 Node 的 deploy-targets 路由测试同款）。 */
    static Map<String, String> sshHostOnlyEnv() {
        return env(null,
                "HUGEGRAPH_DEPLOY_GRAPH", "hugegraph",
                "HUGEGRAPH_DEPLOY_GRAPHSPACE", "DEFAULT",
                "HUGEGRAPH_SSH_HOST", "120.46.58.146",
                "MILVUS_SSH_HOST", "120.46.58.146",
                "MILVUS_COLLECTION", "graph_scene_text",
                "MILVUS_DIM", "1024");
    }

    /**
     * 拼一组环境变量。<b>键序刻意是「显式键在前、凭据在后」</b>：对应 dump 脚本里的
     * {@code Object.assign({...显式}, CREDS)}——golden 的 {@code env} 字段就是按这个序串化的，
     * 顺序错了整段逐字节比对会直接炸（这份顺序本身就是被钉住的契约之一）。
     */
    @SafeVarargs
    private static Map<String, String> env(Map<String, String> creds, String... keyValues) {
        Map<String, String> env = new LinkedHashMap<>();
        for (int index = 0; index + 1 < keyValues.length; index += 2) {
            env.put(keyValues[index], keyValues[index + 1]);
        }
        if (creds != null) {
            env.putAll(creds);
        }
        return env;
    }

    private static Map<String, String> ordered(String... keyValues) {
        return env(null, keyValues);
    }

    @SafeVarargs
    private static Map<String, String> merged(Map<String, String>... sources) {
        Map<String, String> result = new LinkedHashMap<>();
        for (Map<String, String> source : sources) {
            result.putAll(source);
        }
        return result;
    }

    // ── env → GraphBuilderProperties（默认值与 application.yml 对齐）──

    static GraphBuilderProperties properties(Map<String, String> env) {
        GraphBuilderProperties properties = new GraphBuilderProperties();
        GraphBuilderProperties.Deploy deploy = properties.getDeploy();

        GraphBuilderProperties.Deploy.Neo4j neo4j = deploy.getNeo4j();
        neo4j.setUrl(env.getOrDefault("NEO4J_DEPLOY_URL", ""));
        neo4j.setUsername(env.getOrDefault("NEO4J_DEPLOY_USER", "neo4j"));
        neo4j.setPassword(env.getOrDefault("NEO4J_DEPLOY_PASSWORD", ""));
        applySsh(neo4j.getSsh(), env, "NEO4J_SSH", 17687, 7687);

        GraphBuilderProperties.Deploy.HugeGraph hugegraph = deploy.getHugegraph();
        hugegraph.setUrl(env.getOrDefault("HUGEGRAPH_DEPLOY_URL", ""));
        hugegraph.setGraph(env.getOrDefault("HUGEGRAPH_DEPLOY_GRAPH", "hugegraph"));
        hugegraph.setGraphspace(env.getOrDefault("HUGEGRAPH_DEPLOY_GRAPHSPACE", "DEFAULT"));
        hugegraph.setUsername(env.getOrDefault("HUGEGRAPH_DEPLOY_USER", ""));
        hugegraph.setPassword(env.getOrDefault("HUGEGRAPH_DEPLOY_PASSWORD", ""));
        hugegraph.setApiStyle(env.getOrDefault("HUGEGRAPH_API_STYLE", "legacy"));
        applySsh(hugegraph.getSsh(), env, "HUGEGRAPH_SSH", 18080, 8080);

        GraphBuilderProperties.Deploy.Milvus milvus = deploy.getMilvus();
        milvus.setUrl(env.getOrDefault("MILVUS_URL", ""));
        milvus.setCollection(env.getOrDefault("MILVUS_COLLECTION", "graph_scene_text"));
        milvus.setDbName(env.getOrDefault("MILVUS_DB", ""));
        milvus.setIndexType(env.getOrDefault("MILVUS_INDEX", "HNSW"));
        milvus.setMetric(env.getOrDefault("MILVUS_METRIC", "COSINE"));
        milvus.setDimension(number(env.get("MILVUS_DIM"), 1024));
        milvus.setUpsertBatch(number(env.get("MILVUS_UPSERT_BATCH"), 500));
        milvus.setPruneBatch(number(env.get("MILVUS_PRUNE_BATCH"), 500));
        milvus.setToken(env.getOrDefault("MILVUS_TOKEN", ""));
        milvus.setUsername(env.getOrDefault("MILVUS_USER", ""));
        milvus.setPassword(env.getOrDefault("MILVUS_PASSWORD", ""));
        applySsh(milvus.getSsh(), env, "MILVUS_SSH", 19531, 19530);

        deploy.setSceneVectorGraphId(env.getOrDefault("SCENE_VECTOR_GRAPH_ID", ""));
        return properties;
    }

    private static void applySsh(GraphBuilderProperties.Deploy.SshTunnel ssh, Map<String, String> env,
                                 String prefix, int listenPort, int forwardPort) {
        ssh.setHost(env.getOrDefault(prefix + "_HOST", ""));
        ssh.setPort(number(env.get(prefix + "_PORT"), 22));
        ssh.setUsername(env.getOrDefault(prefix + "_USER", "root"));
        ssh.setPassword(env.getOrDefault(prefix + "_PASSWORD", ""));
        ssh.setKeyFile(env.getOrDefault(prefix + "_KEY_FILE", ""));
        ssh.setListenPort(number(env.get(prefix + "_LISTEN_PORT"), listenPort));
        ssh.setForwardHost(env.getOrDefault(prefix + "_FORWARD_HOST", "127.0.0.1"));
        ssh.setForwardPort(number(env.get(prefix + "_FORWARD_PORT"), forwardPort));
        // 只有 Neo4j 通道有这个开关；其余前缀在 env 里根本不存在，取到空串即「关」。
        ssh.setDebug(env.getOrDefault(prefix + "_DEBUG", ""));
    }

    /** {@code Number(x) || 默认}：非数字归一成 0，交给 {@link DeployTargets} 的回落分支处理。 */
    private static int number(String raw, int fallback) {
        if (raw == null || raw.trim().isEmpty()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException error) {
            return 0;
        }
    }

    static DeployTargets targets(Map<String, String> env) {
        return new DeployTargets(properties(env).getDeploy());
    }

    /**
     * 只带部署服务的控制器：{@code /deploy-targets} 与 {@code /deploy-progress} 都不碰资产存储，
     * 其余依赖给 null 正是为了钉住这一点（哪天真去读了，测试会 NPE 而不是悄悄通过）。
     */
    static OrgGraphController controller(DeployService deploy) {
        return new OrgGraphController(null, null, null, null, deploy, null, null);
    }

    static DeployService service(Map<String, String> env) {
        return new DeployService(targets(env), new DeployProgressRegistry());
    }
}
