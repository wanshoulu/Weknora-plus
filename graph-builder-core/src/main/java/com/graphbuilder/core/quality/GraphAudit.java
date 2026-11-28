package com.graphbuilder.core.quality;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.source.SourceModel;
import com.graphbuilder.core.text.JsNumbers;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 图谱质检（AI 质检）核心：确定性规则检查 + 多批发现合并 + 模型输出解析，
 * 对应 {@code tools/graph-audit.js}。prompt 组装在 {@link AuditPrompt}，
 * 连通片分批在 {@link AuditPartition}，分治编排在 {@link PartitionedAudit}。
 *
 * <p><b>取数口径</b>：规则与 prompt 的业务字段一律从 {@link SourceModel} 的规范化行读取，
 * 不从 {@code node.properties} 直接取。投影器把意图语义写进了 {@code properties.scenes}
 * （{@code retrieval_profile.aliases} / {@code negativeExamples}、
 * {@code semantic_definition.description}），节点上并不存在 {@code utterance_view} /
 * {@code intent_type} 等扁平字段——直接从节点取会静默读空，让依赖这些字段的规则全部空转。
 *
 * <p><b>作用域不硬绑类型名</b>：内容类规则（第 7–11 组）作用于「有业务内容的节点」
 * （{@link ContentIndex#hasContent}），而不是 {@code type === 'INTENT'}，
 * 换模板（LEAF/DOMAIN/自定义类型）后规则照样执行。
 *
 * <p><b>finding 形状恒定 6 键</b>：{@code {severity, category, node_ids, edge_ids, issue, suggestion}}，
 * 键序即契约（前端与合并去重都按这套字段读）。
 */
public final class GraphAudit {

    // ── AUDIT_LIMITS（graph-audit.js:28）：键序即契约，见 golden 的 limits 段 ──
    /** 小图路径：节点数在此之内全量入单次 prompt。 */
    public static final int NODE_CAP = 1000;
    /** 小图路径：边数在此之内全量入单次 prompt。 */
    public static final int EDGE_CAP = 1000;
    /** 超限时每种边类型在 prompt 里最多列几条示例。 */
    public static final int EDGE_TYPE_CAP = 200;
    /** 分治路径：每批节点上限（短 prompt 注意力可靠）。 */
    public static final int PARTITION_NODE_CAP = 300;
    /** 分治路径：每批边上限。 */
    public static final int PARTITION_EDGE_CAP = 400;
    /** 小于等于此规模的连通片并入「杂批」，避免批次数爆炸。 */
    public static final int SMALL_COMPONENT_MAX = 8;
    /** 分批 prompt 里跨批引用边最多列几条。 */
    public static final int EXTERNAL_EDGE_CAP = 80;
    /** 全局一致性 prompt 里全图节点清单上限。 */
    public static final int GLOBAL_NODE_LIST_CAP = 3000;
    /** 分治路径的并发批次数。 */
    public static final int AUDIT_CONCURRENCY = 4;
    /** 合并后的总发现上限。 */
    public static final int MAX_FINDINGS = 60;
    /** prompt 内每节点附带的描述摘要长度。 */
    public static final int DESC_PREVIEW = 48;
    /** prompt 内每条说法样例的截断长度。 */
    public static final int ALIAS_PREVIEW = 16;
    /** prompt 内每节点最多附几条说法样例。 */
    public static final int ALIAS_SAMPLE = 2;

    /** 审核流的 system prompt（Node 侧写在路由里，两侧共用同一句）。 */
    public static final String AUDIT_SYSTEM_PROMPT = "你是知识图谱质检专家，输出严格 JSON，不输出任何解释。";

    /** 近义描述判定：字符 2-gram 多重集的 Jaccard 相似度<b>严格大于</b>此值才算。 */
    private static final double NEAR_DUPLICATE_THRESHOLD = 0.75;
    /** 近义描述走分桶粗筛的规模门槛：超过则只比同桶，且总对数受 {@link #NEAR_DUPLICATE_PAIR_CAP} 限制。 */
    private static final int NEAR_DUPLICATE_FULL_SCAN_LIMIT = 800;
    private static final int NEAR_DUPLICATE_PAIR_CAP = 200;
    /** 参与近义比较的描述最短长度。 */
    private static final int NEAR_DUPLICATE_MIN_LENGTH = 8;
    /** 超度枢纽的度数门槛（意图图谱聚合挂 30+ 叶子属正常，故取 45）。 */
    private static final int HUB_DEGREE = 45;
    /** 说法条数的充分性门槛。 */
    private static final int UTTERANCE_MIN_COUNT = 6;
    /** 说法句式单一的首字集中度门槛。 */
    private static final double MONOTONE_RATIO = 0.7;
    /** 说法长度约束（playbook 经验：2–24 字）。 */
    private static final int ALIAS_MIN_LENGTH = 2;
    private static final int ALIAS_MAX_LENGTH = 24;

    private static final Pattern PLACEHOLDER_NAME = Pattern.compile(
            "^(未命名|新节点|新边|示例|example|placeholder|none|null|undefined)$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern DIGIT_RUN = Pattern.compile("\\d{3,}");
    private static final Pattern FENCED_JSON = Pattern.compile("```(?:json)?\\s*([\\s\\S]*?)```");

    /** 说法维度定义：四个维度各至少一条才算覆盖充分。 */
    private static final List<UttDimension> UTT_DIMENSIONS = List.of(
            new UttDimension("direct", "直接说法", Pattern.compile("^(查|看|搜|找|要|想看|想查)")),
            new UttDimension("colloquial", "口语化变体", Pattern.compile("(多少|还剩|有没有|是不是|到底|真的)")),
            new UttDimension("scene", "场景化表达", Pattern.compile("(如果|万一|比如|像.*那样|的时候|之后|之前)")),
            new UttDimension("operation", "操作型表达", Pattern.compile("^(怎么|如何|在哪|哪里|哪能|怎样)")));

    /** 描述核心动词族：用于判定「描述说查询、说法全是办理」这类语义不一致。 */
    private static final List<VerbFamily> VERB_FAMILIES = List.of(
            new VerbFamily("查询", List.of("查询", "查", "看", "搜", "找", "查看")),
            new VerbFamily("办理", List.of("办理", "开", "开通", "申请", "签约", "注册")),
            new VerbFamily("修改", List.of("修改", "改", "变更", "更新", "调整")),
            new VerbFamily("取消", List.of("取消", "撤销", "解除", "关闭", "注销")),
            new VerbFamily("转账", List.of("转账", "转", "汇款", "汇")),
            // Node 源字面量里 '还款' 写了三次（['还款','还','还款','还款']），照抄：
            // 列表只用于 `some(v => text.indexOf(v) >= 0)`，重复项不改变判定结果。
            new VerbFamily("还款", List.of("还款", "还", "还款", "还款")));

    /**
     * {@code JSON.parse} 的严格口径：关掉 {@code FAIL_ON_TRAILING_TOKENS} 会让
     * {@code [{"a":1}] 后面还有话} 这类回包被当成合法 JSON 接受，与 Node 分叉。
     */
    private static final ObjectReader STRICT_JSON =
            Json.mapper().reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private GraphAudit() {
    }

    /** {@code AUDIT_LIMITS} 的 JSON 形态（13 键，顺序与 Node 的对象字面量一致）。 */
    public static ObjectNode limits() {
        ObjectNode limits = Json.obj();
        limits.put("nodeCap", NODE_CAP);
        limits.put("edgeCap", EDGE_CAP);
        limits.put("edgeTypeCap", EDGE_TYPE_CAP);
        limits.put("partitionNodeCap", PARTITION_NODE_CAP);
        limits.put("partitionEdgeCap", PARTITION_EDGE_CAP);
        limits.put("smallComponentMax", SMALL_COMPONENT_MAX);
        limits.put("externalEdgeCap", EXTERNAL_EDGE_CAP);
        limits.put("globalNodeListCap", GLOBAL_NODE_LIST_CAP);
        limits.put("auditConcurrency", AUDIT_CONCURRENCY);
        limits.put("maxFindings", MAX_FINDINGS);
        limits.put("descPreview", DESC_PREVIEW);
        limits.put("aliasPreview", ALIAS_PREVIEW);
        limits.put("aliasSample", ALIAS_SAMPLE);
        return limits;
    }

    /** 超过单次审查上限 → 调用方应改走 {@link PartitionedAudit}。 */
    public static boolean needsPartitionedAudit(JsonNode document) {
        return nodesOf(document).size() > NODE_CAP || edgesOf(document).size() > EDGE_CAP;
    }

    // ───────────────────────── 内容索引 ─────────────────────────

    /** 单节点的业务内容；{@code hasRow} 为 false 时其余字段是空值而不是 null（调用方无需判空）。 */
    public record Content(String funcId, String name, String description, List<String> aliases,
                          List<String> negatives, List<String> keywords, List<String> termSets,
                          String parentId, String path, boolean hasRow) {

        /** golden 对拍用的 JSON 形态（10 键，顺序与 Node 的对象字面量一致）。 */
        public ObjectNode toJson() {
            ObjectNode result = Json.obj();
            result.put("funcId", funcId);
            result.put("name", name);
            result.put("description", description);
            result.set("aliases", textArray(aliases));
            result.set("negatives", textArray(negatives));
            result.set("keywords", textArray(keywords));
            result.set("termSets", textArray(termSets));
            result.put("parentId", parentId);
            result.put("path", path);
            result.put("hasRow", hasRow);
            return result;
        }
    }

    /**
     * 业务内容索引：nodeId → {@link SourceModel} 规范化行。
     *
     * <p>Node 侧用 {@code WeakMap} 把 document → index 缓存起来（反推源表约 40ms/次）。
     * Java 不复刻这个缓存：index 是 {@code (document, model)} 的纯函数，缓存只影响性能，
     * 而调用方（审核流编排与 {@link PartitionedAudit}）本来就只建一次并显式传递。
     */
    public static final class ContentIndex {

        private final Map<String, String> funcIdOf = new LinkedHashMap<>();
        private final Map<String, JsonNode> rowByNodeId = new LinkedHashMap<>();
        private final List<String> contentNodeIds = new ArrayList<>();
        private final String modelSource;
        private final int rowCount;
        private final JsonNode model;

        private ContentIndex(String modelSource, int rowCount, JsonNode model) {
            this.modelSource = modelSource;
            this.rowCount = rowCount;
            this.model = model;
        }

        public String modelSource() {
            return modelSource;
        }

        public int rowCount() {
            return rowCount;
        }

        public JsonNode model() {
            return model;
        }

        /** nodeId → funcId（插入序）；纯数字 id 的键序走 {@link JsonValues#jsObjectKeys}。 */
        public Map<String, String> funcIdOf() {
            return funcIdOf;
        }

        /** funcIdOf 的 JSON 形态（golden 对拍用）。 */
        public ObjectNode funcIdOfJson() {
            ObjectNode result = Json.obj();
            for (String key : JsonValues.jsObjectKeys(funcIdOf.keySet())) {
                result.put(key, funcIdOf.get(key));
            }
            return result;
        }

        public List<String> contentNodeIds() {
            return contentNodeIds;
        }

        /** 该节点是否有可审查的业务内容（描述或说法）。 */
        public boolean hasContent(String nodeId) {
            Content content = contentOf(nodeId);
            return !content.description().isEmpty() || !content.aliases().isEmpty();
        }

        public Content contentOf(String nodeId) {
            JsonNode row = rowByNodeId.get(nodeId);
            JsonNode source = row == null ? Json.obj() : row;
            return new Content(
                    funcIdOf.getOrDefault(nodeId, ""),
                    auditText(source.get("name")),
                    auditText(source.get("description")),
                    auditList(source.get("aliases")),
                    auditList(source.get("negatives")),
                    auditList(source.get("keywords")),
                    auditList(source.get("termSets")),
                    auditText(source.get("parentId")),
                    auditText(source.get("path")),
                    row != null);
        }
    }

    public static ContentIndex buildContentIndex(JsonNode document) {
        return buildContentIndex(document, null);
    }

    /**
     * @param model 调用方已有源表时传入（省一次反推）；此时 {@code modelSource} 是 {@code request}
     */
    public static ContentIndex buildContentIndex(JsonNode document, JsonNode model) {
        // Node: (document && document.nodes) || [] —— 与 nodesOf 的「null 文档即崩」刻意不同，
        // buildContentIndex 对 null 文档返回空索引（golden 的 contentIndex.nullDocument 钉住这一点）
        List<JsonNode> nodes = document == null ? List.of() : nodesOf(document);
        JsonNode sourceModel = model;
        String modelSource = "request";
        if (!JsonValues.truthy(sourceModel)) {
            // Node: try { fromGraphDocument } catch { model = null; modelSource = 'none' }
            try {
                sourceModel = SourceModel.fromGraphDocument(document, null);
                modelSource = "derived";
            } catch (RuntimeException error) {
                sourceModel = null;
                modelSource = "none";
            }
        }
        ContentIndex index = new ContentIndex(modelSource, rowsOf(sourceModel).size(), sourceModel);
        Map<String, JsonNode> rowByFuncId = new LinkedHashMap<>();
        for (JsonNode row : rowsOf(sourceModel)) {
            String funcId = auditText(row.get("funcId"));
            if (!funcId.isEmpty()) {
                rowByFuncId.put(funcId, row);
            }
        }
        for (JsonNode node : nodes) {
            if (node == null || !JsonValues.truthy(node.get("id"))) {
                continue;
            }
            String nodeId = JsonValues.jsString(node.get("id"));
            JsonNode properties = node.get("properties");
            JsonNode provenance = node.get("provenance");
            String funcId = auditText(JsonValues.truthy(properties == null ? null : properties.get("func_id"))
                    ? properties.get("func_id")
                    : (provenance == null ? null : provenance.get("funcId")));
            // 与 SourceModel.fromGraphDocument 完全一致的 funcId 推导，保证两侧键对齐
            if (funcId.isEmpty() || !SourceModel.ID_FORMAT.matcher(funcId).matches()) {
                funcId = SourceModel.generatedFuncId(nodeId);
            }
            index.funcIdOf.put(nodeId, funcId);
            index.rowByNodeId.put(nodeId, rowByFuncId.get(funcId));
        }
        for (JsonNode node : nodes) {
            if (node != null && JsonValues.truthy(node.get("id"))) {
                String nodeId = JsonValues.jsString(node.get("id"));
                if (index.hasContent(nodeId)) {
                    index.contentNodeIds.add(nodeId);
                }
            }
        }
        return index;
    }

    // ───────────────────────── 确定性规则 ─────────────────────────

    /** {@code deterministicAudit} 的第三个参数。 */
    public record AuditOptions(JsonNode model, ContentIndex contentIndex, boolean skipContentRules) {

        public static AuditOptions none() {
            return new AuditOptions(null, null, false);
        }

        public static AuditOptions withContentIndex(ContentIndex index) {
            return new AuditOptions(null, index, false);
        }

        public static AuditOptions structuralOnly() {
            return new AuditOptions(null, null, true);
        }
    }

    /**
     * 确定性规则检查（不发模型）。<b>11 组规则的出现顺序即契约</b>：
     * 结构类（1 孤立节点 / 2 同父同名与跨分支同名 / 3 占位名称 / 4 超度枢纽 / 5 模板无实例类型 /
     * 6 边端点与未声明边类型）在前，内容类（7 跨意图说法 / 8 描述重复 / 8b 近义描述 /
     * 9 说法条目与维度 / 9b 句式单一 / 9c 描述与说法不一致 / 10 别名长度与数字 / 11 父级归属）在后。
     *
     * @param options {@code skipContentRules} 为真时在第 6 组后返回，且不建内容索引
     */
    public static ArrayNode deterministicAudit(JsonNode document, JsonNode template, AuditOptions options) {
        AuditOptions opts = options == null ? AuditOptions.none() : options;
        List<JsonNode> nodes = iterableOf(document, "nodes");
        List<JsonNode> edges = iterableOf(document, "edges");
        ArrayNode findings = Json.arr();

        Map<String, Integer> degree = new LinkedHashMap<>();
        for (JsonNode node : nodes) {
            degree.put(JsonValues.jsString(node.get("id")), 0);
        }
        for (JsonNode edge : edges) {
            bump(degree, JsonValues.jsString(edge.get("source")));
            bump(degree, JsonValues.jsString(edge.get("target")));
        }

        // 1. 孤立节点（无任何边）
        List<String> orphans = new ArrayList<>();
        for (JsonNode node : nodes) {
            if (degree.getOrDefault(JsonValues.jsString(node.get("id")), 0) == 0) {
                orphans.add(JsonValues.jsString(node.get("id")));
            }
        }
        if (!orphans.isEmpty()) {
            findings.add(finding("medium", "orphan_node", orphans, List.of(),
                    "孤立节点：没有任何边连接（" + orphans.size() + " 个）",
                    "挂到所属聚合/对象，或确认无意义后删除"));
        }

        // 2. 同类型同名节点：同父同名 → medium 疑似重复；跨父同名 → low 命名区分建议
        Map<String, String> parentOf = new LinkedHashMap<>();
        for (JsonNode edge : edges) {
            String type = JsonValues.jsString(edge.get("type"));
            if ("has_child".equals(type) || "is_child_of".equals(type)) {
                parentOf.put(JsonValues.jsString(edge.get("target")), JsonValues.jsString(edge.get("source")));
            }
        }
        Map<String, List<String>> nameGroups = new LinkedHashMap<>();
        for (JsonNode node : nodes) {
            String name = displayName(node);
            if (name.isEmpty()) {
                continue;
            }
            nameGroups.computeIfAbsent(JsonValues.jsString(node.get("type")) + "||" + name,
                    key -> new ArrayList<>()).add(JsonValues.jsString(node.get("id")));
        }
        for (String key : JsonValues.jsObjectKeys(nameGroups.keySet())) {
            List<String> ids = nameGroups.get(key);
            if (ids.size() <= 1) {
                continue;
            }
            Map<String, List<String>> byParent = new LinkedHashMap<>();
            for (String id : ids) {
                String parent = parentOf.get(id);
                byParent.computeIfAbsent(parent == null || parent.isEmpty() ? "(root)" : parent,
                        bucket -> new ArrayList<>()).add(id);
            }
            List<String> duplicateIds = new ArrayList<>();
            for (String parent : JsonValues.jsObjectKeys(byParent.keySet())) {
                if (byParent.get(parent).size() > 1) {
                    duplicateIds.addAll(byParent.get(parent));
                }
            }
            String name = splitOnPipes(key);
            if (!duplicateIds.isEmpty()) {
                findings.add(finding("medium", "duplicate_nodes", duplicateIds, List.of(),
                        "同父同名节点疑似重复：" + name + "（" + duplicateIds.size() + " 个，同一父节点下）",
                        "语义相同则合并（保留信息量最大者），不同则改名区分"));
            }
            List<String> crossIds = ids.stream().filter(id -> !duplicateIds.contains(id)).toList();
            if (crossIds.size() > 1) {
                findings.add(finding("low", "same_name_cross_branch", crossIds, List.of(),
                        "跨分支同名节点：" + name + "（" + crossIds.size() + " 个，父节点各不相同，属合法条目）",
                        "建议按业务域加前缀区分（如「基金-首页」），提升向量检索区分度"));
            }
        }

        // 3. 占位名称（未命名/示例等）
        List<String> placeholders = new ArrayList<>();
        for (JsonNode node : nodes) {
            if (PLACEHOLDER_NAME.matcher(displayName(node)).matches()) {
                placeholders.add(JsonValues.jsString(node.get("id")));
            }
        }
        if (!placeholders.isEmpty()) {
            findings.add(finding("low", "placeholder_name", placeholders, List.of(),
                    "占位名称节点（未命名/示例等）：" + placeholders.size() + " 个", "补全真实名称"));
        }

        // 4. 超度枢纽（信息性提示）
        List<JsonNode> hubs = new ArrayList<>();
        for (JsonNode node : nodes) {
            if (degree.getOrDefault(JsonValues.jsString(node.get("id")), 0) >= HUB_DEGREE) {
                hubs.add(node);
            }
        }
        if (!hubs.isEmpty()) {
            List<String> hubIds = new ArrayList<>();
            List<String> labels = new ArrayList<>();
            for (JsonNode node : hubs) {
                hubIds.add(JsonValues.jsString(node.get("id")));
                JsonNode properties = orObject(node.get("properties"));
                JsonNode label = firstTruthy(properties.get("name"), properties.get("title"), node.get("id"));
                labels.add(JsonValues.jsString(label) + "(" + degree.get(JsonValues.jsString(node.get("id"))) + ")");
            }
            findings.add(finding("low", "hub_node", hubIds, List.of(),
                    "超度枢纽节点（度数 >= " + HUB_DEGREE + "）：" + String.join(", ", labels),
                    "确认该节点确为中心节点，或考虑拆分聚合"));
        }

        // 5. 模板声明但无实例的节点类型（信息性）
        if (JsonValues.truthy(template) && JsonValues.isArray(template.get("node_types"))) {
            Set<String> usedTypes = new LinkedHashSet<>();
            for (JsonNode node : nodes) {
                usedTypes.add(JsonValues.jsString(node.get("type")));
            }
            List<String> unused = new ArrayList<>();
            for (JsonNode type : template.get("node_types")) {
                if (!usedTypes.contains(JsonValues.jsString(type.get("type")))) {
                    unused.add(JsonValues.jsString(type.get("type")));
                }
            }
            if (!unused.isEmpty()) {
                findings.add(finding("low", "unused_type", List.of(), List.of(),
                        "模板声明但无实例的节点类型：" + String.join(", ", unused),
                        "按需补充该类型节点，或忽略"));
            }
        }

        // 6. 边端点类型违背模板约束 / 未声明边类型
        if (JsonValues.truthy(template) && JsonValues.isArray(template.get("edge_types"))
                && template.get("edge_types").size() > 0) {
            Map<String, JsonNode> nodeType = new LinkedHashMap<>();
            for (JsonNode node : nodes) {
                nodeType.put(JsonValues.jsString(node.get("id")), node.get("type"));
            }
            Map<String, JsonNode> edgeConstraint = new LinkedHashMap<>();
            for (JsonNode type : template.get("edge_types")) {
                edgeConstraint.put(JsonValues.jsString(type.get("type")), type);
            }
            List<JsonNode> badEndpoints = new ArrayList<>();
            List<JsonNode> undeclared = new ArrayList<>();
            for (JsonNode edge : edges) {
                JsonNode constraint = edgeConstraint.get(JsonValues.jsString(edge.get("type")));
                if (constraint == null) {
                    undeclared.add(edge);
                    continue;
                }
                JsonNode sourceType = nodeType.get(JsonValues.jsString(edge.get("source")));
                JsonNode targetType = nodeType.get(JsonValues.jsString(edge.get("target")));
                boolean bad = violates(constraint.get("source_types"), sourceType)
                        || violates(constraint.get("target_types"), targetType);
                if (bad) {
                    badEndpoints.add(edge);
                }
            }
            if (!badEndpoints.isEmpty()) {
                List<String> samples = new ArrayList<>();
                for (JsonNode edge : badEndpoints.subList(0, Math.min(5, badEndpoints.size()))) {
                    samples.add(JsonValues.jsString(edge.get("id")) + "（" + JsonValues.jsString(edge.get("type"))
                            + "：" + typeOr(nodeType.get(JsonValues.jsString(edge.get("source"))), "?")
                            + "→" + typeOr(nodeType.get(JsonValues.jsString(edge.get("target"))), "?") + "）");
                }
                List<String> edgeIds = new ArrayList<>();
                badEndpoints.forEach(edge -> edgeIds.add(JsonValues.jsString(edge.get("id"))));
                findings.add(finding("high", "invalid_edge_endpoint", List.of(), edgeIds,
                        "边端点类型违背模板约束（" + badEndpoints.size() + " 条）：" + String.join("，", samples)
                                + (badEndpoints.size() > 5 ? " 等" : ""),
                        "对照模板 edge_types 端点约束修正边类型或端点节点"));
            }
            if (!undeclared.isEmpty()) {
                List<String> samples = new ArrayList<>();
                for (JsonNode edge : undeclared.subList(0, Math.min(5, undeclared.size()))) {
                    samples.add(JsonValues.jsString(edge.get("type")));
                }
                List<String> edgeIds = new ArrayList<>();
                undeclared.forEach(edge -> edgeIds.add(JsonValues.jsString(edge.get("id"))));
                findings.add(finding("medium", "undeclared_edge_type", List.of(), edgeIds,
                        "使用了模板未声明的边类型（" + undeclared.size() + " 条）：" + String.join("，", samples),
                        "改用模板声明的边类型，或在模板中补充该类型"));
            }
        }

        // ── 第 7–11 组判定「业务内容」，取数走 contentIndex（source-model 规范化行）──
        if (opts.skipContentRules()) {
            return findings;
        }
        ContentIndex index = opts.contentIndex() != null
                ? opts.contentIndex()
                : buildContentIndex(document, opts.model());
        List<JsonNode> contentNodes = new ArrayList<>();
        for (JsonNode node : nodes) {
            if (node != null && JsonValues.truthy(node.get("id"))
                    && index.hasContent(JsonValues.jsString(node.get("id")))) {
                contentNodes.add(node);
            }
        }

        // 7. 跨意图说法去重：同一说法被多个节点认领时标记歧义
        Map<String, List<String>> utteranceOwner = new LinkedHashMap<>();
        for (JsonNode node : contentNodes) {
            String nodeId = JsonValues.jsString(node.get("id"));
            for (String utterance : index.contentOf(nodeId).aliases()) {
                if (utterance.isEmpty()) {
                    continue;
                }
                List<String> owners = utteranceOwner.computeIfAbsent(utterance, key -> new ArrayList<>());
                if (!owners.contains(nodeId)) {
                    owners.add(nodeId);
                }
            }
        }
        List<String> ambiguousUtterances = keysWithMoreThanOne(utteranceOwner);
        if (!ambiguousUtterances.isEmpty()) {
            List<String> ambiguousNodes = new ArrayList<>();
            for (String utterance : ambiguousUtterances) {
                for (String id : utteranceOwner.get(utterance)) {
                    if (!ambiguousNodes.contains(id)) {
                        ambiguousNodes.add(id);
                    }
                }
            }
            findings.add(finding("high", "cross_intent_utterance", slice(ambiguousNodes, 20), List.of(),
                    "跨意图重复说法（歧义）：" + ambiguousUtterances.size() + " 条说法同时出现在多个功能下，如「"
                            + String.join("、", slice(ambiguousUtterances, 3)) + "」",
                    "同一说法被多个功能认领时应全部丢弃（歧义说法交给下游裁决层）"));
        }

        // 8. 描述唯一性：跨功能描述重复会稀释向量空间
        Map<String, List<String>> descriptionOwner = new LinkedHashMap<>();
        for (JsonNode node : contentNodes) {
            String nodeId = JsonValues.jsString(node.get("id"));
            String description = index.contentOf(nodeId).description();
            if (description.isEmpty()) {
                continue;
            }
            descriptionOwner.computeIfAbsent(description, key -> new ArrayList<>()).add(nodeId);
        }
        List<String> duplicateDescriptions = keysWithMoreThanOne(descriptionOwner);
        if (!duplicateDescriptions.isEmpty()) {
            List<String> duplicateNodes = new ArrayList<>();
            for (String description : duplicateDescriptions) {
                duplicateNodes.addAll(descriptionOwner.get(description));
            }
            List<String> samples = new ArrayList<>();
            for (String description : slice(duplicateDescriptions, 2)) {
                samples.add(slice(description, 30));
            }
            findings.add(finding("high", "duplicate_description", slice(duplicateNodes, 20), List.of(),
                    "描述跨功能重复（稀释向量空间）：" + duplicateDescriptions.size() + " 条描述被多个功能共用，如「"
                            + String.join("」、「", samples) + "...」",
                    "每个功能的 description 必须跨功能唯一，禁止使用共享模板文案"));
        }

        // 8b. 近义描述：字符 2-gram 多重集 Jaccard > 0.75 的描述对
        findings.addAll(nearDuplicateFindings(contentNodes, index));

        // 9. 说法条目不足 + 词群维度覆盖
        List<String> lowUtterances = new ArrayList<>();
        List<DimensionGap> dimensionGaps = new ArrayList<>();
        for (JsonNode node : contentNodes) {
            String nodeId = JsonValues.jsString(node.get("id"));
            List<String> utterances = index.contentOf(nodeId).aliases();
            if (utterances.size() < UTTERANCE_MIN_COUNT) {
                lowUtterances.add(nodeId);
            }
            Set<String> covered = new LinkedHashSet<>();
            for (String raw : utterances) {
                String utterance = auditText(raw);
                for (UttDimension dimension : UTT_DIMENSIONS) {
                    if (!covered.contains(dimension.key()) && dimension.pattern().matcher(utterance).find()) {
                        covered.add(dimension.key());
                    }
                }
            }
            List<UttDimension> missing = UTT_DIMENSIONS.stream()
                    .filter(dimension -> !covered.contains(dimension.key())).toList();
            if (missing.size() >= 2) {
                dimensionGaps.add(new DimensionGap(nodeId, missing));
            }
        }
        if (!lowUtterances.isEmpty()) {
            findings.add(finding("medium", "insufficient_utterances", slice(lowUtterances, 20), List.of(),
                    "召回说法条目不足（<" + UTTERANCE_MIN_COUNT + "条）：" + lowUtterances.size() + " 个功能",
                    "补充说法至 ≥8 条，覆盖直接说法、口语化变体、场景化表达、操作型表达四个维度"));
        }
        if (!dimensionGaps.isEmpty()) {
            List<String> samples = new ArrayList<>();
            for (DimensionGap gap : slice(dimensionGaps, 3)) {
                List<String> labels = gap.missing().stream().map(UttDimension::label).toList();
                samples.add(String.join("+", labels));
            }
            List<String> ids = slice(dimensionGaps, 20).stream().map(DimensionGap::id).toList();
            findings.add(finding("medium", "utterance_dimension_gap", ids, List.of(),
                    "说法维度覆盖不足（≥2个维度缺失）：" + dimensionGaps.size() + " 个功能，缺维度如「"
                            + String.join("、", samples) + "」",
                    "每个维度至少1条：直接说法（查X/看X）、口语化变体（还有多少）、场景化表达（工资到账没）、操作型表达（怎么查/在哪看）"));
        }

        // 9b. 句式单一：同一首字占比 >= 70%
        List<Monotone> monotones = new ArrayList<>();
        for (JsonNode node : contentNodes) {
            String nodeId = JsonValues.jsString(node.get("id"));
            List<String> utterances = index.contentOf(nodeId).aliases();
            if (utterances.size() < 3) {
                continue;
            }
            Map<String, Integer> firstWords = new LinkedHashMap<>();
            for (String raw : utterances) {
                String utterance = auditText(raw);
                if (utterance.isEmpty()) {
                    continue;
                }
                String firstWord = utterance.substring(0, 1);
                firstWords.merge(firstWord, 1, Integer::sum);
            }
            double maxRatio = 0;
            String maxWord = "";
            // 键序走 jsObjectKeys：首字可能是数字字符，V8 会把「数组索引样式」的键提到最前
            for (String word : JsonValues.jsObjectKeys(firstWords.keySet())) {
                double ratio = (double) firstWords.get(word) / utterances.size();
                if (ratio > maxRatio) {
                    maxRatio = ratio;
                    maxWord = word;
                }
            }
            if (maxRatio >= MONOTONE_RATIO) {
                monotones.add(new Monotone(nodeId, maxWord, maxRatio, utterances.size()));
            }
        }
        if (!monotones.isEmpty()) {
            Monotone first = monotones.get(0);
            List<String> ids = slice(monotones, 20).stream().map(Monotone::id).toList();
            findings.add(finding("medium", "utterance_pattern_monotone", ids, List.of(),
                    "说法句式单一（同一首词占比≥70%）：" + monotones.size() + " 个功能，如「" + first.firstWord()
                            + "」开头占比" + JsNumbers.toFixed(first.ratio() * 100, 0) + "%",
                    "补充不同首词开头的说法，避免全部以同一动词开头"));
        }

        // 9c. 描述与说法语义一致性
        List<Mismatch> mismatches = new ArrayList<>();
        for (JsonNode node : contentNodes) {
            String nodeId = JsonValues.jsString(node.get("id"));
            Content content = index.contentOf(nodeId);
            String description = content.description();
            List<String> utterances = content.aliases();
            if (description.isEmpty() || utterances.size() < 3) {
                continue;
            }
            List<VerbFamily> families = VERB_FAMILIES.stream()
                    .filter(family -> family.verbs().stream().anyMatch(description::contains)).toList();
            if (families.isEmpty()) {
                continue;
            }
            String utteranceText = String.join(" ", utterances);
            boolean matched = families.stream()
                    .anyMatch(family -> family.verbs().stream().anyMatch(utteranceText::contains));
            if (!matched) {
                mismatches.add(new Mismatch(nodeId, families.get(0).label(),
                        slice(description, 20), String.join("、", slice(utterances, 3))));
            }
        }
        if (!mismatches.isEmpty()) {
            Mismatch first = mismatches.get(0);
            List<String> ids = slice(mismatches, 20).stream().map(Mismatch::id).toList();
            findings.add(finding("medium", "description_utterance_mismatch", ids, List.of(),
                    "描述与说法语义不一致：" + mismatches.size() + " 个功能的描述核心动词与说法不匹配，如描述为「"
                            + first.descriptionPreview() + "...」（动词族：" + first.descriptionVerb()
                            + "）但说法为「" + first.utteranceSample() + "」",
                    "检查描述的核心动词是否与说法的动词族一致，修正描述或补充匹配的说法"));
        }

        // 10. 别名长度约束（2-24 字，无连续 3 位以上数字）
        List<AliasHit> badLength = new ArrayList<>();
        List<AliasHit> badDigits = new ArrayList<>();
        for (JsonNode node : contentNodes) {
            String nodeId = JsonValues.jsString(node.get("id"));
            for (String raw : index.contentOf(nodeId).aliases()) {
                String utterance = auditText(raw);
                if (utterance.isEmpty()) {
                    continue;
                }
                if (utterance.length() < ALIAS_MIN_LENGTH || utterance.length() > ALIAS_MAX_LENGTH) {
                    badLength.add(new AliasHit(nodeId, utterance));
                }
                if (DIGIT_RUN.matcher(utterance).find()) {
                    badDigits.add(new AliasHit(nodeId, utterance));
                }
            }
        }
        if (!badLength.isEmpty()) {
            findings.add(finding("low", "alias_length",
                    slice(badLength, 20).stream().map(AliasHit::id).toList(), List.of(),
                    "说法长度不在2-24字范围：" + badLength.size() + " 条，如「"
                            + String.join("、", slice(badLength, 3).stream().map(AliasHit::alias).toList()) + "」",
                    "裁剪或改写超长/超短说法"));
        }
        if (!badDigits.isEmpty()) {
            findings.add(finding("low", "alias_digits",
                    slice(badDigits, 20).stream().map(AliasHit::id).toList(), List.of(),
                    "说法含连续3位以上数字：" + badDigits.size() + " 条，如「"
                            + String.join("、", slice(badDigits, 3).stream().map(AliasHit::alias).toList()) + "」",
                    "去除卡号/金额/日期等占位符"));
        }

        // 11. 父级归属校验：父功能 id 是否指向图中真实存在的节点
        Set<String> knownFuncIds = new LinkedHashSet<>();
        for (JsonNode node : nodes) {
            String funcId = index.funcIdOf.get(JsonValues.jsString(node.get("id")));
            if (funcId != null && !funcId.isEmpty()) {
                knownFuncIds.add(funcId);
            }
        }
        List<String> orphanParents = new ArrayList<>();
        for (JsonNode node : contentNodes) {
            String nodeId = JsonValues.jsString(node.get("id"));
            String parentId = index.contentOf(nodeId).parentId();
            if (parentId.isEmpty() || knownFuncIds.contains(parentId)) {
                continue;
            }
            orphanParents.add(nodeId);
        }
        if (!orphanParents.isEmpty()) {
            findings.add(finding("medium", "orphan_parent", slice(orphanParents, 20), List.of(),
                    "父级功能 id 指向图中不存在的节点：" + orphanParents.size()
                            + " 个功能（父子挂接缺失，检索时无法回溯层级）",
                    "修正 parentId，或补齐对应的父功能节点"));
        }
        return findings;
    }

    public static ArrayNode deterministicAudit(JsonNode document, JsonNode template) {
        return deterministicAudit(document, template, AuditOptions.none());
    }

    /** 8b：近义描述检测。小规模全比，超 {@value #NEAR_DUPLICATE_FULL_SCAN_LIMIT} 条按首 8 字分桶。 */
    private static List<JsonNode> nearDuplicateFindings(List<JsonNode> contentNodes, ContentIndex index) {
        List<Described> all = new ArrayList<>();
        for (JsonNode node : contentNodes) {
            String nodeId = JsonValues.jsString(node.get("id"));
            String description = index.contentOf(nodeId).description();
            if (description.length() >= NEAR_DUPLICATE_MIN_LENGTH) {
                all.add(new Described(nodeId, description));
            }
        }
        List<NearPair> pairs = new ArrayList<>();
        if (all.size() <= NEAR_DUPLICATE_FULL_SCAN_LIMIT) {
            for (int i = 0; i < all.size(); i += 1) {
                for (int j = i + 1; j < all.size(); j += 1) {
                    // 精确重复已在第 8 项报告
                    if (all.get(i).description().equals(all.get(j).description())) {
                        continue;
                    }
                    double similarity = jaccardChars(all.get(i).description(), all.get(j).description());
                    if (similarity > NEAR_DUPLICATE_THRESHOLD) {
                        pairs.add(new NearPair(all.get(i), all.get(j), similarity));
                    }
                }
            }
        } else {
            Map<String, List<Described>> buckets = new LinkedHashMap<>();
            for (Described item : all) {
                buckets.computeIfAbsent(slice(item.description(), 8), key -> new ArrayList<>()).add(item);
            }
            for (String key : JsonValues.jsObjectKeys(buckets.keySet())) {
                List<Described> list = buckets.get(key);
                for (int a = 0; a < list.size() && pairs.size() < NEAR_DUPLICATE_PAIR_CAP; a += 1) {
                    for (int b = a + 1; b < list.size() && pairs.size() < NEAR_DUPLICATE_PAIR_CAP; b += 1) {
                        if (list.get(a).description().equals(list.get(b).description())) {
                            continue;
                        }
                        double similarity = jaccardChars(list.get(a).description(), list.get(b).description());
                        if (similarity > NEAR_DUPLICATE_THRESHOLD) {
                            pairs.add(new NearPair(list.get(a), list.get(b), similarity));
                        }
                    }
                }
            }
        }
        if (pairs.isEmpty()) {
            return List.of();
        }
        List<String> nodeIds = new ArrayList<>();
        for (NearPair pair : slice(pairs, 10)) {
            nodeIds.add(pair.left().id());
            nodeIds.add(pair.right().id());
        }
        NearPair first = pairs.get(0);
        return List.of(finding("medium", "near_duplicate_description", nodeIds, List.of(),
                "近义描述高度相似（Jaccard>0.75，稀释向量空间）：" + pairs.size() + " 对描述，如「"
                        + slice(first.left().description(), 20) + "...」≈「"
                        + slice(first.right().description(), 20) + "...」(相似度"
                        + JsNumbers.toFixed(first.similarity(), 2) + ")",
                "近义描述需补充功能边界（包含/不包含什么）以区分相邻功能"));
    }

    /**
     * 字符 2-gram <b>多重集</b>的 Jaccard：交集取 {@code min}、并集取 {@code max}。
     * 任一串短于 6 字直接返回 0（样本太小，相似度没有意义）。
     */
    static double jaccardChars(String left, String right) {
        if (left == null || right == null || left.isEmpty() || right.isEmpty()
                || left.length() < 6 || right.length() < 6) {
            return 0;
        }
        Map<String, Integer> gramsLeft = bigrams(left);
        Map<String, Integer> gramsRight = bigrams(right);
        Set<String> allKeys = new LinkedHashSet<>(gramsLeft.keySet());
        allKeys.addAll(gramsRight.keySet());
        int intersection = 0;
        int union = 0;
        for (String key : JsonValues.jsObjectKeys(allKeys)) {
            int a = gramsLeft.getOrDefault(key, 0);
            int b = gramsRight.getOrDefault(key, 0);
            intersection += Math.min(a, b);
            union += Math.max(a, b);
        }
        return union > 0 ? (double) intersection / union : 0;
    }

    /** {@code substr(i, 2)} 是 UTF-16 code unit 切片，Java 的 {@code substring} 同口径。 */
    private static Map<String, Integer> bigrams(String text) {
        Map<String, Integer> grams = new LinkedHashMap<>();
        for (int index = 0; index < text.length() - 1; index += 1) {
            grams.merge(text.substring(index, index + 2), 1, Integer::sum);
        }
        return grams;
    }

    // ───────────────────────── 合并与解析 ─────────────────────────

    /** {@code SEV_RANK}：未知 severity 当 medium（rank 1）。 */
    static int severityRank(JsonNode finding) {
        String severity = finding == null ? "" : JsonValues.asText(finding.get("severity"));
        return switch (severity) {
            case "high" -> 0;
            case "low" -> 2;
            default -> 1;
        };
    }

    /**
     * 两组节点 id 的重叠率：命中数 / <b>较短</b>那组的长度。
     * 注意 Node 侧不去重 {@code b} 的命中次数（{@code b} 里重复的 id 会被数两次），照抄。
     */
    static double overlapRatio(List<String> left, List<String> right) {
        if (left.isEmpty() || right.isEmpty()) {
            return 0;
        }
        Set<String> set = new LinkedHashSet<>(left);
        int hits = 0;
        for (String id : right) {
            if (set.contains(id)) {
                hits += 1;
            }
        }
        return (double) hits / Math.min(left.size(), right.size());
    }

    /**
     * 多批发现合并：severity 排序（稳定）→ 按「类别 + 节点重叠」去重 → 截断上限。
     *
     * @param maxFindings {@code null} 或 {@code 0} 都回落到 {@value #MAX_FINDINGS}（Node 的 {@code || 60}）
     */
    public static ArrayNode mergeAuditFindings(List<ArrayNode> groups, Integer maxFindings) {
        List<JsonNode> all = new ArrayList<>();
        if (groups != null) {
            for (ArrayNode group : groups) {
                if (group == null) {
                    continue;
                }
                for (JsonNode item : group) {
                    if (JsonValues.truthy(item)) {
                        all.add(item);
                    }
                }
            }
        }
        // List.sort 与 Array.prototype.sort 同为稳定排序，同 rank 的保持 flatten 后的先后
        all.sort((left, right) -> Integer.compare(severityRank(left), severityRank(right)));
        List<JsonNode> accepted = new ArrayList<>();
        for (JsonNode candidate : all) {
            boolean duplicate = accepted.stream().anyMatch(existing -> isDuplicate(existing, candidate));
            if (!duplicate) {
                accepted.add(candidate);
            }
        }
        int limit = maxFindings == null || maxFindings == 0 ? MAX_FINDINGS : maxFindings;
        ArrayNode merged = Json.arr();
        accepted.stream().limit(Math.max(limit, 0)).forEach(merged::add);
        return merged;
    }

    public static ArrayNode mergeAuditFindings(List<ArrayNode> groups) {
        return mergeAuditFindings(groups, null);
    }

    private static boolean isDuplicate(JsonNode accepted, JsonNode candidate) {
        if (!JsonValues.jsString(accepted.get("category")).equals(JsonValues.jsString(candidate.get("category")))) {
            return false;
        }
        if (overlapRatio(idList(accepted.get("node_ids")), idList(candidate.get("node_ids"))) >= 0.5) {
            return true;
        }
        return idList(accepted.get("node_ids")).isEmpty() && idList(candidate.get("node_ids")).isEmpty()
                && slice(JsonValues.jsString(accepted.get("issue")), 40)
                .equals(slice(JsonValues.jsString(candidate.get("issue")), 40));
    }

    /**
     * 模型输出 → 标准化 finding 数组（围栏剥离 + {@code [}…{@code ]} 切片 + 字段清洗 + 上限 15）。
     *
     * @return 解析失败返回 {@code null}——「解析失败」<b>不等于</b>「无发现」，调用方必须区分
     */
    public static ArrayNode parseAuditResponse(String text) {
        String json = JsonValues.jsTrim(text == null ? "" : text);
        Matcher fence = FENCED_JSON.matcher(json);
        if (fence.find()) {
            json = JsonValues.jsTrim(fence.group(1));
        }
        int start = json.indexOf('[');
        int end = json.lastIndexOf(']');
        if (start >= 0 && end > start) {
            json = json.substring(start, end + 1);
        }
        JsonNode parsed = strictParse(json);
        if (parsed == null) {
            // 截断兜底：输出撞 maxTokens 断在半截时，截到最后一个完整对象再闭数组
            int lastObject = json.lastIndexOf('}');
            if (lastObject < 0) {
                return null;
            }
            parsed = strictParse(json.substring(0, lastObject + 1) + "]");
            if (parsed == null) {
                return null;
            }
        }
        if (!JsonValues.isArray(parsed)) {
            return null;
        }
        ArrayNode findings = Json.arr();
        for (JsonNode item : parsed) {
            if (!JsonValues.isObject(item)) {
                continue;
            }
            if (!JsonValues.truthy(item.get("issue")) && !JsonValues.truthy(item.get("suggestion"))) {
                continue;
            }
            findings.add(normalizeFinding(item));
            if (findings.size() >= 15) {
                break;
            }
        }
        return findings;
    }

    /** 六字段清洗：severity 非法回落 medium、category 缺省 other、id 列表非数组回落空、其余 String()。 */
    private static ObjectNode normalizeFinding(JsonNode item) {
        ObjectNode finding = Json.obj();
        String severity = JsonValues.asText(item.get("severity"));
        finding.put("severity",
                "high".equals(severity) || "medium".equals(severity) || "low".equals(severity) ? severity : "medium");
        finding.put("category", JsonValues.truthy(item.get("category"))
                ? JsonValues.jsString(item.get("category")) : "other");
        finding.set("node_ids", stringifiedIds(item.get("node_ids")));
        finding.set("edge_ids", stringifiedIds(item.get("edge_ids")));
        finding.put("issue", JsonValues.truthy(item.get("issue")) ? JsonValues.jsString(item.get("issue")) : "");
        finding.put("suggestion", JsonValues.truthy(item.get("suggestion"))
                ? JsonValues.jsString(item.get("suggestion")) : "");
        return finding;
    }

    private static ArrayNode stringifiedIds(JsonNode value) {
        ArrayNode result = Json.arr();
        if (JsonValues.isArray(value)) {
            for (JsonNode item : value) {
                result.add(JsonValues.jsString(item));
            }
        }
        return result;
    }

    private static JsonNode strictParse(String text) {
        try {
            return STRICT_JSON.readTree(text);
        } catch (Exception error) {
            return null;
        }
    }

    // ───────────────────────── 共用小工具 ─────────────────────────

    /** JS: {@code value === undefined || value === null ? '' : String(value).trim()}。 */
    static String auditText(JsonNode value) {
        return value == null || value.isNull() || value.isMissingNode()
                ? "" : JsonValues.jsTrim(JsonValues.jsString(value));
    }

    /** {@link #auditText(JsonNode)} 的字符串重载：{@code auditList} 的结果已 trim 过，再走一次是幂等的。 */
    static String auditText(String value) {
        return value == null ? "" : JsonValues.jsTrim(value);
    }

    /** JS: {@code (Array.isArray(value) ? value : []).map(auditText).filter(Boolean)}。 */
    static List<String> auditList(JsonNode value) {
        List<String> result = new ArrayList<>();
        if (JsonValues.isArray(value)) {
            for (JsonNode item : value) {
                String text = auditText(item);
                if (!text.isEmpty()) {
                    result.add(text);
                }
            }
        }
        return result;
    }

    /** JS 的 {@code String.prototype.slice(0, limit)}：按 UTF-16 code unit 截断，越界即取到末尾。 */
    static String slice(String text, int limit) {
        if (text == null) {
            return "";
        }
        return text.length() <= limit ? text : text.substring(0, limit);
    }

    static <T> List<T> slice(List<T> items, int limit) {
        return items.size() <= limit ? items : new ArrayList<>(items.subList(0, limit));
    }

    /** {@code String((n.properties && (n.properties.name || n.properties.title)) || '').trim()}。 */
    static String displayName(JsonNode node) {
        JsonNode properties = node == null ? null : node.get("properties");
        JsonNode candidate = null;
        if (JsonValues.truthy(properties)) {
            JsonNode name = properties.get("name");
            candidate = JsonValues.truthy(name) ? name : properties.get("title");
        }
        return JsonValues.truthy(candidate) ? JsonValues.jsTrim(JsonValues.jsString(candidate)) : "";
    }

    /** {@code properties.name || properties.title || node.id}（不 trim、不 String() 之外加工）。 */
    static JsonNode firstTruthy(JsonNode... values) {
        for (JsonNode value : values) {
            if (JsonValues.truthy(value)) {
                return value;
            }
        }
        return null;
    }

    static String typeOr(JsonNode value, String fallback) {
        return JsonValues.truthy(value) ? JsonValues.jsString(value) : fallback;
    }

    static ArrayNode textArray(List<String> values) {
        ArrayNode array = Json.arr();
        values.forEach(array::add);
        return array;
    }

    static List<String> idList(JsonNode value) {
        List<String> ids = new ArrayList<>();
        if (JsonValues.isArray(value)) {
            for (JsonNode item : value) {
                ids.add(JsonValues.jsString(item));
            }
        }
        return ids;
    }

    /** finding 的固定 6 键形状。 */
    static ObjectNode finding(String severity, String category, List<String> nodeIds, List<String> edgeIds,
                              String issue, String suggestion) {
        ObjectNode finding = Json.obj();
        finding.put("severity", severity);
        finding.put("category", category);
        finding.set("node_ids", textArray(nodeIds));
        finding.set("edge_ids", textArray(edgeIds));
        finding.put("issue", issue);
        finding.put("suggestion", suggestion);
        return finding;
    }

    /** {@code Object.keys(map).filter(k => map[k].length > 1)}，键序走 {@link JsonValues#jsObjectKeys}。 */
    private static List<String> keysWithMoreThanOne(Map<String, List<String>> map) {
        List<String> result = new ArrayList<>();
        for (String key : JsonValues.jsObjectKeys(map.keySet())) {
            if (map.get(key).size() > 1) {
                result.add(key);
            }
        }
        return result;
    }

    /** {@code Array.isArray(constraint) && constraint.length && constraint.indexOf(type) < 0}。 */
    private static boolean violates(JsonNode constraint, JsonNode actualType) {
        if (!JsonValues.isArray(constraint) || constraint.size() == 0) {
            return false;
        }
        for (JsonNode allowed : constraint) {
            if (allowed != null && allowed.equals(actualType)) {
                return false;
            }
        }
        return true;
    }

    /** {@code key.split('||')[1]}：分组键是 {@code type + '||' + name}。 */
    private static String splitOnPipes(String key) {
        String[] parts = key.split("\\|\\|", -1);
        return parts.length > 1 ? parts[1] : "";
    }

    private static void bump(Map<String, Integer> degree, String key) {
        Integer current = degree.get(key);
        if (current != null) {
            degree.put(key, current + 1);
        }
    }

    private static JsonNode orObject(JsonNode value) {
        return JsonValues.isObject(value) ? value : Json.obj();
    }

    /**
     * {@code document.nodes || []}。
     *
     * <p>两种「空」必须分开：{@code document} 本身是 null 时 Node 会崩在 {@code document.nodes}
     * 上（golden 的 {@code *nullDocument} 用例按台账 #104 双向登记了这一点，Java 侧同样抛
     * {@link NullPointerException}）；而 {@code nodes} 键缺失只是 {@code undefined || []}，回落空表。
     */
    public static List<JsonNode> nodesOf(JsonNode document) {
        if (document == null) {
            throw new NullPointerException("document is null");
        }
        return listOf(document.get("nodes"));
    }

    public static List<JsonNode> edgesOf(JsonNode document) {
        if (document == null) {
            throw new NullPointerException("document is null");
        }
        return listOf(document.get("edges"));
    }

    /**
     * {@code (document.<field> || [])} <b>后面紧跟 {@code .forEach(...)}</b> 的口径
     * （Node {@code tools/graph-audit.js:147-148}）：键缺失或假值回落空表，
     * 但<b>真值而非数组</b>时 Node 抛 {@code TypeError: <field>.forEach is not a function}
     * （{@code nodes.forEach} 在前、{@code edges.forEach} 在后，于是「{@code edges} 是字符串」
     * 只在 {@code nodes} 合法时才暴露）。
     *
     * <p>与 {@link #listOf} 的「非数组一律空表」<b>刻意不同</b>：后者服务的是
     * {@link #needsPartitionedAudit} 那类只读 {@code .length} 的调用方（{@code (document.nodes || []).length}
     * 对字符串 {@code 'nope'} 是 4、对 {@code {}} 是 {@code undefined}，都不抛）。
     * 两处不能合并——合并成「都抛」会让 {@code needsPartitionedAudit} 多出一条 Node 没有的失败路径，
     * 合并成「都折空表」会让 {@code deterministicAudit} 在 {@code edges:'nope'} 上静默返回结果，
     * 而 Node 是崩的（{@code /audit} 500、{@code audit-stream} 断流）。
     * golden 的 {@code edgesNotArrayStillAudits} 钉的就是后者。
     *
     * @throws NullPointerException {@code document} 为 null（Node 崩在 {@code document.nodes}，台账 #104）
     * @throws UnsupportedOperationException 字段是真值但不是数组
     */
    static List<JsonNode> iterableOf(JsonNode document, String field) {
        if (document == null) {
            throw new NullPointerException("document is null");
        }
        JsonNode value = document.get(field);
        if (!JsonValues.truthy(value)) {
            return List.of();
        }
        if (!JsonValues.isArray(value)) {
            throw new UnsupportedOperationException(field + ".forEach is not a function");
        }
        List<JsonNode> items = new ArrayList<>();
        value.forEach(items::add);
        return items;
    }

    /** {@code Array.isArray(value) ? value : []}——JS 的数组守卫，非数组一律空表。 */
    static List<JsonNode> listOf(JsonNode value) {
        List<JsonNode> items = new ArrayList<>();
        if (JsonValues.isArray(value)) {
            value.forEach(items::add);
        }
        return items;
    }

    private static List<JsonNode> rowsOf(JsonNode model) {
        if (!JsonValues.truthy(model)) {
            return List.of();
        }
        return listOf(model.get("rows"));
    }

    private record UttDimension(String key, String label, Pattern pattern) {
    }

    private record VerbFamily(String label, List<String> verbs) {
    }

    private record DimensionGap(String id, List<UttDimension> missing) {
    }

    private record Monotone(String id, String firstWord, double ratio, int count) {
    }

    private record Mismatch(String id, String descriptionVerb, String descriptionPreview, String utteranceSample) {
    }

    private record Described(String id, String description) {
    }

    private record NearPair(Described left, Described right, double similarity) {
    }

    private record AliasHit(String id, String alias) {
    }
}
