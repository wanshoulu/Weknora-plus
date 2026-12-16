package com.graphbuilder.core.quality;

/**
 * 图连通性指标（从图文档直接计算，不依赖规则）。
 * {@code nodeCount=0} 表示空文档，由 {@link QualityScore} 判定为不可评分。
 */
public record ConnectivityMetrics(
        int nodeCount,
        int edgeCount,
        int components,
        double largestRatio,
        double edgeNodeRatio,
        double orphanRatio) {

    public static ConnectivityMetrics empty(int edgeCount) {
        return new ConnectivityMetrics(0, edgeCount, 0, 0d, 0d, 0d);
    }
}
