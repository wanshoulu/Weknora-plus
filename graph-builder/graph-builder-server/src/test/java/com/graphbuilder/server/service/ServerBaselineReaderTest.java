package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 服务器基线回读（{@link ServerBaselineReader}，移植自 {@code routes/org-graph.js} 的
 * {@code readServerBaseline}）对 {@code parity/dump-deployer.js} F 段的对拍。
 *
 * <p>{@code remote}（Neo4j）通道另有三条非 golden 分支单测：opts 的键序与隧道地址覆盖、
 * 读取器缺席 / 抛错时的静默降级、以及「两条通道共用 {@code documentFromHugeGraph}」这条口径。
 *
 * <p>F 段刻意从 {@code GET /deploy-preview} 这一侧观察，而不是直接调 reader：
 * 「读不到基线」的语义（返回 null → 前端看到 {@code baseline:null} + 那句 hint）只有在路由面上
 * 才看得见，而 {@code hgClientCalls} 又把「打了哪几次 Gremlin、参数是什么」钉死。四段脚本覆盖
 * 还原基线的四条分支：
 * <ul>
 *   <li>{@code populated}：四类行齐全 → 还原出文档 + 素材，diff 里 {@code removed:2}；</li>
 *   <li>{@code emptyVertices}：{@code FunctionNode} 为空 → <b>直接 null</b>（库为空等于没有基线），
 *       即便 SceneText / Scene 有行也不看；</li>
 *   <li>{@code noSceneRows}：只有顶点与边 → 场景两层缺失时 diff 的 {@code vectors.removed} 归 0；</li>
 *   <li>{@code throws}：Gremlin 抛错 → 四次调用<b>全部发出</b>（Node 是 {@code Promise.all}，
 *       数组字面量先把四个请求都发起），首个失败被抛出，调用方 catch 成「无基线」。</li>
 * </ul>
 *
 * <p>{@code throws} 那一条正是本轮修掉的一个真实移植 bug：早先 Java 侧顺序读、第一次抛错就返回，
 * 只发出 1 次调用，与 Node 的 4 次不一致——真实环境里这会少打三条查询日志，也让「连接失败」与
 * 「库为空」在服务端日志上无法区分。
 */
@DisplayName("服务器基线回读：readServerBaseline 的四种服务器状态")
class ServerBaselineReaderTest {

    /** golden.baseline 的键序 == dump 脚本 baselineCase(...) 的调用顺序。 */
    private static final Map<String, Script> SCRIPTS = scripts();

    @TempDir
    Path workDir;

    @Test
    @DisplayName("F 段守卫：四段脚本的清单与顺序与 golden 一致")
    void scriptTableMatchesGolden() {
        DeployerRoutes.assertSectionSize("baseline", DeployerRoutes.BASELINE_CASES);
        assertThat(DeployerRoutes.caseNames("baseline")).isEqualTo(new ArrayList<>(SCRIPTS.keySet()));
    }

    @Test
    @DisplayName("4 段脚本：{targets,hgClientCalls,response} 与 golden 逐字节一致")
    void everyBaselineCaseMatchesGolden() {
        for (Map.Entry<String, Script> entry : SCRIPTS.entrySet()) {
            String caseName = entry.getKey();
            ObjectNode expected = DeployerRoutes.baselineCase(caseName);
            assertThat(Json.stringify(run(caseName, entry.getValue())))
                    .as("golden.baseline.%s", caseName)
                    .isEqualTo(Json.stringify(expected));
            DeployerRoutes.markCovered("baseline", caseName);
        }
    }

    @Test
    @DisplayName("非 golden：未知 targetId 一律 null，且一个客户端都不建")
    void unknownTargetReadsNothing() {
        DeployerRoutes.Harness harness = DeployerRoutes.harness(workDir.resolve("unknown"),
                new LinkedHashMap<>());
        ServerBaselineReader reader = reader(harness);
        assertThat(reader.read("nope", "asset-a", null)).isNull();
        assertThat(reader.read(null, "asset-a", null)).isNull();
        assertThat(reader.read("", "asset-a", null)).isNull();
        assertThat(harness.baseline.calls).isEmpty();
    }

