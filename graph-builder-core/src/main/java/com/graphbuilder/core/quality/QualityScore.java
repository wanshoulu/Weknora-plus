package com.graphbuilder.core.quality;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 图谱质量评分（纯函数，零 IO）—— 评分口径的唯一实现。
 *
 * <p>移植自 {@code tools/quality-score.js}。计分模型：
 * <pre>
 * Q_rule = min(cap, per × 该规则确定性 finding 数)
 * Q_dim  = Σ Q_rule
 * 维度分 = 100 × (1 - min(1, Q_dim / budget))
 * 总分   = 有效维度加权平均（源表缺失时召回/语义标记 skipped 并重新归一化）
 * 等级   = 90/75/60/40；存在阻断项时封顶 D
 * </pre>
 *
 * <p>输入只来自 quality-scan 的确定性 finding；LLM 语义 finding（{@code origin='semantic'}）
 * 不参与计分，只进入质检面板。
 */
public final class QualityScore {

    private static final List<Map.Entry<String, Integer>> GRADE_MIN = List.of(
            Map.entry("A", 90), Map.entry("B", 75), Map.entry("C", 60), Map.entry("D", 40));

    private static final Map<String, Integer> GRADE_RANK =
            Map.of("A", 0, "B", 1, "C", 2, "D", 3, "F", 4);

    private static final List<String> SCORED_DIMENSIONS = List.of("structure", "recall", "semantic");

    private QualityScore() {
    }

    public static String gradeOf(Integer overall) {
        if (overall == null) {
            return null;
        }
        for (Map.Entry<String, Integer> entry : GRADE_MIN) {
            if (overall >= entry.getValue()) {
                return entry.getKey();
            }
        }
        return "F";
    }

    /** 图连通性指标，对应 connectivityMetrics(document)。 */
    public static ConnectivityMetrics connectivityMetrics(JsonNode document) {
        JsonNode rawNodes = document == null ? null : document.get("nodes");
        JsonNode rawEdges = document == null ? null : document.get("edges");
        List<JsonNode> nodes = JsonValues.isArray(rawNodes) ? items(rawNodes) : List.of();
        List<JsonNode> edges = JsonValues.isArray(rawEdges) ? items(rawEdges) : List.of();
        if (nodes.isEmpty()) {
            return ConnectivityMetrics.empty(edges.size());
        }

        Map<String, List<String>> adjacency = new LinkedHashMap<>();
        for (JsonNode node : nodes) {
            String id = nodeId(node);
            if (!id.isEmpty()) {
                adjacency.put(id, new ArrayList<>());
            }
        }
        Set<String> connectedIds = new HashSet<>();
        for (JsonNode edge : edges) {
            if (!JsonValues.isObject(edge)) {
                continue;
            }
            String source = JsonValues.asText(edge.get("source"));
            String target = JsonValues.asText(edge.get("target"));
            if (!source.isEmpty()) {
                connectedIds.add(source);
            }
            if (!target.isEmpty()) {
                connectedIds.add(target);
            }
            if (adjacency.containsKey(source)) {
                adjacency.get(source).add(target);
            }
            if (adjacency.containsKey(target)) {
                adjacency.get(target).add(source);
            }
        }

        Set<String> seen = new HashSet<>();
        int components = 0;
        int largest = 0;
        for (JsonNode node : nodes) {
            String id = nodeId(node);
            if (id.isEmpty() || seen.contains(id)) {
                continue;
            }
            components += 1;
            int size = 0;
            Deque<String> stack = new ArrayDeque<>();
            stack.push(id);
            seen.add(id);
            while (!stack.isEmpty()) {
                String current = stack.pop();
                size += 1;
                for (String next : adjacency.getOrDefault(current, List.of())) {
                    if (next == null || next.isEmpty() || seen.contains(next) || !adjacency.containsKey(next)) {
                        continue;
                    }
                    seen.add(next);
                    stack.push(next);
                }
            }
            if (size > largest) {
                largest = size;
            }
        }

        int orphans = 0;
        for (JsonNode node : nodes) {
            String id = nodeId(node);
            if (!id.isEmpty() && !connectedIds.contains(id)) {
                orphans += 1;
            }
        }

        return new ConnectivityMetrics(nodes.size(), edges.size(), components,
                (double) largest / nodes.size(), (double) edges.size() / nodes.size(),
                (double) orphans / nodes.size());
    }

