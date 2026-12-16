package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.ErrorCodes;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.server.web.Api;
import com.graphbuilder.server.web.GlobalExceptionHandler;
import com.graphbuilder.server.web.OrgGraphController;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code GET /api/org-graph/deploy-progress} 路由面与它唯一的数据源 {@link DeployProgressRegistry}，
 * 逐场景对齐 {@code parity/dump-deploy.js} G 段在 Node 版 {@code routes/org-graph.js} 上实跑产出的 golden。
 *
 * <p>golden 的 7 个场景全部落在「进度表是空的」这条分支上（Node 沙箱里 {@code deployProgress} Map
 * 天生为空），因此覆盖的是<b>入参校验与 idle 回落</b>；「表里有记录时读回什么」在 Node 侧只能通过
 * {@code POST /deploy-graph} 触发，那属于批次 2C-2 的写路径，本轮用
 * {@link #registryIsTheReadSideOfTheWritePath} 一组<b>非 golden</b> 的行为测试先把读端钉住——
 * 2C-2 落地写路径时，这组断言就是它的验收基准。
 *
 * <p>两处 JS 语义要特别注意，都已按 Node 原样实现：
 * <ul>
 *   <li>{@code url.searchParams.get('asset') || ''}：{@code "  "}（纯空白）是<b>真值</b>，
 *       照常通过校验并原样回显，只有 {@code null} 与 {@code ""} 才 400；</li>
 *   <li>{@code v.startedAt > latest.startedAt}：严格 {@code >}，并列时保留<b>先插入</b>的那条；
 *       {@code startedAt} 缺失时两侧都是 {@code NaN}，任何比较都为 false，同样保留先插入的。</li>
 * </ul>
 */
@DisplayName("部署进度查询：GET /deploy-progress")
class DeployProgressEndpointTest {

    private static final GlobalExceptionHandler HANDLER = new GlobalExceptionHandler();

    /** 一个路由场景的调用参数：golden 里记的是 URL，Java 侧直接调控制器方法。 */
    private record ProgressCall(String url, String asset, String deployId) {
    }

    /** 与 dump-deploy.js G 段的 route(...) 调用一一对应（含 URL 原文，用来核对参数解析口径）。 */
    private static Map<String, ProgressCall> calls() {
        Map<String, ProgressCall> calls = new LinkedHashMap<>();
        calls.put("progressMissingAsset",
                new ProgressCall("/api/org-graph/deploy-progress", null, null));
        calls.put("progressBlankAsset",
                new ProgressCall("/api/org-graph/deploy-progress?asset=%20%20", "  ", null));
        calls.put("progressEmptyAsset",
                new ProgressCall("/api/org-graph/deploy-progress?asset=", "", null));
        calls.put("progressUnknownDeployId",
                new ProgressCall("/api/org-graph/deploy-progress?asset=asset-a&deployId=deploy-nope",
                        "asset-a", "deploy-nope"));
        calls.put("progressNoDeployId",
                new ProgressCall("/api/org-graph/deploy-progress?asset=asset-a", "asset-a", null));
        calls.put("progressEmptyDeployId",
                new ProgressCall("/api/org-graph/deploy-progress?asset=asset-a&deployId=", "asset-a", ""));
        calls.put("progressPrefixIsolation",
                new ProgressCall("/api/org-graph/deploy-progress?asset=asset-ab", "asset-ab", null));
        return calls;
    }

    // ── 路由面（golden 对拍）──

    @Test
    @DisplayName("7 个场景的 url / status / envelopeKeys / data|error 与 golden 逐字节一致")
    void everyRouteMatchesGolden() {
        // 空表会让 forEach 静默通过，所以先把「表本身齐不齐」钉住
        assertThat(calls()).hasSize(7);
        assertThat(DeployRoutes.golden().path("routes").size()).isEqualTo(14);
        calls().forEach((scenario, call) -> {
            ObjectNode golden = DeployRoutes.route(scenario);
            assertThat(golden.get("method").asText()).isEqualTo("GET");
            assertThat(golden.get("url").asText()).as("%s 的 URL 口径", scenario).isEqualTo(call.url());
            assertThat(DeployRoutes.routeEnv(scenario)).as("%s 不依赖任何部署配置", scenario).isEmpty();

            OrgGraphController controller = DeployRoutes.controller(DeployRoutes.service(Map.of()));
            int status = golden.get("status").asInt();
            if (status == 200) {
                ObjectNode envelope = controller.deployProgress(call.asset(), call.deployId());
                assertThat(Json.write(fieldNames(envelope))).as("%s envelopeKeys", scenario)
                        .isEqualTo(DeployRoutes.routeEnvelopeKeys(scenario));
                assertThat(Json.write(envelope.get("data"))).as("golden.routes.%s.data", scenario)
                        .isEqualTo(DeployRoutes.routeData(scenario));
                assertThat(DeployRoutes.routeError(scenario)).isNull();
            } else {
                assertThatThrownBy(() -> controller.deployProgress(call.asset(), call.deployId()))
                        .as("%s 应抛业务异常", scenario)
                        .isInstanceOfSatisfying(Exception.class, error -> {
                            ResponseEntity<ObjectNode> response = render(error);
                            assertThat(response.getStatusCode().value()).isEqualTo(status);
                            ObjectNode envelope = response.getBody();
                            assertThat(Json.write(fieldNames(envelope))).as("%s envelopeKeys", scenario)
                                    .isEqualTo(DeployRoutes.routeEnvelopeKeys(scenario));
                            assertThat(Json.write(envelope.get("error"))).as("golden.routes.%s.error", scenario)
                                    .isEqualTo(DeployRoutes.routeError(scenario));
                        });
                assertThat(DeployRoutes.routeData(scenario)).isNull();
            }
        });
    }

    @Test
    @DisplayName("缺 asset 与空串 asset → 400 ORG_GRAPH_ASSET_REQUIRED「缺少 asset 参数」")
    void assetIsRequired() {
        DeployService service = DeployRoutes.service(Map.of());
        for (String asset : new String[] {null, ""}) {
            assertThatThrownBy(() -> service.deployProgress(asset, null))
                    .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                        assertThat(error.code()).isEqualTo(ErrorCodes.ASSET_REQUIRED);
                        assertThat(error.getMessage()).isEqualTo("缺少 asset 参数");
                        assertThat(error.statusCode()).isEqualTo(400);
                        assertThat(error.validation()).isNull();
                        assertThat(error.details()).isNull();
                    });
        }
    }

    @Test
    @DisplayName("纯空白 asset 是真值：照常通过校验并原样回显（String(x || '') 语义，不 trim）")
    void blankAssetIsTruthyAndEchoedVerbatim() {
        ObjectNode data = DeployRoutes.service(Map.of()).deployProgress("  ", null);
        assertThat(data.get("status").asText()).isEqualTo("idle");
        assertThat(data.get("asset").asText()).isEqualTo("  ");
        assertThat(data.get("deployId").asText()).isEmpty();
    }

    @Test
    @DisplayName("查不到进度是正常状态：200 + status=idle，不是 404")
    void unknownProgressIsIdleNotNotFound() {
        DeployService service = DeployRoutes.service(Map.of());
        assertThat(service.deployProgress("asset-a", "deploy-nope").get("status").asText()).isEqualTo("idle");
        assertThat(service.deployProgress("asset-a", null).get("status").asText()).isEqualTo("idle");
        // deployId 为空串时走「取最新」分支，而不是拿 ':'' 当 key 去精确查
        assertThat(service.deployProgress("asset-a", "").get("status").asText()).isEqualTo("idle");
        assertThat(Json.write(fieldNames(service.deployProgress("asset-a", ""))))
                .isEqualTo("[\"status\",\"asset\",\"deployId\"]");
    }

    // ── 进度表（2C-2 写路径的读端）──

    @Test
    @DisplayName("key 口径是 assetId + ':' + deployId，与 Node 的 deployProgress Map 同构")
    void keyFormat() {
        assertThat(DeployProgressRegistry.key("asset-a", "deploy-1")).isEqualTo("asset-a:deploy-1");
        assertThat(DeployProgressRegistry.key("", "")).isEqualTo(":");
    }

    @Test
    @DisplayName("同 key 重复 put 是覆盖：size 不涨，get 拿到最后一条")
    void putOverwritesSameKey() {
        DeployProgressRegistry registry = new DeployProgressRegistry();
        registry.put("asset-a", "deploy-1", record("deploy-1", "asset-a", "running", 1000));
        registry.put("asset-a", "deploy-1", record("deploy-1", "asset-a", "done", 1000));
        assertThat(registry.size()).isEqualTo(1);
        assertThat(registry.get("asset-a", "deploy-1").get("status").asText()).isEqualTo("done");
        assertThat(registry.get("asset-a", "deploy-2")).isNull();
    }

    @Test
    @DisplayName("latestFor 取 startedAt 最大的一条，与插入顺序无关")
    void latestForPicksMaxStartedAt() {
        DeployProgressRegistry registry = new DeployProgressRegistry();
        registry.put("asset-a", "deploy-1", record("deploy-1", "asset-a", "done", 1000));
        registry.put("asset-a", "deploy-3", record("deploy-3", "asset-a", "running", 3000));
        registry.put("asset-a", "deploy-2", record("deploy-2", "asset-a", "failed", 2000));
        assertThat(registry.latestFor("asset-a").get("deployId").asText()).isEqualTo("deploy-3");
        assertThat(registry.latestFor("asset-a")).isSameAs(registry.get("asset-a", "deploy-3"));
    }

    @Test
    @DisplayName("startedAt 并列时保留先插入的那条（严格 > 比较，与 Node 的 forEach 同效）")
    void latestForTieKeepsFirstInserted() {
        DeployProgressRegistry registry = new DeployProgressRegistry();
        registry.put("asset-a", "deploy-first", record("deploy-first", "asset-a", "done", 5000));
        registry.put("asset-a", "deploy-second", record("deploy-second", "asset-a", "running", 5000));
        assertThat(registry.latestFor("asset-a").get("deployId").asText()).isEqualTo("deploy-first");
    }

    @Test
    @DisplayName("startedAt 缺失 = NaN：任何比较都为 false，同样保留先插入的（JS 语义照搬）")
    void latestForWithMissingStartedAtKeepsFirstInserted() {
        DeployProgressRegistry registry = new DeployProgressRegistry();
        ObjectNode noTimestamp = record("deploy-no-ts", "asset-a", "running", 0);
        noTimestamp.remove("startedAt");
        registry.put("asset-a", "deploy-no-ts", noTimestamp);
        registry.put("asset-a", "deploy-with-ts", record("deploy-with-ts", "asset-a", "done", 9000));
        assertThat(registry.latestFor("asset-a").get("deployId").asText()).isEqualTo("deploy-no-ts");

        DeployProgressRegistry reversed = new DeployProgressRegistry();
        reversed.put("asset-a", "deploy-with-ts", record("deploy-with-ts", "asset-a", "done", 9000));
        reversed.put("asset-a", "deploy-no-ts", noTimestamp);
        assertThat(reversed.latestFor("asset-a").get("deployId").asText()).isEqualTo("deploy-with-ts");
    }

    @Test
    @DisplayName("前缀匹配带冒号：asset-a 的记录不会被 asset-ab 查到，反之亦然")
    void prefixIsolationBetweenAssets() {
        DeployProgressRegistry registry = new DeployProgressRegistry();
        registry.put("asset-a", "deploy-1", record("deploy-1", "asset-a", "done", 1000));
        registry.put("asset-ab", "deploy-2", record("deploy-2", "asset-ab", "running", 2000));
        assertThat(registry.latestFor("asset-a").get("deployId").asText()).isEqualTo("deploy-1");
        assertThat(registry.latestFor("asset-ab").get("deployId").asText()).isEqualTo("deploy-2");
        assertThat(registry.latestFor("asset-b")).isNull();
        assertThat(registry.latestFor("asset")).isNull();
        assertThat(registry.size()).isEqualTo(2);
    }

    @Test
    @DisplayName("控制器读到的是同一个对象引用：后台线程边跑边改，轮询读到当下中间态")
    void registryIsTheReadSideOfTheWritePath() {
        DeployProgressRegistry registry = new DeployProgressRegistry();
        DeployService service = new DeployService(DeployRoutes.targets(Map.of()), registry);
        ObjectNode progress = record("deploy-1", "asset-a", "running", 1000);
        registry.put("asset-a", "deploy-1", progress);

        assertThat(service.deployProgress("asset-a", "deploy-1")).isSameAs(progress);
        assertThat(service.deployProgress("asset-a", null)).isSameAs(progress);

        // 模拟 2C-2 的后台线程推进：不重新 put，只改对象，轮询端立刻看见
        progress.put("status", "done");
        progress.put("updatedAt", 2000);
        assertThat(service.deployProgress("asset-a", "deploy-1").get("status").asText()).isEqualTo("done");

        ObjectNode envelope = Api.ok(service.deployProgress("asset-a", "deploy-1"));
        assertThat(Json.write(envelope)).isEqualTo(
                "{\"success\":true,\"data\":{\"deployId\":\"deploy-1\",\"asset\":\"asset-a\","
                        + "\"version\":\"org-graph-v1\",\"graphId\":\"org/custom/asset-a/org-graph-v1\","
                        + "\"status\":\"done\",\"startedAt\":1000,\"updatedAt\":2000,"
                        + "\"embedding\":null,\"targets\":{},\"error\":null}}");
    }

    // ── 小工具 ──

    /** {@code runDeployJob} 初始化的进度记录形状（routes/org-graph.js:1791）。 */
    private static ObjectNode record(String deployId, String asset, String status, long startedAt) {
        ObjectNode progress = Json.obj();
        progress.put("deployId", deployId);
        progress.put("asset", asset);
        progress.put("version", "org-graph-v1");
        progress.put("graphId", "org/custom/asset-a/org-graph-v1");
        progress.put("status", status);
        progress.put("startedAt", startedAt);
        progress.put("updatedAt", startedAt);
        progress.putNull("embedding");
        progress.set("targets", Json.obj());
        progress.putNull("error");
        return progress;
    }

    private static ArrayNode fieldNames(ObjectNode envelope) {
        ArrayNode keys = Json.arr();
        envelope.fieldNames().forEachRemaining(keys::add);
        return keys;
    }

    private static ResponseEntity<ObjectNode> render(Exception error) {
        if (error instanceof GraphBuilderException domain) {
            return HANDLER.onGraphBuilderError(domain);
        }
        if (error instanceof IllegalArgumentException argument) {
            return HANDLER.onIllegalArgument(argument);
        }
        return HANDLER.onUnexpected(error);
    }
}