    @Test
    @DisplayName("非 golden：remote 通道在目标未配置 / 隧道不可用 / 未装配读取器时静默 null")
    void neo4jChannelDegradesSilentlyWhenUnreachable() {
        // 目标没有 uri → null（Node: if (!t || !t.uri) return null）
        DeployerRoutes.Harness bare = DeployerRoutes.harness(workDir.resolve("bare"),
                new LinkedHashMap<>());
        assertThat(reader(bare).read(DeployTargets.REMOTE, "asset-a", null)).isNull();
        assertThat(bare.baseline.neo4jCalls).isEmpty();

        // 目标有 uri 但宿主没装配 Neo4j 读取器（4 参构造器）→ 同样静默 null，不抛
        DeployerRoutes.Harness ready = DeployerRoutes.harness(workDir.resolve("ready"),
                DeployerRoutes.deployEnvOk());
        ServerBaselineReader withoutNeo4j = new ServerBaselineReader(ready.properties.getDeploy(),
                ready.targets, ready.tunnels, ready.baseline);
        assertThat(withoutNeo4j.read(DeployTargets.REMOTE, "asset-a", null)).isNull();
        assertThat(ready.baseline.neo4jCalls).isEmpty();

        // 读取器抛错时**不在 reader 里兜**：与 Node 一致，由两个调用方 catch 成「无基线」
        // （路由面观察不到异常，见 E 段 previewRemoteBaselineFails / Empty 两条 golden）
        ready.baseline.neo4jThrows = true;
        assertThatThrownBy(() -> reader(ready).read(DeployTargets.REMOTE, "asset-a", null))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Neo4j 基线读取未移植");
    }

    @Test
    @DisplayName("非 golden：readGraphState 的 opts 键序是 uri,user,password,graphId，且 uri 用隧道地址")
    void neo4jOptsMatchNodeShape() {
        DeployerRoutes.Harness harness = DeployerRoutes.harness(workDir.resolve("opts"),
                DeployerRoutes.deployEnvOk());
        harness.baseline.neo4jEmpty();
        assertThat(reader(harness).read(DeployTargets.REMOTE, "org/custom/asset-a/v1", null)).isNull();
        assertThat(harness.baseline.neo4jCalls).containsExactly(
                "{\"uri\":\"bolt://golden-neo4j:7687\",\"user\":\"golden-user\","
                        + "\"password\":\"golden-password\",\"graphId\":\"org/custom/asset-a/v1\"}");
    }

    @Test
    @DisplayName("非 golden：Neo4j 读到数据时与 HugeGraph 共用同一个还原适配器")
    void neo4jStateRestoresBaseline() {
        DeployerRoutes.Harness harness = DeployerRoutes.harness(workDir.resolve("state"),
                DeployerRoutes.deployEnvOk());
        harness.baseline.neo4jPopulated();
        ObjectNode baseline = reader(harness).read(DeployTargets.REMOTE, "asset-a", null);
        assertThat(baseline).isNotNull();
        assertThat(Json.stringify(baseline.get("document")))
                .as("两条通道还原出的基线文档必须逐字节相同")
                .isEqualTo(Json.stringify(hgBaseline(harness).get("document")));
        assertThat(Json.stringify(baseline.get("materials")))
                .isEqualTo(Json.stringify(hgBaseline(harness).get("materials")));
    }

    @Test
    @DisplayName("非 golden：ctx.manifestKey 透传给 readGraphState，manifestPayload 原样带出")
    void manifestPayloadTravelsWithBaselineConnection() {
        DeployerRoutes.Harness harness = DeployerRoutes.harness(workDir.resolve("manifest"),
                DeployerRoutes.deployEnvOk());
        harness.baseline.neo4jPopulated();
        harness.baseline.neo4jState.set("manifestPayload", Json.read("{\"key\":\"g1\"}"));

        ObjectNode baseline = reader(harness).read(DeployTargets.REMOTE, "asset-a",
                ServerBaselineReader.Context.of("bolt://tunnel:7687", "g1"));

        // metaKey 追加在 graphId 之后（Node opts 的字面量顺序）
        assertThat(harness.baseline.neo4jCalls).containsExactly(
                "{\"uri\":\"bolt://golden-neo4j:7687\",\"user\":\"golden-user\","
                        + "\"password\":\"golden-password\",\"graphId\":\"asset-a\",\"metaKey\":\"g1\"}");
        assertThat(Json.stringify(baseline.get("manifestPayload"))).isEqualTo("{\"key\":\"g1\"}");
    }