    /**
     * 报告体里的原始连通性指标（**不做 round3**，与 {@code score.metrics} 区分）。
     *
     * <p>键序与 Node 侧对象字面量一致；比率走 {@link Json#putNumber}，
     * 整值输出 {@code 0} 而非 {@code 0.0}。
     */
    public static ObjectNode metricsJson(ConnectivityMetrics metrics) {
        ObjectNode node = Json.obj();
        node.put("nodeCount", metrics.nodeCount());
        node.put("edgeCount", metrics.edgeCount());
        node.put("components", metrics.components());
        Json.putNumber(node, "largestRatio", metrics.largestRatio());
        Json.putNumber(node, "edgeNodeRatio", metrics.edgeNodeRatio());
        Json.putNumber(node, "orphanRatio", metrics.orphanRatio());
        return node;
    }

    /** 连通性维度得分：以最大连通子图占比为基线，叠加边节点比与孤立比例扣分。 */
    public static Integer connectivityScore(ConnectivityMetrics metrics) {
        if (metrics == null || metrics.nodeCount() == 0) {
            return null;
        }
        double value = 100 * metrics.largestRatio();
        double ratio = metrics.edgeNodeRatio();
        if (ratio < 0.3) {
            value -= 20;
        } else if (ratio < 0.6) {
            value -= 10;
        } else if (ratio > 4.0) {
            value -= 10;
        }
        if (metrics.orphanRatio() > 0.3) {
            value -= 10;
        }
        return (int) Math.round(Math.max(0, Math.min(100, value)));
    }

    /** 评分入参。{@code layers} 只需给出 source/graph 是否 skipped。 */
    public record Input(List<QualityFinding> findings, List<QualityRule> rules, ConnectivityMetrics metrics,
                        boolean sourceSkipped, boolean graphSkipped) {
    }

    /** 评分结果：{@code json} 为可直接下发的报告体，其余为门禁需要的强类型字段。 */
    public record Result(ObjectNode json, Integer overall, String grade, boolean blocking) {
    }

    public static Result score(Input input) {
        List<QualityFinding> findings = input.findings() == null ? List.of() : input.findings();
        List<QualityRule> rules = input.rules() == null || input.rules().isEmpty() ? QualityRules.RULES : input.rules();
        ConnectivityMetrics metrics = input.metrics();
        if (metrics == null || metrics.nodeCount() == 0) {
            return null;
        }

        Map<String, QualityRule> rulesById = new LinkedHashMap<>();
        for (QualityRule rule : rules) {
            rulesById.put(rule.id(), rule);
        }

        Map<String, Integer> perRuleCount = new LinkedHashMap<>();
        Map<String, Integer> dimIssues = new LinkedHashMap<>();
        dimIssues.put("structure", 0);
        dimIssues.put("recall", 0);
        dimIssues.put("semantic", 0);
        for (QualityFinding finding : findings) {
            if (finding == null || finding.ruleId() == null || finding.ruleId().isEmpty()) {
                continue;
            }
            // LLM 语义结果不参与计分，保证同一文档多次扫描分数一致
            if ("semantic".equals(finding.origin())) {
                continue;
            }
            QualityRule rule = rulesById.get(finding.ruleId());
            if (rule == null || rule.score() == null || !rule.score().graded()) {
                continue;
            }
            String dimension = rule.score().dimension();
            if (!dimIssues.containsKey(dimension)) {
                continue;
            }
            perRuleCount.merge(finding.ruleId(), 1, Integer::sum);
            dimIssues.merge(dimension, 1, Integer::sum);
        }

        Map<String, Double> dimQ = new HashMap<>();
        dimQ.put("structure", 0d);
        dimQ.put("recall", 0d);
        dimQ.put("semantic", 0d);
        for (Map.Entry<String, Integer> entry : perRuleCount.entrySet()) {
            ScoreSpec spec = rulesById.get(entry.getKey()).score();
            double penalty = Math.min(spec.cap(), spec.per() * entry.getValue());
            dimQ.merge(spec.dimension(), penalty, Double::sum);
        }

        ArrayNode dimensions = Json.arr();
        List<ObjectNode> dimensionList = new ArrayList<>();
        for (String key : SCORED_DIMENSIONS) {
            QualityRules.Dimension definition = QualityRules.DIMENSIONS.get(key);
            boolean skipped = input.sourceSkipped() && !"structure".equals(key);
            Integer value = skipped ? null
                    : (int) Math.round(Math.max(0,
                            100 * (1 - Math.min(1, dimQ.get(key) / definition.budget()))));
            ObjectNode dimension = dimension(key, definition.name(), value, definition.weight(),
                    dimIssues.get(key), skipped);
            dimensions.add(dimension);
            dimensionList.add(dimension);
        }

        Integer connection = connectivityScore(metrics);
        ObjectNode connectivity = dimension("connectivity", QualityRules.DIMENSIONS.get("connectivity").name(),
                connection, QualityRules.DIMENSIONS.get("connectivity").weight(), 0, connection == null);
        dimensions.add(connectivity);
        dimensionList.add(connectivity);

        int weightSum = 0;
        double weighted = 0;
        for (ObjectNode dimension : dimensionList) {
            if (dimension.get("skipped").booleanValue() || dimension.get("score").isNull()) {
                continue;
            }
            weightSum += dimension.get("weight").intValue();
            weighted += dimension.get("score").doubleValue() * dimension.get("weight").intValue();
        }
        Integer overall = weightSum > 0 ? (int) Math.round(weighted / weightSum) : null;

        boolean blocking = findings.stream().anyMatch(finding -> finding != null && finding.blocking());
        String grade = gradeOf(overall);
        // 阻断项无论如何不允许高于 D（保证「能发布 ⇒ 至少 C」）
        if (grade != null && blocking && GRADE_RANK.get(grade) < GRADE_RANK.get("D")) {
            grade = "D";
        }

        ObjectNode result = Json.obj();
        if (overall == null) {
            result.putNull("overall");
        } else {
            result.put("overall", overall);
        }
        if (grade == null) {
            result.putNull("grade");
        } else {
            result.put("grade", grade);
        }
        result.put("blocking", blocking);
        result.put("rulesVersion", QualityRules.SCORE_VERSION);
        result.set("dimensions", dimensions);

        ObjectNode metricsNode = Json.obj();
        metricsNode.put("nodeCount", metrics.nodeCount());
        metricsNode.put("edgeCount", metrics.edgeCount());
        metricsNode.put("components", metrics.components());
        Json.putNumber(metricsNode, "largestRatio", round3(metrics.largestRatio()));
        Json.putNumber(metricsNode, "edgeNodeRatio", round3(metrics.edgeNodeRatio()));
        Json.putNumber(metricsNode, "orphanRatio", round3(metrics.orphanRatio()));
        result.set("metrics", metricsNode);

        result.set("advice", buildAdvice(findings, rulesById, dimensionList));

        ArrayNode skippedLayers = Json.arr();
        if (input.sourceSkipped()) {
            skippedLayers.add("source");
        }
        result.set("skipped", skippedLayers);

        return new Result(result, overall, grade, blocking);
    }

