package com.graphbuilder.core.quality;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.json.Timestamps;
import com.graphbuilder.core.source.SourceModel;
import com.graphbuilder.core.template.EdgeProperties;
import com.graphbuilder.core.text.JsCollations;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * 增强提议生成（finding 驱动），移植自 {@code tools/enhance-proposals.js}。
 *
 * <p>按「规则 × 问题模式」分派增强任务：
 * <pre>
 * R01 描述与别名/词组语义不一致 → E01 召回素材对齐（描述视为人工确认，只改别名/词组）
 * R02 负例与别名冲突           → E02 负例清理（完全相同自动移除，语义等价转人工）
 * R03 描述跨功能冲突           → exact    完全相同：E03 建立 same_as 关系
 *                                semantic 高度相似：E04 建立 confusable_with 关系
 * R04 别名跨功能冲突           → exact    完全相同：E05 别名去重裁决 + E03 same_as
 *                                semantic 高度相似：E06 别名优化 + E04 confusable_with
 * G02 图谱结构缺陷             → E07 全量重投影
 * </pre>
 *
 * <p>G01（模板 schema 校验失败）没有增强任务：它是发布阻断项，重投影修不了源模型自身的
 * schema 违规，必须人工修正。这类 finding 会落进 {@code summary.uncoveredByRule}。
 *
 * <p>{@link #TASKS} 与 {@link QualityRules} 的 {@code enhance} 声明在类初始化时<b>双向校验</b>：
 * 任务引用的规则必须已注册且层级一致，规则声明的每个增强提示也必须被某个任务认领。
 * 任一侧改名或漏配都会在启动时直接抛错，而不是等到线上产不出提议才发现。
 *
 * <p>本类纯函数式：不修改 SourceModel / GraphDocument。语义类任务（E01 / E06）通过注入的
 * {@link LlmCall} 生成候选，未注入时 E01 记 deferred、E06 退化为人工提议。
 *
 * <p>与 Node 的一处结构性差异：Node 的 {@code propose} 是 {@code async} 函数，但 E01 / E06
 * 内部都是「按批次 {@code for} + {@code await}」的<b>顺序</b>执行，并没有并发。因此 Java 侧
 * 直接做成同步方法即可完全等价，不需要 {@link QualitySemantic} 那样的线程池。
 */
public final class EnhanceProposals {

    public static final int PROPOSAL_SCHEMA = 1;
    public static final int LLM_BATCH = 10;

    /** {@code maxLlmTargets} 的硬上限：再多的目标也不该一次性塞给模型。 */
    private static final int MAX_LLM_TARGETS_CAP = 2000;

    /** {@code noteDeferred} 的 detail 截断长度。 */
    private static final int DETAIL_LIMIT = 300;

    private static final String RECALL_ALIGN_PROMPT = "以下功能的业务描述已由人工确认，是唯一权威口径，绝对不要改写描述。\n"
            + "请据此优化召回素材：别名（aliases）与词组（termSets）。\n"
            + "要求：保留与描述一致的高价值说法；删除或改写与描述语义冲突的说法；别名、词组各自去重；不要照抄其他功能。\n"
            + "输出严格 JSON：{\"nodes\":[{\"func_id\":\"...\",\"aliases\":[\"...\"],\"termSets\":[\"...\"]}]}\n\n节点列表：\n";

    private static final String ALIAS_REFINE_PROMPT = "两个银行手机APP功能的别名语义高度相似，导致召回互相抢占。\n"
            + "以目标功能的描述（已人工确认，不得改动）为准，优化目标功能的别名：\n"
            + "删除或改写与对方功能语义重叠的说法，保留高价值且不冲突的别名，不要照抄对方别名。\n"
            + "输出严格 JSON：{\"nodes\":[{\"func_id\":\"...\",\"aliases\":[\"...\"]}]}\n\n节点列表：\n";

    private static final String OPTIMIZER_SYSTEM = "你是银行手机APP召回素材优化专家。只输出单个合法 JSON 对象，不输出任何解释。";

    /** 模型常把 JSON 裹在 markdown 代码块里，先剥壳再解析。 */
    private static final Pattern FENCED_JSON = Pattern.compile("```json\\s*", Pattern.CASE_INSENSITIVE);

    /**
     * 任务对规则的认领条目，对应 Node 的 {@code rules: [{id, mode?}]}。
     *
     * <p>{@code mode == null} 表示「不区分模式」（序列化时整个键不出现），与 {@code mode == ""}
     * 是两种写法但归一后等价——{@code text(undefined)} 也是空串。
     */
    public record RuleRef(String id, String mode) {

        public String normalizedMode() {
            return mode == null ? "" : mode.trim();
        }

        public ObjectNode toJson() {
            ObjectNode node = Json.obj();
            node.put("id", id);
            if (mode != null) {
                node.put("mode", mode);
            }
            return node;
        }
    }

    /** 一个增强任务的静态定义。 */
    public record Task(String id, String task, String label, String layer, String strategy, List<RuleRef> rules) {

        public ObjectNode toJson() {
            ObjectNode node = Json.obj();
            node.put("id", id);
            node.put("task", task);
            node.put("label", label);
            node.put("layer", layer);
            node.put("strategy", strategy);
            ArrayNode rulesNode = Json.arr();
            rules.forEach(rule -> rulesNode.add(rule.toJson()));
            node.set("rules", rulesNode);
            return node;
        }
    }

    /** {@code RULE_TASKS} 的条目：某规则的某个模式由哪个任务认领。 */
    public record RuleTask(String mode, Task task) {
    }

    public static final List<Task> TASKS;
    public static final Map<String, Task> TASK_BY_ID;
    /** 按 {@code rule.code}（不是 rule.id）索引——{@code finding.code} 才是分派键。 */
    public static final Map<String, List<RuleTask>> RULE_TASKS;

    static {
        List<Task> tasks = new ArrayList<>();
        tasks.add(new Task("E01", "recall_align", "召回素材对齐", "source", "llm",
                List.of(new RuleRef("R01", null))));
        tasks.add(new Task("E02", "negative_cleanup", "负例清理", "source", "mixed",
                List.of(new RuleRef("R02", null))));
        tasks.add(new Task("E03", "same_relation", "同义功能关系", "source", "rule",
                List.of(new RuleRef("R03", "exact"), new RuleRef("R04", "exact"))));
        tasks.add(new Task("E04", "confusable_relation", "易混淆关系", "source", "rule",
                List.of(new RuleRef("R03", "semantic"), new RuleRef("R04", "semantic"))));
        tasks.add(new Task("E05", "alias_ownership", "别名去重裁决", "source", "manual",
                List.of(new RuleRef("R04", "exact"))));
        tasks.add(new Task("E06", "alias_refine", "别名优化", "source", "llm",
                List.of(new RuleRef("R04", "semantic"))));
        tasks.add(new Task("E07", "reproject", "全量重投影", "graph", "action",
                List.of(new RuleRef("G02", null))));

        Map<String, Task> byId = new LinkedHashMap<>();
        Map<String, List<RuleTask>> ruleTasks = new LinkedHashMap<>();
        for (Task task : tasks) {
            if (byId.put(task.id(), task) != null) {
                throw new IllegalStateException("重复的增强任务 ID：" + task.id());
            }
            for (RuleRef entry : task.rules()) {
                QualityRule rule = QualityRules.ruleForId(entry.id());
                if (rule == null) {
                    throw new IllegalStateException("增强任务 " + task.id() + " 引用了未注册规则：" + entry.id());
                }
                String mode = entry.normalizedMode();
                if (!rule.layer().equals(task.layer())) {
                    throw new IllegalStateException("规则 " + entry.id() + " 的层级与增强任务 " + task.id() + " 不一致");
                }
                boolean declared = QualityRules.enhancersOf(rule).stream()
                        .anyMatch(trigger -> trigger.task().equals(task.task()) && trigger.mode().equals(mode));
                if (!declared) {
                    throw new IllegalStateException("规则 " + entry.id() + " 的 enhance 未声明任务 " + task.task()
                            + "（mode=" + (mode.isEmpty() ? "any" : mode) + "）");
                }
                List<RuleTask> list = ruleTasks.computeIfAbsent(rule.code(), key -> new ArrayList<>());
                boolean duplicated = list.stream()
                        .anyMatch(item -> item.mode().equals(mode) && item.task().task().equals(task.task()));
                if (duplicated) {
                    throw new IllegalStateException("规则 " + entry.id() + " 的同一模式被重复认领：" + task.id());
                }
                list.add(new RuleTask(mode, task));
            }
        }
        // 反向校验：注册表里的每条增强提示都必须有对应任务认领
        for (QualityRule rule : QualityRules.RULES) {
            for (EnhanceTrigger trigger : QualityRules.enhancersOf(rule)) {
                boolean claimed = ruleTasks.getOrDefault(rule.code(), List.of()).stream()
                        .anyMatch(item -> item.mode().equals(trigger.mode())
                                && item.task().task().equals(trigger.task()));
                if (!claimed) {
                    throw new IllegalStateException("规则 " + rule.id() + " 的增强提示 " + trigger.task()
                            + "（mode=" + (trigger.mode().isEmpty() ? "any" : trigger.mode())
                            + "）未被任何增强任务认领");
                }
            }
        }
        TASKS = List.copyOf(tasks);
        TASK_BY_ID = Collections.unmodifiableMap(byId);
        RULE_TASKS = Collections.unmodifiableMap(ruleTasks);
    }

    private EnhanceProposals() {
    }

    // ── 注入点 ──

    /**
     * 模型调用注入点，对应 Node 的 {@code llm.generate({task, prompt, system})}。
     *
     * <p>与 {@link QualitySemantic.LlmCall} 一样只返回文本：真实网关返回的就是文本，
     * 测试里的假实现同样返回文本，这样 {@link #parseJsonLoose} 的剥壳路径永远被覆盖到。
     * 抛出的 {@link RuntimeException} 会被当作「本批失败」，其 message 进入 deferred 的 detail。
     */
    public interface LlmCall {

        String generate(String taskId, String prompt, String system);
    }

    /** 进度回调。Node 侧是 {@code onProgress(progress)}，任务级与批次级共用同一形态。 */
    public interface ProgressListener {

        void onProgress(ObjectNode progress);
    }

    /**
     * @param model       源模型（可选；给了就 normalize）
     * @param document    图谱文档（可选）
     * @param template    图谱模板（可选，决定边属性白名单）
     * @param report      质检报告（可选；缺省时基于 model/document 现场扫描）
     * @param llm         模型调用（可选，null 表示无 LLM）
     * @param options     {@code {maxLlmTargets}}
     * @param proposalId  显式报告 ID，空则按 {@code 'ep-' + Date.now().toString(36) + '-' + 随机串} 生成
     * @param generatedAt 显式生成时间，空则取当前时钟
     */
    public record Options(JsonNode model, JsonNode document, JsonNode template, JsonNode report,
                          String assetId, LlmCall llm, JsonNode options, String proposalId,
                          String generatedAt, ProgressListener onProgress) {

        public static Options of(JsonNode model, JsonNode document, JsonNode template) {
            return new Options(model, document, template, null, null, null, null, null, null, null);
        }

        public Options withLlm(LlmCall value) {
            return new Options(model, document, template, report, assetId, value, options,
                    proposalId, generatedAt, onProgress);
        }

        public Options withProgress(ProgressListener value) {
            return new Options(model, document, template, report, assetId, llm, options,
                    proposalId, generatedAt, value);
        }
    }

    /** 按 finding 的 {@code code} + {@code values.mode} 找到应执行的增强任务。 */
    public static List<Task> tasksForFinding(String code, String mode) {
        String key = mode == null ? "" : mode.trim();
        List<RuleTask> claimed = RULE_TASKS.get(code);
        if (claimed == null) {
            return List.of();
        }
        List<Task> matched = new ArrayList<>();
        for (RuleTask item : claimed) {
            // mode 为空表示「不区分模式」，任何 finding 都认领
            if (item.mode().isEmpty() || item.mode().equals(key)) {
                matched.add(item.task());
            }
        }
        return matched;
    }

    private static List<Task> tasksForFinding(JsonNode finding) {
        JsonNode values = finding.get("values");
        return tasksForFinding(JsonValues.asText(finding.get("code")),
                JsonValues.jsText(JsonValues.truthy(values) ? values.get("mode") : values));
    }

    // ── 编排 ──

    /** 生成提议报告。返回体的键序与 Node 的 {@code propose()} 逐一对应。 */
    public static ObjectNode propose(Options options) {
        Options opts = options == null ? Options.of(null, null, null) : options;
        Ctx ctx = new Ctx(opts);
        List<ObjectNode> proposals = new ArrayList<>();
        Map<String, ObjectNode> index = new LinkedHashMap<>();
        Consumer<ObjectNode> add = proposal -> merge(index, proposals, proposal);

        // 只执行本轮真正有 finding 的任务，作为进度分母
        List<Task> activeTasks = new ArrayList<>();
        for (Task task : TASKS) {
            if (GENERATORS.containsKey(task.id())) {
                List<JsonNode> findings = ctx.findingsByTask.get(task.id());
                if (findings != null && !findings.isEmpty()) {
                    activeTasks.add(task);
                }
            }
        }
        ctx.progressTotal = activeTasks.size();
        int taskCount = activeTasks.isEmpty() ? 1 : activeTasks.size();
        if (ctx.onProgress != null) {
            ctx.onProgress.onProgress(progress(0, "task", null, "", 0, activeTasks.size()));
        }

        for (int taskIndex = 0; taskIndex < activeTasks.size(); taskIndex += 1) {
            Task task = activeTasks.get(taskIndex);
            ctx.progressIndex = taskIndex;
            ctx.progressTaskId = task.id();
            ctx.progressTask = task.label();
            if (ctx.onProgress != null) {
                ctx.onProgress.onProgress(progress(Math.min(99, round(taskIndex * 100d / taskCount)),
                        "task", task.id(), task.label(), taskIndex, activeTasks.size()));
            }
            try {
                GENERATORS.get(task.id()).generate(ctx, add);
            } catch (RuntimeException error) {
                noteDeferred(ctx, task.id(), "GENERATOR_FAILED", null, error.getMessage());
                ObjectNode entry = Json.obj();
                entry.put("taskId", task.id());
                entry.put("message", messageOf(error));
                if (ctx.errors == null) {
                    ctx.errors = Json.arr();
                }
                ctx.errors.add(entry);
            }
            if (ctx.onProgress != null) {
                ctx.onProgress.onProgress(progress(Math.min(99, round((taskIndex + 1) * 100d / taskCount)),
                        "task", task.id(), task.label(), taskIndex + 1, activeTasks.size()));
            }
        }

        ArrayNode sorted = sortProposals(proposals);
        ObjectNode summary = summarize(ctx, sorted);
        if (ctx.errors != null) {
            // errors 是 Object.assign 之外追加的键，落在 summary 的最后
            summary.set("errors", ctx.errors);
        }

        ObjectNode report = Json.obj();
        report.put("schema", PROPOSAL_SCHEMA);
        String proposalId = opts.proposalId() == null ? "" : opts.proposalId().trim();
        report.put("proposalId", proposalId.isEmpty() ? newProposalId() : proposalId);
        String generatedAt = opts.generatedAt() == null ? "" : opts.generatedAt().trim();
        report.put("generatedAt", generatedAt.isEmpty() ? Timestamps.now() : generatedAt);
        report.put("assetId", ctx.assetId);
        report.put("sourceDigest", ctx.model == null ? "" : JsonValues.jsText(ctx.model.get("canonicalDigest")));
        // report 恒非 null（缺省时内部会现场扫描或回落空报告），因此这两个键是否存在
        // 完全取决于报告体自己有没有——内部回落的空报告没有，JSON 里整个键都不出现
        copyIfPresent(ctx.report, report, "semanticDigest");
        copyIfPresent(ctx.report, report, "scanId");
        report.set("llm", ctx.llmStats());
        report.set("summary", summary);
        report.set("proposals", sorted);
        return report;
    }

    /** {@code 'ep-' + Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 8)}。 */
    private static String newProposalId() {
        return "ep-" + Long.toString(System.currentTimeMillis(), 36) + "-" + randomSuffix();
    }

    /**
     * {@code Math.random().toString(36).slice(2, 8)} 的等价物。
     *
     * <p>不能直接 {@code Long.toString(bits, 36)}：JS 把 0–1 的小数转成 {@code "0.xxxxx"} 再切掉
     * 前两位，长度是 6 位上下（尾部可能出现不足 6 位的情况，但概率极低）。这里取 30 位随机量
     * 转 36 进制后左侧补零到 6 位，长度恒定且分布等价，够用作 ID 尾串。
     *
     * <p>public 是因为 review-apply 的 {@code applyId} 用的是同一个尾串口径
     * （{@code 'ap-' + Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 8)}）。
     */
    public static String randomSuffix() {
        String base36 = Long.toString((long) (Math.random() * (1L << 30)), 36);
        StringBuilder builder = new StringBuilder(base36);
        while (builder.length() < 6) {
            builder.insert(0, '0');
        }
        return builder.substring(builder.length() - 6);
    }

    /**
     * 同 id 提议合并：同一目标/字段/动作/值可能被多条规则命中（R03 exact 与 R04 exact 都会
     * 指向同一对功能的 {@code same_as} 边），此时合并规则归因，不重复出提议。
     */
    private static void merge(Map<String, ObjectNode> index, List<ObjectNode> proposals, ObjectNode proposal) {
        if (proposal == null) {
            return;
        }
        String id = proposal.get("id").asText();
        ObjectNode existing = index.get(id);
        if (existing == null) {
            index.put(id, proposal);
            proposals.add(proposal);
            return;
        }
        unionInto(existing, "ruleIds", proposal.get("ruleIds"));
        unionInto(existing, "ruleCodes", proposal.get("ruleCodes"));
        if (existing.get("evidence").asText("").isEmpty() && !proposal.get("evidence").asText("").isEmpty()) {
            existing.put("evidence", proposal.get("evidence").asText());
        }
        // 跨功能问题的涉及功能取并集（同一提议可能被多条 finding 命中）
        JsonNode incoming = proposal.get("involvedFunctions");
        if (JsonValues.isArray(incoming) && incoming.size() > 0) {
            ArrayNode merged = JsonValues.isArray(existing.get("involvedFunctions"))
                    ? (ArrayNode) existing.get("involvedFunctions") : Json.arr();
            Set<String> seen = new LinkedHashSet<>();
            merged.forEach(item -> seen.add(item.get("funcId").asText("")));
            for (JsonNode item : incoming) {
                String funcId = item.get("funcId").asText("");
                if (seen.add(funcId)) {
                    merged.add(item.deepCopy());
                }
            }
            existing.set("involvedFunctions", merged);
        }
        // 合并后的问题清单按 findingId + message 去重，保证与规则归因一致
        JsonNode problems = proposal.get("problems");
        if (JsonValues.isArray(problems) && problems.size() > 0) {
            ArrayNode merged = JsonValues.isArray(existing.get("problems"))
                    ? (ArrayNode) existing.get("problems") : Json.arr();
            Set<String> seen = new LinkedHashSet<>();
            merged.forEach(item -> seen.add(problemKey(item)));
            for (JsonNode item : problems) {
                if (seen.add(problemKey(item))) {
                    merged.add(item.deepCopy());
                }
            }
            existing.set("problems", merged);
        }
    }

    private static String problemKey(JsonNode problem) {
        return problem.get("findingId").asText("") + "|" + problem.get("message").asText("");
    }

    private static void unionInto(ObjectNode target, String key, JsonNode incoming) {
        if (!JsonValues.isArray(incoming)) {
            return;
        }
        ArrayNode merged = JsonValues.isArray(target.get(key)) ? (ArrayNode) target.get(key) : Json.arr();
        Set<String> seen = new LinkedHashSet<>();
        merged.forEach(item -> seen.add(item.asText()));
        for (JsonNode item : incoming) {
            if (seen.add(item.asText())) {
                merged.add(item.deepCopy());
            }
        }
        target.set(key, merged);
    }

    /**
     * 排序口径全部走 {@code localeCompare}（{@link JsCollations}），四级：
     * taskId → target.funcId → field → id。Java 的 {@code List.sort} 与 JS 的
     * {@code Array.prototype.sort} 同为稳定排序，平局时保持生成顺序。
     */
    private static ArrayNode sortProposals(List<ObjectNode> proposals) {
        List<ObjectNode> sorted = new ArrayList<>(proposals);
        sorted.sort((left, right) -> {
            int taskDiff = JsCollations.compare(left.get("taskId").asText(""), right.get("taskId").asText(""));
            if (taskDiff != 0) {
                return taskDiff;
            }
            int funcDiff = JsCollations.compare(funcIdOf(left.get("target")), funcIdOf(right.get("target")));
            if (funcDiff != 0) {
                return funcDiff;
            }
            int fieldDiff = JsCollations.compare(left.get("field").asText(""), right.get("field").asText(""));
            if (fieldDiff != 0) {
                return fieldDiff;
            }
            return JsCollations.compare(left.get("id").asText(""), right.get("id").asText(""));
        });
        ArrayNode node = Json.arr();
        sorted.forEach(node::add);
        return node;
    }

    /** JS: {@code String(target.funcId || '')}。 */
    private static String funcIdOf(JsonNode target) {
        JsonNode funcId = target == null ? null : target.get("funcId");
        return JsonValues.truthy(funcId) ? JsonValues.jsString(funcId) : "";
    }

    private static ObjectNode summarize(Ctx ctx, ArrayNode proposals) {
        List<JsonNode> findings = ctx.reportFindings;
        List<JsonNode> unmapped = new ArrayList<>();
        int covered = 0;
        for (JsonNode finding : findings) {
            if (tasksForFinding(finding).isEmpty()) {
                unmapped.add(finding);
            } else {
                covered += 1;
            }
        }
        Map<String, Integer> uncoveredByRule = new LinkedHashMap<>();
        for (JsonNode finding : unmapped) {
            uncoveredByRule.merge(JsonValues.asText(finding.get("ruleId")), 1, Integer::sum);
        }
        Map<String, Integer> byTask = new LinkedHashMap<>();
        Map<String, Integer> byLayer = new LinkedHashMap<>();
        Map<String, Integer> byAction = new LinkedHashMap<>();
        int autoCount = 0;
        int manualCount = 0;
        for (JsonNode proposal : proposals) {
            byTask.merge(proposal.get("taskId").asText(""), 1, Integer::sum);
            byLayer.merge(proposal.get("layer").asText(""), 1, Integer::sum);
            byAction.merge(proposal.get("action").asText(""), 1, Integer::sum);
            JsonNode auto = proposal.get("auto");
            boolean notAuto = auto != null && auto.isBoolean() && !auto.booleanValue();
            if ("manual".equals(proposal.get("action").asText("")) || notAuto) {
                manualCount += 1;
            } else {
                autoCount += 1;
            }
        }
        ObjectNode summary = Json.obj();
        summary.put("findings", findings.size());
        summary.put("covered", covered);
        summary.put("uncovered", unmapped.size());
        summary.set("uncoveredByRule", countsNode(uncoveredByRule));
        summary.put("proposals", proposals.size());
        summary.set("byTask", countsNode(byTask));
        summary.set("byLayer", countsNode(byLayer));
        summary.set("byAction", countsNode(byAction));
        summary.put("autoCount", autoCount);
        summary.put("manualCount", manualCount);
        summary.set("deferred", ctx.deferred);
        summary.set("skipped", ctx.skipped);
        return summary;
    }

    private static ObjectNode countsNode(Map<String, Integer> counts) {
        ObjectNode node = Json.obj();
        counts.forEach(node::put);
        return node;
    }

    // ── 上下文 ──

    /** {@code buildContext} 的产物。所有生成器共享同一份，deferred / skipped 直接往里累加。 */
    private static final class Ctx {

        private final ObjectNode model;
        private final JsonNode document;
        private final JsonNode report;
        private final List<JsonNode> reportFindings;
        private final JsonNode template;
        private final String assetId;
        private final JsonNode options;
        private final List<JsonNode> rows;
        private final Map<String, JsonNode> rowsByFuncId = new LinkedHashMap<>();
        private final List<JsonNode> nodes;
        private final Map<String, JsonNode> nodesByFuncId = new LinkedHashMap<>();
        private final Map<String, List<JsonNode>> findingsByTask = new LinkedHashMap<>();
        private final LlmCall llm;
        private final ArrayNode deferred = Json.arr();
        private final ArrayNode skipped = Json.arr();
        private final ProgressListener onProgress;
        private ArrayNode errors;
        private int llmCalls;
        private int llmFailed;
        private int progressIndex;
        private int progressTotal;
        private String progressTaskId = "";
        private String progressTask = "";

        private Ctx(Options opts) {
            model = JsonValues.truthy(opts.model()) ? SourceModel.normalize(opts.model()) : null;
            document = JsonValues.truthy(opts.document()) ? opts.document() : null;
            JsonNode resolvedReport = opts.report();
            if (!JsonValues.truthy(resolvedReport)) {
                resolvedReport = model != null || document != null
                        ? QualityScan.scan(new QualityScan.Options(model, document, opts.template(),
                                text(opts.assetId()), null, null, null, null, false, false,
                                List.of(), List.of(), null)).report()
                        : emptyReport();
            }
            report = resolvedReport;
            reportFindings = JsonValues.isArray(report.get("findings")) ? list(report.get("findings")) : List.of();
            template = JsonValues.truthy(opts.template()) ? opts.template() : null;
            String requested = text(opts.assetId());
            if (requested.isEmpty() && model != null && JsonValues.truthy(model.get("assetId"))) {
                requested = JsonValues.jsText(model.get("assetId"));
            }
            assetId = requested;
            options = JsonValues.truthy(opts.options()) ? opts.options() : Json.obj();
            onProgress = opts.onProgress();
            llm = opts.llm();

            rows = new ArrayList<>();
            if (model != null && JsonValues.isArray(model.get("rows"))) {
                for (JsonNode row : model.get("rows")) {
                    if (SourceModel.RENDERABLE_STATUS.contains(JsonValues.jsText(row.get("rowStatus")))) {
                        rows.add(row);
                    }
                }
            }
            // JS 的 rowsByFuncId[funcId] = row 是「后者覆盖前者」
            for (JsonNode row : rows) {
                String funcId = JsonValues.jsText(row.get("funcId"));
                if (!funcId.isEmpty()) {
                    rowsByFuncId.put(funcId, row);
                }
            }
            nodes = document != null && JsonValues.isArray(document.get("nodes"))
                    ? list(document.get("nodes")) : List.of();
            // nodesByFuncId 相反，是「首个胜出」
            for (JsonNode node : nodes) {
                if (!JsonValues.truthy(node) || !JsonValues.truthy(node.get("id"))) {
                    continue;
                }
                JsonNode properties = node.get("properties");
                String funcId = JsonValues.jsText(JsonValues.truthy(properties) ? properties.get("func_id") : null);
                if (!funcId.isEmpty() && !nodesByFuncId.containsKey(funcId)) {
                    nodesByFuncId.put(funcId, node);
                }
            }
            for (JsonNode finding : reportFindings) {
                for (Task task : tasksForFinding(finding)) {
                    findingsByTask.computeIfAbsent(task.id(), key -> new ArrayList<>()).add(finding);
                }
            }
        }

        private static ObjectNode emptyReport() {
            ObjectNode report = Json.obj();
            report.set("findings", Json.arr());
            report.set("summary", Json.obj());
            report.set("layers", Json.obj());
            return report;
        }

        private ObjectNode llmStats() {
            ObjectNode node = Json.obj();
            node.put("available", llm != null);
            node.put("calls", llmCalls);
            node.put("failed", llmFailed);
            return node;
        }

        private List<JsonNode> findingsOf(String taskId) {
            return findingsByTask.getOrDefault(taskId, List.of());
        }
    }

    // ── 提议构造 ──

    /** {@code makeProposal} 的 {@code meta} 参数。缺省值即 Node 侧 {@code info.xxx || 默认} 的那一组。 */
    private static final class Meta {

        private List<String> ruleIds = List.of();
        private List<String> ruleCodes = List.of();
        private List<JsonNode> findings = List.of();
        private String source = "rule";
        private Double confidence;
        private Boolean auto;
        private String status = "";
        private String evidence = "";
        private JsonNode rejected;
        private ObjectNode patch;

        private Meta findings(List<JsonNode> value) {
            findings = value;
            ruleIds = distinct(value, finding -> JsonValues.asText(finding.get("ruleId")));
            ruleCodes = distinct(value, finding -> JsonValues.asText(finding.get("code")));
            return this;
        }

        private Meta source(String value) {
            source = value;
            return this;
        }

        private Meta confidence(double value) {
            confidence = value;
            return this;
        }

        private Meta auto(boolean value) {
            auto = value;
            return this;
        }

        private Meta status(String value) {
            status = value;
            return this;
        }

        private Meta evidence(String value) {
            evidence = value;
            return this;
        }

        private Meta rejected(JsonNode value) {
            rejected = value;
            return this;
        }

        private Meta patch(ObjectNode value) {
            patch = value;
            return this;
        }
    }

    private static List<String> distinct(List<JsonNode> findings, Function<JsonNode, String> mapper) {
        Set<String> seen = new LinkedHashSet<>();
        for (JsonNode finding : findings) {
            seen.add(mapper.apply(finding));
        }
        return new ArrayList<>(seen);
    }

    /**
     * 构造一条提议。
     *
     * <p>两条硬规则：
     * <ul>
     *   <li>{@code action === 'manual' && target.kind === 'document'} → 返回 null。文档级人工
     *       提议无法定位到具体行/场景，审核人无据可改；</li>
     *   <li>{@code involvedFunctions} 只在<b>多于一个</b>功能时才写键，{@code rejected} 只在
     *       真的是数组时才写键——JS 侧这两个字段的值是 {@code undefined}，
     *       {@code JSON.stringify} 直接丢键，与写 {@code null} / {@code []} 不是同一份文件。</li>
     * </ul>
     */
    private static ObjectNode makeProposal(Ctx ctx, Task task, ObjectNode target, String field, String action,
                                           JsonNode current, JsonNode proposed, Meta meta) {
        if ("manual".equals(action) && target != null && "document".equals(JsonValues.asText(target.get("kind")))) {
            return null;
        }
        Meta info = meta == null ? new Meta() : meta;
        JsonNode value = proposed == null || proposed.isMissingNode() ? com.fasterxml.jackson.databind.node.NullNode.getInstance() : proposed;
        String id = proposalId(task.id(), target, field, action, value);
        // 目标补全功能名：审核/编辑时与质检问题里的对象口径一致（草稿或版本文档都能显示）
        String targetFuncId = JsonValues.jsText(target == null ? null : target.get("funcId"));
        JsonNode targetNode = targetFuncId.isEmpty() ? null : ctx.nodesByFuncId.get(targetFuncId);
        String resolvedTitle = target != null && JsonValues.truthy(target.get("nodeTitle"))
                ? "" : nodeTitleOf(targetNode);
        ObjectNode targetOut = target;
        if (!resolvedTitle.isEmpty()) {
            targetOut = target == null ? Json.obj() : target.deepCopy();
            targetOut.put("nodeTitle", resolvedTitle);
        }
        List<ObjectNode> involved = involvedFunctionsOf(ctx, info.findings, targetOut);

        ObjectNode proposal = Json.obj();
        proposal.put("id", id);
        proposal.put("taskId", task.id());
        proposal.put("task", task.task());
        proposal.put("title", task.label());
        proposal.put("layer", task.layer());
        ArrayNode ruleIds = Json.arr();
        info.ruleIds.forEach(ruleIds::add);
        proposal.set("ruleIds", ruleIds);
        ArrayNode ruleCodes = Json.arr();
        info.ruleCodes.forEach(ruleCodes::add);
        proposal.set("ruleCodes", ruleCodes);
        proposal.set("target", targetOut == null ? Json.obj() : targetOut);
        if (involved.size() > 1) {
            ArrayNode involvedNode = Json.arr();
            involved.forEach(involvedNode::add);
            proposal.set("involvedFunctions", involvedNode);
        }
        proposal.put("field", field);
        proposal.put("action", action);
        proposal.set("current", current == null || current.isMissingNode()
                ? com.fasterxml.jackson.databind.node.NullNode.getInstance() : current.deepCopy());
        proposal.set("proposed", value);
        proposal.put("source", info.source);
        Json.putNumber(proposal, "confidence", info.confidence == null ? 0.9d : info.confidence);
        // JS: info.auto !== false && action !== 'manual'
        proposal.put("auto", (info.auto == null || info.auto) && !"manual".equals(action));
        proposal.put("status", info.status.isEmpty() ? ("manual".equals(action) ? "manual" : "proposed") : info.status);
        proposal.put("evidence", info.evidence);
        ArrayNode problems = Json.arr();
        for (JsonNode finding : info.findings) {
            ObjectNode problem = Json.obj();
            problem.put("findingId", JsonValues.jsText(finding.get("id")));
            problem.put("ruleId", JsonValues.jsText(finding.get("ruleId")));
            problem.put("code", JsonValues.jsText(finding.get("code")));
            problem.put("severity", JsonValues.jsText(finding.get("severity")));
            problem.put("title", JsonValues.jsText(finding.get("title")));
            problem.put("message", JsonValues.jsText(finding.get("message")));
            problem.put("suggestion", JsonValues.jsText(finding.get("suggestion")));
            JsonNode problemTarget = finding.get("target");
            if (JsonValues.truthy(problemTarget)) {
                problem.set("target", problemTarget.deepCopy());
            } else {
                problem.putNull("target");
            }
            problems.add(problem);
        }
        proposal.set("problems", problems);
        if (JsonValues.isArray(info.rejected)) {
            proposal.set("rejected", info.rejected.deepCopy());
        }
        if (info.patch != null) {
            proposal.set("patch", info.patch);
        } else {
            String kind = JsonValues.asText(target.get("kind"));
            ObjectNode patch = Json.obj();
            patch.put("kind", "row".equals(kind) ? "source-row" : ("document".equals(kind) ? "document" : "scene"));
            patch.put("field", field);
            patch.put("op", action);
            patch.set("value", value);
            proposal.set("patch", patch);
        }
        return proposal;
    }

    /**
     * 提议 ID：对「任务 + 目标 + 字段 + 动作 + 候选值」的稳定序列化取 sha1 前 16 位。
     *
     * <p>值必须先过 {@link SourceModel#stableValue}（递归排序对象键）再序列化，否则同一候选
     * 因为键序不同会算出两个 ID，失去「多条规则命中同一提议时合并归因」的能力。
     */
    private static String proposalId(String taskId, ObjectNode target, String field, String action, JsonNode proposed) {
        ObjectNode safe = target == null ? Json.obj() : target;
        List<String> parts = new ArrayList<>();
        parts.add(taskId);
        parts.add(JsonValues.jsString(safe.get("kind")));
        parts.add(orEmpty(safe.get("funcId")));
        parts.add(orEmpty(safe.get("nodeId")));
        parts.add(orEmpty(safe.get("sourceId")));
        parts.add(orEmpty(safe.get("targetId")));
        JsonNode sceneIndex = safe.get("sceneIndex");
        parts.add(sceneIndex == null || sceneIndex.isNull() || sceneIndex.isMissingNode()
                ? "" : JsonValues.jsString(sceneIndex));
        parts.add(field == null || field.isEmpty() ? "" : field);
        parts.add(action == null || action.isEmpty() ? "" : action);
        parts.add(SourceModel.stableStringify(proposed));
        return "pp-" + Json.sha1Hex(String.join("|", parts)).substring(0, 16);
    }

    /** JS 数组 join 时对 {@code undefined} / {@code null} 元素输出空串。 */
    private static String orEmpty(JsonNode value) {
        return JsonValues.truthy(value) ? JsonValues.jsString(value) : "";
    }

    // ── 功能引用与涉及功能 ──

    private static String nodeTitleOf(JsonNode node) {
        JsonNode properties = node != null && JsonValues.truthy(node.get("properties"))
                ? node.get("properties") : Json.obj();
        JsonNode chosen = JsonValues.truthy(properties.get("title")) ? properties.get("title")
                : (JsonValues.truthy(properties.get("name")) ? properties.get("name")
                : (node == null ? null : node.get("id")));
        return JsonValues.jsText(chosen);
    }

    /** 图节点的功能菜单路径：{@code properties.menu} 优先，否则 {@code scope_in > 标题}。 */
    private static String menuPathOfNode(JsonNode node) {
        JsonNode properties = node != null && JsonValues.truthy(node.get("properties"))
                ? node.get("properties") : Json.obj();
        if (JsonValues.truthy(properties.get("menu"))) {
            return JsonValues.jsText(properties.get("menu"));
        }
        List<String> scope = new ArrayList<>();
        if (JsonValues.isArray(properties.get("scope_in"))) {
            for (JsonNode item : properties.get("scope_in")) {
                String value = JsonValues.jsText(item);
                if (!value.isEmpty()) {
                    scope.add(value);
                }
            }
        }
        String title = nodeTitleOf(node);
        if (!title.isEmpty()) {
            scope.add(title);
        }
        return String.join(">", scope);
    }

    /** 功能引用：funcId + 名称 + 功能菜单路径（源表优先，其次图节点）。 */
    private static ObjectNode functionRef(Ctx ctx, String funcId, String name) {
        String id = funcId == null ? "" : funcId.trim();
        if (id.isEmpty()) {
            return null;
        }
        JsonNode row = ctx.rowsByFuncId.get(id);
        JsonNode node = ctx.nodesByFuncId.get(id);
        String resolved = name == null ? "" : name.trim();
        if (resolved.isEmpty() && row != null) {
            resolved = JsonValues.jsText(row.get("name"));
        }
        if (resolved.isEmpty() && node != null) {
            resolved = nodeTitleOf(node);
        }
        String path = row != null ? JsonValues.jsText(row.get("path")) : "";
        if (path.isEmpty() && node != null) {
            path = menuPathOfNode(node);
        }
        ObjectNode ref = Json.obj();
        ref.put("funcId", id);
        ref.put("name", resolved);
        ref.put("path", path);
        return ref;
    }

    /**
     * R03/R04 跨功能问题涉及的功能集合：目标功能 + finding 里记录的对方功能
     * （R04 完全相同用 {@code values.others[]}，R03/R04 语义用 {@code values.otherFuncId}）。
     * 只有一个功能时 {@link #makeProposal} 不写 {@code involvedFunctions} 键。
     */
    private static List<ObjectNode> involvedFunctionsOf(Ctx ctx, List<JsonNode> findings, ObjectNode primary) {
        List<ObjectNode> result = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        if (primary != null && JsonValues.truthy(primary.get("funcId"))) {
            pushRef(ctx, result, seen, JsonValues.jsText(primary.get("funcId")),
                    JsonValues.jsText(primary.get("nodeTitle")));
        }
        for (JsonNode finding : findings) {
            JsonNode target = JsonValues.truthy(finding.get("target")) ? finding.get("target") : Json.obj();
            pushRef(ctx, result, seen, JsonValues.jsText(target.get("funcId")), JsonValues.jsText(target.get("nodeTitle")));
            JsonNode values = JsonValues.truthy(finding.get("values")) ? finding.get("values") : Json.obj();
            if (JsonValues.isArray(values.get("others"))) {
                for (JsonNode item : values.get("others")) {
                    pushRef(ctx, result, seen,
                            JsonValues.jsText(JsonValues.truthy(item) ? item.get("funcId") : item),
                            JsonValues.jsText(JsonValues.truthy(item) ? item.get("name") : item));
                }
            }
            if (JsonValues.truthy(values.get("otherFuncId"))) {
                pushRef(ctx, result, seen, JsonValues.jsText(values.get("otherFuncId")),
                        JsonValues.jsText(values.get("otherName")));
            }
        }
        return result;
    }

    private static void pushRef(Ctx ctx, List<ObjectNode> result, Set<String> seen, String funcId, String name) {
        ObjectNode ref = functionRef(ctx, funcId, name);
        if (ref == null || !seen.add(ref.get("funcId").asText())) {
            return;
        }
        result.add(ref);
    }

    /** finding 里记录的「另一个功能」：R03/R04 语义模式用 otherFuncId，R04 完全相同用 others[]。 */
    private static List<String> otherFuncIdsOf(JsonNode finding) {
        JsonNode values = JsonValues.truthy(finding.get("values")) ? finding.get("values") : Json.obj();
        Set<String> ids = new LinkedHashSet<>();
        if (JsonValues.isArray(values.get("others"))) {
            for (JsonNode item : values.get("others")) {
                String funcId = JsonValues.jsText(JsonValues.truthy(item) ? item.get("funcId") : item);
                if (!funcId.isEmpty()) {
                    ids.add(funcId);
                }
            }
        }
        String single = JsonValues.jsText(values.get("otherFuncId"));
        if (!single.isEmpty()) {
            ids.add(single);
        }
        return new ArrayList<>(ids);
    }

    // ── 候选值守卫 ──

    /** {@code (Array.isArray(value) ? value : []).map(text).filter(Boolean)}。 */
    private static List<String> listValue(JsonNode value) {
        List<String> result = new ArrayList<>();
        if (JsonValues.isArray(value)) {
            for (JsonNode item : value) {
                String text = JsonValues.jsText(item);
                if (!text.isEmpty()) {
                    result.add(text);
                }
            }
        }
        return result;
    }

    private static boolean sameList(List<String> left, List<String> right) {
        return left.equals(right);
    }

    /** 列表型候选守卫的结果：通过时 {@code rejected} 为空数组。 */
    private record Guard(List<String> values, ArrayNode rejected) {
    }

    /** 列表型候选守卫：空 / 未改动。 */
    private static Guard guardList(JsonNode next, JsonNode current) {
        List<String> values = listValue(next);
        if (values.isEmpty()) {
            return new Guard(values, rejectedOf(rejectedEntry(arrayOf(values), "EMPTY")));
        }
        if (sameList(values, listValue(current))) {
            return new Guard(values, rejectedOf(rejectedEntry(arrayOf(values), "UNCHANGED")));
        }
        return new Guard(values, Json.arr());
    }

    /**
     * 别名优化守卫：空 / 未改动 / 仍与对方别名直接撞车。
     *
     * <p>撞车项的 {@code value} 是<b>字符串</b>（撞车的那一个别名），而 EMPTY / UNCHANGED 的
     * {@code value} 是整个候选数组——两种形状都得原样保留，前端按 reason 分别渲染。
     */
    private static Guard guardRefinedAliases(JsonNode next, JsonNode current, List<JsonNode> otherRows) {
        Guard base = guardList(next, current);
        if (base.rejected().size() > 0) {
            return base;
        }
        Set<String> others = new LinkedHashSet<>();
        for (JsonNode row : otherRows) {
            for (String alias : listValue(row.get("aliases"))) {
                others.add(alias.toLowerCase(Locale.ROOT));
            }
        }
        for (String alias : base.values()) {
            if (others.contains(alias.toLowerCase(Locale.ROOT))) {
                return new Guard(base.values(), rejectedOf(rejectedEntry(alias, "CONFLICTS_WITH_OTHER")));
            }
        }
        return base;
    }

    private static ArrayNode rejectedOf(ObjectNode... entries) {
        ArrayNode node = Json.arr();
        for (ObjectNode entry : entries) {
            node.add(entry);
        }
        return node;
    }

    private static ObjectNode rejectedEntry(JsonNode value, String reason) {
        ObjectNode entry = Json.obj();
        entry.set("value", value);
        entry.put("reason", reason);
        return entry;
    }

    private static ObjectNode rejectedEntry(String value, String reason) {
        ObjectNode entry = Json.obj();
        entry.put("value", value);
        entry.put("reason", reason);
        return entry;
    }

    private static ArrayNode arrayOf(List<String> values) {
        ArrayNode node = Json.arr();
        values.forEach(node::add);
        return node;
    }

    // ── deferred / skipped / 限流 / 进度 ──

    /**
     * 真实失败（LLM 不可用 / 调用失败 / 生成器异常）记入 deferred。
     *
     * <p>按 {@code taskId + reason} 去重累加 targets；{@code detail} 截 300 字，
     * 且为假值时<b>整个键都不写</b>。
     */
    private static void noteDeferred(Ctx ctx, String taskId, String reason, Integer targets, String detail) {
        int count = targets == null ? 1 : targets;
        for (JsonNode item : ctx.deferred) {
            if (taskId.equals(item.get("taskId").asText()) && reason.equals(item.get("reason").asText())) {
                ObjectNode entry = (ObjectNode) item;
                entry.put("targets", entry.get("targets").asInt() + count);
                if (!JsonValues.truthy(entry.get("detail")) && detail != null && !detail.isEmpty()) {
                    entry.put("detail", truncate(detail));
                }
                return;
            }
        }
        ObjectNode entry = Json.obj();
        entry.put("taskId", taskId);
        entry.put("task", taskNameOf(taskId));
        entry.put("reason", reason);
        entry.put("targets", count);
        if (detail != null && !detail.isEmpty()) {
            entry.put("detail", truncate(detail));
        }
        ctx.deferred.add(entry);
    }

    /** 目标无法自动推导（不是任务失败），归入 skipped，前端只做提示不做告警。 */
    private static void noteSkipped(Ctx ctx, String taskId, String reason, Integer targets) {
        int count = targets == null ? 1 : targets;
        for (JsonNode item : ctx.skipped) {
            if (taskId.equals(item.get("taskId").asText()) && reason.equals(item.get("reason").asText())) {
                ObjectNode entry = (ObjectNode) item;
                entry.put("targets", entry.get("targets").asInt() + count);
                return;
            }
        }
        ObjectNode entry = Json.obj();
        entry.put("taskId", taskId);
        entry.put("task", taskNameOf(taskId));
        entry.put("reason", reason);
        entry.put("targets", count);
        ctx.skipped.add(entry);
    }

    private static String taskNameOf(String taskId) {
        Task task = TASK_BY_ID.get(taskId);
        return task == null ? taskId : task.task();
    }

    private static String truncate(String detail) {
        return detail.length() > DETAIL_LIMIT ? detail.substring(0, DETAIL_LIMIT) : detail;
    }

    /** 按 {@code options.maxLlmTargets} 选择目标；0 / 缺省 / 非数字 = 全部，显式限流才裁掉并提示。 */
    private static <T> List<T> selectTargets(Ctx ctx, String taskId, List<T> targets) {
        double configured = JsonValues.jsNumber(ctx.options.get("maxLlmTargets"));
        int limit = !Double.isNaN(configured) && !Double.isInfinite(configured) && configured > 0
                ? (int) Math.min(Math.floor(configured), MAX_LLM_TARGETS_CAP)
                : targets.size();
        List<T> selected = targets.subList(0, Math.min(Math.max(limit, 0), targets.size()));
        if (targets.size() > selected.size()) {
            noteSkipped(ctx, taskId, "TARGET_LIMIT", targets.size() - selected.size());
        }
        return new ArrayList<>(selected);
    }

    /** 上报当前任务的 LLM 批次进度（percent 在任务区间内按批次比例推进）。 */
    private static void reportBatch(Ctx ctx, int done, int total) {
        if (ctx.onProgress == null || ctx.progressTotal == 0) {
            return;
        }
        double base = (double) ctx.progressIndex / ctx.progressTotal;
        double span = 1d / ctx.progressTotal;
        double fraction = total > 0 ? Math.min(1d, (double) done / total) : 0d;
        int percent = Math.min(99, round((base + span * fraction) * 100));
        ctx.onProgress.onProgress(progress(percent, "batch", ctx.progressTaskId, ctx.progressTask, done, total));
    }

    private static ObjectNode progress(int percent, String phase, String taskId, String task, int done, int total) {
        ObjectNode node = Json.obj();
        node.put("percent", percent);
        node.put("phase", phase);
        if (taskId == null) {
            node.putNull("taskId");
        } else {
            node.put("taskId", taskId);
        }
        node.put("task", task);
        node.put("done", done);
        node.put("total", total);
        return node;
    }

    /** {@code Math.round}：JS 对 .5 向正无穷取整，与 Java 的 {@code Math.round} 一致。 */
    private static int round(double value) {
        return (int) Math.floor(value + 0.5d);
    }

    // ── LLM ──

    /** 单批失败重试一次（网络抖动 / JSON 偶发截断），仍失败才计入 deferred。 */
    private static JsonNode llmJson(Ctx ctx, String taskId, String prompt, String system) {
        if (ctx.llm == null) {
            throw new IllegalStateException("LLM_UNAVAILABLE");
        }
        RuntimeException lastError = null;
        for (int attempt = 0; attempt < 2; attempt += 1) {
            ctx.llmCalls += 1;
            try {
                return parseJsonLoose(ctx.llm.generate(taskId, prompt, system));
            } catch (RuntimeException error) {
                lastError = error;
                if ("LLM_UNAVAILABLE".equals(error.getMessage())) {
                    break;
                }
            }
        }
        ctx.llmFailed += 1;
        throw lastError != null ? lastError : new IllegalStateException("LLM_FAILED");
    }

    /**
     * 剥掉 markdown 代码块外壳后解析 JSON，对应 Node 的 {@code parseJsonLoose}。
     *
     * <p>截取 {@code {} 之间的片段再解析时，如果连这一步都失败，抛出的是解析器自己的异常
     * （Node 侧是 {@code SyntaxError}）。因此 deferred 的 detail 文案在这一条路径上是
     * 引擎相关的，不做逐字对齐——golden 覆盖的是「压根没有花括号」那条稳定路径。
     */
    static JsonNode parseJsonLoose(String raw) {
        String content = raw == null ? "" : FENCED_JSON.matcher(raw).replaceAll("");
        content = content.replace("```", "").trim();
        if (content.isEmpty()) {
            throw new IllegalStateException("LLM 返回空内容");
        }
        JsonNode parsed = tryParse(content);
        if (parsed != null) {
            return parsed;
        }
        int start = content.indexOf('{');
        int end = content.lastIndexOf('}');
        if (start >= 0 && end > start) {
            return Json.read(content.substring(start, end + 1));
        }
        throw new IllegalStateException("LLM 返回内容不是合法 JSON");
    }

    private static JsonNode tryParse(String content) {
        try {
            return Json.read(content);
        } catch (RuntimeException error) {
            return null;
        }
    }

    private static <T> List<List<T>> chunk(List<T> list, int size) {
        List<List<T>> chunks = new ArrayList<>();
        for (int index = 0; index < list.size(); index += size) {
            chunks.add(new ArrayList<>(list.subList(index, Math.min(index + size, list.size()))));
        }
        return chunks;
    }

    // ── 生成器 ──

    private interface Generator {

        void generate(Ctx ctx, Consumer<ObjectNode> add);
    }

    private static final Map<String, Generator> GENERATORS = new LinkedHashMap<>();

    static {
        GENERATORS.put("E01", EnhanceProposals::genE01);
        GENERATORS.put("E02", EnhanceProposals::genE02);
        GENERATORS.put("E03", EnhanceProposals::genE03);
        GENERATORS.put("E04", EnhanceProposals::genE04);
        GENERATORS.put("E05", EnhanceProposals::genE05);
        GENERATORS.put("E06", EnhanceProposals::genE06);
        GENERATORS.put("E07", EnhanceProposals::genE07);
    }

    /** E01 的一个待优化目标。 */
    private record AlignTarget(String funcId, JsonNode row, List<JsonNode> findings, ObjectNode context,
                               List<JsonNode> others) {
    }

    private static void genE01(Ctx ctx, Consumer<ObjectNode> add) {
        Map<String, List<JsonNode>> groups = groupByFuncId(ctx.findingsOf("E01"));
        List<AlignTarget> items = new ArrayList<>();
        for (Map.Entry<String, List<JsonNode>> entry : groups.entrySet()) {
            JsonNode row = ctx.rowsByFuncId.get(entry.getKey());
            if (row == null) {
                continue;
            }
            ObjectNode context = Json.obj();
            context.set("func_id", row.get("funcId").deepCopy());
            context.put("功能名", JsonValues.jsText(row.get("name")));
            context.put("已确认描述", JsonValues.jsText(row.get("description")));
            context.set("现有别名", arrayOf(listValue(row.get("aliases"))));
            context.set("现有词组", arrayOf(listValue(row.get("termSets"))));
            items.add(new AlignTarget(entry.getKey(), row, entry.getValue(), context, List.of()));
        }
        if (items.isEmpty()) {
            return;
        }
        if (ctx.llm == null) {
            noteDeferred(ctx, "E01", "LLM_UNAVAILABLE", items.size(), null);
            return;
        }
        List<AlignTarget> selected = selectTargets(ctx, "E01", items);
        List<List<AlignTarget>> batches = chunk(selected, LLM_BATCH);
        for (int batchIndex = 0; batchIndex < batches.size(); batchIndex += 1) {
            List<AlignTarget> batch = batches.get(batchIndex);
            JsonNode out;
            try {
                out = llmJson(ctx, "E01", RECALL_ALIGN_PROMPT + nodeList(batch), OPTIMIZER_SYSTEM);
            } catch (RuntimeException error) {
                noteDeferred(ctx, "E01", "LLM_FAILED", batch.size(), error.getMessage());
                reportBatch(ctx, batchIndex + 1, batches.size());
                continue;
            }
            List<JsonNode> nodesOut = JsonValues.isArray(out.get("nodes")) ? list(out.get("nodes")) : List.of();
            for (AlignTarget item : batch) {
                JsonNode matched = matchFuncId(nodesOut, item.funcId());
                Meta meta = new Meta().findings(item.findings()).source("llm").auto(true);
                ObjectNode target = rowTarget(item.funcId(), item.row());
                Guard aliasGuard = guardList(matched == null ? null : matched.get("aliases"), item.row().get("aliases"));
                Guard termGuard = guardList(matched == null ? null : matched.get("termSets"), item.row().get("termSets"));
                if (aliasGuard.rejected().isEmpty()) {
                    add.accept(makeProposal(ctx, TASK_BY_ID.get("E01"), target, "aliases", "replace",
                            arrayOf(listValue(item.row().get("aliases"))), arrayOf(aliasGuard.values()),
                            copy(meta).confidence(0.8d).evidence("LLM 依据已确认描述对齐别名")));
                }
                if (termGuard.rejected().isEmpty()) {
                    add.accept(makeProposal(ctx, TASK_BY_ID.get("E01"), target, "termSets", "replace",
                            arrayOf(listValue(item.row().get("termSets"))), arrayOf(termGuard.values()),
                            copy(meta).confidence(0.8d).evidence("LLM 依据已确认描述对齐词组")));
                }
                if (!aliasGuard.rejected().isEmpty() && !termGuard.rejected().isEmpty()) {
                    ArrayNode rejected = Json.arr();
                    rejected.addAll(aliasGuard.rejected());
                    rejected.addAll(termGuard.rejected());
                    add.accept(makeProposal(ctx, TASK_BY_ID.get("E01"), target, "aliases", "replace",
                            arrayOf(listValue(item.row().get("aliases"))), null,
                            copy(meta).confidence(0d).status("skipped")
                                    .evidence("LLM 召回素材未通过质量守卫").rejected(rejected)));
                }
            }
            reportBatch(ctx, batchIndex + 1, batches.size());
        }
    }

    private static void genE02(Ctx ctx, Consumer<ObjectNode> add) {
        Map<String, List<JsonNode>> groups = groupByFuncId(ctx.findingsOf("E02"));
        for (Map.Entry<String, List<JsonNode>> entry : groups.entrySet()) {
            String funcId = entry.getKey();
            JsonNode row = ctx.rowsByFuncId.get(funcId);
            if (row == null) {
                continue;
            }
            List<JsonNode> findings = entry.getValue();
            List<JsonNode> exact = withMode(findings, "exact");
            List<JsonNode> semantic = withMode(findings, "semantic");

            if (!exact.isEmpty()) {
                List<String> remove = new ArrayList<>();
                for (JsonNode finding : exact) {
                    JsonNode conflicts = finding.path("values").get("conflicts");
                    if (!JsonValues.isArray(conflicts)) {
                        continue;
                    }
                    for (JsonNode conflict : conflicts) {
                        String value = JsonValues.jsText(JsonValues.truthy(conflict) ? conflict.get("negative") : conflict);
                        if (!value.isEmpty() && !remove.contains(value)) {
                            remove.add(value);
                        }
                    }
                }
                if (!remove.isEmpty()) {
                    add.accept(makeProposal(ctx, TASK_BY_ID.get("E02"), rowTarget(funcId, row),
                            "negatives", "remove", row.get("negatives").deepCopy(), arrayOf(remove),
                            new Meta().findings(exact).source("rule").auto(true).confidence(0.95d)
                                    .evidence("负例与别名完全相同：" + String.join("、", remove))));
                }
            }

            if (!semantic.isEmpty()) {
                List<String> pairs = new ArrayList<>();
                for (JsonNode finding : semantic) {
                    JsonNode conflicts = finding.path("values").get("conflicts");
                    if (!JsonValues.isArray(conflicts)) {
                        continue;
                    }
                    for (JsonNode conflict : conflicts) {
                        JsonNode safe = JsonValues.truthy(conflict) ? conflict : Json.obj();
                        String negative = JsonValues.jsText(safe.get("negative"));
                        String alias = JsonValues.jsText(safe.get("alias"));
                        if (!negative.isEmpty()) {
                            pairs.add(negative + "（别名：" + (alias.isEmpty() ? "—" : alias) + "）");
                        }
                    }
                }
                add.accept(makeProposal(ctx, TASK_BY_ID.get("E02"), rowTarget(funcId, row),
                        "negatives", "manual", row.get("negatives").deepCopy(), null,
                        new Meta().findings(semantic).source("manual").auto(false)
                                .evidence("语义等价的负例需人工确认是否移除：" + String.join("；", pairs))));
            }
        }
    }

    private static void genE03(Ctx ctx, Consumer<ObjectNode> add) {
        for (JsonNode finding : ctx.findingsOf("E03")) {
            String funcId = JsonValues.jsText(finding.path("target").get("funcId"));
            for (String other : otherFuncIdsOf(finding)) {
                suggestRelation(ctx, add, funcId, other, "same_as", finding);
            }
        }
    }

    private static void genE04(Ctx ctx, Consumer<ObjectNode> add) {
        for (JsonNode finding : ctx.findingsOf("E04")) {
            String funcId = JsonValues.jsText(finding.path("target").get("funcId"));
            for (String other : otherFuncIdsOf(finding)) {
                suggestRelation(ctx, add, funcId, other, "confusable_with", finding);
            }
        }
    }

    private static void genE05(Ctx ctx, Consumer<ObjectNode> add) {
        Map<String, List<JsonNode>> groups = groupByFuncId(ctx.findingsOf("E05"));
        for (Map.Entry<String, List<JsonNode>> entry : groups.entrySet()) {
            JsonNode row = ctx.rowsByFuncId.get(entry.getKey());
            if (row == null) {
                continue;
            }
            List<JsonNode> findings = entry.getValue();
            add.accept(makeProposal(ctx, TASK_BY_ID.get("E05"), rowTarget(entry.getKey(), row),
                    "aliases", "manual", row.get("aliases").deepCopy(), null,
                    new Meta().findings(findings).source("manual").auto(false)
                            // 「关系。 」后面那个空格是 Node 原文，别顺手删掉
                            .evidence("别名完全相同：去重并裁决归属，或确认同一功能后采纳 same_as 关系。 "
                                    + String.join("；", messages(findings)))));
        }
    }

    private static void genE06(Ctx ctx, Consumer<ObjectNode> add) {
        Map<String, List<JsonNode>> groups = groupByFuncId(ctx.findingsOf("E06"));
        List<AlignTarget> items = new ArrayList<>();
        for (Map.Entry<String, List<JsonNode>> entry : groups.entrySet()) {
            String funcId = entry.getKey();
            JsonNode row = ctx.rowsByFuncId.get(funcId);
            if (row == null) {
                continue;
            }
            List<JsonNode> findings = entry.getValue();
            List<String> otherIds = new ArrayList<>();
            for (JsonNode finding : findings) {
                for (String other : otherFuncIdsOf(finding)) {
                    if (!otherIds.contains(other)) {
                        otherIds.add(other);
                    }
                }
            }
            List<JsonNode> others = new ArrayList<>();
            ArrayNode similar = Json.arr();
            for (String id : otherIds) {
                JsonNode other = ctx.rowsByFuncId.get(id);
                if (other == null) {
                    continue;
                }
                others.add(other);
                ObjectNode entry2 = Json.obj();
                entry2.put("功能名", JsonValues.jsText(other.get("name")));
                entry2.put("描述", JsonValues.jsText(other.get("description")));
                entry2.set("别名", arrayOf(listValue(other.get("aliases"))));
                similar.add(entry2);
            }
            ObjectNode context = Json.obj();
            context.set("func_id", row.get("funcId").deepCopy());
            context.put("功能名", JsonValues.jsText(row.get("name")));
            context.put("已确认描述", JsonValues.jsText(row.get("description")));
            context.set("现有别名", arrayOf(listValue(row.get("aliases"))));
            context.set("相似功能", similar);
            items.add(new AlignTarget(funcId, row, findings, context, others));
        }
        if (items.isEmpty()) {
            return;
        }
        if (ctx.llm == null) {
            // 无 LLM 时退化为人工优化：保留描述不动，只让人改别名
            for (AlignTarget item : items) {
                add.accept(makeProposal(ctx, TASK_BY_ID.get("E06"), rowTarget(item.funcId(), item.row()),
                        "aliases", "manual", arrayOf(listValue(item.row().get("aliases"))), null,
                        new Meta().findings(item.findings()).source("manual").auto(false)
                                .evidence("别名语义高度相似，需人工优化为可区分说法："
                                        + String.join("；", messages(item.findings())))));
            }
            return;
        }
        List<AlignTarget> selected = selectTargets(ctx, "E06", items);
        List<List<AlignTarget>> batches = chunk(selected, LLM_BATCH);
        for (int batchIndex = 0; batchIndex < batches.size(); batchIndex += 1) {
            List<AlignTarget> batch = batches.get(batchIndex);
            JsonNode out;
            try {
                out = llmJson(ctx, "E06", ALIAS_REFINE_PROMPT + nodeList(batch), OPTIMIZER_SYSTEM);
            } catch (RuntimeException error) {
                noteDeferred(ctx, "E06", "LLM_FAILED", batch.size(), error.getMessage());
                reportBatch(ctx, batchIndex + 1, batches.size());
                continue;
            }
            List<JsonNode> nodesOut = JsonValues.isArray(out.get("nodes")) ? list(out.get("nodes")) : List.of();
            for (AlignTarget item : batch) {
                JsonNode matched = matchFuncId(nodesOut, item.funcId());
                Guard guard = guardRefinedAliases(matched == null ? null : matched.get("aliases"),
                        item.row().get("aliases"), item.others());
                Meta meta = new Meta().findings(item.findings()).source("llm").auto(true);
                ObjectNode target = rowTarget(item.funcId(), item.row());
                if (!guard.rejected().isEmpty()) {
                    add.accept(makeProposal(ctx, TASK_BY_ID.get("E06"), target, "aliases", "replace",
                            arrayOf(listValue(item.row().get("aliases"))), null,
                            copy(meta).confidence(0d).status("skipped")
                                    .evidence("LLM 别名优化未通过质量守卫").rejected(guard.rejected())));
                } else {
                    add.accept(makeProposal(ctx, TASK_BY_ID.get("E06"), target, "aliases", "replace",
                            arrayOf(listValue(item.row().get("aliases"))), arrayOf(guard.values()),
                            copy(meta).confidence(0.8d).evidence("LLM 依据已确认描述与相似功能优化别名")));
                }
            }
            reportBatch(ctx, batchIndex + 1, batches.size());
        }
    }

    private static void genE07(Ctx ctx, Consumer<ObjectNode> add) {
        List<JsonNode> findings = ctx.findingsOf("E07");
        if (findings.isEmpty()) {
            return;
        }
        Set<String> funcIds = new LinkedHashSet<>();
        Set<String> ruleIds = new LinkedHashSet<>();
        for (JsonNode finding : findings) {
            String funcId = JsonValues.jsText(finding.path("target").get("funcId"));
            if (!funcId.isEmpty()) {
                funcIds.add(funcId);
            }
            ruleIds.add(JsonValues.asText(finding.get("ruleId")));
        }
        Set<String> codes = new LinkedHashSet<>();
        for (JsonNode finding : findings) {
            codes.add(JsonValues.asText(finding.get("code")));
        }
        ObjectNode target = Json.obj();
        target.put("kind", "document");
        target.put("funcId", "");
        Meta meta = new Meta();
        meta.ruleIds = new ArrayList<>(ruleIds);
        meta.ruleCodes = new ArrayList<>(codes);
        meta.findings = findings;
        add.accept(makeProposal(ctx, TASK_BY_ID.get("E07"), target, "document", "reproject", null, null,
                meta.source("rule").auto(true).confidence(0.95d)
                        .evidence("检测到 " + findings.size() + " 项结构/同步问题（涉及 " + funcIds.size()
                                + " 个功能），建议按源模型全量重投影")));
    }

    /**
     * 跨功能语义关系建议：{@code same_as} 表示两者是同一功能，{@code confusable_with} 表示易混淆。
     * 写回源模型 {@code sameIds} / {@code confusedIds} 后由重投影生成边，审核人必须显式采纳。
     *
     * <p>属性口径与 {@link EdgeProperties} 一致：{@code same_as} 是「同一功能」的等价声明，
     * 不携带任何属性；{@code confusable_with} 与建图阶段共用 {@code confusable_note} 字段，
     * 按模板白名单裁剪，未声明字段与枚举越界值一律不写，避免采纳后触发
     * {@code PROPERTY_NOT_IN_SCHEMA} / {@code ENUM_VALUE_INVALID}。
     */
    private static void suggestRelation(Ctx ctx, Consumer<ObjectNode> add, String funcIdA, String funcIdB,
                                        String type, JsonNode finding) {
        if (funcIdA == null || funcIdA.isEmpty() || funcIdB == null || funcIdB.isEmpty()
                || funcIdA.equals(funcIdB)) {
            return;
        }
        JsonNode nodeA = ctx.nodesByFuncId.get(funcIdA);
        JsonNode nodeB = ctx.nodesByFuncId.get(funcIdB);
        if (nodeA == null || nodeB == null) {
            return;
        }
        if (relationExists(ctx, type, funcIdA, funcIdB)) {
            return;
        }
        Task task = TASK_BY_ID.get("same_as".equals(type) ? "E03" : "E04");
        boolean isSame = "same_as".equals(type);
        // 关系无方向：按节点 ID 排序，保证 R03/R04 从两端命中也产出同一条提议。
        // 这里是 JS 的字符串 < / >（UTF-16 码元序），不是 localeCompare，别换成 JsCollations。
        String idA = JsonValues.jsString(nodeA.get("id"));
        String idB = JsonValues.jsString(nodeB.get("id"));
        JsonNode from = idA.compareTo(idB) <= 0 ? nodeA : nodeB;
        JsonNode to = idA.compareTo(idB) <= 0 ? nodeB : nodeA;
        String fromId = JsonValues.jsString(from.get("id"));
        String fromFuncId = fromId.equals(idA) ? funcIdA : funcIdB;
        String toFuncId = fromId.equals(idA) ? funcIdB : funcIdA;
        String edgeId = "edge:" + type + ":" + Json.sha1Hex(fromId + "->" + JsonValues.jsString(to.get("id")))
                .substring(0, 10);
        Map<String, Map<String, EdgeProperties.FieldDefinition>> fieldIndex =
                EdgeProperties.buildFieldIndex(ctx.template);
        ObjectNode candidates = Json.obj();
        candidates.put("relation_category", isSame ? "semantic" : "clarification");
        // 说明性内容与建图阶段同字段。文案固定不带具体 finding 文本：proposalId 参与
        // JSON.stringify(proposed) 哈希，带 finding 会让同一对功能被多条规则命中时产出
        // 不同 ID、失去合并归因能力（具体问题原文另由 problems 字段承载）。
        candidates.put("confusable_note", isSame ? "" : "跨功能语义高度相似，需澄清功能边界");

        ObjectNode provenance = Json.obj();
        provenance.put("source", "ai-assist");
        // 生成器标识落在 provenance（模板不校验该对象），不再写进 properties.generator
        provenance.put("generator", "rule-enhance");
        provenance.put("description", isSame
                ? "由跨功能完全相同质检结果推导的同义关系"
                : "由跨功能语义相似质检结果推导的易混淆关系");

        ObjectNode proposed = Json.obj();
        proposed.put("id", edgeId);
        proposed.put("type", type);
        proposed.put("source", fromId);
        proposed.put("target", JsonValues.jsString(to.get("id")));
        proposed.set("properties", EdgeProperties.sanitizeEdgeProperties(
                com.fasterxml.jackson.databind.node.TextNode.valueOf(type), candidates, fieldIndex));
        proposed.set("provenance", provenance);
        Json.putNumber(proposed, "confidence", isSame ? 0.8d : 0.6d);
        proposed.put("review_status", "pending");

        ObjectNode target = Json.obj();
        target.put("kind", "edge");
        target.put("edgeId", edgeId);
        target.put("sourceId", fromId);
        target.put("targetId", JsonValues.jsString(to.get("id")));
        target.put("sourceFuncId", fromFuncId);
        target.put("targetFuncId", toFuncId);
        target.put("edgeType", type);
        target.put("sourceTitle", nodeTitleOf(from));
        target.put("targetTitle", nodeTitleOf(to));

        ObjectNode patch = Json.obj();
        patch.put("kind", "edge");
        patch.put("op", "add");
        patch.set("value", proposed);

        add.accept(makeProposal(ctx, task, target, "edge", "add", null, proposed,
                new Meta().findings(List.of(finding)).source("derived").auto(false)
                        .confidence(isSame ? 0.8d : 0.6d)
                        .evidence((isSame
                                ? "内容/语义完全相同：建议建立相同功能（same_as）关系"
                                : "语义高度相似：建议建立易混淆（confusable_with）关系")
                                + "（" + JsonValues.jsText(finding.get("message")) + "）")
                        .patch(patch)));
    }

    /** 关系是否已存在：图里已有同类型边，或源表已声明 {@code sameIds} / {@code confusedIds}。 */
    private static boolean relationExists(Ctx ctx, String type, String funcIdA, String funcIdB) {
        JsonNode nodeA = ctx.nodesByFuncId.get(funcIdA);
        JsonNode nodeB = ctx.nodesByFuncId.get(funcIdB);
        if (nodeA != null && nodeB != null) {
            JsonNode edges = ctx.document != null && JsonValues.isArray(ctx.document.get("edges"))
                    ? ctx.document.get("edges") : Json.arr();
            String idA = JsonValues.jsString(nodeA.get("id"));
            String idB = JsonValues.jsString(nodeB.get("id"));
            for (JsonNode edge : edges) {
                if (!JsonValues.truthy(edge) || !type.equals(JsonValues.asText(edge.get("type")))) {
                    continue;
                }
                String source = JsonValues.asText(edge.get("source"));
                String target = JsonValues.asText(edge.get("target"));
                if ((source.equals(idA) && target.equals(idB)) || (source.equals(idB) && target.equals(idA))) {
                    return true;
                }
            }
        }
        String field = "same_as".equals(type) ? "sameIds" : "confusedIds";
        for (String funcId : List.of(funcIdA, funcIdB)) {
            JsonNode row = ctx.rowsByFuncId.get(funcId);
            String other = funcId.equals(funcIdA) ? funcIdB : funcIdA;
            if (row != null && JsonValues.isArray(row.get(field))) {
                for (JsonNode item : row.get(field)) {
                    if (other.equals(JsonValues.jsString(item))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    // ── 小工具 ──

    /**
     * 按 funcId 分组，并把键重排成 JS 的对象键序。
     *
     * <p>这一步不是可选的：funcId 通常是 {@code "10001"} 这样的数字串，JS 会把它们按数值升序
     * 排在最前，与 finding 出现顺序无关。批次内节点列表的排列、{@code maxLlmTargets} 裁掉谁，
     * 都由这个顺序决定。详见 {@link JsonValues#jsObjectKeys}。
     */
    private static Map<String, List<JsonNode>> groupByFuncId(List<JsonNode> findings) {
        Map<String, List<JsonNode>> groups = new LinkedHashMap<>();
        for (JsonNode finding : findings) {
            JsonNode target = finding.get("target");
            String funcId = JsonValues.jsText(JsonValues.truthy(target) ? target.get("funcId") : target);
            groups.computeIfAbsent(funcId, key -> new ArrayList<>()).add(finding);
        }
        Map<String, List<JsonNode>> ordered = new LinkedHashMap<>();
        for (String key : JsonValues.jsObjectKeys(groups.keySet())) {
            ordered.put(key, groups.get(key));
        }
        return ordered;
    }

    private static List<JsonNode> withMode(List<JsonNode> findings, String mode) {
        List<JsonNode> matched = new ArrayList<>();
        for (JsonNode finding : findings) {
            JsonNode values = finding.get("values");
            if (JsonValues.truthy(values) && mode.equals(JsonValues.asText(values.get("mode")))) {
                matched.add(finding);
            }
        }
        return matched;
    }

    private static List<String> messages(List<JsonNode> findings) {
        List<String> result = new ArrayList<>();
        for (JsonNode finding : findings) {
            result.add(JsonValues.jsText(finding.get("message")));
        }
        return result;
    }

    private static ObjectNode rowTarget(String funcId, JsonNode row) {
        ObjectNode target = Json.obj();
        target.put("kind", "row");
        target.put("funcId", funcId);
        JsonNode rowNumber = row.get("rowNumber");
        if (rowNumber == null || rowNumber.isMissingNode()) {
            target.putNull("rowNumber");
        } else {
            target.set("rowNumber", rowNumber.deepCopy());
        }
        return target;
    }

    /** 批次内节点列表：每个 context 单独 {@code JSON.stringify}，再用换行拼接。 */
    private static String nodeList(List<AlignTarget> batch) {
        List<String> lines = new ArrayList<>();
        for (AlignTarget item : batch) {
            lines.add(Json.write(item.context()));
        }
        return String.join("\n", lines);
    }

    /** JS: {@code nodesOut.find(entry => String(entry && entry.func_id) === funcId)}。 */
    private static JsonNode matchFuncId(List<JsonNode> nodesOut, String funcId) {
        for (JsonNode entry : nodesOut) {
            JsonNode expr = JsonValues.truthy(entry) ? entry.get("func_id") : entry;
            if (JsonValues.jsString(expr).equals(funcId)) {
                return entry;
            }
        }
        return null;
    }

    /** {@code Object.assign({}, meta, {...})} 的等价物：Meta 是可变对象，复用前必须复制。 */
    private static Meta copy(Meta source) {
        Meta copy = new Meta();
        copy.ruleIds = source.ruleIds;
        copy.ruleCodes = source.ruleCodes;
        copy.findings = source.findings;
        copy.source = source.source;
        copy.confidence = source.confidence;
        copy.auto = source.auto;
        copy.status = source.status;
        copy.evidence = source.evidence;
        copy.rejected = source.rejected;
        copy.patch = source.patch;
        return copy;
    }

    private static List<JsonNode> list(JsonNode array) {
        List<JsonNode> items = new ArrayList<>();
        array.forEach(items::add);
        return items;
    }

    private static String text(String value) {
        return value == null ? "" : value.trim();
    }

    private static void copyIfPresent(JsonNode source, ObjectNode target, String key) {
        JsonNode value = source == null ? null : source.get(key);
        if (value != null && !value.isMissingNode()) {
            target.set(key, value.deepCopy());
        }
    }

    /** JS: {@code (error && error.message) || String(error)}。 */
    private static String messageOf(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isEmpty() ? error.toString() : message;
    }
}
