package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 部署进度状态机：把后端的 {@code onProgress(phase, data)} 事件流累积成前端可渲染的步骤表。
 *
 * <p>移植自 {@code routes/org-graph.js} 的 {@code DEPLOY_STEP_PLAN / initDeploySteps /
 * applyTargetStep}（三个模块级函数，Node 侧不导出，这里作为 {@code DeployService} 的协作者独立成类，
 * 便于直接对拍 golden 的 D 段）。
 *
 * <p>三条累积规则（与 Node 的注释同源）：
 * <ul>
 *   <li>新阶段到来时，之前 {@code running} 的步骤收口为 {@code done}；</li>
 *   <li>同阶段不同 {@code label}（如 vertices 的 FunctionNode / Scene / SceneText）合并为一行，
 *       行上的 {@code done/total} 是各分项之和；</li>
 *   <li>其余标量字段进 {@code detail}，数组取长度，对象整个丢弃。</li>
 * </ul>
 *
 * <p><b>键序即契约</b>：步骤对象固定是 {@code {phase,status,label,done,total,labels,detail}}，
 * 分项固定是 {@code {label,done,total,note}}，前端按下标渲染。golden 用 {@code JSON.stringify}
 * 整段比对，多一个键、少一个键、换个顺序都会炸。
 *
 * <p>入参一律 {@link ObjectNode}：Node 的 {@code tp} 是进度记录里的活对象（原地改），
 * 这里同样原地改，不做快照——{@code GET /deploy-progress} 要的就是「当下的中间态」。
 */
public final class DeployStepPlan {

    /** 分隔多个 note 片段的连接符（中点，前后各一个空格）。 */
    private static final String NOTE_SEPARATOR = " · ";

    /** 计划外的阶段名：既不在两个后端的清单里，也不是收口用的 {@code done}。 */
    private static final String PHASE_DONE = "done";

    private static final String PHASE_SCHEMA = "schema";

    /** 这几个键在 note 与 detail 里都被排除（note 排除 phase 之外的四个，detail 五个全排除）。 */
    private static final List<String> NOTE_EXCLUDED = List.of("label", "done", "total", "summary");

    private static final List<String> DETAIL_EXCLUDED = List.of("label", "done", "total", "phase", "summary");

    /** 全量部署没有差异计算这一步，列出来会一直停在「待执行」。 */
    private static final String PHASE_DIFF = "diff";

    /** 全量部署不校准向量库标量（后端只在增量下发射），列出来同样会一直停在「待执行」。 */
    private static final String PHASE_RECONCILE = "reconcile";

    private static final String MODE_FULL = "full";

    /**
     * 按后端<b>真实执行顺序</b>渲染的步骤清单（{@code pending → running → done/failed}）。
     *
     * <p>两个后端的阶段名<b>不同</b>：HugeGraph 有 {@code schema}（要先建 label），
     * Neo4j 有 {@code indexing} / {@code vectorIndex} / {@code tree}（Cypher 通道的写入顺序）。
     * 键序即前端渲染顺序，不可调整。
     *
     * <p>顺序必须与后端 {@code onProgress} 的发射顺序一致：缺项会被当作未知阶段追加到末尾
     * （{@code diff} 曾因此排到最后）。
     */
    public static final Map<String, List<String>> DEPLOY_STEP_PLAN = buildPlan();

    private DeployStepPlan() {
    }

    private static Map<String, List<String>> buildPlan() {
        Map<String, List<String>> plan = new LinkedHashMap<>();
        plan.put("hugegraph", List.of("diff", "connecting", "schema", "cleaning", "vertices",
                "edges", "vectors", "prune", "reconcile", "closure"));
        plan.put("neo4j", List.of("diff", "connecting", "cleaning", "indexing", "vectors",
                "vectorIndex", "tree", "sceneMeta", "reconcile", "closure"));
        return Collections.unmodifiableMap(plan);
    }

    /** {@code initDeploySteps(backend)}：不带 mode 时按增量渲染（保留 {@code diff}）。 */
    public static ArrayNode initDeploySteps(String backend) {
        return initDeploySteps(backend, null);
    }

    /**
     * {@code initDeploySteps(backend, mode)}：未知后端回落到空清单（Node: {@code PLAN[backend] || []}）。
     *
     * @param mode {@code full} 时滤掉 {@code diff} 与 {@code reconcile}——全量既没有差异计算，
     *             也不会校准向量库标量
     */
    public static ArrayNode initDeploySteps(String backend, String mode) {
        List<String> phases = DEPLOY_STEP_PLAN.getOrDefault(backend == null ? "" : backend, List.of());
        ArrayNode steps = Json.arr();
        for (String phase : phases) {
            if (MODE_FULL.equals(mode) && (PHASE_DIFF.equals(phase) || PHASE_RECONCILE.equals(phase))) {
                continue;
            }
            ObjectNode step = Json.obj();
            step.put("phase", phase);
            step.put("status", "pending");
            step.put("label", "");
            Json.putNumber(step, "done", 0);
            Json.putNumber(step, "total", 0);
            step.set("labels", Json.arr());
            step.set("detail", Json.mapper().getNodeFactory().nullNode());
            steps.add(step);
        }
        return steps;
    }

