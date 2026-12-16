package com.graphbuilder.core.quality;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 质检规则注册表 —— 自动建图质量流水线（质检 → 增强 → 审核 → 再质检）的唯一事实源。
 *
 * <p>移植自 {@code tools/quality-rules.js}。2026-10 收敛后只剩两层：
 * <pre>
 * 源表（warning，不阻断发布）
 *   R01 描述与别名/词组语义不一致（LLM）
 *   R02 负例与别名重复或语义冲突（确定性 + LLM）
 *   R03 描述跨功能重复或语义冲突（确定性 + LLM）
 *   R04 别名跨功能重复或语义冲突（确定性 + LLM）
 * 图谱（error，阻断发布）
 *   G01 模板 schema 校验未通过
 *   G02 图谱结构缺陷（自环边 / 节点未挂树 / 场景块无法解析 / 文档摘要与源模型不一致）
 * </pre>
 *
 * <p>规则 → 增强任务：E01↔R01、E02↔R02、E03/E04↔R03、E05/E06↔R04、E07↔G02。
 */
public final class QualityRules {

    public static final Map<String, String> LAYERS = Map.of(
            "source", "源表",
            "graph", "图谱");

    public static final Map<String, String> CATEGORIES = Map.of(
            "structure", "结构完整性",
            "recall", "召回素材",
            "semantic", "语义描述");

    /** 评分维度（唯一事实源）：quality-score 只按这里的权重与预算计算。 */
    public static final Map<String, Dimension> DIMENSIONS;

    /** 评分口径版本：规则或权重变化时递增，用于前端缓存失效与口径标注。 */
    public static final String SCORE_VERSION = "2026-10-29.1";

    /** 与 enhance-proposals 的 task 字段一一对应，改名前请同步两侧。 */
    public static final Map<String, String> ENHANCE_TASKS;

    public static final List<QualityRule> RULES;

    private static final Map<String, QualityRule> BY_ID = new LinkedHashMap<>();
    private static final Map<String, QualityRule> BY_CODE = new LinkedHashMap<>();

    static {
        Map<String, Dimension> dimensions = new LinkedHashMap<>();
        dimensions.put("structure", new Dimension("structure", "结构完整性", 35, 10));
        dimensions.put("recall", new Dimension("recall", "召回素材", 20, 10));
        dimensions.put("semantic", new Dimension("semantic", "语义描述", 20, 10));
        dimensions.put("connectivity", new Dimension("connectivity", "图连通性", 25, null));
        DIMENSIONS = Map.copyOf(dimensions);

        Map<String, String> tasks = new LinkedHashMap<>();
        tasks.put("alias_ownership", "别名去重裁决");
        tasks.put("recall_align", "召回素材对齐");
        tasks.put("negative_cleanup", "清理负例");
        tasks.put("alias_refine", "别名优化");
        tasks.put("reproject", "全量重投影");
        tasks.put("confusable_relation", "易混淆关系");
        tasks.put("same_relation", "同义功能关系");
        ENHANCE_TASKS = Map.copyOf(tasks);

        List<QualityRule> rules = new ArrayList<>();
        rules.addAll(sourceRules());
        rules.addAll(graphRules());
        for (QualityRule rule : rules) {
            if (BY_ID.containsKey(rule.id())) {
                throw new IllegalStateException("重复的规则 ID：" + rule.id());
            }
            if (BY_CODE.containsKey(rule.code())) {
                throw new IllegalStateException("重复的规则 code：" + rule.code());
            }
            // LLM / 混合引擎结果不稳定，禁止参与发布门禁阻断
            if (!"deterministic".equals(rule.engine()) && rule.blocking()) {
                throw new IllegalStateException("LLM 规则不可阻断发布：" + rule.id());
            }
            if (rule.score() == null || !DIMENSIONS.containsKey(rule.score().dimension())) {
                throw new IllegalStateException("未知评分维度：" + rule.id());
            }
            if (rule.score().per() <= 0 || rule.score().cap() <= 0) {
                throw new IllegalStateException("评分权重必须为正：" + rule.id());
            }
            BY_ID.put(rule.id(), rule);
            BY_CODE.put(rule.code(), rule);
        }
        RULES = List.copyOf(rules);
    }

    /** 评分维度定义：budget 表示该维度扣到 0 分所需的问题分；connectivity 无预算。 */
    public record Dimension(String key, String name, int weight, Integer budget) {
    }

    private QualityRules() {
    }

    private static EnhanceTrigger enhance(String task, String field, boolean auto, String mode, String suggestion) {
        String label = ENHANCE_TASKS.get(task);
        if (label == null) {
            throw new IllegalStateException("未知增强任务：" + task);
        }
        return new EnhanceTrigger(task, label, field == null ? "" : field, auto,
                mode == null ? "" : mode.trim(), suggestion == null ? "" : suggestion.trim());
    }

