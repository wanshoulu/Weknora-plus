package com.graphbuilder.core.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * 向量存储 SPI：负责 embedding 的持久化与 ANN 检索。
 *
 * <p>对应 Node 侧 {@code tools/vector-store/contract.js} 的契约方法
 * {@code ['ensure','upsert','count','pruneStale','close']}。两个内建实现：
 * <ul>
 *   <li>{@code neo4j-native} —— 向量写在 SceneText 节点属性上、索引由图后端建，
 *       因此 {@link #external()} 为 false，编排层不得直接调用 upsert / count；</li>
 *   <li>{@code milvus} —— 独立向量库，pk = SceneText id，{@code graph_id} 作 partition key，
 *       多图谱共用一个 collection。</li>
 * </ul>
 *
 * <p>向量行的 pk 口径由 {@link GraphIds#sceneTextId} 决定，保证图库 SceneText 顶点与
 * 向量库记录一一对应——闭合校验（{@code SceneText 数 === 向量数}）就靠这个恒等式。
 *
 * <p><b>参数为什么是 {@code ObjectNode} 而不是 record</b>：Node 的每个契约方法都收一个
 * 动态 options 包（{@code {graphId, rows, batch, dim, metric, expectedPks, topK, filter, ...}}），
 * 且不同 provider 认的键并不一样。逐字对齐这些键序与缺省行为是对拍的前提，
 * 用 {@code ObjectNode} 才能让 Java 与 Node 消费<b>同一份</b> golden 语料。
 */
public interface VectorStore {

    /** 可选能力名：对应 Node 的 {@code typeof store.<name> === 'function'} 探测。 */
    String CAP_READ_SCALARS = "readScalars";

    /** 可选能力名：按 pk 批量读回向量（新鲜度抽样）。 */
    String CAP_READ_EMBEDDINGS = "readEmbeddings";

    /** 可选能力名：读 collection schema 字段名（多余字段检测）。 */
    String CAP_READ_SCHEMA_FIELDS = "readSchemaFields";

    /** 可选能力名：标量对账（逐 pk 比对后只补写差异行）。 */
    String CAP_RECONCILE_SCALARS = "reconcileScalars";

    /** 存储标识：{@code neo4j-native} / {@code milvus} / 宿主注册的自定义 id。 */
    String provider();

    /** 检索模式：{@code native-ann}（图库自带）/ {@code external-ann}（独立向量库）。 */
    String mode();

    /**
     * 向量是否由本存储独立管理。
     *
     * <p>false 表示「图后端原生管理」，{@code graph-deployer} 会跳过 upsert / count / pruneStale，
     * 闭合校验改从图库的 SceneText 顶点上直接读 embedding。
     */
    boolean external();

    /** 能力声明（{@code {ann, managedBy}} 或 {@code {ann, provider, groupMode}}），前端按它决定 UI 分支。 */
    ObjectNode capabilities();

    /** 确保 collection / 索引就绪，返回 {@code {provider, collection, created, dim, metric, loadState, polls}}。 */
    ObjectNode ensure(ObjectNode args);

    /** 批量 upsert 向量行（每行含 pk、text、embedding 与标量字段）。 */
    ObjectNode upsert(ObjectNode args, VectorProgress progress);

    /** 当前 graphId 下的向量条数（Node 侧 {@code count()} resolve 的就是一个数字）。 */
    double count(ObjectNode args);

    /** 删除不在 {@code expectedPks} 里的陈旧向量，返回 {@code {deleted, examined, batches}}。 */
    ObjectNode pruneStale(ObjectNode args);

    void close();

    default ObjectNode upsert(ObjectNode args) {
        return upsert(args, null);
    }

    /** 列出 graphId 下的全部 pk（prune 的读取端）。仅 external 存储实现。 */
    default ArrayNode listPks(ObjectNode args) {
        throw new UnsupportedOperationException(provider() + " 不支持 listPks");
    }

    /**
     * 抽样一条已有向量（模型一致性自检用），无数据返回 null。仅 external 存储实现。
     *
     * <p>Node 侧的判据是 {@code typeof store.sample === 'function'}——即「这个 provider 有没有
     * 这个能力」（只有 {@code milvus-store} 导出 sample）。Java 的接口方法恒存在，因此默认实现
     * 返回 null，语义等价于 Node 里「没有 sample 方法」的 provider，调用方拿到 null 就跳过自检。
     */
    default JsonNode sample(ObjectNode args) {
        return null;
    }

    /** ANN 检索。Neo4j 原生通道由图库 Cypher 承担，故此处仅 external 存储实现。 */
    default ArrayNode search(ObjectNode args) {
        throw new UnsupportedOperationException(provider() + " 不支持 search");
    }

    /**
     * 可选能力探测，等价于 Node 的 {@code typeof store.<capability> === 'function'}。
     *
     * <p>Java 的接口方法恒存在，无法用 {@code typeof} 判断 provider 有没有实现某个能力，
     * 因此把「能力有无」显式收在这个方法上：调用方（{@code VectorClosure.verifyVectorStore}、
     * {@code HugeGraphBackend} 的标量对账阶段）先问再调，语义与 Node 逐条对齐。
     * 默认全部为 false，只有 {@code milvus-store} 这类真正实现了对应方法的存储才返回 true。
     */
    default boolean supports(String capability) {
        return false;
    }

    /**
     * 读取某 {@code graph_id} 下全部行的标量（不含 embedding），供闭合校验逐 pk 比对。
     * 返回行数组，每行是 {@code SCALAR_FIELDS} 的 {@code ObjectNode}。
     */
    default ArrayNode readScalars(ObjectNode args) {
        throw new UnsupportedOperationException(provider() + " 不支持 readScalars");
    }

    /**
     * 按 pk 读取若干条向量（新鲜度抽样用），返回 {@code pk → embedding} 的 {@code ObjectNode}。
     * 只取抽样 pk，避免把 1024 维全量向量拉回来。
     */
    default ObjectNode readEmbeddings(ObjectNode args) {
        throw new UnsupportedOperationException(provider() + " 不支持 readEmbeddings");
    }

    /** 读 collection 的 schema 字段名，用于发现「登记表之外多出来的字段」造成的漂移。 */
    default ArrayNode readSchemaFields() {
        throw new UnsupportedOperationException(provider() + " 不支持 readSchemaFields");
    }

    /**
     * 标量对账：逐 pk 比对「本轮期望标量」与「库内实际标量」，只补写差异行，
     * 返回 {@code {checked, repaired, mismatched}}。
     */
    default ObjectNode reconcileScalars(ObjectNode args, VectorProgress progress) {
        throw new UnsupportedOperationException(provider() + " 不支持 reconcileScalars");
    }

    default ObjectNode reconcileScalars(ObjectNode args) {
        return reconcileScalars(args, null);
    }
}
