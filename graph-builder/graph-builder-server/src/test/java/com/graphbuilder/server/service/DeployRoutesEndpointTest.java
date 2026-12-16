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
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code POST /api/org-graph/deploy-graph} 与 {@code GET /api/org-graph/deploy-preview}
 * 两个写端点对 {@code parity/dump-deployer.js} E 段的对拍。
 *
 * <p>E 段与 D 段互补：D 段把编排换成脚本、只测进度状态机；E 段跑<b>真编排</b>
 * （{@code GraphDeployer} + 假后端 + 假向量库 + 假 embedder），测的是路由层的整条校验链与
 * 落盘副作用。43 个用例覆盖：
 * <ul>
 *   <li>POST 23 例：资产 / 版本 / mode / targets 的校验顺序（顺序即错误优先级）、三条隧道各自的
 *       502、happy path（单目标与双目标）、graphId 覆盖、增量三态（无基线 / 有基线 / 基线读取抛错）、
 *       后端写入失败；</li>
 *   <li>GET 20 例：预演<b>不校验目标可用性</b>（未知 target 照常出现在结果里、基线为 null）、
 *       targets 的 trim 与空串回落、服务器基线的四种读法、已部署元信息、graphId 覆盖。</li>
 * </ul>
 *
 * <p>每个用例的记录形状是 {@code {method, url, env, body, randomCalls, response, manifest,
 * hgClientCalls}}：{@code response} 钉 HTTP 状态 + 响应壳 + data/error 的<b>逐字节内容</b>，
 * {@code manifest} 钉 {@code deployedVersions} 与最后一条审计（含 backends / vectorProviders /
 * results），{@code hgClientCalls} 钉基线回读打了哪些 Gremlin。
 *
 * <p><b>Neo4j 基线的三态</b>：{@code previewRemoteBaselineFails}（{@code readGraphState} 抛错）、
 * {@code previewRemoteBaselineEmpty}（读到四个空数组）、{@code previewRemoteBaselineOk_DEFERRED_2C2b2b}
 * （读到数据 → 还原出基线文档并算出 diff）。前两条在 Node 侧响应<b>完全一致</b>，
 * 正好证明「读失败」与「读到空」可观察等价——调用方一律 catch / 收敛成「无基线 → 全量」。
 *
 * <p>第三条的键名带 {@code _DEFERRED_2C2b2b} 后缀是<b>历史遗留</b>：这份 golden 是 2C-2c 轮
 * 生成的，当时 Java 侧还读不出 Neo4j 基线，只能登记延期。批次 2C-2b-2b 已把它接通，
 * 但改键名会动 golden 字节（也就动 md5），因此沿用原名，只在 {@link #NEO4J_BASELINE_OK}
 * 的注释里说明。
 */
@DisplayName("POST /deploy-graph 与 GET /deploy-preview 的路由错误矩阵")
class DeployRoutesEndpointTest {

    /** golden.routes 的键序 == dump 脚本 routeCase(...) 的调用顺序。 */
    private static final Map<String, Setup> SETUPS = setups();

    /** golden 里的历史键名（见类注释）：这条现在是真的在对拍 Neo4j 基线，不再延期。 */
    private static final String NEO4J_BASELINE_OK = "previewRemoteBaselineOk_DEFERRED_2C2b2b";

    @TempDir
    Path workDir;

    @Test
    @DisplayName("E 段守卫：43 个用例的清单与顺序与 golden 一致，SETUPS 表不多不少")
    void setupTableMatchesGolden() {
        DeployerRoutes.assertSectionSize("routes", DeployerRoutes.ROUTE_CASES);
        assertThat(DeployerRoutes.caseNames("routes")).isEqualTo(new ArrayList<>(SETUPS.keySet()));
        assertThat(SETUPS).as("SETUPS 表").hasSize(DeployerRoutes.ROUTE_CASES);
    }

    @Test
    @DisplayName("23 个 POST 用例：response / manifest / hgClientCalls 与 golden 逐字节一致")
    void postDeployGraphMatchesGolden() {
        runGroup("POST");
    }

    @Test
    @DisplayName("20 个 GET 用例：预演不校验目标可用性，基线四态与 diff 与 golden 逐字节一致")
    void getDeployPreviewMatchesGolden() {
        runGroup("GET");
    }

    @AfterAll
    static void coverage() {
        DeployerRoutes.assertSectionCovered("routes");
    }

    // ── 跑批 ──

    private void runGroup(String method) {
        int seen = 0;
        for (Map.Entry<String, Setup> entry : SETUPS.entrySet()) {
            String caseName = entry.getKey();
            ObjectNode goldenCase = DeployerRoutes.routeCase(caseName);
            if (!method.equals(goldenCase.get("method").asText())) {
                continue;
            }
            seen += 1;
            Setup setup = entry.getValue();
            assertThat(Json.stringify(run(caseName, goldenCase, setup)))
                    .as("golden.routes.%s", caseName)
                    .isEqualTo(Json.stringify(goldenCase));
            DeployerRoutes.markCovered("routes", caseName);
        }
        assertThat(seen).as("%s 用例数", method).isEqualTo("POST".equals(method) ? 23 : 20);
    }

    private ObjectNode run(String caseName, ObjectNode goldenCase, Setup setup) {
        Path caseDir = workDir.resolve(caseName);
        Map<String, String> env = DeployerRoutes.envOf(Json.read(goldenCase.get("env").asText()), caseDir);
        DeployerRoutes.Harness harness = DeployerRoutes.harness(caseDir, env);
        applyBaseline(harness, setup);
        if (setup.backendFails()) {
            harness.backendScript.failure = DeployerRoutes.failureWithSummary("闭合校验失败",
                    Json.read("{\"backend\":\"hugegraph\",\"closure\":{\"ok\":false}}"));
        }
        if (setup.race()) {
            // 必须在 harness 构造（含 reconcileManifests）之后把版本塞回去，才能复现「校准后文件才消失」
            DeployerRoutes.reAddVersion(caseDir, "org-graph-v9", "org-graph-v9.json");
        }

        String method = goldenCase.get("method").asText();
        String url = goldenCase.get("url").asText();
        boolean hasBody = !goldenCase.get("body").isNull();
        ObjectNode body = hasBody ? (ObjectNode) Json.read(goldenCase.get("body").asText()) : null;
        DeployerRoutes.Call response = DeployerRoutes.call(harness, method, url, body);

        ObjectNode record = Json.obj();
        record.put("method", method);
        record.put("url", url);
        record.put("env", goldenCase.get("env").asText());
        if (hasBody) {
            record.put("body", goldenCase.get("body").asText());
        } else {
            record.putNull("body");
        }
        record.put("randomCalls", harness.randomCalls.get());
        record.set("response", DeployerRoutes.routeRecord(response.status(), response.envelope(), caseDir));
        record.put("manifest", Json.stringify(harness.manifestAfter()));
        ArrayNode calls = Json.arr();
        for (String call : harness.baseline.calls) {
            calls.add(Json.read(call));
        }
        record.set("hgClientCalls", calls);
        return record;
    }

    private static void applyBaseline(DeployerRoutes.Harness harness, Setup setup) {
        switch (setup.baseline()) {
            case EMPTY -> harness.baseline.reset();
            case POPULATED -> harness.baseline.populated();
            default -> harness.baseline.throwing(setup.baseline().error());
        }
        // dump 脚本里 neoStateScript 与 hgClientScript 是两条独立的累积赋值，这里也分开拨
        switch (setup.neo4j()) {
            case EMPTY -> harness.baseline.neo4jEmpty();
            case POPULATED -> harness.baseline.neo4jPopulated();
            case THROWS -> harness.baseline.neo4jThrows = true;
        }
    }

    // ── 逐用例状态表（== dump 脚本里对 hgClientScript / backendScript 的累积赋值）──

    /**
     * 假基线源的四种状态。{@code GREMLIN_FAILS} 与 {@code REFUSED} 的文案不同是因为 dump 脚本
     * 在部署段与预演段各写了一句，两句都会原样出现在日志里（响应体里没有），照抄以免混淆。
     */
    private enum Baseline {
        EMPTY,
        POPULATED,
        GREMLIN_FAILS("Gremlin 查询失败"),
        REFUSED("连接被拒绝");

        private final String error;

        Baseline() {
            this(null);
        }

        Baseline(String error) {
            this.error = error;
        }

        String error() {
            return error;
        }
    }

    /** 假 Neo4j 基线源（{@code readGraphState}）的三种状态，== dump 脚本对 {@code neoStateScript} 的赋值。 */
    private enum Neo4jState {
        THROWS,
        EMPTY,
        POPULATED
    }

    /**
     * @param baseline     假 HugeGraph 基线源的状态
     * @param neo4j        假 Neo4j 基线源的状态（只有 {@code targets=remote} 的用例拨得动它）
     * @param backendFails 后端写入是否抛带 summary 的错
     * @param race         是否复现「校准之后版本文件才消失」的竞态
     */
    private record Setup(Baseline baseline, Neo4jState neo4j, boolean backendFails, boolean race) {
    }

    private static Setup plain() {
        return new Setup(Baseline.EMPTY, Neo4jState.THROWS, false, false);
    }

    private static Setup populated() {
        return new Setup(Baseline.POPULATED, Neo4jState.THROWS, false, false);
    }

    private static Setup baselineThrows(Baseline baseline) {
        return new Setup(baseline, Neo4jState.THROWS, false, false);
    }

    private static Setup race() {
        return new Setup(Baseline.EMPTY, Neo4jState.THROWS, false, true);
    }

    private static Setup backendFails() {
        return new Setup(Baseline.GREMLIN_FAILS, Neo4jState.THROWS, true, false);
    }

    private static Setup neo4j(Neo4jState state) {
        return new Setup(Baseline.EMPTY, state, false, false);
    }

    private static Map<String, Setup> setups() {
        Map<String, Setup> map = new LinkedHashMap<>();
        // POST：校验链（资产 → manifest → 版本名 → 版本条目 → 版本文件 → mode → targets → 目标可用性 → 隧道）
        map.put("deployUnknownAsset", plain());
        map.put("deployDefaultAsset", plain());
        map.put("deployNoPublishedVersion", plain());
        map.put("deployVersionNotFound", plain());
        map.put("deployVersionFileMissing", race());
        map.put("deployVersionDroppedByReconcile", plain());
        map.put("deployModeInvalid", plain());
        map.put("deployModeCaseInsensitive", plain());
        map.put("deployTargetsEmpty", plain());
        map.put("deployTargetsUnknown", plain());
        map.put("deployTargetsNotArray", plain());
        map.put("deployNoTargetConfigured", plain());
        map.put("deployNeo4jTunnelFailed", plain());
        map.put("deployHugeTunnelFailed", plain());
        map.put("deployMilvusTunnelFailed", plain());
        // POST：写路径
        map.put("deployHappyHg", plain());
        map.put("deployHappyBoth", plain());
        map.put("deployGraphIdOverride", plain());
        map.put("deployIncrementalNoBaseline", plain());
        map.put("deployIncrementalWithBaseline", plain());
        map.put("deployIncrementalBaselinePopulated", populated());
        map.put("deployIncrementalBaselineThrows", baselineThrows(Baseline.GREMLIN_FAILS));
        map.put("deployBackendFails", backendFails());
        // GET：校验链与预演
        map.put("previewUnknownAsset", plain());
        map.put("previewNoPublishedVersion", plain());
        map.put("previewVersionNotFound", plain());
        map.put("previewVersionFileMissing", race());
        map.put("previewVersionDroppedByReconcile", plain());
        map.put("previewNoBaseline", plain());
        map.put("previewWithBaseline", populated());
        map.put("previewWithBaselineV2", populated());
        map.put("previewBaselineThrows", baselineThrows(Baseline.REFUSED));
        map.put("previewUnknownTarget", plain());
        map.put("previewBlankTargets", plain());
        map.put("previewTargetsPadded", plain());
        map.put("previewDefaultTargets", plain());
        map.put("previewRemoteBaselineFails", neo4j(Neo4jState.THROWS));
        map.put("previewRemoteBaselineEmpty", neo4j(Neo4jState.EMPTY));
        map.put(NEO4J_BASELINE_OK, neo4j(Neo4jState.POPULATED));
        map.put("previewNoTunnelConfig", plain());
        map.put("previewMissingTemplate", plain());
        map.put("previewDeployedMeta", populated());
        map.put("previewGraphIdOverride", populated());
        return Collections.unmodifiableMap(map);
    }

    /** 让「表里有没人跑到的用例」这种失误立刻暴露，而不是靠 forEach 静默跳过。 */
    @SuppressWarnings("unused")
    private static List<String> setupNames() {
        return new ArrayList<>(SETUPS.keySet());
    }
}
