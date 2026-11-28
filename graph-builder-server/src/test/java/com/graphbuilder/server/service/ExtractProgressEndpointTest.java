package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.error.ErrorCodes;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.server.service.ExtractRoutes.Harness;
import com.graphbuilder.server.service.ExtractRoutes.Outcome;
import com.graphbuilder.server.web.OrgGraphController;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * E 段：{@code GET /api/org-graph/extract-progress}（12 个场景）。
 *
 * <p>场景之间<b>共享进度表</b>（{@code progressAfterSet} 写下 {@code r1}，
 * 紧接着的 {@code progressPhaseDefaulted} 读同一条），所以整段在一个 harness、一个测试方法里
 * 按 golden 的 {@code routeSteps} 顺序跑完，末尾再对拍一次顺序本身。
 *
 * <p>每个场景比四件事：HTTP 状态码、外壳键序、响应体逐字、{@code data} 键序。
 * 前置状态来自 golden 的 {@code setup} 脚本（{@code at} 是相对真实时钟的偏移，
 * 对应 Node 侧临时打桩 {@code Date.now}），Java 侧只是解释器。
 *
 * <h2>四个容易写错的点</h2>
 * <ul>
 *   <li><b>缺参数 / 空参数都是 404，不是 400</b>：Node 是
 *       {@code String(url.searchParams.get('jobId') || '')} 然后直接查表，
 *       查不到就 {@code ORG_GRAPH_PROGRESS_NOT_FOUND}——与 {@code /deploy-progress}
 *       「缺 asset → 400 {@code ASSET_REQUIRED}」的口径<b>相反</b>；</li>
 *   <li><b>响应套标准 {@code {success,data}} 外壳</b>，与 {@code /generate} 的专有外壳不同；</li>
 *   <li><b>{@code gleanTotal} 为 undefined 时整键消失</b>（4 个键而不是「5 个键其中一个是 null」），
 *       而 {@code extra} 里的其它键（golden 用的 {@code secret}）<b>永不外泄</b>——路由是逐键挑；</li>
 *   <li><b>数字键与字符串键在 Map 里是两个键</b>：{@code setExtractProgress(88, …)} 之后
 *       {@code ?jobId=88} 查的是字符串 {@code "88"} → 404
 *       （{@code progressNumericJobIdSetAsNumber}），而 {@code setExtractProgress('77', …)}
 *       就能查到（{@code progressNumericJobId}）。</li>
 * </ul>
 */
@DisplayName("抽取进度查询：GET /extract-progress 的 12 个场景")
class ExtractProgressEndpointTest {

    @AfterAll
    static void guard() {
        ExtractRoutes.assertSectionSize("routes");
        ExtractRoutes.assertSectionCovered("routes");
    }

    @TempDir
    static Path workDir;

    @Test
    @DisplayName("12 个场景的 status / envelopeKeys / payload / dataKeys 与 golden 逐字一致")
    void everyRouteMatchesGolden() throws IOException {
        Harness harness = ExtractRoutes.harness(workDir);
        List<String> executed = new ArrayList<>();
        for (String name : ExtractRoutes.names("routes")) {
            executed.add(name);
            JsonNode scenario = ExtractRoutes.record("routes", name);
            applySetup(harness, scenario);
            if ("progressWrongMethod".equals(name)) {
                assertOnlyGetIsMapped();
            }
            Outcome outcome = ExtractRoutes.call(harness, name);
            assertThat(outcome.status()).as("routes.%s：HTTP 状态码", name)
                    .isEqualTo(scenario.path("status").asInt());
            assertThat(keysJson(outcome.envelopeKeys())).as("routes.%s：外壳键序", name)
                    .isEqualTo(scenario.path("envelopeKeys").asText());
            assertThat(Json.write(outcome.payload())).as("routes.%s：响应体逐字", name)
                    .isEqualTo(scenario.path("payload").asText());
            JsonNode data = outcome.payload().get("data");
            assertThat(data != null && data.isObject() ? keysJson(ExtractRoutes.keysOf(data)) : "null")
                    .as("routes.%s：data 键序（gleanTotal 缺省时整键消失）", name)
                    .isEqualTo(scenario.path("dataKeys").asText());
            ExtractRoutes.markCovered("routes", name);
        }
        ExtractRoutes.assertStepOrder("routes", executed);
    }

