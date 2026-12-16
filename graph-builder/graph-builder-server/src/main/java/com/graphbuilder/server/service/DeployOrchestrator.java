package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.deploy.GraphDeployer;

import java.util.function.Consumer;

/**
 * 部署编排的接缝：{@code POST /deploy-graph} 的后台作业只认这个接口。
 *
 * <p>生产装配是 {@code core} 的
 * {@link com.graphbuilder.core.deploy.GraphDeployer#deployGraph(JsonNode, Consumer)} 的方法引用。
 * 抽一层接口的唯一理由是<b>可替换</b>：Node 的 {@code runDeployJob} 把「素材向量化 + 逐目标导入」
 * 整体丢给 {@code deployGraph}，进度状态机只消费它吐出来的事件流。要在测试里钉住状态机
 * （{@code steps} 的八阶段推进、失败收口、detail 累积），就必须能喂<b>脚本化的事件序列</b>，
 * 而 {@code GraphDeployer} 是 final 且真跑一次要连图库——沙箱禁 socket，连不上。
 *
 * <p>刻意放在 {@code server} 而不是 {@code core}：这是路由层的测试接缝，不是领域概念；
 * {@code core} 的 {@code GraphDeployer} 保持对它的存在毫不知情。
 */
@FunctionalInterface
public interface DeployOrchestrator {

    /**
     * @param opts       {@code {document, graphId, targets, template, mode, baseDocuments, onProgress}}
     * @param onProgress 进度事件回调（{@code {type:'embedding'|'target', ...}}）
     * @return {@code {graphId, results, failed, failures}}
     */
    ObjectNode deployGraph(JsonNode opts, Consumer<ObjectNode> onProgress);

    /**
     * 带「每目标连接前刷新隧道地址」钩子的重载。
     *
     * <p>默认实现忽略钩子：脚本化编排器（测试用）不连真库，也就没有隧道可刷新。
     * 生产装配走 {@link GraphDeployer#deployGraph(JsonNode, Consumer, GraphDeployer.TargetUriRefresher)}。
     */
    default ObjectNode deployGraph(JsonNode opts, Consumer<ObjectNode> onProgress,
                                   GraphDeployer.TargetUriRefresher refreshTargetUri) {
        return deployGraph(opts, onProgress);
    }
}