    private static ObjectNode hgBaseline(DeployerRoutes.Harness harness) {
        harness.baseline.populated();
        return reader(harness).read(DeployTargets.HG_REMOTE, "asset-a", null);
    }

    @Test
    @DisplayName("非 golden：ctx.hugegraphUrl（隧道地址）优先于配置里的直连地址")
    void tunnelUrlWinsOverConfiguredUrl() {
        DeployerRoutes.Harness harness = DeployerRoutes.harness(workDir.resolve("tunnel"),
                DeployerRoutes.deployEnvOk());
        harness.baseline.populated();
        ObjectNode baseline = reader(harness).read(DeployTargets.HG_REMOTE, "asset-a",
                new ServerBaselineReader.Context("http://127.0.0.1:18080", null, null));
        assertThat(baseline).isNotNull();
        assertThat(harness.baseline.calls.get(0)).contains("\"url\":\"http://127.0.0.1:18080\"");
    }

    @Test
    @DisplayName("非 golden：读边的标签白名单是常量，顺序即 Gremlin union 的顺序")
    void edgeLabelWhitelistIsStable() {
        assertThat(ServerBaselineReader.BASELINE_EDGE_LABELS)
                .containsExactly("HAS_CHILD", "SAME_AS", "CONFUSABLE_WITH", "HAS_SCENE");
        assertThat(ServerBaselineReader.BASELINE_VERTEX_LABELS)
                .containsExactly("FunctionNode", "SceneText", "Scene");
    }

    @AfterAll
    static void coverage() {
        DeployerRoutes.assertSectionCovered("baseline");
    }

    // ── 跑批 ──

    private ObjectNode run(String caseName, Script script) {
        Path caseDir = workDir.resolve(caseName);
        DeployerRoutes.Harness harness = DeployerRoutes.harness(caseDir, DeployerRoutes.deployEnvOk());
        script.apply(harness.baseline);
        ObjectNode expected = DeployerRoutes.baselineCase(caseName);
        String targets = expected.get("targets").asText();
        DeployerRoutes.Call response = DeployerRoutes.call(harness, "GET",
                "/api/org-graph/deploy-preview?asset=" + DeployerRoutes.ASSET_ID
                        + "&version=org-graph-v1&targets=" + targets, null);

        ObjectNode record = Json.obj();
        record.put("targets", targets);
        ArrayNode calls = Json.arr();
        for (String call : harness.baseline.calls) {
            calls.add(Json.read(call));
        }
        record.set("hgClientCalls", calls);
        record.set("response", DeployerRoutes.routeRecord(response.status(), response.envelope(), caseDir));
        return record;
    }

    /** 直接给 reader（不经过路由），供非 golden 的分支单测使用。 */
    private static ServerBaselineReader reader(DeployerRoutes.Harness harness) {
        return new ServerBaselineReader(harness.properties.getDeploy(), harness.targets, harness.tunnels,
                harness.baseline, harness.baseline.neo4jReader());
    }

    // ── 四段脚本（== dump 脚本 baselineCase 的第二个实参）──

    private interface Script {
        void apply(DeployerRoutes.ScriptedBaseline baseline);
    }

    private static Map<String, Script> scripts() {
        Map<String, Script> map = new LinkedHashMap<>();
        map.put("populated", baseline -> baseline.populated());
        map.put("emptyVertices", baseline -> {
            ObjectNode script = Json.obj();
            script.set("vertices", Json.arr());
            script.set("edges", Json.arr());
            script.set("SceneText", DeployerRoutes.baselineSceneTexts());
            script.set("Scene", DeployerRoutes.baselineScenes());
            baseline.script = script;
            baseline.error = null;
        });
        map.put("noSceneRows", baseline -> {
            ObjectNode script = Json.obj();
            script.set("vertices", DeployerRoutes.baselineVertices());
            script.set("edges", DeployerRoutes.baselineEdges());
            baseline.script = script;
            baseline.error = null;
        });
        map.put("throws", baseline -> baseline.throwing("HTTP 503"));
        return Collections.unmodifiableMap(map);
    }
}
