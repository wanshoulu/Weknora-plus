package com.graphbuilder.core.quality;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;

import java.util.List;

/**
 * 质检规则定义（唯一事实源，见 {@link QualityRules}）。
 *
 * <p>固定字段：id / code / layer / category / severity / engine / subject / title /
 * description / target / rescan / enhance / suggestion，外加运行期元数据
 * enabled / blocking / score。
 *
 * <p>engine 取值：{@code deterministic | llm | mixed}。mixed 表示「确定性重复 + LLM 语义」
 * 两段判定；LLM 与 mixed 规则一律不可阻断发布（注册表在初始化时强校验）。
 *
 * <p>序列化键序刻意对齐 Node 侧 {@code Object.assign({layer, enabled, engine, subject,
 * blocking, score}, rule)} 的结果——规则清单会原样出现在 {@code /quality/scan} 响应里，
 * 键序不同会破坏与 Node 版的逐字节对拍。
 *
 * <p>{@code enhance} 允许为 {@code null}：Node 侧阻断类规则（G01）显式写 {@code enhance: null}
 * 表示「重投影修不了，必须人工改」，与空数组语义不同，序列化后也必须保持 {@code null}。
 * 取值统一走 {@link QualityRules#enhancersOf(QualityRule)}，不要直接判空。
 */
@JsonPropertyOrder({"layer", "enabled", "engine", "subject", "blocking", "score",
        "id", "code", "category", "severity", "title", "target", "rescan", "enhance",
        "description", "suggestion"})
public record QualityRule(
        String id,
        String code,
        String layer,
        String category,
        String severity,
        String engine,
        String subject,
        boolean enabled,
        boolean blocking,
        ScoreSpec score,
        String title,
        String description,
        String target,
        String rescan,
        List<EnhanceTrigger> enhance,
        String suggestion) {
}