    private static List<QualityRule> sourceRules() {
        List<QualityRule> rules = new ArrayList<>();
        rules.add(withRuntimeMeta("source", new RuleDraft(
                "R01", "SOURCE_DESC_PROFILE_MISMATCH", "semantic", "warning", "llm", "description",
                ScoreSpec.of("semantic", 3, 6, false),
                "描述与别名/词组语义不一致", "row", "always",
                List.of(enhance("recall_align", "aliases", true, "",
                        "描述视为人工确认的权威口径：对齐别名与词组，删除或改写与描述冲突的说法。")),
                "功能描述的核心语义与别名/关键词/词组明显冲突（例如描述是查余额，别名却全是转账）。",
                "以人工确认的描述为准，优化与该描述语义不一致的别名与词组。")));
        rules.add(withRuntimeMeta("source", new RuleDraft(
                "R02", "RECALL_NEGATIVE_ALIAS_CONFLICT", "recall", "warning", "mixed", "negatives",
                ScoreSpec.of("recall", 3, 10, true),
                "负例与别名重复或语义冲突", "row", "always",
                List.of(enhance("negative_cleanup", "negatives", true, null, null)),
                "同一说法既是本功能别名又是负例（完全相同或语义等价），会直接压制本功能召回。",
                "删除冲突负例，保持别名与负例互斥。")));
        rules.add(withRuntimeMeta("source", new RuleDraft(
                "R03", "CROSS_DESC_CONFLICT", "semantic", "warning", "mixed", "description",
                ScoreSpec.of("semantic", 3, 10, true),
                "描述跨功能重复或语义冲突", "row", "always",
                List.of(
                        enhance("same_relation", "edge", false, "exact",
                                "两者内容完全相同：建议建立相同功能（same_as）关系，避免重复维护。"),
                        enhance("confusable_relation", "edge", false, "semantic",
                                "语义高度相似：建议建立易混淆（confusable_with）关系以澄清功能边界。")),
                "多个功能的描述完全相同或语义高度相似，无法体现功能边界差异。",
                "内容完全相同可建立相同功能关系；语义高度相似可建立易混淆关系。")));
        rules.add(withRuntimeMeta("source", new RuleDraft(
                "R04", "CROSS_ALIAS_CONFLICT", "recall", "warning", "mixed", "aliases",
                ScoreSpec.of("recall", 3, 10, true),
                "别名跨功能重复或语义冲突", "row", "always",
                List.of(
                        enhance("alias_ownership", "aliases", false, "exact",
                                "别名完全相同：去重并裁决归属，或确认二者为同一功能后建立 same_as 关系。"),
                        enhance("same_relation", "edge", false, "exact",
                                "两者内容完全相同：建议建立相同功能（same_as）关系。"),
                        enhance("alias_refine", "aliases", true, "semantic",
                                "别名高度相似：改写为有区分度的说法，并建立易混淆（confusable_with）关系。"),
                        enhance("confusable_relation", "edge", false, "semantic",
                                "语义高度相似：建议建立易混淆（confusable_with）关系。")),
                "同一问法被多个功能同时认领，或两个功能的别名语义高度相似，召回会互相抢占。",
                "完全相同可去重或建立相同功能关系；高度相似需优化别名并建立易混淆关系。")));
        return rules;
    }

    private static List<QualityRule> graphRules() {
        List<QualityRule> rules = new ArrayList<>();
        rules.add(withRuntimeMeta("graph", new RuleDraft(
                "G01", "GRAPH_TEMPLATE_SCHEMA", "structure", "error", "deterministic", "structure",
                ScoreSpec.of("structure", 10, 10, true),
                // 阻断项：重投影无法修复源模型自身的 schema 违规，必须人工修正 → enhance 为 null
                "模板 schema 校验未通过", "node", "target", null,
                "节点/边字段不满足模板字段定义（类型/枚举/必填）。",
                "按模板字段定义修正对应属性。")));
        rules.add(withRuntimeMeta("graph", new RuleDraft(
                "G02", "GRAPH_STRUCTURAL_DEFECT", "structure", "error", "deterministic", "structure",
                ScoreSpec.of("structure", 10, 10, true),
                "图谱结构缺陷", "document", "always",
                List.of(enhance("reproject", "document", true, null, null)),
                "自环边、节点未挂到树上、场景块无法解析，或文档摘要与源模型不一致（源表已修改但图谱未重建）。",
                "按源模型重新投影后复核；仍失败时查看该条的具体原因。")));
        return rules;
    }