    private static ObjectNode dimension(String key, String name, Integer score, int weight, int issues,
                                        boolean skipped) {
        ObjectNode node = Json.obj();
        node.put("key", key);
        node.put("name", name);
        if (score == null) {
            node.putNull("score");
        } else {
            node.put("score", score);
        }
        node.put("weight", weight);
        node.put("issues", issues);
        node.put("skipped", skipped);
        return node;
    }

    /**
     * 改进建议：只基于确定性 finding，保证预览 / 门禁口径一致。
     * 最多 8 条，顺序为 阻断项 → 可自动修复 → 需人工 → 维度短板。
     */
    private static ArrayNode buildAdvice(List<QualityFinding> findings, Map<String, QualityRule> rulesById,
                                         List<ObjectNode> dimensions) {
        List<ObjectNode> advice = new ArrayList<>();

        Map<String, List<QualityFinding>> blockerByRule = groupBy(findings,
                finding -> finding != null && finding.blocking(), QualityFinding::ruleId);
        for (String ruleId : sortedByCountDesc(blockerByRule)) {
            List<QualityFinding> list = blockerByRule.get(ruleId);
            QualityRule rule = rulesById.get(ruleId);
            String task = enhanceTaskOf(list.get(0), rule);
            boolean auto = !task.isEmpty();
            ObjectNode filter = Json.obj();
            filter.put("ruleId", ruleId);
            if (auto) {
                filter.put("task", task);
            }
            advice.add(adviceItem("blocker",
                    ruleLabel(rule, ruleId) + " " + list.size() + " 处" + (auto ? "（可一键增强）" : ""),
                    List.of(ruleId), list.size(), auto ? "enhance" : "quality-panel", filter, null));
        }

        Map<String, List<QualityFinding>> autofixByTask = groupBy(findings,
                finding -> finding != null && !finding.blocking() && !"semantic".equals(finding.origin())
                        && finding.enhance() != null && finding.enhance().auto(),
                finding -> {
                    String task = finding.enhance() == null ? "" : finding.enhance().task();
                    return task == null || task.isEmpty() ? "manual" : task;
                });
        for (String task : sortedByCountDesc(autofixByTask)) {
            List<QualityFinding> list = autofixByTask.get(task);
            String label = QualityRules.ENHANCE_TASKS.getOrDefault(task, task);
            Set<String> ruleIds = new LinkedHashSet<>();
            list.forEach(finding -> ruleIds.add(finding.ruleId()));
            ObjectNode filter = Json.obj();
            filter.put("task", task);
            advice.add(adviceItem("autofix", label + " " + list.size() + " 处",
                    new ArrayList<>(ruleIds), list.size(), "enhance", filter, null));
        }

        Map<String, List<QualityFinding>> manualByRule = groupBy(findings,
                finding -> finding != null && !finding.blocking() && !"semantic".equals(finding.origin())
                        && "warning".equals(finding.severity())
                        && !(finding.enhance() != null && finding.enhance().auto()),
                QualityFinding::ruleId);
        sortedByCountDesc(manualByRule).stream().limit(3).forEach(ruleId -> {
            List<QualityFinding> list = manualByRule.get(ruleId);
            QualityRule rule = rulesById.get(ruleId);
            String label = rule != null && rule.suggestion() != null && !rule.suggestion().isEmpty()
                    ? rule.suggestion() : ruleLabel(rule, ruleId);
            ObjectNode filter = Json.obj();
            filter.put("ruleId", ruleId);
            advice.add(adviceItem("manual", label, List.of(ruleId), list.size(), "locate", filter,
                    list.get(0).target()));
        });

        for (ObjectNode dimension : dimensions) {
            if (dimension.get("skipped").booleanValue() || dimension.get("score").isNull()) {
                continue;
            }
            if ("connectivity".equals(dimension.get("key").textValue())) {
                continue;
            }
            int score = dimension.get("score").intValue();
            int issues = dimension.get("issues").intValue();
            if (score >= 70 || issues <= 0) {
                continue;
            }
            advice.add(adviceItem("dimension",
                    dimension.get("name").textValue() + " " + score + " 分：" + issues + " 个问题需处理",
                    List.of(), issues, "quality-panel", Json.obj(), null));
        }

        ArrayNode result = Json.arr();
        advice.stream().limit(8).forEach(result::add);
        return result;
    }