    /** golden 的 {@code setup} 脚本：{@code at} 非零时把时钟拨一个偏移，写完立刻拨回来。 */
    private void applySetup(Harness harness, JsonNode scenario) {
        for (JsonNode op : Json.read(scenario.path("setup").asText())) {
            assertThat(op.path("op").asText()).as("golden 的 setup 只认 set").isEqualTo("set");
            long at = op.path("at").asLong();
            if (at == 0) {
                harness.clock().system();
            } else {
                harness.clock().offsetBy(at);
            }
            harness.registry().set(ExtractRoutes.arg(op, "jobId"), ExtractRoutes.arg(op, "completed"),
                    ExtractRoutes.arg(op, "total"), ExtractRoutes.arg(op, "phase"),
                    ExtractRoutes.extraOf(op));
        }
        harness.clock().system();
    }

    /**
     * Node 的 {@code POST /extract-progress} 落到路由表末尾的 404 {@code ORG_GRAPH_ROUTE_NOT_FOUND}。
     * Java 侧的结构等价物是「控制器上根本没有 POST 映射」：请求会被 Spring 交给
     * {@code @RequestMapping("/**")} 那条兜底，于是响应体与 Node 完全一致。
     * 这里用反射把「没有 POST 映射」这件事本身钉住（打不到控制器，所以只能这么验）。
     */
    private void assertOnlyGetIsMapped() {
        List<String> mapped = new ArrayList<>();
        for (Method method : OrgGraphController.class.getDeclaredMethods()) {
            for (PostMapping post : method.getAnnotationsByType(PostMapping.class)) {
                for (String path : post.value()) {
                    mapped.add("POST " + path);
                }
            }
            for (GetMapping get : method.getAnnotationsByType(GetMapping.class)) {
                for (String path : get.value()) {
                    mapped.add("GET " + path);
                }
            }
        }
        assertThat(mapped).contains("GET /extract-progress").doesNotContain("POST /extract-progress");
    }

    @Test
    @DisplayName("404 的码与文案是契约：ORG_GRAPH_PROGRESS_NOT_FOUND「抽取任务不存在或已过期」")
    void notFoundCarriesTheContractCode() throws IOException {
        Harness harness = ExtractRoutes.harness(workDir);
        assertThatThrownBy(() -> harness.extract().progress("nope"))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo(ErrorCodes.PROGRESS_NOT_FOUND);
                    assertThat(error.getMessage()).isEqualTo("抽取任务不存在或已过期");
                    assertThat(error.statusCode()).isEqualTo(404);
                    assertThat(error.validation()).isNull();
                    assertThat(error.details()).isNull();
                });
    }

    @Test
    @DisplayName("jobId 为 null（缺参数）按 String(x || '') 折成空串，随后 404 而不是 NPE")
    void missingParamIsFoldedToEmptyString() throws IOException {
        Harness harness = ExtractRoutes.harness(workDir);
        assertThatThrownBy(() -> harness.extract().progress(null))
                .isInstanceOfSatisfying(GraphBuilderException.class,
                        error -> assertThat(error.code()).isEqualTo(ErrorCodes.PROGRESS_NOT_FOUND));
        // 空串本身是一个**合法的 Map 键**：写过就能查到，且 jobId 原样回显成空串
        harness.clock().system();
        harness.registry().set("", Json.read("1"), Json.read("1"), null, null);
        ObjectNode data = harness.extract().progress(null);
        assertThat(data.get("jobId").asText()).isEmpty();
        assertThat(data.get("phase").asText()).isEqualTo("extracting");
    }

    @Test
    @DisplayName("phase 有双重默认：extra 里带 phase:'' 覆盖掉 registry 的默认值后，由路由这层兜住")
    void phaseHasTwoLayersOfDefaulting() throws IOException {
        Harness harness = ExtractRoutes.harness(workDir);
        ObjectNode extra = Json.obj();
        extra.put("phase", "");
        harness.clock().system();
        harness.registry().set("job", Json.read("1"), Json.read("2"), TextNode.valueOf("gleaning"), extra);
        assertThat(harness.registry().get("job").get("phase").asText())
                .as("Object.assign 会把 extra 里的假值覆盖上来").isEmpty();
        assertThat(harness.extract().progress("job").get("phase").asText())
                .as("路由侧的 p.phase || 'extracting' 兜住").isEqualTo("extracting");
    }

    private static String keysJson(List<String> keys) {
        return Json.write(Json.mapper().valueToTree(keys));
    }
}