    private record RuleDraft(String id, String code, String category, String severity, String engine,
                             String subject, ScoreSpec score, String title, String target, String rescan,
                             List<EnhanceTrigger> enhance, String description, String suggestion) {
    }

    /** 统一补齐执行引擎与门禁语义：默认确定性；error 默认阻断，LLM/混合引擎不可阻断。 */
    private static QualityRule withRuntimeMeta(String layer, RuleDraft draft) {
        String engine = switch (draft.engine()) {
            case "llm" -> "llm";
            case "mixed" -> "mixed";
            default -> "deterministic";
        };
        boolean blocking = "error".equals(draft.severity());
        String subject = draft.subject() == null || draft.subject().isEmpty() ? "structure" : draft.subject();
        return new QualityRule(draft.id(), draft.code(), layer, draft.category(), draft.severity(), engine,
                subject, true, blocking, draft.score(), draft.title(), draft.description(),
                draft.target(), draft.rescan(), draft.enhance(), draft.suggestion());
    }

    public static QualityRule ruleForId(String id) {
        return id == null ? null : BY_ID.get(id.trim());
    }

    public static QualityRule ruleForCode(String code) {
        return code == null ? null : BY_CODE.get(code.trim());
    }

    /** 规则上的增强提示列表：{@code enhance} 为 null（无可自动增强路径）时回落空列表。 */
    public static List<EnhanceTrigger> enhancersOf(QualityRule rule) {
        return rule == null || rule.enhance() == null ? List.of() : rule.enhance();
    }

    /** 按 finding 的 mode 选择主增强提示：优先同模式，其次无模式约束的默认提示。 */
    public static EnhanceTrigger enhanceFor(QualityRule rule, String mode) {
        List<EnhanceTrigger> list = enhancersOf(rule);
        String key = mode == null ? "" : mode.trim();
        return list.stream()
                .filter(trigger -> trigger.mode().equals(key))
                .findFirst()
                .or(() -> list.stream().filter(trigger -> trigger.mode().isEmpty()).findFirst())
                .orElse(null);
    }

    /** 建议文案占位符填充（{name}/{count}/{other}/{column}…）。 */
    public static String fillSuggestion(QualityRule rule, Map<String, String> vars) {
        String value = rule == null || rule.suggestion() == null ? "" : rule.suggestion();
        if (vars != null) {
            for (Map.Entry<String, String> entry : vars.entrySet()) {
                value = value.replace("{" + entry.getKey() + "}", entry.getValue());
            }
        }
        return value;
    }

    /** 规则清单过滤，对应 listRules({enabledOnly, layer, category, severity})。 */
    public static List<QualityRule> listRules(String layer, String category, String severity, boolean enabledOnly) {
        List<QualityRule> result = new ArrayList<>();
        for (QualityRule rule : RULES) {
            if (enabledOnly && !rule.enabled()) {
                continue;
            }
            if (layer != null && !layer.isEmpty() && !layer.equals(rule.layer())) {
                continue;
            }
            if (category != null && !category.isEmpty() && !category.equals(rule.category())) {
                continue;
            }
            if (severity != null && !severity.isEmpty() && !severity.equals(rule.severity())) {
                continue;
            }
            result.add(rule);
        }
        return result;
    }

    /** 注册表自检统计（规则数 / 分层 / 分严重度 / 分引擎 / 分类别）。 */
    public static Map<String, Object> registerStats() {
        Map<String, Integer> byLayer = new LinkedHashMap<>();
        byLayer.put("source", 0);
        byLayer.put("graph", 0);
        Map<String, Integer> bySeverity = new LinkedHashMap<>();
        bySeverity.put("error", 0);
        bySeverity.put("warning", 0);
        bySeverity.put("info", 0);
        Map<String, Integer> byEngine = new LinkedHashMap<>();
        byEngine.put("deterministic", 0);
        byEngine.put("llm", 0);
        byEngine.put("mixed", 0);
        Map<String, Integer> byCategory = new LinkedHashMap<>();
        int active = 0;
        int disabled = 0;
        for (QualityRule rule : RULES) {
            byLayer.merge(rule.layer(), 1, Integer::sum);
            byCategory.merge(rule.category(), 1, Integer::sum);
            byEngine.merge(rule.engine(), 1, Integer::sum);
            if (!rule.enabled()) {
                disabled += 1;
            } else {
                active += 1;
                bySeverity.merge(rule.severity(), 1, Integer::sum);
            }
        }
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("total", RULES.size());
        stats.put("active", active);
        stats.put("disabled", disabled);
        stats.put("byLayer", byLayer);
        stats.put("bySeverity", bySeverity);
        stats.put("byEngine", byEngine);
        stats.put("byCategory", byCategory);
        return stats;
    }
}
