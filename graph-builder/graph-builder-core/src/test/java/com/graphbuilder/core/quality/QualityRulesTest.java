package com.graphbuilder.core.quality;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 规则注册表是「唯一事实源」：前端规则清单、评分权重、增强任务映射全部读它。
 * 与 Node 侧 {@code tools/quality-rules.js} 逐条对齐（顺序也一致，规则清单会原样下发）。
 */
class QualityRulesTest {

    @Test
    @DisplayName("六条规则，顺序为 R01 R02 R03 R04 G01 G02")
    void registryContainsSixRulesInOrder() {
        assertThat(QualityRules.RULES).extracting(QualityRule::id)
                .containsExactly("R01", "R02", "R03", "R04", "G01", "G02");
    }

    @Test
    @DisplayName("code 与 Node 侧一致（前端与豁免存储按 code 分支）")
    void ruleCodesMatchNodeRegistry() {
        assertThat(QualityRules.RULES).extracting(QualityRule::code).containsExactly(
                "SOURCE_DESC_PROFILE_MISMATCH", "RECALL_NEGATIVE_ALIAS_CONFLICT", "CROSS_DESC_CONFLICT",
                "CROSS_ALIAS_CONFLICT", "GRAPH_TEMPLATE_SCHEMA", "GRAPH_STRUCTURAL_DEFECT");
    }

    @Test
    @DisplayName("源表层全是 warning 且不阻断；图谱层全是 error 且阻断")
    void severityAndBlockingFollowLayer() {
        assertThat(QualityRules.listRules("source", null, null, false))
                .allSatisfy(rule -> {
                    assertThat(rule.severity()).isEqualTo("warning");
                    assertThat(rule.blocking()).isFalse();
                });
        assertThat(QualityRules.listRules("graph", null, null, false))
                .allSatisfy(rule -> {
                    assertThat(rule.severity()).isEqualTo("error");
                    assertThat(rule.blocking()).isTrue();
                });
    }

    @Test
    @DisplayName("非确定性引擎（llm / mixed）一律不可阻断发布")
    void nonDeterministicRulesNeverBlock() {
        assertThat(QualityRules.RULES)
                .filteredOn(rule -> !"deterministic".equals(rule.engine()))
                .isNotEmpty()
                .allSatisfy(rule -> assertThat(rule.blocking()).isFalse());
    }

    @Test
    @DisplayName("评分维度权重：structure 35 / recall 20 / semantic 20 / connectivity 25")
    void dimensionWeightsAreStable() {
        assertThat(QualityRules.DIMENSIONS).containsOnlyKeys("structure", "recall", "semantic", "connectivity");
        assertThat(QualityRules.DIMENSIONS.get("structure").weight()).isEqualTo(35);
        assertThat(QualityRules.DIMENSIONS.get("recall").weight()).isEqualTo(20);
        assertThat(QualityRules.DIMENSIONS.get("semantic").weight()).isEqualTo(20);
        assertThat(QualityRules.DIMENSIONS.get("connectivity").weight()).isEqualTo(25);
        assertThat(QualityRules.DIMENSIONS.get("connectivity").budget()).isNull();
    }

    @Test
    @DisplayName("纯 LLM 规则 R01 不计分（graded=false），避免分数随模型输出波动")
    void llmOnlyRuleIsNotGraded() {
        QualityRule rule = QualityRules.ruleForId("R01");

        assertThat(rule.engine()).isEqualTo("llm");
        assertThat(rule.score().graded()).isFalse();
    }

    @Test
    @DisplayName("规则 → 增强任务映射：R01 recall_align、R02 negative_cleanup、G02 reproject、G01 无")
    void enhanceTaskMappingMatchesNode() {
        assertThat(QualityRules.enhancersOf(QualityRules.ruleForId("R01")))
                .extracting(EnhanceTrigger::task).containsExactly("recall_align");
        assertThat(QualityRules.enhancersOf(QualityRules.ruleForId("R02")))
                .extracting(EnhanceTrigger::task).containsExactly("negative_cleanup");
        assertThat(QualityRules.enhancersOf(QualityRules.ruleForId("G02")))
                .extracting(EnhanceTrigger::task).containsExactly("reproject");
        assertThat(QualityRules.enhancersOf(QualityRules.ruleForId("G01"))).isEmpty();
    }

