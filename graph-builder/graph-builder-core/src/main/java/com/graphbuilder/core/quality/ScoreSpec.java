package com.graphbuilder.core.quality;

/**
 * 规则计分口径：{@code Q_rule = min(cap, per × 该规则确定性 finding 数)}。
 * {@code graded=false} 表示只提示不计分（纯 LLM 规则，避免分数随模型输出波动）。
 */
public record ScoreSpec(String dimension, int per, int cap, boolean graded) {

    public static ScoreSpec of(String dimension, int per, int cap, boolean graded) {
        return new ScoreSpec(dimension, per, cap, graded);
    }
}