    /**
     * {@code applyTargetStep(tp, evt)}：把一个 {@code type:'target'} 事件累积进 {@code tp.steps}。
     *
     * <p>{@code evt.phase} falsy（缺失 / null / 空串）时<b>什么都不做</b>——路由层只在
     * {@code evt.phase} 为真时才调用本方法，这里再判一次是为了守住 Node 的双重保险。
     *
     * @param targetProgress 进度记录里的单个目标对象（{@code {status,backend,phase,steps,...}}），原地修改
     * @param event          {@code {type:'target', target, phase?, status?, data?, error?, summary?}}
     */
    public static void applyTargetStep(ObjectNode targetProgress, JsonNode event) {
        JsonNode stepsNode = targetProgress.get("steps");
        if (!JsonValues.isArray(stepsNode)) {
            stepsNode = initDeploySteps(JsonValues.jsString(targetProgress.get("backend")),
                    JsonValues.jsString(targetProgress.get("mode")));
            targetProgress.set("steps", stepsNode);
        }
        ArrayNode steps = (ArrayNode) stepsNode;

        JsonNode phaseNode = event.get("phase");
        if (!JsonValues.truthy(phaseNode)) {
            return;
        }
        String phase = JsonValues.jsString(phaseNode);
        if (PHASE_DONE.equals(phase)) {
            markAll(steps, "done", true);
            return;
        }

        ObjectNode step = findStep(steps, phase);
        if (step == null) {
            markAll(steps, "done", false);
            step = Json.obj();
            step.put("phase", phase);
            step.put("status", "running");
            step.put("label", "");
            Json.putNumber(step, "done", 0);
            Json.putNumber(step, "total", 0);
            step.set("labels", Json.arr());
            step.set("detail", Json.mapper().getNodeFactory().nullNode());
            steps.add(step);
        } else if ("pending".equals(JsonValues.jsString(step.get("status")))) {
            markAll(steps, "done", false);
            step.put("status", "running");
        }

        JsonNode data = JsonValues.isObject(event.get("data")) ? event.get("data") : Json.obj();
        // 汇总事件（summary:true）只携带 skipped 等说明信息，不参与进度累加：
        // 它若同时带 label/total，会与后续真实批次生成第二个子项，total 被叠加
        // （「导入场景向量 24492/48984」「导入树结构 4561/6805」即由此产生）。
        boolean isSummary = data.path("summary").isBoolean() && data.path("summary").booleanValue();
        JsonNode labelNode = data.get("label");
        // Node: data.label !== undefined && data.label !== null && String(data.label)
        if (!isSummary && labelNode != null && !labelNode.isMissingNode() && !labelNode.isNull()
                && !JsonValues.jsString(labelNode).isEmpty()) {
            String label = JsonValues.jsString(labelNode);
            step.put("label", label);
            ArrayNode labels = labelsOf(step);
            ObjectNode sub = findLabel(labels, label);
            if (sub == null) {
                sub = Json.obj();
                sub.put("label", label);
                Json.putNumber(sub, "done", 0);
                Json.putNumber(sub, "total", 0);
                sub.put("note", "");
                labels.add(sub);
            }
            if (isNumber(data.get("done"))) {
                sub.set("done", data.get("done"));
            }
            if (isNumber(data.get("total"))) {
                sub.set("total", data.get("total"));
            }
            String note = buildNote(data);
            if (!note.isEmpty()) {
                sub.put("note", note);
            }
            // 行上的进度 = 各分项之和（Number(x.done) || 0：NaN 与 0 都归零）
            Json.putNumber(step, "done", sum(labels, "done"));
            Json.putNumber(step, "total", sum(labels, "total"));
        } else if (!isSummary) {
            if (isNumber(data.get("done"))) {
                step.set("done", data.get("done"));
            }
            if (isNumber(data.get("total"))) {
                step.set("total", data.get("total"));
            }
        }

        ObjectNode detail = Json.obj();
        if (PHASE_SCHEMA.equals(phase)) {
            JsonNode existing = step.get("detail");
            double items = JsonValues.truthy(existing == null ? null : existing.get("items"))
                    ? JsonValues.jsNumber(existing.get("items")) : 0d;
            Json.putNumber(detail, "items", items + 1);
        }
        data.fields().forEachRemaining(entry -> {
            String key = entry.getKey();
            if (DETAIL_EXCLUDED.contains(key)) {
                return;
            }
            JsonNode value = entry.getValue();
            if (value == null || value.isNull()) {
                detail.set(key, Json.mapper().getNodeFactory().nullNode());
            } else if (value.isTextual() || value.isNumber() || value.isBoolean()) {
                detail.set(key, value);
            } else if (value.isArray()) {
                detail.put(key, value.size());
            }
        });
        if (detail.size() > 0) {
            JsonNode existing = step.get("detail");
            ObjectNode merged = JsonValues.isObject(existing) ? (ObjectNode) existing : Json.obj();
            // Object.assign(step.detail || {}, detail)：已有键保持原位置、值被覆盖，新键追加在末尾
            merged.setAll(detail);
            step.set("detail", merged);
        }
    }