    @Test
    @DisplayName("R03 / R04 按 finding.values.mode 选主提示：exact 与 semantic 各一条")
    void enhanceTriggerIsSelectedByMode() {
        QualityRule rule = QualityRules.ruleForId("R03");

        assertThat(QualityRules.enhanceFor(rule, "exact").task()).isEqualTo("same_relation");
        assertThat(QualityRules.enhanceFor(rule, "semantic").task()).isEqualTo("confusable_relation");
        assertThat(QualityRules.enhanceFor(QualityRules.ruleForId("R04"), "exact").task())
                .isEqualTo("alias_ownership");
        assertThat(QualityRules.enhanceFor(QualityRules.ruleForId("R04"), "semantic").task())
                .isEqualTo("alias_refine");
    }

    @Test
    @DisplayName("mode 未知时回落到无模式约束的默认提示；R01 只有一条默认提示")
    void enhanceForFallsBackToDefaultTrigger() {
        assertThat(QualityRules.enhanceFor(QualityRules.ruleForId("R01"), "whatever").task())
                .isEqualTo("recall_align");
        assertThat(QualityRules.enhanceFor(null, "exact")).isNull();
    }

    @Test
    @DisplayName("listRules 过滤：layer / severity / enabledOnly")
    void listRulesFilters() {
        assertThat(QualityRules.listRules(null, null, null, false)).hasSize(6);
        assertThat(QualityRules.listRules("source", null, null, false)).hasSize(4);
        assertThat(QualityRules.listRules(null, null, "error", false)).hasSize(2);
        assertThat(QualityRules.listRules(null, "structure", null, false))
                .extracting(QualityRule::id).containsExactly("G01", "G02");
        assertThat(QualityRules.listRules(null, null, null, true)).hasSize(6);
    }

    @Test
    @DisplayName("ruleForId / ruleForCode 会 trim，未知返回 null")
    void lookupsTrimAndReturnNullForUnknown() {
        assertThat(QualityRules.ruleForId("  G02 ").id()).isEqualTo("G02");
        assertThat(QualityRules.ruleForCode("GRAPH_TEMPLATE_SCHEMA").id()).isEqualTo("G01");
        assertThat(QualityRules.ruleForId("NOPE")).isNull();
        assertThat(QualityRules.ruleForId(null)).isNull();
    }

    @Test
    @DisplayName("建议文案占位符填充")
    void fillSuggestionReplacesPlaceholders() {
        QualityRule rule = QualityRules.ruleForId("R03");

        assertThat(QualityRules.fillSuggestion(rule, Map.of("name", "余额查询")))
                .isEqualTo(rule.suggestion().replace("{name}", "余额查询"));
        assertThat(QualityRules.fillSuggestion(null, Map.of())).isEmpty();
    }

    @Test
    @DisplayName("注册表自检统计：总数 / 分层 / 分严重度 / 分引擎")
    void registerStatsSummarizesRegistry() {
        Map<String, Object> stats = QualityRules.registerStats();

        assertThat(stats.get("total")).isEqualTo(6);
        assertThat(stats.get("active")).isEqualTo(6);
        assertThat(stats.get("disabled")).isEqualTo(0);
        assertThat(stats).containsKeys("byLayer", "bySeverity", "byEngine", "byCategory");
    }

    @Test
    @DisplayName("评分口径版本号与 Node 侧一致（前端据此失效缓存）")
    void scoreVersionIsPinned() {
        assertThat(QualityRules.SCORE_VERSION).isEqualTo("2026-10-29.1");
    }

    @Test
    @DisplayName("增强任务字典覆盖所有规则引用到的 task")
    void everyEnhanceTaskIsRegistered() {
        List<String> referenced = QualityRules.RULES.stream()
                .flatMap(rule -> QualityRules.enhancersOf(rule).stream())
                .map(EnhanceTrigger::task)
                .distinct()
                .toList();

        assertThat(QualityRules.ENHANCE_TASKS.keySet()).containsAll(referenced);
        assertThat(QualityRules.LAYERS).containsOnlyKeys("source", "graph");
        assertThat(QualityRules.CATEGORIES).containsOnlyKeys("structure", "recall", "semantic");
    }
}
