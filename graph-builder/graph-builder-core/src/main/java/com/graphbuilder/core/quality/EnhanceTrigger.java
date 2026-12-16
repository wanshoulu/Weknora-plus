package com.graphbuilder.core.quality;

import com.fasterxml.jackson.databind.JsonNode;
import com.graphbuilder.core.json.JsonValues;

/**
 * 增强提示。一条规则可挂多条，按 {@code finding.values.mode}（exact / semantic）选择主提示；
 * {@code mode} 为空串表示无模式约束的默认提示。
 */
public record EnhanceTrigger(String task, String label, String field, boolean auto, String mode, String suggestion) {

    /**
     * 从 LLM 语义缓存文件里的 {@code enhance} 对象还原。
     *
     * <p>缓存命中时不重新查注册表：{@link QualityRules} 若调整过提示文案，缓存里固化的仍是
     * 当时那一版，与 Node 侧「原样回放缓存」的行为一致。{@code enhance: null} 还原为 null。
     */
    public static EnhanceTrigger fromJson(JsonNode node) {
        if (!JsonValues.isObject(node)) {
            return null;
        }
        return new EnhanceTrigger(
                JsonValues.asText(node.get("task")),
                JsonValues.asText(node.get("label")),
                JsonValues.asText(node.get("field")),
                JsonValues.booleanValue(node.get("auto")),
                JsonValues.asText(node.get("mode")),
                JsonValues.asText(node.get("suggestion")));
    }
}
