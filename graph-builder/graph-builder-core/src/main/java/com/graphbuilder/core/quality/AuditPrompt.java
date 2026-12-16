package com.graphbuilder.core.quality;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 质检 prompt 组装，对应 {@code tools/graph-audit.js} 的
 * {@code auditPreambleLines}（:578）/ {@code nodeLines}（:634）/ {@code edgeDistributionLines}（:674）/
 * {@code groupedEdgesLines}（:690）/ {@code auditFocusLines}（:708）/ {@code buildAuditPrompt}（:748）/
 * {@code buildPartitionAuditPrompt}（:929）/ {@code buildGlobalAuditPrompt}（:965）。
 *
 * <p><b>三条路径共用同一份判定依据</b>：小图单次审查（{@link #buildAuditPrompt}）、大图分批审查
 * （{@link #buildPartitionAuditPrompt}）与跨批汇总（{@link #buildGlobalAuditPrompt}）都从
 * {@link #auditPreambleLines} 起手、以 {@link #auditFocusLines} 收尾，保证三者的结论口径一致、
 * 发现格式一致（可被 {@link GraphAudit#mergeAuditFindings} 合并）。
 *
 * <p>所有文本行都是<b>逐字节契约</b>：golden 的 {@code preamble} / {@code lines} / {@code prompt} /
 * {@code partitionPrompt} 四段直接存 Node 的实跑输出，Java 侧逐字比对。
 */
public final class AuditPrompt {

    /** 容器类型：没有业务内容时补 {@code children:<n>}，让模型能判断「聚合节点是否挂了叶子」。 */
    private static final List<String> CONTAINER_TYPES = List.of("AGGREGATE_INTENT", "ROOT", "DOMAIN", "CATEGORY");

    private AuditPrompt() {
    }

    /** {@code buildAuditPrompt} / {@code buildPartitionAuditPrompt} 的可选入参。 */
    public record PromptOptions(GraphAudit.ContentIndex contentIndex, JsonNode model) {

        public static PromptOptions none() {
            return new PromptOptions(null, null);
        }

        public static PromptOptions withContentIndex(GraphAudit.ContentIndex index) {
            return new PromptOptions(index, null);
        }
    }

    /** {@code buildPartitionAuditPrompt} 的 info 参数。 */
    public record BatchInfo(int batchNo, int batchTotal, int totalNodes, int totalEdges,
                            GraphAudit.ContentIndex contentIndex) {
    }

    // ───────────────────────── 共享判定依据 ─────────────────────────

    /**
     * 审查判定依据四节：一 schema / 二领域语义 / 三业务规则 / 四确定性发现。
     * 返回的列表<b>以空串结尾</b>（Node 侧最后 {@code lines.push('')}），拼接方直接续写即可。
     *
     * <p>{@code assetRules} 可以缺键（{@code rules} / {@code entityTypes} / {@code relationTypes}
     * 各自回落），但 {@code template} <b>不可为 null</b>：Node 直接解引用 {@code template.node_types}，
     * golden 的 {@code preamble.nullTemplate} 记的就是那次 TypeError。
     */
    public static List<String> auditPreambleLines(JsonNode template, JsonNode assetRules, JsonNode findings) {
        List<JsonNode> rules = array(assetRules == null ? null : assetRules.get("rules"));
        List<String> lines = new ArrayList<>();
        lines.add("你是知识图谱质检专家。审查下面这份图谱的质量问题。审查判定必须严格基于「模板 schema」与「业务规则」——不理解 schema 配置与建图要求的判断一律不要给出。");
        lines.add("");
        lines.add("一、模板 schema（字段全量）：");
        // Node 是 (template.node_types || [])：template 为 null 时**当场崩**（TypeError），
        // 照抄成 NPE —— 调用方（/audit-stream）在此之前必然已 loadTemplate 成功，实际不可达
        JsonNode nodeTypes = template.get("node_types");
        for (JsonNode type : array(nodeTypes)) {
            lines.add("- 节点类型 " + JsonValues.jsString(type.get("type")) + "（"
                    + (JsonValues.truthy(type.get("label")) ? JsonValues.jsString(type.get("label")) : "") + "）：");
            for (JsonNode field : array(type.get("fields"))) {
                StringBuilder line = new StringBuilder("  · ")
                        .append(JsonValues.jsString(field.get("key"))).append('：')
                        .append(JsonValues.truthy(field.get("type")) ? JsonValues.jsString(field.get("type")) : "string")
                        .append(JsonValues.truthy(field.get("required")) ? "（必填）" : "（可选）");
                JsonNode options = field.get("options");
                if (JsonValues.isArray(options) && options.size() > 0) {
                    line.append("，取值 ∈ ").append(join(options, "/"));
                }
                lines.add(line.toString());
            }
        }
        JsonNode edgeTypes = template.get("edge_types");
        for (JsonNode type : array(edgeTypes)) {
            StringBuilder line = new StringBuilder("- 边类型 ")
                    .append(JsonValues.jsString(type.get("type"))).append('（')
                    .append(JsonValues.truthy(type.get("label")) ? JsonValues.jsString(type.get("label")) : "")
                    .append("）：").append(join(arrayNode(type.get("source_types")), "/"))
                    .append(" → ").append(join(arrayNode(type.get("target_types")), "/"));
            JsonNode fields = type.get("fields");
            if (JsonValues.isArray(fields) && fields.size() > 0) {
                List<String> keys = new ArrayList<>();
                for (JsonNode field : fields) {
                    keys.add(JsonValues.jsString(field.get("key")));
                }
                line.append("；properties: ").append(String.join(", ", keys));
            }
            lines.add(line.toString());
        }
        lines.add("");
        lines.add("二、领域语义说明（节点/边类型的业务含义，用于判断类型-内容匹配与语义边界）：");
        JsonNode entityTypes = assetRules == null ? null : assetRules.get("entityTypes");
        if (JsonValues.truthy(entityTypes)) {
            for (String key : orderedKeys(entityTypes)) {
                JsonNode detail = entityTypes.get(key);
                if (JsonValues.truthy(detail) && JsonValues.truthy(detail.get("desc"))) {
                    lines.add("- " + key + "：" + JsonValues.jsString(detail.get("desc"))
                            + (JsonValues.truthy(detail.get("examples"))
                            ? "（例：" + JsonValues.jsString(detail.get("examples")) + "）" : ""));
                }
            }
        }
        JsonNode relationTypes = assetRules == null ? null : assetRules.get("relationTypes");
        if (JsonValues.truthy(relationTypes)) {
            for (String key : orderedKeys(relationTypes)) {
                JsonNode detail = relationTypes.get(key);
                if (JsonValues.truthy(detail) && JsonValues.truthy(detail.get("desc"))) {
                    lines.add("- " + key + "：" + JsonValues.jsString(detail.get("desc"))
                            + (JsonValues.truthy(detail.get("example"))
                            ? "（例：" + JsonValues.jsString(detail.get("example")) + "）" : ""));
                }
            }
        }
        lines.add("");
        lines.add("三、业务规则（质检判定依据，逐条核对图谱是否违背）：");
        if (rules.isEmpty()) {
            lines.add("（无）");
        }
        for (JsonNode rule : rules) {
            lines.add("- " + JsonValues.jsString(rule));
        }
        lines.add("");
        lines.add("四、确定性检查已发现（不要重复报告）：");
        List<JsonNode> found = array(findings);
        if (found.isEmpty()) {
            lines.add("（无）");
        }
        for (JsonNode item : found) {
            lines.add("- [" + JsonValues.jsString(item.get("severity")) + "] " + JsonValues.jsString(item.get("issue")));
        }
        lines.add("");
        return lines;
    }

    /** 重点排查类别与输出契约（全静态常量行，小图/分批审查共用）。 */
    public static List<String> auditFocusLines() {
        List<String> lines = new ArrayList<>();
        lines.add("重点排查（schema 与业务规则是判定参照，三类发现都有效）：");
        lines.add("A. 规则违背类（必须注明对应的字段/枚举/业务规则条款）：");
        lines.add("  - missing_relation：业务规则要求的关系缺失（如叶子意图未挂聚合意图、SLOT 未挂叶子意图）");
        lines.add("  - type_mismatch：节点类型与属性内容不匹配（如动作类内容建成了意图节点、领域名不属于该类型业务域）");
        lines.add("  - boundary_conflict：枚举语义边界冲突（如 intent_type 与名称语义不符：查询类意图标成了 DO；字段取值不在声明枚举内）");
        lines.add("B. 语义质量类（基于「领域语义说明」的语义判断，列出具体节点对即可，不必对应规则条款）：");
        lines.add("  - duplicate_nodes：不同名但语义相同的节点（如 风险测评/风险评测）");
        lines.add("  - suspicious_edge：连接语义不相关两端的边（按边类型语义判断）");
        lines.add("C. 语义充分性类（基于意图节点属性 intent_meta 判断，规则检查只看数量和维度覆盖，你需判断语义质量和内容充分度）：");
        lines.add("  - insufficient_utterances：意图典型说法质量不足（数量够但句式单一全是\"查X\"\"问X\"；缺少口语化/场景化/变体表述；utt 字段列出的说法代表性不够）");
        lines.add("  - utterance_dimension_gap：说法维度覆盖不足（确定性检查已识别≥2个维度缺失，你需判断缺失维度对召回率的实际影响）");
        lines.add("  - utterance_pattern_monotone：说法句式单一（确定性检查已识别同一首词占比≥70%，你需判断是否影响召回覆盖面）");
        lines.add("  - description_low_quality：描述质量不足——描述必须包含四要素：用户角色（谁用）+触发场景（什么时候用）+功能边界（包含/不包含什么）+产出结果（得到什么）。缺少任一要素应标记，尤其是功能边界缺失会导致相邻意图区分度不足");
        lines.add("  - description_utterance_mismatch：描述与说法语义不一致（确定性检查已识别描述核心动词族与说法不匹配，你需确认是否为实质性语义偏差）");
        lines.add("  - near_duplicate_description：近义描述高度相似（确定性检查已识别 Jaccard 相似度>0.75 的描述对，你需判断是否足以区分相邻意图）");
        lines.add("  - coverage_gap：明显缺少的用户目标/意图（根据领域语义说明和已有意图推断，图谱中应有的意图类型缺失）");
        lines.add("  - delivery_incomplete：交付链不完整（intent 配置了 fulfillment_kind=answer 但无 KNOWLEDGE_ANSWER 连接；fulfillment_kind=query 但 query_ref 缺失；有意图但无对应 BUSINESS_OBJECT 连接）");
        lines.add("  - semantic_overlap：不同 INTENT 节点语义高度重叠（表达同一用户目标但分别建了节点，应合并或明确边界区分）");
        lines.add("确有问题就明确列出；没有把握的具体判断不要凑数。");
        lines.add("输出纪律：同质问题（如大量节点同样缺连接、句式同样单一）必须合并为一条发现，issue 注明数量概括；node_ids 只列最有代表性的节点（最多 20 个），禁止逐节点罗列长清单——超长输出会被截断导致整批作废。");
        lines.add("输出严格 JSON 数组（不要 markdown 围栏），每项：");
        lines.add(focusShape());
        lines.add("最多 15 条；没有发现问题输出 []。");
        return lines;
    }

    /** {@code JSON.stringify({...})} 那一行的逐字节结果（键序即契约）。 */
    private static String focusShape() {
        ObjectNode shape = Json.obj();
        shape.put("severity", "high|medium|low");
        shape.put("category", "duplicate_nodes|missing_relation|type_mismatch|suspicious_edge|boundary_conflict"
                + "|insufficient_utterances|utterance_dimension_gap|utterance_pattern_monotone"
                + "|description_low_quality|description_utterance_mismatch|near_duplicate_description"
                + "|coverage_gap|delivery_incomplete|semantic_overlap|other");
        shape.set("node_ids", GraphAudit.textArray(List.of("涉及的节点 id 数组，可空")));
        shape.set("edge_ids", GraphAudit.textArray(List.of("涉及的边 id 数组，可空")));
        shape.put("issue", "一句话问题描述（规则违背类注明对应条款，语义质量类注明语义依据）");
        shape.put("suggestion", "一句话修复建议");
        return Json.stringify(shape);
    }

    // ───────────────────────── 图谱内容行 ─────────────────────────

    /**
     * 节点摘要行：{@code id|type|name|degree|内容摘要}。<b>degree 相对传入的边集</b>计算
     * （分批审查传的是批内边，于是 degree 是批内度数）。
     *
     * <p>内容摘要三段：{@code desc:<长度>(<48 字预览>)} / {@code utt:<条数>(<前 2 条各 16 字，';' 连接>)} /
     * {@code neg:<条数>}，以 {@code |} 连接。摘要为空且节点是容器类型时补 {@code children:<n>}。
     *
     * @param index 为 null 时退化为只输出结构信息（Node 侧 {@code if (contentIndex)} 的真值判定）
     */
    public static List<String> nodeLines(List<JsonNode> nodes, List<JsonNode> edges,
                                         GraphAudit.ContentIndex index) {
        Map<String, Integer> degree = new LinkedHashMap<>();
        for (JsonNode node : nodes) {
            degree.put(JsonValues.jsString(node.get("id")), 0);
        }
        for (JsonNode edge : edges) {
            bump(degree, JsonValues.jsString(edge.get("source")));
            bump(degree, JsonValues.jsString(edge.get("target")));
        }
        Map<String, Integer> childCount = new LinkedHashMap<>();
        for (JsonNode edge : edges) {
            String type = JsonValues.jsString(edge.get("type"));
            if ("has_child".equals(type) || "is_child_of".equals(type)) {
                childCount.merge(JsonValues.jsString(edge.get("source")), 1, Integer::sum);
            }
        }
        List<String> lines = new ArrayList<>();
        for (JsonNode node : nodes) {
            String nodeId = JsonValues.jsString(node.get("id"));
            JsonNode properties = node.get("properties");
            JsonNode name = GraphAudit.firstTruthy(properties == null ? null : properties.get("name"),
                    properties == null ? null : properties.get("title"));
            StringBuilder base = new StringBuilder(nodeId).append('|')
                    .append(JsonValues.jsString(node.get("type"))).append('|')
                    .append(name == null ? "" : JsonValues.jsString(name)).append('|')
                    .append(degree.getOrDefault(nodeId, 0));
            String meta = "";
            if (index != null) {
                GraphAudit.Content content = index.contentOf(nodeId);
                List<String> parts = new ArrayList<>();
                if (!content.description().isEmpty()) {
                    parts.add("desc:" + content.description().length()
                            + "(" + GraphAudit.slice(content.description(), GraphAudit.DESC_PREVIEW) + ")");
                }
                if (!content.aliases().isEmpty()) {
                    List<String> samples = new ArrayList<>();
                    for (String utterance : GraphAudit.slice(content.aliases(), GraphAudit.ALIAS_SAMPLE)) {
                        // aliases 已由 auditList 过过一遍 String()+trim，这里只剩 slice
                        samples.add(GraphAudit.slice(utterance, GraphAudit.ALIAS_PREVIEW));
                    }
                    parts.add("utt:" + content.aliases().size() + "(" + String.join(";", samples) + ")");
                }
                if (!content.negatives().isEmpty()) {
                    parts.add("neg:" + content.negatives().size());
                }
                meta = String.join("|", parts);
            }
            if (meta.isEmpty() && isContainerType(node.get("type"))) {
                meta = "children:" + childCount.getOrDefault(nodeId, 0);
            }
            lines.add(meta.isEmpty() ? base.toString() : base + "|" + meta);
        }
        return lines;
    }

    public static List<String> nodeLines(JsonNode nodes, JsonNode edges, GraphAudit.ContentIndex index) {
        return nodeLines(GraphAudit.listOf(nodes), GraphAudit.listOf(edges), index);
    }

    /**
     * 边端点类型分布摘要：{@code - T：A→B ×n，C→D ×m}。
     * 让模型一眼看到异常端点组合（裸扫长边清单会漏看位置靠后的违规）。
     */
    static List<String> edgeDistributionLines(List<JsonNode> edges) {
        Map<String, List<JsonNode>> byType = new LinkedHashMap<>();
        for (JsonNode edge : edges) {
            byType.computeIfAbsent(JsonValues.jsString(edge.get("type")), key -> new ArrayList<>()).add(edge);
        }
        List<String> lines = new ArrayList<>();
        for (String type : JsonValues.jsObjectKeys(byType.keySet())) {
            Map<String, Integer> pairs = new LinkedHashMap<>();
            for (JsonNode edge : byType.get(type)) {
                String key = GraphAudit.typeOr(edge.get("_sourceType"), "?") + "→"
                        + GraphAudit.typeOr(edge.get("_targetType"), "?");
                pairs.merge(key, 1, Integer::sum);
            }
            List<String> rendered = new ArrayList<>();
            for (String key : JsonValues.jsObjectKeys(pairs.keySet())) {
                rendered.add(key + " ×" + pairs.get(key));
            }
            lines.add("- " + type + "：" + String.join("，", rendered));
        }
        return lines;
    }

    /**
     * 按类型分组的边清单：{@code - T（共 n 条）：} + 每边 {@code   source -> target}。
     *
     * @param capPerType 走 JS 真值判定——{@code null} 与 {@code 0} 都表示全量
     */
    static List<String> groupedEdgesLines(List<JsonNode> edges, Integer capPerType) {
        Map<String, List<JsonNode>> byType = new LinkedHashMap<>();
        for (JsonNode edge : edges) {
            byType.computeIfAbsent(JsonValues.jsString(edge.get("type")), key -> new ArrayList<>()).add(edge);
        }
        boolean capped = capPerType != null && capPerType != 0;
        List<String> lines = new ArrayList<>();
        for (String type : JsonValues.jsObjectKeys(byType.keySet())) {
            List<JsonNode> group = byType.get(type);
            if (capped) {
                lines.add("- " + type + "（共 " + group.size() + " 条，列前 "
                        + Math.min(capPerType, group.size()) + " 条）：");
                group.stream().limit(capPerType).forEach(edge -> lines.add(endpointLine(edge)));
            } else {
                lines.add("- " + type + "（共 " + group.size() + " 条）：");
                group.forEach(edge -> lines.add(endpointLine(edge)));
            }
        }
        return lines;
    }

    private static String endpointLine(JsonNode edge) {
        return "  " + JsonValues.jsString(edge.get("source")) + " -> " + JsonValues.jsString(edge.get("target"));
    }

    // ───────────────────────── 三条路径的整段 prompt ─────────────────────────

    /**
     * 小图路径：图谱压缩摘要 → 单次全量语义审查 prompt。
     *
     * <p>节点/边在规模上限内全量入 prompt；超限才采样并<b>显式声明未覆盖</b>——
     * 但调用方（路由层）应在超限时改走 {@link PartitionedAudit}，这里的采样只是兜底。
     */
    public static String buildAuditPrompt(JsonNode document, JsonNode template, JsonNode findings,
                                          JsonNode assetRules, PromptOptions options) {
        PromptOptions opts = options == null ? PromptOptions.none() : options;
        List<JsonNode> nodes = GraphAudit.nodesOf(document);
        List<JsonNode> edges = GraphAudit.edgesOf(document);
        GraphAudit.ContentIndex index = opts.contentIndex() != null
                ? opts.contentIndex()
                : GraphAudit.buildContentIndex(document, opts.model());
        List<String> lines = new ArrayList<>(auditPreambleLines(template, assetRules, findings));
        lines.add("五、图谱内容（共 " + nodes.size() + " 节点 / " + edges.size() + " 边）：");
        List<JsonNode> shownNodes = nodes.size() <= GraphAudit.NODE_CAP
                ? nodes : new ArrayList<>(nodes.subList(0, GraphAudit.NODE_CAP));
        lines.add("节点（id|type|name|degree|内容摘要 — desc 为描述、utt 为召回说法条数与样例、neg 为负例数、children 为子节点数）：");
        lines.addAll(nodeLines(shownNodes, edges, index));
        if (shownNodes.size() < nodes.size()) {
            lines.add("（注意：节点超过 " + GraphAudit.NODE_CAP + "，仅列前 " + GraphAudit.NODE_CAP + "，其余 "
                    + (nodes.size() - shownNodes.size()) + " 个未纳入本次审查，结论仅针对已列节点）");
        }
        lines.add("");
        // 端点类型注入：_sourceType/_targetType 由调用上下文补（保持 nodeLines 纯净）
        Map<String, JsonNode> nodeTypeOf = new LinkedHashMap<>();
        for (JsonNode node : nodes) {
            nodeTypeOf.put(JsonValues.jsString(node.get("id")), node.get("type"));
        }
        List<JsonNode> taggedEdges = new ArrayList<>();
        for (JsonNode edge : edges) {
            taggedEdges.add(tagEndpoints(edge, nodeTypeOf));
        }
        lines.add("边端点类型分布（快速定位异常组合）：");
        lines.addAll(edgeDistributionLines(taggedEdges));
        lines.add("");
        if (edges.size() <= GraphAudit.EDGE_CAP) {
            lines.add("边（全量，按类型分组）：");
            lines.addAll(groupedEdgesLines(edges, null));
        } else {
            lines.add("边（按类型分组，每组最多 " + GraphAudit.EDGE_TYPE_CAP + " 条示例；图超过 "
                    + GraphAudit.EDGE_CAP + " 条边未能全量审查，结论仅针对已列边）：");
            lines.addAll(groupedEdgesLines(edges, GraphAudit.EDGE_TYPE_CAP));
        }
        lines.add("");
        lines.addAll(auditFocusLines());
        return String.join("\n", lines);
    }

    /**
     * 单批审查 prompt：与全量审查同一份判定依据（preamble）与输出契约（focus），
     * 本批节点/边全量列出并明确「必须逐一过目」，跨批引用边压缩列出。
     */
    public static String buildPartitionAuditPrompt(AuditPartition.Partition partition, List<String> preambleLines,
                                                   List<String> focusLines, BatchInfo info) {
        List<String> lines = new ArrayList<>(preambleLines);
        lines.add("【分批审查】全图共 " + info.totalNodes() + " 节点 / " + info.totalEdges()
                + " 边，超过单次审查上限，已切成 " + info.batchTotal() + " 批并行审查，本提示是第 "
                + info.batchNo() + "/" + info.batchTotal() + " 批。");
        lines.add("各批独立审查同一份 schema 与业务规则；跨批重复发现会在汇总层去重合并。你只需对本批内容负责，但本批列出的每个节点、每条边都必须逐一过目，不许抽样。需要对照其它批内容才能下的判断（如与未列出节点的语义重复）交给汇总层，不要猜测其它批内容。");
        lines.add("");
        lines.add("五、本批图谱内容（第 " + info.batchNo() + " 批：" + partition.nodes().size()
                + " 节点 / " + partition.internalEdges().size() + " 批内边）：");
        lines.add("节点（id|type|name|degree|内容摘要 — desc 为描述、utt 为召回说法条数与样例、neg 为负例数、children 为子节点数；degree 为批内度数）：");
        lines.addAll(nodeLines(partition.nodes(), partition.internalEdges(), info.contentIndex()));
        lines.add("");
        Map<String, JsonNode> nodeTypeOf = new LinkedHashMap<>();
        for (JsonNode node : partition.nodes()) {
            nodeTypeOf.put(JsonValues.jsString(node.get("id")), node.get("type"));
        }
        List<JsonNode> tagged = new ArrayList<>();
        for (JsonNode edge : partition.internalEdges()) {
            tagged.add(tagEndpoints(edge, nodeTypeOf));
        }
        lines.add("批内边端点类型分布：");
        lines.addAll(edgeDistributionLines(tagged));
        lines.add("");
        lines.add("批内边（全量，按类型分组）：");
        lines.addAll(groupedEdgesLines(partition.internalEdges(), null));
        lines.add("");
        lines.add("跨批引用边（本批节点与其它批节点之间的边，列前 " + GraphAudit.EXTERNAL_EDGE_CAP + " 条）：");
        List<AuditPartition.ExternalEdge> external = partition.externalEdges();
        if (external.isEmpty()) {
            lines.add("（无）");
        }
        external.stream().limit(GraphAudit.EXTERNAL_EDGE_CAP)
                .forEach(item -> lines.add("  " + item.edgeId() + "(" + item.edgeType() + ") -> " + item.otherId()));
        if (external.size() > GraphAudit.EXTERNAL_EDGE_CAP) {
            lines.add("  （另有 " + (external.size() - GraphAudit.EXTERNAL_EDGE_CAP) + " 条跨批边未列出）");
        }
        lines.add("");
        lines.addAll(focusLines);
        return String.join("\n", lines);
    }

    /**
     * 全局跨批一致性审查 prompt：全图节点清单（{@code id|type|name}）→ 语义重复 / 命名不一致 / 覆盖缺口。
     *
     * @param globalNodeListCap 为 null 时用 {@link GraphAudit#GLOBAL_NODE_LIST_CAP}
     */
    public static String buildGlobalAuditPrompt(JsonNode document, Integer globalNodeListCap) {
        int cap = globalNodeListCap == null ? GraphAudit.GLOBAL_NODE_LIST_CAP : globalNodeListCap;
        List<JsonNode> nodes = GraphAudit.nodesOf(document);
        List<String> lines = new ArrayList<>();
        lines.add("你是知识图谱质检专家。一份大图谱（共 " + nodes.size()
                + " 节点）已分批完成局部语义审查（类型匹配、规则违背、说法充分性等已由各批负责），现在只做跨批一致性汇总审查。");
        lines.add("只排查三类跨批问题，局部问题不要重复：");
        lines.add("- semantic_overlap：分布在清单不同位置的节点语义高度重叠（同义/近义名称、表达同一用户目标），应合并或明确边界区分");
        lines.add("- naming_inconsistency：同类型节点命名风格不一致（如同为查询类意图，一部分带「查询」前缀一部分不带，影响检索与消解）");
        lines.add("- coverage_gap：从全图类型分布推断明显缺失的用户目标/意图（谨慎判断，没有把握不要给）");
        lines.add("");
        Map<String, Integer> typeDist = new LinkedHashMap<>();
        for (JsonNode node : nodes) {
            typeDist.merge(JsonValues.jsString(node.get("type")), 1, Integer::sum);
        }
        List<String> rendered = new ArrayList<>();
        for (String type : JsonValues.jsObjectKeys(typeDist.keySet())) {
            rendered.add(type + " ×" + typeDist.get(type));
        }
        lines.add("一、类型分布：" + String.join("，", rendered));
        lines.add("");
        lines.add("二、全图节点清单（id|type|name）：");
        List<JsonNode> shown = nodes.size() <= cap ? nodes : new ArrayList<>(nodes.subList(0, cap));
        for (JsonNode node : shown) {
            JsonNode properties = node.get("properties");
            JsonNode name = GraphAudit.firstTruthy(properties == null ? null : properties.get("name"),
                    properties == null ? null : properties.get("title"));
            lines.add(JsonValues.jsString(node.get("id")) + "|" + JsonValues.jsString(node.get("type"))
                    + "|" + (name == null ? "" : JsonValues.jsString(name)));
        }
        if (shown.size() < nodes.size()) {
            lines.add("（节点超过 " + cap + "，仅列前 " + cap + "，其余 " + (nodes.size() - shown.size())
                    + " 个未纳入跨批清单，命名一致性判断仅针对已列节点）");
        }
        lines.add("");
        lines.add("输出严格 JSON 数组（不要 markdown 围栏），每项：");
        lines.add(globalShape());
        lines.add("最多 10 条；没有发现问题输出 []。");
        return String.join("\n", lines);
    }

    public static String buildGlobalAuditPrompt(JsonNode document) {
        return buildGlobalAuditPrompt(document, null);
    }

    private static String globalShape() {
        ObjectNode shape = Json.obj();
        shape.put("severity", "high|medium|low");
        shape.put("category", "semantic_overlap|naming_inconsistency|coverage_gap|other");
        shape.set("node_ids", GraphAudit.textArray(List.of("涉及的节点 id 数组")));
        shape.set("edge_ids", Json.arr());
        shape.put("issue", "一句话问题描述");
        shape.put("suggestion", "一句话修复建议");
        return Json.stringify(shape);
    }

    // ───────────────────────── 小工具 ─────────────────────────

    /** {@code {type, source, target, id, _sourceType, _targetType}} —— 端点类型注入后的边副本。 */
    private static JsonNode tagEndpoints(JsonNode edge, Map<String, JsonNode> nodeTypeOf) {
        ObjectNode tagged = Json.obj();
        tagged.set("type", edge.get("type"));
        tagged.set("source", edge.get("source"));
        tagged.set("target", edge.get("target"));
        tagged.set("id", edge.get("id"));
        JsonNode sourceType = nodeTypeOf.get(JsonValues.jsString(edge.get("source")));
        JsonNode targetType = nodeTypeOf.get(JsonValues.jsString(edge.get("target")));
        if (sourceType != null) {
            tagged.set("_sourceType", sourceType);
        }
        if (targetType != null) {
            tagged.set("_targetType", targetType);
        }
        return tagged;
    }

    /** {@code n.type === 'AGGREGATE_INTENT'} 等严格相等：只有字符串类型名才算容器。 */
    private static boolean isContainerType(JsonNode type) {
        return type != null && type.isTextual() && CONTAINER_TYPES.contains(type.textValue());
    }

    private static void bump(Map<String, Integer> degree, String key) {
        Integer current = degree.get(key);
        if (current != null) {
            degree.put(key, current + 1);
        }
    }

    /** {@code Object.keys(value)}（数组索引样式的键按数值升序排最前）。 */
    private static List<String> orderedKeys(JsonNode value) {
        List<String> keys = new ArrayList<>();
        value.fieldNames().forEachRemaining(keys::add);
        return JsonValues.jsObjectKeys(keys);
    }

    /** {@code Array.prototype.join(separator)}：null/undefined 元素输出空串，其余走 {@code String()}。 */
    private static String join(JsonNode array, String separator) {
        StringBuilder builder = new StringBuilder();
        if (JsonValues.isArray(array)) {
            for (JsonNode item : array) {
                if (builder.length() > 0) {
                    builder.append(separator);
                }
                builder.append(item == null || item.isNull() || item.isMissingNode() ? "" : JsonValues.jsString(item));
            }
        }
        return builder.toString();
    }

    private static JsonNode arrayNode(JsonNode value) {
        return JsonValues.isArray(value) ? value : Json.arr();
    }

    private static List<JsonNode> array(JsonNode value) {
        return GraphAudit.listOf(value);
    }
}
