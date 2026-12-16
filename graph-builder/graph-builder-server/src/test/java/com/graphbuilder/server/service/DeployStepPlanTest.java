package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 部署进度组装的回归（对应 Node 的 {@code tests/org-graph-deploy-progress.test.js}）。
 *
 * <p>前端实测出的两个缺陷：
 * <ul>
 *   <li>「导入场景向量 24492/48984」「导入树结构 4561/6805」——增量汇总事件带 {@code label+total}，
 *       与真实批次生成两个子项，{@code total} 被叠加；</li>
 *   <li>{@code diff} 最先执行却排在最后一项——步骤清单缺 {@code diff}，动态追加到了末尾。</li>
 * </ul>
 *
 * <p>golden 对拍（{@link DeployProgressStateMachineTest}）钉的是整棵进度树的字节形态，
 * 本类钉的是这两条修复各自的<b>因果</b>：阶段清单顺序、汇总事件不累加。
 */
@DisplayName("部署进度组装：阶段顺序 / 汇总事件不污染进度")
class DeployStepPlanTest {

    @Test
    @DisplayName("initDeploySteps：步骤顺序与后端真实执行顺序一致，diff 必须在首位")
    void stepOrderMatchesBackendExecutionOrder() {
        assertThat(phases(DeployStepPlan.initDeploySteps("neo4j"))).containsExactly(
                "diff", "connecting", "cleaning", "indexing",
                "vectors", "vectorIndex", "tree", "sceneMeta", "reconcile", "closure");
        assertThat(phases(DeployStepPlan.initDeploySteps("hugegraph"))).containsExactly(
                "diff", "connecting", "schema", "cleaning", "vertices", "edges", "vectors", "prune",
                "reconcile", "closure");
        // 全量没有差异计算、也不校准向量库标量，不能留永远「待执行」的步骤
        assertThat(phases(DeployStepPlan.initDeploySteps("neo4j", "full"))).containsExactly(
                "connecting", "cleaning", "indexing", "vectors", "vectorIndex", "tree", "sceneMeta", "closure");
        assertThat(phases(DeployStepPlan.initDeploySteps("hugegraph", "full"))).containsExactly(
                "connecting", "schema", "cleaning", "vertices", "edges", "vectors", "prune", "closure");
    }

    @Test
    @DisplayName("applyTargetStep：diff 事件落在首位并置为执行中，不会被追加到末尾")
    void diffEventLandsOnFirstStep() {
        ObjectNode target = makeTarget("neo4j");
        DeployStepPlan.applyTargetStep(target, event("diff", Json.read("{\"summary\":true}")));
        assertThat(stepAt(target, 0).path("phase").asText()).isEqualTo("diff");
        assertThat(stepAt(target, 0).path("status").asText()).isEqualTo("running");

        // 进入下一阶段时，diff 收口为完成
        DeployStepPlan.applyTargetStep(target, event("connecting", Json.obj()));
        assertThat(stepAt(target, 0).path("status").asText()).isEqualTo("done");
        assertThat(stepAt(target, 1).path("phase").asText()).isEqualTo("connecting");
        assertThat(stepAt(target, 1).path("status").asText()).isEqualTo("running");
    }

    @Test
    @DisplayName("applyTargetStep：增量汇总事件（summary）不参与进度累加，不产生额外子项")
    void summaryEventDoesNotAccumulateProgress() {
        ObjectNode target = makeTarget("neo4j");

        // 旧实现会在这里建出「场景向量(增量) 0/24492」的子项
        DeployStepPlan.applyTargetStep(target,
                event("vectors", Json.read("{\"summary\":true,\"skipped\":100}")));
        DeployStepPlan.applyTargetStep(target,
                event("vectors", Json.read("{\"label\":\"场景向量\",\"done\":12246,\"total\":24492}")));
        DeployStepPlan.applyTargetStep(target,
                event("vectors", Json.read("{\"label\":\"场景向量\",\"done\":24492,\"total\":24492}")));
        DeployStepPlan.applyTargetStep(target,
                event("vectors", Json.read("{\"label\":\"叶锚点标签\",\"done\":1925,\"total\":1925}")));

        ObjectNode step = findStep(target, "vectors");
        assertThat(labelNames(step)).containsExactly("场景向量", "叶锚点标签");
        assertThat(step.path("total").asDouble()).isEqualTo(24492d + 1925d);
        assertThat(step.path("done").asDouble()).isEqualTo(24492d + 1925d);
        // skipped 仍要保留为说明
        assertThat(step.path("detail").path("skipped").asDouble()).isEqualTo(100d);
    }

