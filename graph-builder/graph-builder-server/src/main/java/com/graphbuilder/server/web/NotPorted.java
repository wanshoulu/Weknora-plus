package com.graphbuilder.server.web;

import com.graphbuilder.core.error.GraphBuilderException;

/**
 * 尚未移植端点的统一出口。
 *
 * <p>刻意返回 501 而不是「假装成功」：调用方（前端 / 上游服务）能立刻看出能力缺口，
 * 而不是拿到一份结构正确但内容为空的结果。各端点的落地批次见 docs/00-migration-plan.md。
 */
public final class NotPorted {

    public static final String CODE = "ORG_GRAPH_NOT_PORTED";

    private NotPorted() {
    }

    /**
     * <b>能力缺口</b>出口：端点可能已经移植，只是当前进程缺少它依赖的
     * 运行期能力（典型是宿主排除了 POI / PDFBox ⇒ 没有 {@code DocumentTextExtractor} 适配器）。
     *
     * <p>状态码与错误码仍是 501 + {@link #CODE}：调用方看得见缺口，
     * 不会拿到「结构正确但内容为空」的假成功。⚠ 这是<b>条件性</b> 501，
     * <b>不要拿它做灰度回退</b>（判据见 docs/04-integration-guide.md §8 的 ⑩）。
     */
    public static GraphBuilderException capability(String endpoint, String requirement) {
        return new GraphBuilderException(CODE,
                "端点 " + endpoint + " 缺少运行期能力：" + requirement
                        + "。过渡期请把该请求路由到 Node 版 graph-builder，补齐方式见 docs/04-integration-guide.md §4。",
                501);
    }
}
