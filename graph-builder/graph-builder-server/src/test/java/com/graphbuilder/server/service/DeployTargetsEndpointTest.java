package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.server.config.GraphBuilderProperties;
import com.graphbuilder.server.web.OrgGraphController;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 部署目标解析（{@link DeployTargets}）与 {@code GET /api/org-graph/deploy-targets} 路由面，
 * 逐场景对齐 {@code parity/dump-deploy.js} G 段在 Node 版 {@code tools/graph-deployer.js} +
 * {@code routes/org-graph.js} 上实跑产出的 golden。
 *
 * <p>两侧的配置来源不同：Node 直接读 {@code process.env}，Java 读
 * {@link GraphBuilderProperties.Deploy}（由 {@code application.yml} 绑定同名环境变量）。
 * 因此 {@link DeployRoutes#properties} 那份「env → properties」翻译表本身就是被钉住的契约——
 * {@link #everyEnvCaseMatchesGolden} 把整段七键对象（含 {@code env} 的<b>键序</b>）做逐字节比对，
 * yml 默认值写错、翻译表漏键、键序漂移都会在这里炸。
 *
 * <p>{@link #routeScenariosMatchGolden} 刻意用 {@link DeployRoutes#controller} 构造只带部署服务的
 * 控制器（其余四个依赖是 null）：{@code /deploy-targets} 不该碰资产存储，真去读了会 NPE 而不是悄悄通过。
 */
@DisplayName("部署目标解析与 GET /deploy-targets")
class DeployTargetsEndpointTest {

    /** 路由面场景 → 该场景使用的环境变量组合（与 dump-deploy.js G 段的 route(...) 调用一一对应）。 */
    private static final Map<String, String> ROUTE_ENV_CASE = routeEnvCases();

    private static Map<String, String> routeEnvCases() {
        Map<String, String> cases = new LinkedHashMap<>();
        cases.put("targetsNothing", "nothing");
        cases.put("targetsNeo4jDirect", "neo4jDirect");
        cases.put("targetsNeo4jSsh", "neo4jSsh");
        cases.put("targetsHugeSshDefaults", "hugeSshDefaults");
        cases.put("targetsHugeMissingMilvus", "hugeMissingMilvus");
        cases.put("targetsBoth", "both");
        return cases;
    }

    // ── 整段对拍 ──

    @Test
    @DisplayName("17 组环境变量组合：{env,info,available,remote,hgRemote,unknownId,meta} 与 golden 逐字节一致")
    void everyEnvCaseMatchesGolden() {
        // 空表会让 forEach 静默通过，所以先把「表本身齐不齐」钉住
        assertThat(DeployRoutes.envCases()).hasSize(17);
        assertThat(DeployRoutes.golden().path("targets").size()).isEqualTo(17);
        DeployRoutes.envCases().forEach((name, env) -> {
            DeployTargets targets = DeployRoutes.targets(env);
            assertThat(Json.write(aggregate(targets, env)))
                    .as("golden.targets.%s", name)
                    .isEqualTo(DeployRoutes.targetCaseText(name));
        });
    }

    @Test
    @DisplayName("application.yml 的默认值 == 「什么都没配」那组 env（默认值漂移会在这里暴露）")
    void ymlDefaultsMatchTheNothingCase() {
        DeployTargets targets = new DeployTargets(new GraphBuilderProperties().getDeploy());
        assertThat(Json.write(aggregate(targets, Map.of())))
                .as("golden.targets.nothing")
                .isEqualTo(DeployRoutes.targetCaseText("nothing"));
    }

    @Test
    @DisplayName("DEPLOY_TARGET_META 是常量：键序 remote/hg-remote，与 env 无关")
    void metaIsConstant() {
        ObjectNode meta = meta();
        assertThat(Json.write(fieldNames(meta))).isEqualTo("[\"remote\",\"hg-remote\"]");
        DeployRoutes.envCases().forEach((name, env) ->
                assertThat(DeployRoutes.targetCase(name).get("meta"))
                        .as("golden.targets.%s.meta", name)
                        .isEqualTo(meta));
    }

    // ── 连接地址解析 ──

    @Test
    @DisplayName("什么都没配：两个目标都不可用，info 里 available 全 false")
    void nothingConfigured() {
        DeployTargets targets = DeployRoutes.targets(envCase("nothing"));
        assertThat(targets.targetFromEnv(DeployTargets.REMOTE)).isNull();
        assertThat(targets.targetFromEnv(DeployTargets.HG_REMOTE)).isNull();
        assertThat(targets.availableTargets()).isEmpty();
        assertThat(targets.deployTargetsInfo().get(0).get("available").asBoolean()).isFalse();
        assertThat(targets.deployTargetsInfo().get(1).get("available").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("直连 URL 去首尾空白与尾部斜杠：'  bolt://10.0.0.1:7687//  ' → bolt://10.0.0.1:7687")
    void directUrlIsTrimmedAndUnslashed() {
        assertThat(target(envCase("neo4jDirect"), DeployTargets.REMOTE).get("uri").asText())
                .isEqualTo("bolt://10.0.0.1:7687");
        ObjectNode huge = target(envCase("hugeBlankOverrides"), DeployTargets.HG_REMOTE);
        assertThat(huge.get("url").asText()).isEqualTo("http://hg:8080");
        assertThat(huge.get("vector").get("url").asText()).isEqualTo("http://mv:19530");
    }

    @Test
    @DisplayName("直连与 SSH 同时配：直连优先（Node 是 directUrl() || 隧道地址）")
    void directUrlWinsOverSshTunnel() {
        assertThat(target(envCase("neo4jDirectWins"), DeployTargets.REMOTE).get("uri").asText())
                .isEqualTo("bolt://direct:7687");
    }

    @Test
    @DisplayName("只配 SSH 主机：回落到隧道监听地址 bolt://127.0.0.1:<listenPort>")
    void sshListenPortFallback() {
        assertThat(uriOf("neo4jSsh")).isEqualTo("bolt://127.0.0.1:17999");
        assertThat(uriOf("neo4jSshDefaultPort")).isEqualTo("bolt://127.0.0.1:17687");
        // Number('abc') = NaN、Number('0') = 0，两者都 falsy → 回落默认端口
        assertThat(uriOf("neo4jSshBadPort")).isEqualTo("bolt://127.0.0.1:17687");
        assertThat(uriOf("neo4jSshZeroPort")).isEqualTo("bolt://127.0.0.1:17687");
    }

    @Test
    @DisplayName("SSH 主机是纯空白：等于没配（判定用 trim 后的值）")
    void blankSshHostMeansUnconfigured() {
        DeployTargets targets = DeployRoutes.targets(envCase("neo4jBlankHost"));
        assertThat(targets.targetFromEnv(DeployTargets.REMOTE)).isNull();
        assertThat(targets.availableTargets()).isEmpty();
    }

    @Test
    @DisplayName("HugeGraph + Milvus 双隧道：各自回落 18080 / 19531，显式端口则照用")
    void hugeGraphSshPorts() {
        ObjectNode defaults = target(envCase("hugeSshDefaults"), DeployTargets.HG_REMOTE);
        assertThat(defaults.get("url").asText()).isEqualTo("http://127.0.0.1:18080");
        assertThat(defaults.get("vector").get("url").asText()).isEqualTo("http://127.0.0.1:19531");

        ObjectNode explicit = target(envCase("hugeSshPorts"), DeployTargets.HG_REMOTE);
        assertThat(explicit.get("url").asText()).isEqualTo("http://127.0.0.1:28080");
        assertThat(explicit.get("vector").get("url").asText()).isEqualTo("http://127.0.0.1:29531");
    }

    @Test
    @DisplayName("hg-remote 要求两侧都解析得出地址：缺 Milvus 或缺 HugeGraph 都整体不可用")
    void hugeGraphTargetNeedsBothSides() {
        assertThat(DeployRoutes.targets(envCase("hugeMissingMilvus")).targetFromEnv(DeployTargets.HG_REMOTE))
                .as("只配 HUGEGRAPH_DEPLOY_URL").isNull();
        assertThat(DeployRoutes.targets(envCase("hugeMissingGraph")).targetFromEnv(DeployTargets.HG_REMOTE))
                .as("只配 MILVUS_URL").isNull();
        assertThat(DeployRoutes.targets(envCase("hugeMissingMilvus")).availableTargets()).isEmpty();
    }

    // ── 凭据与数值回落 ──

    @Test
    @DisplayName("凭据回落：Neo4j user 缺省 'neo4j'、password 缺省空串；HugeGraph/Milvus 三个凭据都缺省空串")
    void credentialFallbacks() {
        ObjectNode noCreds = target(envCase("neo4jDirectNoCreds"), DeployTargets.REMOTE);
        assertThat(noCreds.get("user").asText()).isEqualTo("neo4j");
        assertThat(noCreds.get("password").asText()).isEmpty();

        ObjectNode withCreds = target(envCase("neo4jSsh"), DeployTargets.REMOTE);
        assertThat(withCreds.get("user").asText()).isEqualTo("golden-user");
        assertThat(withCreds.get("password").asText()).isEqualTo("golden-password");

        JsonNode vector = target(envCase("hugeSshDefaults"), DeployTargets.HG_REMOTE).get("vector");
        assertThat(vector.get("token").asText()).isEmpty();
        assertThat(vector.get("user").asText()).isEmpty();
        assertThat(vector.get("password").asText()).isEmpty();
        // MILVUS_USER（不是 MILVUS_USERNAME）映射到 vector.user
        assertThat(target(envCase("hugeDirect"), DeployTargets.HG_REMOTE).get("vector").get("user").asText())
                .isEqualTo("mv-user");
    }

    @Test
    @DisplayName("字符串型配置：空白覆盖值 trim 后为空 → 回落默认；非空则原样透出（apiStyle 可被改成 modern）")
    void stringOverridesAndFallbacks() {
        ObjectNode overridden = target(envCase("hugeDirect"), DeployTargets.HG_REMOTE);
        assertThat(overridden.get("graphName").asText()).isEqualTo("mygraph");
        assertThat(overridden.get("graphspace").asText()).isEqualTo("myspace");
        assertThat(overridden.get("apiStyle").asText()).isEqualTo("modern");
        assertThat(overridden.get("vector").get("dbName").asText()).isEqualTo("mydb");
        assertThat(overridden.get("vector").get("collection").asText()).isEqualTo("my_coll");

        ObjectNode blank = target(envCase("hugeBlankOverrides"), DeployTargets.HG_REMOTE);
        assertThat(blank.get("graphName").asText()).isEqualTo("hugegraph");
        assertThat(blank.get("graphspace").asText()).isEqualTo("DEFAULT");
        assertThat(blank.get("apiStyle").asText()).isEqualTo("legacy");
        assertThat(blank.get("vector").get("collection").asText()).isEqualTo("graph_scene_text");
        assertThat(blank.get("vector").get("dbName").asText()).isEmpty();
    }

    @Test
    @DisplayName("数值型配置：0 与非数字都 falsy → 回落默认；dim/metric/indexType/两个 batch 全可覆盖")
    void numericOverridesAndFallbacks() {
        JsonNode overridden = target(envCase("hugeDirect"), DeployTargets.HG_REMOTE).get("vector");
        assertThat(overridden.get("dim").asInt()).isEqualTo(768);
        assertThat(overridden.get("metric").asText()).isEqualTo("L2");
        assertThat(overridden.get("indexType").asText()).isEqualTo("IVF_FLAT");
        assertThat(overridden.get("upsertBatch").asInt()).isEqualTo(128);
        assertThat(overridden.get("pruneBatch").asInt()).isEqualTo(64);

        JsonNode fallback = target(envCase("hugeZeroNumbers"), DeployTargets.HG_REMOTE).get("vector");
        assertThat(fallback.get("dim").asInt()).as("MILVUS_DIM=0").isEqualTo(1024);
        assertThat(fallback.get("upsertBatch").asInt()).as("MILVUS_UPSERT_BATCH=abc").isEqualTo(500);
        assertThat(fallback.get("pruneBatch").asInt()).as("MILVUS_PRUNE_BATCH=0").isEqualTo(500);
        assertThat(fallback.get("metric").asText()).isEqualTo("COSINE");
        assertThat(fallback.get("indexType").asText()).isEqualTo("HNSW");
    }

    @Test
    @DisplayName("availableTargets：顺序固定为 [remote, hg-remote]，不随配置出现的先后变化")
    void availableTargetsOrderIsFixed() {
        assertThat(DeployRoutes.targets(envCase("both")).availableTargets())
                .containsExactly(DeployTargets.REMOTE, DeployTargets.HG_REMOTE);
        assertThat(DeployRoutes.targets(envCase("hugeSshDefaults")).availableTargets())
                .containsExactly(DeployTargets.HG_REMOTE);
    }

    @Test
    @DisplayName("未知目标 id 一律 null（Node 的 targetFromEnv 走到末尾的 return null）")
    void unknownTargetIdIsNull() {
        DeployTargets targets = DeployRoutes.targets(envCase("both"));
        assertThat(targets.targetFromEnv("nope")).isNull();
        assertThat(targets.targetFromEnv("")).isNull();
        assertThat(targets.targetFromEnv(null)).isNull();
        assertThat(targets.targetFromEnv("REMOTE")).as("id 大小写敏感").isNull();
    }

    // ── 路由面 ──

    @Test
    @DisplayName("GET /deploy-targets：7 个场景的 status / envelopeKeys / data 与 golden 逐字节一致")
    void routeScenariosMatchGolden() {
        assertThat(ROUTE_ENV_CASE).hasSize(6);
        ROUTE_ENV_CASE.forEach((scenario, envCase) -> assertRoute(scenario, envCase(envCase)));
        // 与 tests/org-graph-deploy-targets.test.js 同款组合：只配 SSH 主机也算可用
        assertRoute("targetsSshHostOnly", DeployRoutes.sshHostOnlyEnv());
    }

    @Test
    @DisplayName("GET /deploy-targets 的 data 只含展示字段，任何连接密钥都不外泄")
    void routeDataLeaksNoCredentials() {
        ObjectNode envelope = DeployRoutes.controller(DeployRoutes.service(envCase("both"))).deployTargets();
        String data = Json.write(envelope.get("data"));
        assertThat(data).doesNotContain("golden-password", "hg-password", "mv-token", "bolt://", "http://");
        assertThat(Json.write(fieldNames(envelope.get("data").get("targets").get(0))))
                .isEqualTo("[\"id\",\"label\",\"backend\",\"vector\",\"available\"]");
    }

    // ── 断言与小工具 ──

    private static void assertRoute(String scenario, Map<String, String> env) {
        ObjectNode golden = DeployRoutes.route(scenario);
        assertThat(golden.get("method").asText()).isEqualTo("GET");
        assertThat(golden.get("url").asText()).isEqualTo("/api/org-graph/deploy-targets");
        assertThat(golden.get("status").asInt()).isEqualTo(200);
        assertThat(DeployRoutes.routeError(scenario)).as("%s 不该有 error", scenario).isNull();
        // golden 记录的 env 必须与本次喂给 Java 的 env 完全一致（含键序），否则对拍没有意义
        assertThat(env).as("golden.routes.%s.env", scenario)
                .containsExactlyEntriesOf(DeployRoutes.routeEnv(scenario));

        OrgGraphController controller = DeployRoutes.controller(DeployRoutes.service(env));
        ObjectNode envelope = controller.deployTargets();
        assertThat(Json.write(fieldNames(envelope))).as("%s envelopeKeys", scenario)
                .isEqualTo(DeployRoutes.routeEnvelopeKeys(scenario));
        assertThat(Json.write(envelope.get("data"))).as("golden.routes.%s.data", scenario)
                .isEqualTo(DeployRoutes.routeData(scenario));
    }

    /** 与 dump-deploy.js G 段同构：把 Java 侧的解析结果拼成 golden 那个七键对象。 */
    private static ObjectNode aggregate(DeployTargets targets, Map<String, String> env) {
        ObjectNode aggregate = Json.obj();
        ObjectNode envNode = Json.obj();
        env.forEach(envNode::put);
        aggregate.set("env", envNode);
        aggregate.set("info", targets.deployTargetsInfo());
        ArrayNode available = Json.arr();
        targets.availableTargets().forEach(available::add);
        aggregate.set("available", available);
        setOrNull(aggregate, "remote", targets.targetFromEnv(DeployTargets.REMOTE));
        setOrNull(aggregate, "hgRemote", targets.targetFromEnv(DeployTargets.HG_REMOTE));
        assertThat(targets.targetFromEnv("nope")).as("未知目标 id 应解析为 null").isNull();
        aggregate.putNull("unknownId");
        aggregate.set("meta", meta());
        return aggregate;
    }

    private static void setOrNull(ObjectNode target, String field, ObjectNode value) {
        if (value == null) {
            target.putNull(field);
        } else {
            target.set(field, value);
        }
    }

    private static ObjectNode meta() {
        ObjectNode meta = Json.obj();
        DeployTargets.DEPLOY_TARGET_META.forEach((id, item) -> {
            ObjectNode node = Json.obj();
            node.put("label", item.label());
            node.put("backend", item.backend());
            node.put("vector", item.vector());
            meta.set(id, node);
        });
        return meta;
    }

    private static ArrayNode fieldNames(JsonNode envelope) {
        ArrayNode keys = Json.arr();
        envelope.fieldNames().forEachRemaining(keys::add);
        return keys;
    }

    private static Map<String, String> envCase(String name) {
        Map<String, String> env = DeployRoutes.envCases().get(name);
        assertThat(env).as("DeployRoutes.envCases().%s", name).isNotNull();
        return env;
    }

    private static ObjectNode target(Map<String, String> env, String id) {
        ObjectNode target = DeployRoutes.targets(env).targetFromEnv(id);
        assertThat(target).as("targetFromEnv(%s) 应解析出目标", id).isNotNull();
        return target;
    }

    private static String uriOf(String envCase) {
        return target(envCase(envCase), DeployTargets.REMOTE).get("uri").asText();
    }

}
