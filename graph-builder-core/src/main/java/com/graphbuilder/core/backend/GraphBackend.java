package com.graphbuilder.core.backend;

import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * 图后端 SPI（Neo4j / HugeGraph 共用契约）。移植自 {@code tools/graph-backend/contract.js}。
 *
 * <p>Node 的 {@code REQUIRED_METHODS} 只有一个：{@code deployDocument}。因此
 * {@link GraphBackends#validateBackend} 也只校验这一个方法，{@link #id()} 与
 * {@link #capabilities()} 是「两个内建后端都有、但契约不强制」的部分。
 *
 * <p>契约方法签名（Node 原文）：
 * <pre>
 *   deployDocument({ document, graphId, target, batch, steps, prebuilt, vectorStore, onProgress })
 *     → Promise&lt;summary&gt;
 *   capabilities: { nativeVector, multiLabel, externalVector }
 * </pre>
 *
 * <p><b>为什么 summary 是 {@code ObjectNode} 而不是 record</b>：两个后端的 summary 键集不同
 * （HugeGraph 有 {@code schema/cleaned/written/closure}，Neo4j 有 {@counts/indexes}），
 * 且都随 {@code steps} 开关增删键。用 {@code ObjectNode} 才能让 Java 与 Node 消费同一份 golden。
 *
 * <p><b>与 Phase 1 骨架的差异</b>：骨架期的 {@code available() / describe() / deploy() /
 * readGraphState()} 四个方法是<b>凭空设计</b>的，Node 侧没有对应物——目标可用性判定在
 * {@code graph-deployer.targetFromEnv}（已由 {@code server} 侧的 {@code DeployTargets} 移植），
 * 服务器基线还原在 {@code graph-server-baseline.js}（已由 {@link GraphServerBaseline} 移植），
 * 都不是后端的契约方法。批次 2C-2b 按 Node 原文重塑，{@code DeployResult} 一并删除。
 */
public interface GraphBackend {

    /** 后端标识：{@code neo4j} / {@code hugegraph} / 宿主注册的自定义 id。 */
    String id();

    /** 能力声明 {@code {nativeVector, multiLabel, externalVector}}，编排层按它决定要不要外置向量库。 */
    ObjectNode capabilities();

    /** 把一份图文档写进目标图库，返回 summary。 */
    ObjectNode deployDocument(DeployRequest request);
}
