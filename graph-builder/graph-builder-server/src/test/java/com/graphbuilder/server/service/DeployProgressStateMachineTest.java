package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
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
 * 部署进度状态机（{@code runDeployJob} + {@link DeployStepPlan} + {@link DeployService#applyProgress}）
 * 对 {@code parity/dump-deployer.js} D 段的对拍。
 *
 * <p>D 段的打法与 E 段相反：E 段跑真编排、假后端；D 段<b>把整个编排换成脚本化事件流</b>
 * （{@link DeployerRoutes.ScriptedOrchestrator}），这样被测的就是「事件 → 进度树」这一层状态机本身，
 * 不受后端行为干扰。八段脚本各自钉住状态机的一条分支：
 * <ul>
 *   <li>{@code hugeHappy} / {@code neoHappy}：两套不同的阶段计划（HugeGraph 八阶段 vs Neo4j 十一阶段），
 *       含 embedding 汇总、多 label 合并成一行、{@code note} 拼接；</li>
 *   <li>{@code unknownPhase}：计划外阶段 push 成新步骤，之前 running 的收口为 done；</li>
 *   <li>{@code failedMidway}：running → failed，pending 保持 pending（{@link DeployStepPlan#markFinished}）；</li>
 *   <li>{@code detailShapes}：detail 累积——数字递增、数组取长度、对象被跳过、null 保留；</li>
 *   <li>{@code noOpEvents}：空 data / 无 phase / 未知 target / 未知 type，四种「什么也不该发生」；</li>
 *   <li>{@code rejected}：编排直接抛错 → catch 分支写 status/error/durationMs，且不写审计；</li>
 *   <li>{@code incrementalDiff}：diff 事件带 mode/reason，出现在 running 之前也要能落进 steps。</li>
 * </ul>
 *
 * <p>时钟与随机数都注入（{@code deployId} 恒为 {@code deploy-mw7m38vn-i}），后台作业改成同步执行，
 * 因此 POST 返回时作业已收敛——不必像 Node 侧那样 {@code settle(12)} 轮空转。
 * {@code manifestAfter()} 会把审计里那个走 {@code Timestamps.now()} 的 {@code at} 按注入时钟复原，
 * 复原之后整段 manifest 可逐字节比对。
 */
@DisplayName("部署进度状态机：POST /deploy-graph + GET /deploy-progress（脚本化事件流）")
class DeployProgressStateMachineTest {

    /** golden.steps 的键序 == dump 脚本 STEP_SCRIPTS 的声明顺序。 */
    private static final Map<String, String> SCRIPTS = scripts();

    @TempDir
    Path workDir;

    @Test
    @DisplayName("D 段守卫：八段脚本的清单与顺序与 golden 一致")
    void scriptTableMatchesGolden() {
        DeployerRoutes.assertSectionSize("steps", DeployerRoutes.STEP_CASES);
        assertThat(DeployerRoutes.caseNames("steps")).isEqualTo(new ArrayList<>(SCRIPTS.keySet()));
    }

    @Test
    @DisplayName("8 段脚本：{body,randomCalls,post,progress,manifest,deployerCalls} 与 golden 逐字节一致")
    void everyScriptMatchesGolden() {
        for (Map.Entry<String, String> entry : SCRIPTS.entrySet()) {
            String caseName = entry.getKey();
            ObjectNode expected = DeployerRoutes.stepCase(caseName);
            assertThat(Json.stringify(run(caseName, entry.getValue())))
                    .as("golden.steps.%s", caseName)
                    .isEqualTo(Json.stringify(expected));
            DeployerRoutes.markCovered("steps", caseName);
        }
    }

    @Test
    @DisplayName("非 golden：注入的作业线程池同步跑完，POST 返回时进度已收敛并带上 durationMs")
    void jobExecutorRunsInlineSoPostReturnsAfterConvergence() {
        // D 段整段对拍都建立在「不必像 Node 那样 settle(12) 轮空转」这个前提上，前提本身要钉住
        DeployerRoutes.Harness harness = DeployerRoutes
                .harness(workDir.resolve("inline"), DeployerRoutes.deployEnvOk())
                .scripted(SCRIPTS.get("incrementalDiff"));
        DeployerRoutes.Call post = DeployerRoutes.call(harness, "POST", "/api/org-graph/deploy-graph",
                body("hg-remote"));
        assertThat(post.status()).isEqualTo(200);
        ObjectNode posted = DeployerRoutes.envelopeData(post);
        assertThat(posted.get("status").asText()).isEqualTo("started");

        // DeployerRoutes.call 只认 /deploy-graph 与 /deploy-preview 两个写端点，进度查询直接打控制器
        ObjectNode progress = (ObjectNode) harness
                .controller.deployProgress(DeployerRoutes.ASSET_ID, posted.get("deployId").asText())
                .get("data");
        assertThat(progress.get("status").asText()).isEqualTo("done");
        assertThat(progress.get("startedAt").asLong()).isEqualTo(DeployerRoutes.FIXED_NOW);
        // durationMs == 脚本注入的 advance（时钟只被编排器推进）
        assertThat(progress.get("durationMs").asLong()).isEqualTo(600L);
        assertThat(progress.get("updatedAt").asLong()).isEqualTo(DeployerRoutes.FIXED_NOW + 600L);
    }

    @AfterAll
    static void coverage() {
        DeployerRoutes.assertSectionCovered("steps");
    }

    // ── 跑一段脚本 ──

    private ObjectNode run(String caseName, String scriptJson) {
        Path caseDir = workDir.resolve(caseName);
        DeployerRoutes.Harness harness = DeployerRoutes
                .harness(caseDir, DeployerRoutes.deployEnvOk())
                .scripted(scriptJson);
        boolean neo = "neoHappy".equals(caseName);
        ObjectNode body = body(neo ? "remote" : "hg-remote");

        DeployerRoutes.Call post = DeployerRoutes.call(harness, "POST", "/api/org-graph/deploy-graph", body);
        ObjectNode posted = DeployerRoutes.envelopeData(post);
        String deployId = posted == null || !posted.path("deployId").isTextual()
                ? null : posted.get("deployId").asText();
        JsonNode progress = deployId == null ? null : scrubbed(
                harness.controller.deployProgress(DeployerRoutes.ASSET_ID, deployId).get("data"), caseDir);

        ObjectNode record = Json.obj();
        record.put("body", Json.stringify(body));
        record.put("randomCalls", harness.randomCalls.get());
        record.set("post", DeployerRoutes.routeRecord(post.status(), post.envelope(), caseDir));
        if (progress == null) {
            record.putNull("progress");
        } else {
            record.set("progress", progress);
        }
        record.put("manifest", Json.stringify(harness.manifestAfter()));
        ArrayNode calls = Json.arr();
        for (String call : harness.scripted.calls) {
            calls.add(Json.read(call));
        }
        record.set("deployerCalls", calls);
        return record;
    }

    /** Node 侧 {@code scrub(JSON.parse(progress.body).data)}：深拷贝 + 把 workDir 换成占位符。 */
    private static JsonNode scrubbed(JsonNode node, Path caseDir) {
        return Json.read(DeployerRoutes.scrub(Json.stringify(node), caseDir));
    }

    /** 请求体：{@code {asset, version, mode, targets}}，键序与 dump 脚本的对象字面量一致。 */
    private static ObjectNode body(String target) {
        ObjectNode body = Json.obj();
        body.put("asset", DeployerRoutes.ASSET_ID);
        body.put("version", "org-graph-v1");
        body.put("mode", "full");
        ArrayNode targets = Json.arr();
        targets.add(target);
        body.set("targets", targets);
        return body;
    }

    // ── STEP_SCRIPTS 的逐字转写 ──

    private static Map<String, String> scripts() {
        Map<String, String> scripts = new LinkedHashMap<>();
        scripts.put("hugeHappy", """
                {"advance":1500,"events":[
                {"type":"embedding","status":"running","done":0,"total":0,"materials":6},
                {"type":"embedding","status":"running","done":3,"total":6,"materials":6},
                {"type":"embedding","status":"done","done":6,"total":6,"materials":6},
                {"type":"target","target":"hg-remote","status":"running","phase":"connecting"},
                {"type":"target","target":"hg-remote","phase":"schema","data":{"label":"vertexlabel","name":"FunctionNode"}},
                {"type":"target","target":"hg-remote","phase":"schema","data":{"label":"vertexlabel","name":"Scene"}},
                {"type":"target","target":"hg-remote","phase":"schema","data":{"label":"edgelabel","name":"HAS_CHILD"}},
                {"type":"target","target":"hg-remote","phase":"cleaning","data":{"dropped":12}},
                {"type":"target","target":"hg-remote","phase":"vertices","data":{"label":"FunctionNode","done":2,"total":4,"batch":300}},
                {"type":"target","target":"hg-remote","phase":"vertices","data":{"label":"Scene","done":1,"total":2}},
                {"type":"target","target":"hg-remote","phase":"vertices","data":{"label":"FunctionNode","done":4,"total":4}},
                {"type":"target","target":"hg-remote","phase":"edges","data":{"done":4,"total":4}},
                {"type":"target","target":"hg-remote","phase":"vectors","data":{"done":6,"total":6,"provider":"milvus"}},
                {"type":"target","target":"hg-remote","phase":"prune","data":{"deleted":1,"examined":7}},
                {"type":"target","target":"hg-remote","phase":"closure","data":{"ok":true,"mismatches":[]}},
                {"type":"target","target":"hg-remote","phase":"done"},
                {"type":"target","target":"hg-remote","status":"ok","summary":{"backend":"hugegraph","written":10}}
                ]}""");
        scripts.put("neoHappy", """
                {"advance":900,"events":[
                {"type":"target","target":"remote","status":"running","phase":"connecting"},
                {"type":"target","target":"remote","phase":"cleaning","data":{"rounds":2}},
                {"type":"target","target":"remote","phase":"indexing","data":{"label":"FunctionNode","online":true}},
                {"type":"target","target":"remote","phase":"vectors","data":{"done":6,"total":6}},
                {"type":"target","target":"remote","phase":"sceneMeta","data":{"done":2,"total":2}},
                {"type":"target","target":"remote","phase":"vectorIndex","data":{"name":"scene_text_idx"}},
                {"type":"target","target":"remote","phase":"tree","data":{"done":8,"total":8}},
                {"type":"target","target":"remote","phase":"closure","data":{"ok":true}},
                {"type":"target","target":"remote","status":"ok","summary":{"backend":"neo4j"}}
                ]}""");
        scripts.put("unknownPhase", """
                {"advance":300,"events":[
                {"type":"target","target":"hg-remote","status":"running","phase":"connecting"},
                {"type":"target","target":"hg-remote","phase":"schema","data":{"label":"vertexlabel"}},
                {"type":"target","target":"hg-remote","phase":"mystery","data":{"done":1,"total":3}},
                {"type":"target","target":"hg-remote","phase":"mystery","data":{"done":3,"total":3}},
                {"type":"target","target":"hg-remote","status":"ok","summary":{}}
                ]}""");
        scripts.put("failedMidway", """
                {"advance":700,"events":[
                {"type":"target","target":"hg-remote","status":"running","phase":"connecting"},
                {"type":"target","target":"hg-remote","phase":"schema","data":{"label":"vertexlabel"}},
                {"type":"target","target":"hg-remote","phase":"vertices","data":{"label":"FunctionNode","done":1,"total":4}},
                {"type":"target","target":"hg-remote","status":"failed","error":"写入失败","summary":{"backend":"hugegraph"}}
                ],"result":{"graphId":"org/custom/asset-a/org-graph-v3","results":{"hg-remote":{"status":"failed","error":"写入失败"}},"failed":true,"failures":["hg-remote"]}}""");
        scripts.put("detailShapes", """
                {"advance":200,"events":[
                {"type":"target","target":"hg-remote","status":"running","phase":"connecting"},
                {"type":"target","target":"hg-remote","phase":"schema","data":{"label":"vertexlabel","phase":"ignored","nested":{"a":1},"list":[1,2,3],"nothing":null,"flag":true,"n":7}},
                {"type":"target","target":"hg-remote","phase":"schema","data":{"label":"edgelabel","list":[]}},
                {"type":"target","target":"hg-remote","phase":"closure","data":{"ok":false,"mismatches":["a","b"],"deep":{"x":[1]}}},
                {"type":"target","target":"hg-remote","status":"ok","summary":{}}
                ]}""");
        scripts.put("noOpEvents", """
                {"advance":100,"events":[
                {"type":"target","target":"hg-remote","status":"running","phase":"connecting"},
                {"type":"target","target":"hg-remote"},
                {"type":"target","target":"nope","phase":"schema","data":{"label":"x"}},
                {"type":"target","target":"hg-remote","phase":"schema"},
                {"type":"weird","target":"hg-remote","phase":"schema"},
                {"type":"target","target":"hg-remote","phase":"schema","data":{"label":"","done":0,"total":0}},
                {"type":"target","target":"hg-remote","phase":"schema","data":{"label":null,"done":2,"total":5}},
                {"type":"target","target":"hg-remote","status":"ok","summary":{}}
                ]}""");
        scripts.put("rejected", """
                {"advance":400,"reject":"该文档没有可向量化的场景素材（无 LEAF.scenes）"}""");
        scripts.put("incrementalDiff", """
                {"advance":600,"events":[
                {"type":"target","target":"hg-remote","phase":"diff","data":{"mode":"full","reason":"该目标无部署基线，本次按全量执行"}},
                {"type":"target","target":"hg-remote","status":"running","phase":"connecting"},
                {"type":"target","target":"hg-remote","phase":"closure","data":{"ok":true}},
                {"type":"target","target":"hg-remote","status":"ok","summary":{"backend":"hugegraph"}}
                ]}""");
        return Collections.unmodifiableMap(scripts);
    }

    /** 让「脚本清单没写全」这种失误在编译期之后立刻暴露，而不是靠 forEach 静默跳过。 */
    @SuppressWarnings("unused")
    private static List<String> scriptNames() {
        return new ArrayList<>(SCRIPTS.keySet());
    }
}