    @Test
    @DisplayName("applyTargetStep：树 / 场景元数据的汇总事件同样不污染进度")
    void summaryEventsForTreeAndSceneMeta() {
        ObjectNode target = makeTarget("neo4j");

        DeployStepPlan.applyTargetStep(target, event("tree", Json.read("{\"summary\":true,\"skipped\":2244}")));
        DeployStepPlan.applyTargetStep(target,
                event("tree", Json.read("{\"label\":\"HAS_CHILD边\",\"done\":2317,\"total\":2317}")));

        ObjectNode tree = findStep(target, "tree");
        assertThat(labelNames(tree)).hasSize(1);
        assertThat(tree.path("done").asDouble()).isEqualTo(2317d);
        assertThat(tree.path("total").asDouble()).isEqualTo(2317d);

        DeployStepPlan.applyTargetStep(target,
                event("sceneMeta", Json.read("{\"summary\":true,\"skipped\":1925}")));
        DeployStepPlan.applyTargetStep(target,
                event("sceneMeta", Json.read("{\"label\":\"场景元数据\",\"done\":10,\"total\":10}")));
        assertThat(findStep(target, "sceneMeta").path("total").asDouble()).isEqualTo(10d);
    }

    @Test
    @DisplayName("applyTargetStep：无进度的阶段（连接 / 建索引 / 闭合）保持 total=0，供前端渲染不确定态进度条")
    void phasesWithoutProgressKeepZeroTotal() {
        ObjectNode target = makeTarget("neo4j");
        for (String phase : List.of("connecting", "indexing", "closure")) {
            DeployStepPlan.applyTargetStep(target, event(phase, Json.obj()));
            ObjectNode step = findStep(target, phase);
            assertThat(step.path("total").asDouble()).as(phase).isZero();
            assertThat(step.path("status").asText()).isEqualTo("running");
        }
    }

    // ── 夹具 ──────────────────────────────────────────────────────────────────

    private static ObjectNode makeTarget(String backend) {
        ObjectNode target = Json.obj();
        target.put("backend", backend);
        target.set("steps", DeployStepPlan.initDeploySteps(backend));
        return target;
    }

    private static ObjectNode event(String phase, JsonNode data) {
        ObjectNode event = Json.obj();
        event.put("phase", phase);
        event.set("data", data);
        return event;
    }

    private static ObjectNode stepAt(ObjectNode target, int index) {
        return (ObjectNode) stepsOf(target).get(index);
    }

    private static ObjectNode findStep(ObjectNode target, String phase) {
        for (JsonNode node : stepsOf(target)) {
            if (phase.equals(JsonValues.jsString(node.get("phase")))) {
                return (ObjectNode) node;
            }
        }
        throw new AssertionError("步骤清单里没有阶段 " + phase);
    }

    private static ArrayNode stepsOf(ObjectNode target) {
        return (ArrayNode) target.get("steps");
    }

    private static List<String> phases(ArrayNode steps) {
        List<String> phases = new ArrayList<>();
        steps.forEach(step -> phases.add(JsonValues.jsString(step.get("phase"))));
        return phases;
    }

    private static List<String> labelNames(ObjectNode step) {
        List<String> names = new ArrayList<>();
        step.path("labels").forEach(sub -> names.add(JsonValues.jsString(sub.get("label"))));
        return names;
    }
}