    /**
     * 目标整体收口：{@code evt.status === 'ok'} 时把 {@code running|pending} 全标 {@code done}，
     * {@code 'failed'} 时只把 {@code running} 标 {@code failed}（{@code pending} 保持不动，
     * 前端据此看出「失败发生在哪一步」）。
     *
     * <p>路由层在 {@code applyTargetStep} 之后调用，对应 Node 的
     * {@code tp.steps.forEach(...)} 两个分支。单独抽出来是因为它不属于「阶段推进」，
     * 而是「作业终态」——{@code status:'ok'} 的事件可以不带 {@code phase}。
     *
     * @param targetProgress 进度记录里的单个目标对象，原地修改
     * @param succeeded      {@code true} = 收口为 done，{@code false} = 收口为 failed
     */
    public static void markFinished(ObjectNode targetProgress, boolean succeeded) {
        JsonNode stepsNode = targetProgress.get("steps");
        if (JsonValues.isArray(stepsNode)) {
            markAll((ArrayNode) stepsNode, succeeded ? PHASE_DONE : "failed", succeeded);
        }
    }

    // ── 内部 ──

    /**
     * @param status      要写入的状态
     * @param includePending Node 的 {@code phase === 'done'} 分支收口 {@code running|pending}，
     *                       其余分支只收口 {@code running}
     */
    private static void markAll(ArrayNode steps, String status, boolean includePending) {
        for (JsonNode node : steps) {
            if (!(node instanceof ObjectNode step)) {
                continue;
            }
            String current = JsonValues.jsString(step.get("status"));
            if ("running".equals(current) || (includePending && "pending".equals(current))) {
                step.put("status", status);
            }
        }
    }

    private static ObjectNode findStep(ArrayNode steps, String phase) {
        for (JsonNode node : steps) {
            if (node instanceof ObjectNode step && phase.equals(JsonValues.jsString(step.get("phase")))) {
                return step;
            }
        }
        return null;
    }

    private static ArrayNode labelsOf(ObjectNode step) {
        JsonNode labels = step.get("labels");
        if (!JsonValues.isArray(labels)) {
            labels = Json.arr();
            step.set("labels", labels);
        }
        return (ArrayNode) labels;
    }

    private static ObjectNode findLabel(ArrayNode labels, String label) {
        for (JsonNode node : labels) {
            if (node instanceof ObjectNode sub && label.equals(JsonValues.jsString(sub.get("label")))) {
                return sub;
            }
        }
        return null;
    }

    /** {@code Object.keys(data).filter(...).map(k => `${k}=${data[k]}`).join(' · ')}。 */
    private static String buildNote(JsonNode data) {
        StringBuilder note = new StringBuilder();
        data.fields().forEachRemaining(entry -> {
            String key = entry.getKey();
            JsonNode value = entry.getValue();
            if (NOTE_EXCLUDED.contains(key) || value == null || value.isNull()
                    || !(value.isTextual() || value.isNumber() || value.isBoolean())) {
                return;
            }
            if (note.length() > 0) {
                note.append(NOTE_SEPARATOR);
            }
            note.append(key).append('=').append(JsonValues.jsString(value));
        });
        return note.toString();
    }

    private static double sum(ArrayNode labels, String field) {
        double total = 0d;
        for (JsonNode node : labels) {
            double value = JsonValues.jsNumber(node.get(field));
            if (!Double.isNaN(value) && value != 0d) {
                total += value;
            }
        }
        return total;
    }

    /** {@code typeof x === 'number'}：JSON 数字才算，字符串 {@code "3"} 不算。 */
    private static boolean isNumber(JsonNode value) {
        return value != null && value.isNumber();
    }
}