    private static ObjectNode adviceItem(String kind, String label, List<String> ruleIds, int count,
                                         String action, ObjectNode filter, Map<String, Object> sampleTarget) {
        ObjectNode node = Json.obj();
        node.put("kind", kind);
        node.put("label", label);
        ArrayNode ids = Json.arr();
        ruleIds.forEach(ids::add);
        node.set("ruleIds", ids);
        node.put("count", count);
        node.put("action", action);
        node.set("filter", filter);
        if (sampleTarget != null && !sampleTarget.isEmpty()) {
            node.set("sampleTarget", Json.mapper().valueToTree(sampleTarget));
        }
        return node;
    }

    private static Map<String, List<QualityFinding>> groupBy(List<QualityFinding> findings,
                                                             java.util.function.Predicate<QualityFinding> filter,
                                                             java.util.function.Function<QualityFinding, String> keyOf) {
        Map<String, List<QualityFinding>> grouped = new LinkedHashMap<>();
        for (QualityFinding finding : findings) {
            if (!filter.test(finding)) {
                continue;
            }
            String key = keyOf.apply(finding);
            if (key == null || key.isEmpty()) {
                continue;
            }
            grouped.computeIfAbsent(key, ignored -> new ArrayList<>()).add(finding);
        }
        return grouped;
    }

    private static List<String> sortedByCountDesc(Map<String, List<QualityFinding>> grouped) {
        List<String> keys = new ArrayList<>(grouped.keySet());
        keys.sort(Comparator.comparingInt((String key) -> grouped.get(key).size()).reversed());
        return keys;
    }

    private static String ruleLabel(QualityRule rule, String ruleId) {
        return rule == null ? ruleId : ruleId + " " + rule.title();
    }

    private static String enhanceTaskOf(QualityFinding finding, QualityRule rule) {
        if (finding != null && finding.enhance() != null && finding.enhance().task() != null
                && !finding.enhance().task().isEmpty()) {
            return finding.enhance().task();
        }
        List<EnhanceTrigger> triggers = QualityRules.enhancersOf(rule);
        if (!triggers.isEmpty() && triggers.get(0).task() != null) {
            return triggers.get(0).task();
        }
        return "";
    }

    private static double round3(double value) {
        return Math.round(value * 1000) / 1000.0;
    }

    private static String nodeId(JsonNode node) {
        return JsonValues.isObject(node) ? JsonValues.asText(node.get("id")) : "";
    }

    private static List<JsonNode> items(JsonNode array) {
        List<JsonNode> list = new ArrayList<>();
        array.forEach(list::add);
        return list;
    }
}
