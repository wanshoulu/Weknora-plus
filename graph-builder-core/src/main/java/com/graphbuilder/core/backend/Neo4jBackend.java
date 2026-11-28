package com.graphbuilder.core.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.deploy.GraphDeployDiff;
import com.graphbuilder.core.embedding.EmbeddingService;
import com.graphbuilder.core.http.HttpTransport;
import com.graphbuilder.core.http.RemoteServiceException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.logging.AppLog;
import com.graphbuilder.core.logging.AppLogger;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.text.JsNumbers;

import java.nio.file.Path;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Neo4j 图后端：Cypher 常量、label 白名单、索引族、预清理、基线回读与写入主体。
 * 移植自 {@code tools/graph-backend/neo4j-backend.js}（922 行）。
 *
 * <p><b>写入顺序是契约</b>：{@code connecting → 抽样自检 → cleaning → indexing → vectors →
 * vectorIndex → tree → sceneMeta → closure → done}。场景顶点 / 元数据排在树节点之后，
 * 向量索引排在向量写入之后（否则会在空列上建索引），这些顺序都体现在 golden 的
 * {@code neo4jDeploy.*.calls}（有序 (cypher, params) 序列）里。
 *
 * <p><b>Cypher 语句是契约</b>：Node 走真 Bolt driver，Java 按既定选型（§2.2）改走
 * HTTP tx 端点（{@link Neo4jHttpDriver}），两侧的传输错误码与重试语义不可能逐字对齐；
 * 能对齐、也必须对齐的是<b>语句本身</b>与「有序 (cypher, params) 序列 + summary / closure」。
 *
 * <p><b>命名空间隔离是唯一实现</b>：所有写入语句都带图谱作用域标签
 * （{@link GraphNamespaces#scopeLabel}），向量索引按 {@code graph_id + text_kind} 拆分，
 * 各图谱的 ANN 互不挤占。
 *
 * <p><b>label 白名单防注入</b>：{@code scopedRelationCypherForType} 只认
 * {@link #RELATION_LABELS} 里的两个关系类型，{@code scopedTreeCypherForType} 只认
 * {@code ^[A-Z][A-Z0-9_]*$} 的节点类型——因为 label 在 Cypher 里<b>不能参数化</b>，
 * 只能拼进语句文本，白名单是唯一的防线。索引名同理：先经 {@link GraphNamespaces} 收敛字符集。
 *
 * <p><b>五处运维日志</b>（预清理完成、清理陈旧节点、一致性告警、自检跳过、未纳管场景字段）
 * 都是「不阻断部署但运维要看」的信号，统一走 {@code AppLog}（模块名 {@code neo4j-backend}，
 * 与 Node 的 {@code createLogger('neo4j-backend')} 同名）。级别按「要不要人看」分档：
 * 逐标签的陈旧节点清理是 {@code debug}（每图每标签一条，量大且正常），预清理汇总是 {@code info}，
 * 三类告警是 {@code warn}；上下文一律带 {@code graphId}。
 */
public final class Neo4jBackend implements GraphBackend {

    // ══════════════ 命名空间隔离（graph + kind）语句 ══════════════
    //
    // 写入语句把「图谱作用域标签」放进 MERGE pattern：MERGE 只有匹配到带该标签的节点才会
    // 复用，否则会新建节点。因此调用方必须先完成作用域标签回填与预检（见 deployDocument），
    // 否则存量节点会被复制一份。

    /** 向量行写入（按 kind 分组后调用）：三层 MERGE 都带图谱作用域标签，SceneText 再 SET kind 标签。 */
    public static String scopedVectorCypher(String graphId, String kind) {
        String fn = GraphNamespaces.scopeLabel("FunctionNode", graphId);
        String scene = GraphNamespaces.scopeLabel("Scene", graphId);
        String text = GraphNamespaces.scopeLabel("SceneText", graphId);
        String kindLabel = GraphNamespaces.kindLabel(graphId, kind);
        return """

                UNWIND $rows AS row
                MERGE (l:FunctionNode:`%s` {graph_id:$gid, id:row.leafId})
                ON CREATE SET l.title=row.leafTitle, l.func_id=row.funcId, l.menu=row.menu
                MERGE (s:Scene:`%s` {graph_id:$gid, id:row.sceneId})
                ON CREATE SET s.scene_type=row.sceneType, s.scene_index=row.sceneIndex, s.leaf_ref=row.leafRef, s.title=row.leafTitle
                MERGE (l)-[:HAS_SCENE]->(s)
                MERGE (t:SceneText:`%s` {graph_id:$gid, id:row.textId})
                SET t:`%s`, t.text_kind=row.kind, t.text=row.text, t.embedding=row.embedding, t.scene_ref=row.sceneRef, t.leaf_ref=row.leafRef, t.title=row.leafTitle
                MERGE (s)-[:HAS_TEXT]->(t)""".formatted(fn, scene, text, kindLabel);
    }

    /** 仅向量导入时补 {@code FunctionLeaf} 兼容标签（带图谱作用域）。 */
    public static String scopedVectorLeafLabelCypher(String graphId) {
        String fn = GraphNamespaces.scopeLabel("FunctionNode", graphId);
        String leaf = GraphNamespaces.scopeLabel("FunctionLeaf", graphId);
        return """

                UNWIND $rows AS row
                MATCH (l:FunctionNode:`%s` {graph_id:$gid, id:row.leafId})
                SET l:FunctionLeaf:`%s`""".formatted(fn, leaf);
    }

    /** 增量对账（带图谱作用域）。 */
    public static String scopedSceneTextRefCypher(String graphId) {
        String text = GraphNamespaces.scopeLabel("SceneText", graphId);
        return """

                UNWIND $rows AS row
                MATCH (t:SceneText:`%s` {graph_id:$gid, id:row.textId})
                WITH t, row
                WHERE coalesce(t.leaf_ref, '') <> coalesce(row.leafRef, '')
                   OR coalesce(t.scene_ref, '') <> coalesce(row.sceneRef, '')
                   OR coalesce(t.title, '') <> coalesce(row.leafTitle, '')
                SET t.leaf_ref=row.leafRef, t.scene_ref=row.sceneRef, t.title=row.leafTitle
                RETURN count(t) AS repaired""".formatted(text);
    }

    /** 场景元数据（带图谱作用域）。 */
    public static String scopedSceneMetaCypher(String graphId) {
        String scene = GraphNamespaces.scopeLabel("Scene", graphId);
        return """

                UNWIND $rows AS row
                MATCH (s:Scene:`%s` {graph_id:$gid, id:row.sceneId})
                SET s += row.props""".formatted(scene);
    }

    /** 场景顶点 upsert（带图谱作用域）。 */
    public static String scopedSceneUpsertCypher(String graphId) {
        String scene = GraphNamespaces.scopeLabel("Scene", graphId);
        String fn = GraphNamespaces.scopeLabel("FunctionNode", graphId);
        return """

                UNWIND $rows AS row
                MERGE (s:Scene:`%s` {graph_id:$gid, id:row.sceneId})
                SET s.scene_index=row.sceneIndex, s.leaf_key=row.leafKey, s.scene_type=row.sceneType,
                    s.leaf_ref=row.anchorId, s.title=row.title
                WITH s, row
                MATCH (n:FunctionNode:`%s` {graph_id:$gid, id:row.anchorId})
                MERGE (n)-[:HAS_SCENE]->(s)""".formatted(scene, fn);
    }

    /** 树节点（非叶，带图谱作用域）；角色标签仍由 {@code SET n:&lt;TYPE&gt;} 追加。 */
    public static String scopedTreeNodeCypher(String graphId) {
        String fn = GraphNamespaces.scopeLabel("FunctionNode", graphId);
        return """

                UNWIND $rows AS row
                MERGE (n:FunctionNode:`%s` {graph_id:$gid, id:row.cypherId})
                SET n.name=row.name, n.title=row.name, n.type=row.type, n.node_role=row.node_role, n.func_id=row.func_id,
                    n.menu=row.menu, n.scope_in=row.scope_in, n.navigation_terms=row.navigation_terms,
                    n.description=row.description""".formatted(fn);
    }

    /** 叶节点（带图谱作用域与 FunctionLeaf 作用域）。 */
    public static String scopedTreeLeafCypher(String graphId) {
        String fn = GraphNamespaces.scopeLabel("FunctionNode", graphId);
        String leaf = GraphNamespaces.scopeLabel("FunctionLeaf", graphId);
        return """

                UNWIND $rows AS row
                MERGE (l:FunctionNode:`%s` {graph_id:$gid, id:row.cypherId})
                SET l:FunctionLeaf:`%s`:LEAF,
                    l.name=row.name, l.title=row.title, l.type='LEAF', l.node_role=row.node_role, l.func_id=row.func_id,
                    l.menu=row.menu, l.scope_in=row.scope_in, l.navigation_terms=row.navigation_terms,
                    l.description=row.description""".formatted(fn, leaf);
    }

    /** 父子边（两端都带图谱作用域，才能吃到 per-graph id 索引）。 */
    public static String scopedTreeEdgeCypher(String graphId) {
        String fn = GraphNamespaces.scopeLabel("FunctionNode", graphId);
        return """

                UNWIND $rows AS row
                MATCH (a:FunctionNode:`%s` {graph_id:$gid, id:row.srcId})
                MATCH (b:FunctionNode:`%s` {graph_id:$gid, id:row.dstId})
                MERGE (a)-[:HAS_CHILD]->(b)""".formatted(fn, fn);
    }

    /** 横切关系写入（带图谱作用域）。 */
    public static String scopedRelationCypherForType(String type, String graphId) {
        String label = type == null ? null : RELATION_LABELS.get(type);
        if (label == null || label.isEmpty()) {
            throw bare("未知关系类型: " + type);
        }
        String fn = GraphNamespaces.scopeLabel("FunctionNode", graphId);
        return """

                UNWIND $rows AS row
                MATCH (a:FunctionNode:`%s` {graph_id:$gid, id:row.srcId})
                MATCH (b:FunctionNode:`%s` {graph_id:$gid, id:row.dstId})
                MERGE (a)-[r:%s]->(b)
                SET r += row.props""".formatted(fn, fn, label);
    }

    /** 陈旧边删除（带图谱作用域）。 */
    public static String scopedEdgeDeleteCypher(String type, String graphId) {
        String label = type == null ? null : DEPLOYED_EDGE_LABELS.get(type);
        if (label == null || label.isEmpty()) {
            throw bare("未知边类型: " + type);
        }
        String fn = GraphNamespaces.scopeLabel("FunctionNode", graphId);
        return """

                UNWIND $rows AS row
                MATCH (a:FunctionNode:`%s` {graph_id:$gid, id:row.srcId})-[r:%s]->(b:FunctionNode:`%s` {graph_id:$gid, id:row.dstId})
                DELETE r""".formatted(fn, label, fn);
    }

    /**
     * 作用域标签回填：给存量节点补 {@code <Base>_<gk>}，循环到返回 &lt; limit。
     *
     * <p>为什么不能省：增量部署只写变更行，历史节点永远拿不到作用域标签；
     * 而带标签的 MERGE 会把这些节点当成"不存在"再建一份。
     */
    public static String scopeBackfillCypher(String baseLabel, String graphId) {
        String scope = GraphNamespaces.scopeLabel(baseLabel, graphId);
        return """

                MATCH (n:%s {graph_id:$gid})
                WHERE NOT n:`%s`
                WITH n LIMIT $limit
                SET n:`%s`
                RETURN count(n) AS labeled""".formatted(baseLabel, scope, scope);
    }

    /** 回填预检：仍有缺作用域标签的节点就中止，避免多标签 MERGE 造重复点。 */
    public static String scopeMissingCypher(String baseLabel, String graphId) {
        String scope = GraphNamespaces.scopeLabel(baseLabel, graphId);
        return "MATCH (n:%s {graph_id:$gid}) WHERE NOT n:`%s` RETURN count(n) AS missing"
                .formatted(baseLabel, scope);
    }

    /** kind 标签回填：给存量 SceneText 补 {@code SceneText_<gk>__<KIND>}。 */
    public static String kindBackfillCypher(String graphId, String kind) {
        String kindLabel = GraphNamespaces.kindLabel(graphId, kind);
        return """

                MATCH (t:SceneText {graph_id:$gid})
                WHERE t.text_kind = $kind AND NOT t:`%s`
                WITH t LIMIT $limit
                SET t:`%s`
                RETURN count(t) AS labeled""".formatted(kindLabel, kindLabel);
    }

    /** kind 标签缺失计数（闭合校验）。 */
    public static String kindMissingCypher(String graphId, String kind) {
        String kindLabel = GraphNamespaces.kindLabel(graphId, kind);
        return "MATCH (t:SceneText {graph_id:$gid}) WHERE t.text_kind = $kind AND NOT t:`%s` "
                .formatted(kindLabel) + "RETURN count(t) AS missing";
    }

    /** 带图谱作用域标签的节点计数（闭合校验）。 */
    public static String scopeCountCypher(String baseLabel, String graphId) {
        String scope = GraphNamespaces.scopeLabel(baseLabel, graphId);
        return "MATCH (n:`%s` {graph_id:$gid}) RETURN count(n) AS n".formatted(scope);
    }

    /** 横切关系类型 → Neo4j 关系类型（白名单，防注入）。 */
    public static final Map<String, String> RELATION_LABELS = relationLabels();

    /** 落库边类型（含层级边）→ Neo4j label，供增量删除陈旧边使用。 */
    public static final Map<String, String> DEPLOYED_EDGE_LABELS = deployedEdgeLabels();

    /** 按 {@code graph_id} 预清理（幂等替换语义）。语句逐字节固定，测试守门。 */
    public static final String PRE_CLEAN_CYPHER = "MATCH (n) WHERE n.graph_id = $gid DETACH DELETE n";

    /**
     * 分批预清理：{@code DETACH DELETE} 会把待删节点及其全部关系载入事务内存，
     * 一次性删除上万节点（尤其带 1024 维向量的 SceneText）会打满
     * {@code dbms.memory.transaction.total.max}（实测 716.8 MiB 上限，29244 节点时溢出）。
     * 故改为每批 {@code LIMIT $limit} 循环删除，内存占用与库规模解耦。
     *
     * <p>用 {@code CALL {}} 子查询包住 MATCH + LIMIT + DELETE：Cypher 的 DELETE 与 LIMIT
     * 不允许直接同层，且子查询保证每批只锁定 limit 个节点。{@code RETURN count} 供调用方判断是否继续。
     */
    public static final String PRE_CLEAN_BATCH_CYPHER =
            "CALL { MATCH (n) WHERE n.graph_id = $gid WITH n LIMIT $limit DETACH DELETE n RETURN count(*) AS deleted } "
                    + "RETURN deleted";

    /** 单批删除节点数：偏保守，2.5 万节点约 13 批，每批内存占用远低于事务上限。 */
    public static final double PRE_CLEAN_BATCH_SIZE = 2000d;

    /** {@code waitIndexOnline} 的轮询语句：带 {@code failureMessage}，索引 FAILED 时给出服务端原因。 */
    private static final String SHOW_INDEX_STATE_CYPHER =
            "SHOW INDEXES YIELD name, state, populationPercent, failureMessage WHERE name = $name "
                    + "RETURN name, state, populationPercent, failureMessage";

    /** 按名字取向量索引的完整配置：「同名同配复用、异配失败」的判据。 */
    private static final String SHOW_VECTOR_INDEX_DETAIL_CYPHER =
            "SHOW INDEXES YIELD name, type, labelsOrTypes, properties, options, state WHERE name = $name "
                    + "RETURN name, type, labelsOrTypes, properties, options, state";

    /** ⓪-1 模型一致性自检的抽样语句：取库里已有的一条带向量的 SceneText。 */
    private static final String SAMPLE_TEXT_CYPHER =
            "MATCH (t:SceneText {graph_id:$gid}) WHERE t.embedding IS NOT NULL AND t.text IS NOT NULL "
                    + "RETURN t.text AS text, t.embedding AS embedding LIMIT 1";

    /** 增量删除（顶点 id 口径）：精确匹配，不走 CONTAINS，吃得到索引。 */
    private static final String DELETE_IDS_CYPHER =
            "UNWIND $ids AS k MATCH (n:FunctionNode {graph_id:$gid, id:k}) DETACH DELETE n "
                    + "RETURN count(*) AS deleted";

    /** 增量删除（业务键口径）：LEAF 用 func_id，非 LEAF 用 id 尾段（{@code graphId:node:<docNodeId>}）。 */
    private static final String DELETE_KEYS_CYPHER =
            "UNWIND $keys AS k MATCH (n:FunctionNode {graph_id:$gid}) "
                    + "WHERE n.func_id = k OR n.id = k "
                    + "OR n.id ENDS WITH (\":\" + k) "
                    + "DETACH DELETE n RETURN count(*) AS deleted";

    // ── readGraphState 的四个分页查询（末尾由 readPaged 追加 " SKIP $skip LIMIT $limit"）──

    private static final String PAGE_NODES_CYPHER =
            "MATCH (n:FunctionNode {graph_id:$gid}) "
                    + "RETURN n.id AS id, n.biz_id AS biz_id, n.type AS type, n.node_role AS node_role, "
                    + "n.func_id AS func_id, n.name AS name, n.title AS title, n.menu AS menu, "
                    + "n.scope_in AS scope_in, n.navigation_terms AS navigation_terms, "
                    + "n.description AS description ORDER BY n.id";

    private static final String PAGE_EDGES_CYPHER =
            "MATCH (a:FunctionNode {graph_id:$gid})-[r]->(b {graph_id:$gid}) "
                    + "RETURN type(r) AS t, a.id AS src, b.id AS dst, properties(r) AS props "
                    + "ORDER BY a.id, b.id";

    private static final String PAGE_SCENES_CYPHER = "MATCH (s:Scene {graph_id:$gid}) RETURN s ORDER BY s.id";

    private static final String PAGE_TEXTS_CYPHER =
            "MATCH (t:SceneText {graph_id:$gid}) "
                    + "RETURN t.id AS id, t.text_kind AS text_kind, t.text AS text, "
                    + "t.leaf_ref AS leaf_ref, t.scene_ref AS scene_ref, t.title AS title "
                    + "ORDER BY t.leaf_ref, t.scene_ref, t.text_kind, toInteger(last(split(t.id, ':')))";

    // ── 闭合校验的三条引用完整性查询（{empty, missing} 两列）──

    private static final String SCENE_LEAF_REF_CYPHER =
            "MATCH (s:Scene {graph_id:$gid}) "
                    + "OPTIONAL MATCH (f:FunctionNode {graph_id:$gid, id:s.leaf_ref}) "
                    + "RETURN count(CASE WHEN coalesce(s.leaf_ref,'') = '' THEN 1 END) AS empty, "
                    + "count(CASE WHEN coalesce(s.leaf_ref,'') <> '' AND f IS NULL THEN 1 END) AS missing";

    private static final String TEXT_LEAF_REF_CYPHER =
            "MATCH (t:SceneText {graph_id:$gid}) "
                    + "OPTIONAL MATCH (f:FunctionNode {graph_id:$gid, id:t.leaf_ref}) "
                    + "RETURN count(CASE WHEN coalesce(t.leaf_ref,'') = '' THEN 1 END) AS empty, "
                    + "count(CASE WHEN coalesce(t.leaf_ref,'') <> '' AND f IS NULL THEN 1 END) AS missing";

    private static final String TEXT_SCENE_REF_CYPHER =
            "MATCH (t:SceneText {graph_id:$gid}) "
                    + "OPTIONAL MATCH (s:Scene {graph_id:$gid, id:t.scene_ref}) "
                    + "RETURN count(CASE WHEN coalesce(t.scene_ref,'') = '' THEN 1 END) AS empty, "
                    + "count(CASE WHEN coalesce(t.scene_ref,'') <> '' AND s IS NULL THEN 1 END) AS missing";

    /** 索引等待：120 轮 × 2s（约 4 分钟）。轮次写死是 Node 原文，超时即失败。 */
    private static final int WAIT_INDEX_ROUNDS = 120;

    private static final long WAIT_INDEX_INTERVAL_MILLIS = 2000L;

    /** 分页读回的每页条数。实测最优：25381 条 69s（500→187s，5000→71s）。 */
    private static final double READ_PAGE_SIZE = 2000d;

    /** 单页的连接类错误重试次数；每次重试都换一条新 session。 */
    private static final int READ_RETRIES = 5;

    private static final long READ_RETRY_BASE_MILLIS = 1500L;

    /** 分页安全阀：skip 超过这个值就停，防止服务端行为异常时死循环。 */
    private static final double READ_SKIP_CEILING = 500_000d;

    /** 只有连接类错误才重试；语法 / 权限错误直接抛出。 */
    private static final Pattern RETRYABLE_READ_ERROR = Pattern.compile(
            "Connection was closed|ECONNRESET|socket hang up|Pool is closed|closed by server",
            Pattern.CASE_INSENSITIVE);

    /** {@code deleteByCypherIds} 的默认批大小。 */
    private static final double DELETE_BATCH_SIZE = 500d;

    /** {@code pruneStaleNodes} 的默认单批删除条数。 */
    private static final double PRUNE_DELETE_BATCH_SIZE = 500d;

    /** 预清理安全轮次的估算基准：约 200 万节点。 */
    private static final double PRE_CLEAN_NODE_CEILING = 2_000_000d;

    /** {@code Math.max(1, Number(opts.batch) || 300)}。 */
    private static final double DEFAULT_BATCH = 300d;

    /** 节点类型白名单：大写字母开头，后接大写字母 / 数字 / 下划线。 */
    private static final Pattern TREE_TYPE_PATTERN = Pattern.compile("^[A-Z][A-Z0-9_]*$");


    /** 能力声明。Node 用 {@code Object.freeze} 锁死这个对象；Jackson 的 {@link ObjectNode}
     * 没有不可变视图，Java 侧改为「返回共享常量实例 + 约定不得修改」，
     * 偏离登记在 docs/01-module-mapping.md §6。
     */
    private static final ObjectNode CAPABILITIES = buildCapabilities();

    private static final AppLogger LOG = AppLog.createLogger("neo4j-backend");

    /**
     * {@code deleteByCypherIds} 的进度回调。
     *
     * <p>Node 侧这里只有 {@code (done, total)} 两个参数——与 {@link BatchProgress}（三个）和
     * {@link VectorProgress}（四个）刻意不合并：删除没有「批大小被下调」这种事，
     * 硬塞一个恒 null 的参数只会让调用方多写一层 lambda。
     */
    @FunctionalInterface
    public interface DeleteProgress {

        void onProgress(double done, double total);

        DeleteProgress NOOP = (done, total) -> {
        };

        static DeleteProgress orNoop(DeleteProgress progress) {
            return progress == null ? NOOP : progress;
        }
    }

    private final HttpTransport transport;
    private final Map<String, String> env;
    private final LongSupplier clock;
    private final LongConsumer sleeper;
    private final EmbeddingService embedding;
    /** 未注入 {@code embedding} 时取配置状态用的只读兜底（见 {@link #embeddingStatus()}）。 */
    private final EmbeddingService statusFallback;
    private final Neo4jDriver.Factory driverFactory;

    public Neo4jBackend(HttpTransport transport, Map<String, String> env) {
        this(transport, env, System::currentTimeMillis, null, null);
    }

    public Neo4jBackend(HttpTransport transport, Map<String, String> env, LongSupplier clock,
                        LongConsumer sleeper, EmbeddingService embedding) {
        this(transport, env, clock, sleeper, embedding, null);
    }

    /**
     * @param transport     出站 HTTP 传输（默认 driver 走 Neo4j 的 HTTP tx 端点，见 §2.2 选型）
     * @param env           环境变量视图（{@code NEO4J_DEPLOY_DATABASE} / {@code SCENE_META_STRICT}）
     * @param clock         毫秒时钟（{@code durationMs}）
     * @param sleeper       退避等待（{@code waitIndexOnline} 的 2s 轮询、{@code readPaged} 的 1.5s 重试）；
     *                      null 表示真的 {@code Thread.sleep}
     * @param embedding     语义向量化服务，用于「取配置状态」与「模型一致性自检」；null 时前者回落到
     *                      按 {@code env} 现造的只读兜底实例（与 Node 的模块级 {@code embeddingStatus()}
     *                      同口径），后者整体跳过
     * @param driverFactory 连接工厂；null 时用 {@link Neo4jHttpDriver}（宿主可换成自带的 Bolt driver）
     */
    public Neo4jBackend(HttpTransport transport, Map<String, String> env, LongSupplier clock,
                        LongConsumer sleeper, EmbeddingService embedding, Neo4jDriver.Factory driverFactory) {
        this.transport = transport;
        this.env = env == null ? Map.of() : env;
        this.clock = clock == null ? System::currentTimeMillis : clock;
        this.sleeper = sleeper;
        this.embedding = embedding;
        this.statusFallback = new EmbeddingService(null, this.env, null, null);
        this.driverFactory = driverFactory == null
                ? Neo4jHttpDriver.factory(this.transport, this.env)
                : driverFactory;
    }

    /**
     * 当前向量化配置状态（{@code embeddingStatus()} 的对位）。
     *
     * <p>Node 侧 {@code deploy-manifest.embeddingFingerprint()} <b>永远</b>调模块级
     * {@code embeddingStatus()}（读 {@code process.env}），没有「未注入就没有状态」这条路径。
     * 少了它，指纹会退化成 {@code sha16("undefined|undefined|NaN|undefined")}：
     * 与真实指纹永不相等 ⇒ 每轮都判定「模型换了」而全量重写向量；两个未注入的实例之间
     * 又恒相等 ⇒ 真换了模型也判不出来。故未注入时用 {@code env} 造一个<b>只读</b>兜底实例
     * （{@code cachePath == null} ⇒ 不碰磁盘、不发请求）对齐口径。
     *
     * <p>注意范围：兜底只覆盖「取状态」。{@code verifyEmbeddingConsistency} 仍要求真的注入
     * {@code EmbeddingService}（它要打模型端点），那条差异登记在 docs/01-module-mapping.md §6。
     */
    private JsonNode embeddingStatus() {
        return (embedding == null ? statusFallback : embedding).embeddingStatus();
    }

    @Override
    public String id() {
        return "neo4j";
    }

    @Override
    public ObjectNode capabilities() {
        return CAPABILITIES;
    }

    // ══════════════ 索引族 ══════════════

    /**
     * 等索引 ONLINE（最多 {@value #WAIT_INDEX_ROUNDS} 轮 × 2s）。
     *
     * <p>三条早退出口都是为了避免「空等四分钟」：
     * <ul>
     *   <li>没有记录 → 索引名不存在（等价索引复用场景下名字可能不同），立刻失败；</li>
     *   <li>{@code FAILED} → 不会自愈，带上服务端 {@code failureMessage} 立刻失败；</li>
     *   <li>{@code ONLINE} 且 {@code populationPercent == 100} → 正常返回。</li>
     * </ul>
     * {@code failureMessage} 的读取包在 {@code try/catch} 里：旧版服务端与测试桩没有这个字段，
     * 而 Bolt 的 {@code record.get(未知字段)} 是抛错的（见 {@link Neo4jDriver.Record}）。
     */
    public void waitIndexOnline(Neo4jDriver.Session session, String name) {
        for (int round = 0; round < WAIT_INDEX_ROUNDS; round++) {
            Neo4jDriver.Record row = session.run(SHOW_INDEX_STATE_CYPHER, params("name", name)).first();
            if (row == null) {
                throw bare("索引 " + name + " 不存在");
            }
            String state = text(row.get("state"));
            if ("FAILED".equals(state)) {
                String reason = null;
                try {
                    reason = text(row.get("failureMessage"));
                } catch (RuntimeException ignored) {
                    // 旧版/测试桩无该字段
                }
                throw bare("索引 " + name + " 构建失败" + (notEmpty(reason) ? ": " + reason : ""));
            }
            if ("ONLINE".equals(state) && numberOrZero(row.get("populationPercent")) == 100d) {
                return;
            }
            sleep(WAIT_INDEX_INTERVAL_MILLIS);
        }
        throw bare("索引 " + name + " 等待 ONLINE 超时");
    }

    /**
     * 确保图谱作用域标签上的 {@code (id)} RANGE 索引存在。
     *
     * <p>只认<b>本图谱自己的索引名</b>，不复用同 label 上其它名字的索引——否则多图谱会互相顶掉。
     */
    public ObjectNode ensureScopedIdIndex(Neo4jDriver.Session session, String baseLabel, String type,
                                         String graphId) {
        String name = GraphNamespaces.idIndex(type, graphId);
        String label = GraphNamespaces.scopeLabel(baseLabel, graphId);
        List<Neo4jDriver.Record> existing = session.run(SHOW_INDEX_STATE_CYPHER, params("name", name)).records();
        if (!existing.isEmpty()) {
            String state = text(existing.get(0).get("state"));
            if (!"ONLINE".equals(state)) {
                waitIndexOnline(session, name);
            }
            return indexInfo(true, name);
        }
        session.run("CREATE INDEX " + name + " IF NOT EXISTS FOR (f:`" + label + "`) ON (f.id)");
        waitIndexOnline(session, name);
        return indexInfo(false, name);
    }

    /**
     * 确保「图谱 + kind」向量索引存在（隔离模式）。
     *
     * <p>同名索引必须维度与相似度一致：换 embedding 模型后维度变了却复用旧索引，
     * 新向量写入会静默失败（Neo4j 只在索引上校验维度）。不一致直接失败并给出两个值。
     */
    public ObjectNode ensureKindVectorIndex(Neo4jDriver.Session session, String graphId, String kind,
                                            double dim) {
        String name = GraphNamespaces.vectorIndex(graphId, kind);
        String label = GraphNamespaces.kindLabel(graphId, kind);
        List<Neo4jDriver.Record> existing =
                session.run(SHOW_VECTOR_INDEX_DETAIL_CYPHER, params("name", name)).records();
        if (!existing.isEmpty()) {
            Neo4jDriver.Record record = existing.get(0);
            JsonNode options = toJson(record.get("options"));
            JsonNode config = options != null && options.isObject() ? options.get("indexConfig") : null;
            double existingDim = config == null ? 0d : numberOrZero(config.get("vector.dimensions"));
            String existingSimilarity = config == null ? ""
                    : orEmpty(text(config.get("vector.similarity_function")));
            if (existingDim > 0 && existingDim != dim) {
                throw error("VECTOR_INDEX_DIM_MISMATCH",
                        "向量索引 " + name + " 维度 " + JsNumbers.toString(existingDim)
                                + " 与当前模型维度 " + JsNumbers.toString(dim) + " 不一致");
            }
            // Neo4j 5.26 的 SHOW INDEXES 会把建索引时的小写 'cosine' 归一化成 'COSINE' 回显，
            // 因此比较必须忽略大小写，否则第二次复用同一索引的部署会误判为配置不一致。
            if (!existingSimilarity.isEmpty() && !"cosine".equalsIgnoreCase(existingSimilarity)) {
                throw error("VECTOR_INDEX_SIMILARITY_MISMATCH",
                        "向量索引 " + name + " 相似度 " + existingSimilarity + " 与 cosine 不一致");
            }
            if (!"ONLINE".equals(text(record.get("state")))) {
                waitIndexOnline(session, name);
            }
            return indexInfo(true, name);
        }
        session.run("CREATE VECTOR INDEX " + name
                + " IF NOT EXISTS FOR (t:`" + label + "`) ON (t.embedding) "
                + "OPTIONS {indexConfig: {`vector.dimensions`: " + JsNumbers.toString(dim)
                + ", `vector.similarity_function`: 'cosine'}}");
        waitIndexOnline(session, name);
        return indexInfo(false, name);
    }

    // ══════════════ 预清理与增量删除 ══════════════

    /**
     * 同 graphId 旧数据预清理：库内该 graphId 的内容应与本次发布版本一致。
     *
     * <p>分批执行（见 {@link #PRE_CLEAN_BATCH_CYPHER} 注释）：每批独立事务，删完即释放内存。
     * 循环直到某批返回不足 {@code batchSize}（已删净），并设安全上限避免数据异常时无限循环。
     *
     * @param batchSize null / 0 回落到 {@link #PRE_CLEAN_BATCH_SIZE}
     * @return {@code {deleted, rounds}}
     */
    public ObjectNode preClean(Neo4jDriver.Session session, String graphId, Double batchSize,
                               DeployProgress onProgress) {
        DeployProgress progress = DeployProgress.orNoop(onProgress);
        double size = Math.max(1d, orFallback(batchSize, PRE_CLEAN_BATCH_SIZE));
        // 上限按「最坏情况约 200 万节点」估算，正常资产远达不到；触发即说明数据异常，立即中止
        double maxRounds = Math.max(1d, Math.ceil(PRE_CLEAN_NODE_CEILING / size));
        double deleted = 0d;
        double rounds = 0d;
        while (rounds < maxRounds) {
            Neo4jDriver.Transaction tx = session.beginTransaction();
            double count;
            try {
                // LIMIT 只接受整数：浮点会被序列化成 2000.0，Neo4j 报 "Invalid input"，
                // 所以这里传 Long（Node 用 neo4j.int() 表达同一件事）
                Neo4jDriver.Record record = tx.run(PRE_CLEAN_BATCH_CYPHER,
                        params("gid", graphId, "limit", whole(size))).first();
                count = record == null ? 0d : numberOrZero(record.get("deleted"));
                tx.commit();
            } catch (RuntimeException failure) {
                rollback(tx);
                throw failure;
            }
            rounds += 1d;
            deleted += count;
            if (count > 0d) {
                ObjectNode event = Json.obj();
                Json.putNumber(event, "deleted", deleted);
                Json.putNumber(event, "batch", count);
                Json.putNumber(event, "rounds", rounds);
                progress.onProgress("cleaning", event);
            }
            if (count < size) {
                break;   // 本批未满 = 已删净
            }
        }
        if (rounds >= maxRounds) {
            throw error("NEO4J_PRECLEAN_ROUNDS_EXCEEDED", "预清理超过安全轮次上限（"
                    + JsNumbers.toString(maxRounds) + " 批 × " + JsNumbers.toString(size)
                    + " 条），已中止以免误删：graphId=" + graphId);
        }
        ObjectNode result = Json.obj();
        Json.putNumber(result, "deleted", deleted);
        Json.putNumber(result, "rounds", rounds);
        return result;
    }

    /**
     * 增量：按业务键（{@code func_id} / {@code docNodeId}）或顶点 id 删除节点。
     *
     * <p>与全量预清理的区别——只删点名的那些，不做全库扫描，保留未变数据的索引。
     * 用 {@code UNWIND + IN} 分批，每批独立事务；{@code DETACH DELETE} 会级联删掉节点的全部关系。
     *
     * <p>匹配口径分两种，不能混为一谈：
     * <ul>
     *   <li><b>业务键</b>（{@code func_id} / {@code docNodeId}）：节点可能在层级间移动，顶点 id 会变，
     *       只按业务键才删得到，所以 {@code func_id} 与 id 后缀都要试；</li>
     *   <li><b>顶点 id</b>（{@code cypherId}，形如 {@code graphId:leaf:xxx}）：漂移清理传的是旧顶点 id，
     *       直接精确匹配最快，不要走 {@code CONTAINS}。</li>
     * </ul>
     * 早期版本无条件用 {@code n.id CONTAINS k}，既吃不到索引（全标签扫描），
     * 又可能因业务键恰好是另一节点 id 的子串而误删，已改为按形态（有没有 {@code :}）分流。
     * 同一批里两种形态都有时，<b>先删顶点 id 再删业务键</b>（两条语句，顺序固定）。
     */
    public ObjectNode deleteByCypherIds(Neo4jDriver.Session session, String graphId, JsonNode keys,
                                        Double batchSize, DeleteProgress onProgress) {
        return deleteByCypherIds(session, graphId, truthyStrings(keys), batchSize, onProgress);
    }

    public ObjectNode deleteByCypherIds(Neo4jDriver.Session session, String graphId, List<String> keys,
                                        Double batchSize, DeleteProgress onProgress) {
        DeleteProgress progress = DeleteProgress.orNoop(onProgress);
        List<String> list = new ArrayList<>();
        for (String key : keys == null ? List.<String>of() : keys) {
            if (notEmpty(key)) {
                list.add(key);
            }
        }
        ObjectNode result = Json.obj();
        if (list.isEmpty()) {
            Json.putNumber(result, "deleted", 0d);
            Json.putNumber(result, "rounds", 0d);
            return result;
        }
        int size = (int) Math.max(1d, orFallback(batchSize, DELETE_BATCH_SIZE));
        double deleted = 0d;
        double rounds = 0d;
        for (int from = 0; from < list.size(); from += size) {
            List<String> chunk = list.subList(from, Math.min(from + size, list.size()));
            List<String> byCypher = new ArrayList<>();
            List<String> byKey = new ArrayList<>();
            for (String key : chunk) {
                // 顶点 id 长这样：`<graphId>:leaf:<x>` / `<graphId>:node:<TYPE>:<hash>`
                if (key.contains(":")) {
                    byCypher.add(key);
                } else {
                    byKey.add(key);
                }
            }
            Neo4jDriver.Transaction tx = session.beginTransaction();
            double count = 0d;
            try {
                if (!byCypher.isEmpty()) {
                    count += deletedOf(tx.run(DELETE_IDS_CYPHER, params("gid", graphId, "ids", byCypher)));
                }
                if (!byKey.isEmpty()) {
                    count += deletedOf(tx.run(DELETE_KEYS_CYPHER, params("gid", graphId, "keys", byKey)));
                }
                tx.commit();
            } catch (RuntimeException failure) {
                rollback(tx);
                throw failure;
            }
            rounds += 1d;
            deleted += count;
            progress.onProgress(Math.min(from + chunk.size(), list.size()), list.size());
        }
        Json.putNumber(result, "deleted", deleted);
        Json.putNumber(result, "rounds", rounds);
        return result;
    }

    /**
     * 增量：删除目标版本已不存在的 Scene / SceneText。
     *
     * <p>为什么必须单独做：增量只按业务键删 FunctionNode，{@code DETACH DELETE} 只级联关系，
     * 对端的 Scene / SceneText 顶点会以孤儿形态留在库里（Node 实测旧版本残留 283 个场景、
     * 1665 条文本），闭合校验就会报「Scene=2208/1925」「缺失 leaf_ref=1948」——
     * 数字全部来自旧数据，与本次写入无关。
     *
     * <p>判定口径是「目标期望 id 全集」差分：先分页读现有 id，再把不在期望集合里的批量删掉。
     * 与全量清理后的最终状态对齐，同时不动未变数据（保住向量索引与已有向量）。
     *
     * @param label       只支持 {@code Scene} / {@code SceneText}，其它标签直接抛错
     * @param expectedIds 目标版本应存在的全部顶点 id
     * @return {@code {label, scanned, stale, deleted}}
     */
    public ObjectNode pruneStaleNodes(Neo4jDriver.Session session, String label, String graphId,
                                      Collection<String> expectedIds, PruneOptions options) {
        if (!"Scene".equals(label) && !"SceneText".equals(label)) {
            throw bare("不支持清理的标签: " + label);
        }
        PruneOptions opts = options == null ? new PruneOptions(null, null, null) : options;
        PruneProgress onProgress = opts.onProgress() == null ? data -> {
        } : opts.onProgress();
        Set<String> expected = new LinkedHashSet<>();
        if (expectedIds != null) {
            expected.addAll(expectedIds);
        }
        double pageSize = Math.max(1d, orFallback(opts.pageSize(), PRE_CLEAN_BATCH_SIZE));
        double batchSize = Math.max(1d, orFallback(opts.batchSize(), PRUNE_DELETE_BATCH_SIZE));

        List<String> existing = new ArrayList<>();
        String pageCypher = "MATCH (n:" + label + " {graph_id:$gid}) RETURN n.id AS id ORDER BY n.id";
        for (double skip = 0d; ; skip += pageSize) {
            List<Neo4jDriver.Record> records = session.run(pageCypher + " SKIP $skip LIMIT $limit",
                    params("gid", graphId, "skip", whole(skip), "limit", whole(pageSize))).records();
            for (Neo4jDriver.Record record : records) {
                Object id = record.get("id");
                if (truthyValue(id)) {
                    existing.add(text(id));
                }
            }
            if (records.size() < pageSize) {
                break;
            }
        }

        List<String> stale = new ArrayList<>();
        for (String id : existing) {
            if (!expected.contains(id)) {
                stale.add(id);
            }
        }
        double deleted = 0d;
        int size = (int) batchSize;
        String deleteCypher = "UNWIND $ids AS k MATCH (n:" + label
                + " {graph_id:$gid, id:k}) DETACH DELETE n RETURN count(*) AS deleted";
        for (int from = 0; from < stale.size(); from += size) {
            List<String> chunk = stale.subList(from, Math.min(from + size, stale.size()));
            Neo4jDriver.Record record = session.run(deleteCypher, params("gid", graphId, "ids", chunk)).first();
            deleted += record == null ? 0d : numberOrZero(record.get("deleted"));
            ObjectNode event = Json.obj();
            event.put("label", label);
            Json.putNumber(event, "done", Math.min(from + chunk.size(), stale.size()));
            Json.putNumber(event, "total", stale.size());
            onProgress.onProgress(event);
        }
        ObjectNode result = Json.obj();
        result.put("label", label);
        Json.putNumber(result, "scanned", existing.size());
        Json.putNumber(result, "stale", stale.size());
        Json.putNumber(result, "deleted", deleted);
        return result;
    }

    /** {@code pruneStaleNodes} 的进度回调：收到 {@code {label, done, total}}。 */
    public interface PruneProgress {

        void onProgress(ObjectNode data);
    }

    /**
     * {@code pruneStaleNodes} 的可选项。
     *
     * @param pageSize  分页读 id 的每页条数；{@code Number(x) || PRE_CLEAN_BATCH_SIZE}
     * @param batchSize 单批删除条数；{@code Number(x) || 500}
     */
    public record PruneOptions(Double pageSize, Double batchSize, PruneProgress onProgress) {
    }

    // ══════════════ 基线回读 ══════════════

    /**
     * 读回某 graph_id 下的实际数据，用于「以服务器为准」的增量基线。
     *
     * <p>返回形态与 HugeGraph 侧对齐，便于共用同一个还原适配器（{@link GraphServerBaseline}）：
     * {@code {nodes, edges, scenes, sceneTexts}}。Neo4j 落库的属性名是扁平化的
     * （{@code rp_aliases} / {@code sd_user_goal} …），与 HugeGraph 同名，所以还原逻辑可以共用。
     *
     * @param opts {@code {uri, user, password, graphId}}
     */
    public ObjectNode readGraphState(JsonNode opts) {
        JsonNode options = JsonValues.isObject(opts) ? opts : Json.obj();
        Neo4jDriver driver = driverFactory.open(text(options.get("uri")), text(options.get("user")),
                text(options.get("password")));
        String graphId = text(options.get("graphId"));
        Map<String, Object> gid = params("gid", graphId);
        try {
            ArrayNode nodes = Json.arr();
            for (Neo4jDriver.Record record : readPaged(driver, PAGE_NODES_CYPHER, gid)) {
                ObjectNode node = Json.obj();
                putRaw(node, "id", record.get("id"));
                putRaw(node, "biz_id", record.get("biz_id"));
                putRaw(node, "node_type", record.get("type"));
                putRaw(node, "node_role", record.get("node_role"));
                putRaw(node, "func_id", record.get("func_id"));
                putRaw(node, "name", record.get("name"));
                putRaw(node, "title", record.get("title"));
                putRaw(node, "menu", record.get("menu"));
                putRaw(node, "scope_in", record.get("scope_in"));
                putRaw(node, "navigation_terms", record.get("navigation_terms"));
                putRaw(node, "description", record.get("description"));
                nodes.add(node);
            }

            // 关系边（HAS_CHILD / SAME_AS / CONFUSABLE_WITH）与 HAS_SCENE 合并到一个查询，
            // 用类型过滤区分，减少一次全表扫描
            ArrayNode edges = Json.arr();
            for (Neo4jDriver.Record record : readPaged(driver, PAGE_EDGES_CYPHER, gid)) {
                ObjectNode edge = Json.obj();
                putRaw(edge, "label", record.get("t"));
                ObjectNode out = Json.obj();
                putRaw(out, "id", record.get("src"));
                edge.set("OUT", out);
                ObjectNode in = Json.obj();
                putRaw(in, "id", record.get("dst"));
                edge.set("IN", in);
                // Node: `...(rec.get('props') || {})` —— 关系属性平铺到边上
                spread(edge, record.get("props"));
                edges.add(edge);
            }

            ArrayNode scenes = Json.arr();
            for (Neo4jDriver.Record record : readPaged(driver, PAGE_SCENES_CYPHER, gid)) {
                Object properties = propertiesOf(record.get("s"));
                ObjectNode scene = Json.obj();
                // Node 侧是 `{ id: sp.id, …, title: sp.title }`：顶点没写过的属性取到的是
                // undefined，JSON.stringify 会整键省略（不是 null），所以这里必须缺键就不写。
                putDefined(scene, "id", fieldOf(properties, "id"));
                putDefined(scene, "scene_type", fieldOf(properties, "scene_type"));
                putDefined(scene, "scene_index", fieldOf(properties, "scene_index"));
                putDefined(scene, "leaf_ref", fieldOf(properties, "leaf_ref"));
                // 补读 leaf_key：增量预演的内容体检对 neo4j 会比对 Scene.leaf_key，而 Node 原版
                // 这里漏读 ⇒ 实际值恒为空、每次预演都误报「不一致=N」。写入侧 SCENE_UPSERT 一直有写，
                // 只是回读没带出来；多返回这一个键不影响 diff（场景按 leafKey:sceneIndex 重建）。
                putDefined(scene, "leaf_key", fieldOf(properties, "leaf_key"));
                putDefined(scene, "title", fieldOf(properties, "title"));
                scenes.add(scene);
            }

            // SceneText 只取判定需要的字段；embedding 是 1024 维数组，读回来开销大且不参与比对，
            // 刻意不取——增量的向量判定只比 text，向量值本身由 upsert 覆盖。
            //
            // 顺序很关键：diff 的 materialKey 是 `leafKey:sceneIndex:kind#序号`，序号取的是
            // 「同一组内按文档数组出现的先后」。库里没有单独的序号字段，只能靠 id 尾段的 seq 还原，
            // 因此必须按 (leaf_ref, scene_ref, text_kind, 数字 seq) 排序，不能按字符串 id 排
            // （字符串序会把 :10: 排在 :2: 前面，导致同组顺序错乱 → 误判上万个「变更」）。
            ArrayNode sceneTexts = Json.arr();
            for (Neo4jDriver.Record record : readPaged(driver, PAGE_TEXTS_CYPHER, gid)) {
                ObjectNode item = Json.obj();
                putRaw(item, "id", record.get("id"));
                putRaw(item, "text_kind", record.get("text_kind"));
                putRaw(item, "text", record.get("text"));
                putRaw(item, "leaf_ref", record.get("leaf_ref"));
                putRaw(item, "scene_ref", record.get("scene_ref"));
                putRaw(item, "title", record.get("title"));
                sceneTexts.add(item);
            }

            ObjectNode state = Json.obj();
            state.set("nodes", nodes);
            state.set("edges", edges);
            state.set("scenes", scenes);
            state.set("sceneTexts", sceneTexts);

            // 部署清单：借用同一条 driver 读，driver 一旦关闭就再无机会读 L2。
            // 预演没有「读完基线还留着」的 session，只能借这条连接把清单带出来。
            String metaKey = text(options.get("metaKey"));
            Object manifestPayload = null;
            if (metaKey != null && !metaKey.isEmpty()) {
                Neo4jDriver.Session metaSession = driver.session();
                try {
                    manifestPayload = DeployManifest.readGraphMeta(
                            new DeployManifest.MetaArgs("neo4j", metaKey, null, metaSession));
                } catch (RuntimeException failure) {
                    // 清单读失败不阻断基线读取：调用方按「无 L2 → L1 兜底」处理
                    LOG.warn("DeployMeta 回读失败，基线不受影响", AppLog.fields()
                            .put("graphId", graphId)
                            .put("key", metaKey)
                            .put("error", failure.getMessage())
                            .build());
                } finally {
                    closeQuietly(metaSession);
                }
            }
            if (manifestPayload == null) {
                state.set("manifestPayload", NullNode.getInstance());
            } else if (manifestPayload instanceof JsonNode node) {
                state.set("manifestPayload", node);
            } else {
                state.set("manifestPayload", TextNode.valueOf(String.valueOf(manifestPayload)));
            }
            return state;
        } finally {
            closeQuietly(driver);
        }
    }

    /**
     * 分页读全量结果。
     *
     * <p>为什么必须分页 + 串行：
     * <ul>
     *   <li>一次性 MATCH 全量（25381 条 SceneText）会被服务端事务内存限制截断，
     *       且截断是<b>静默的</b>——返回条数变少但不报错，很难察觉；</li>
     *   <li>多个查询并发更糟：实测节点从 2237 掉到 24~961 条不等，结果不可用。</li>
     * </ul>
     * 因此逐查询串行 + SKIP/LIMIT 分页。隧道在长时间大流量下可能被中间设备断开
     * （实测 2000/页跑到中途会断），而分页本身可重入：单页失败就<b>重建 session</b> 重试该页，
     * 不影响已读到的数据；连接类错误最多重试 5 次，退避 {@code 1500 × (attempt + 1)} 毫秒，
     * 语法 / 权限类错误直接抛出。
     */
    private List<Neo4jDriver.Record> readPaged(Neo4jDriver driver, String cypher, Map<String, Object> baseParams) {
        List<Neo4jDriver.Record> out = new ArrayList<>();
        double size = READ_PAGE_SIZE;
        Neo4jDriver.Session session = driver.session();
        for (double skip = 0d; ; skip += size) {
            List<Neo4jDriver.Record> records = null;
            RuntimeException lastError = null;
            for (int attempt = 0; attempt < READ_RETRIES && records == null; attempt++) {
                try {
                    Map<String, Object> pageParams = new LinkedHashMap<>(baseParams);
                    pageParams.put("skip", whole(skip));
                    pageParams.put("limit", whole(size));
                    // 必须在 session 关闭前把记录物化，否则重建 session 后记录会失效
                    records = session.run(cypher + " SKIP $skip LIMIT $limit", pageParams).records();
                } catch (RuntimeException failure) {
                    lastError = failure;
                    String message = failure.getMessage() == null ? "" : failure.getMessage();
                    // 连接类错误才重试；查询语法/权限错误直接抛出
                    if (!RETRYABLE_READ_ERROR.matcher(message).find()) {
                        throw failure;
                    }
                    closeQuietly(session);
                    sleep((long) (READ_RETRY_BASE_MILLIS * (attempt + 1)));
                    session = driver.session();   // 换一条新连接重试
                }
            }
            if (records == null) {
                closeQuietly(session);
                throw lastError != null ? lastError : bare("分页读取失败");
            }
            if (records.isEmpty()) {
                break;
            }
            out.addAll(records);
            if (records.size() < size) {
                break;
            }
            if (skip > READ_SKIP_CEILING) {
                break;   // 安全阀，防死循环
            }
        }
        closeQuietly(session);
        return out;
    }

    // ══════════════ deployDocument ══════════════

    /**
     * 单目标部署（Neo4j）。
     *
     * <p>执行顺序是<b>契约</b>，不是实现细节：
     * {@code connecting → 抽样自检 → cleaning → indexing → vectors → vectorIndex → tree →
     * sceneMeta → closure → done}。场景顶点/元数据必须排在树节点之后——{@code Scene.leaf_ref}
     * 指向 FunctionNode，节点没写就建场景会留下悬空引用（闭合校验的「缺失 leaf_ref」即由此而来）。
     *
     * <p>summary 的键随 {@code steps} 开关增删，键序即 Node 的赋值顺序（{@code durationMs} 恒在第 3 位，
     * 结尾再回填数值也不会挪位）。
     */
    @Override
    public ObjectNode deployDocument(DeployRequest request) {
        JsonNode document = request.document();
        String graphId = request.graphId();
        JsonNode target = request.target();
        double batch = Math.max(1d, orFallback(request.batch(), DEFAULT_BATCH));
        JsonNode prebuilt = JsonValues.truthy(request.prebuilt()) ? request.prebuilt() : Json.obj();
        ObjectNode steps = mergeSteps(request.steps());
        // 场景元数据依赖 Scene 节点：默认随向量导入开启；显式传入时以调用方为准
        if (!steps.has("sceneMeta")) {
            steps.put("sceneMeta", JsonValues.truthy(steps.get("vectors")));
        }
        boolean doVectors = JsonValues.truthy(steps.get("vectors"));
        boolean doTree = JsonValues.truthy(steps.get("tree"));
        boolean doSceneMeta = JsonValues.truthy(steps.get("sceneMeta"));
        DeployProgress onProgress = request.onProgress();
        long startedAt = clock.getAsLong();
        if (!doVectors && !doTree && !doSceneMeta) {
            throw error("NEO4J_NOTHING_TO_DEPLOY", "steps.vectors、steps.tree 与 steps.sceneMeta 不能同时为 false");
        }
        // 仅回填场景元数据时若允许预清理，会把整图删掉再往空库写，必须显式关闭
        if (!doVectors && !doTree && doSceneMeta && !isStrictFalse(request.clean())) {
            throw error("SCENE_META_ONLY_REQUIRES_NO_CLEAN", "仅回填场景元数据时必须 clean=false（避免预清理删除整图）");
        }
        // 场景元数据行 / 树行：优先复用编排层预构建产物（双目标共享），否则按文档现算
        JsonNode sceneMeta = doSceneMeta
                ? orBuild(prebuilt.get("sceneMeta"), () -> TreeRows.buildSceneRows(document, graphId).toJson())
                : null;
        JsonNode tree = doTree
                ? orBuild(prebuilt.get("tree"), () -> TreeRows.buildTreeRows(document, graphId, request.template()).toJson())
                : null;

        ObjectNode connecting = Json.obj();
        putDefined(connecting, "uri", target.get("uri"));
        onProgress.onProgress("connecting", connecting);
        Neo4jDriver driver = driverFactory.open(text(target.get("uri")), text(target.get("user")),
                text(target.get("password")));
        Neo4jDriver.Session session = driver.writeSession();
        ObjectNode summary = Json.obj();
        putDefined(summary, "targetId", target.get("id"));
        summary.put("backend", "neo4j");
        Json.putNumber(summary, "durationMs", 0d);
        try {
            boolean clean = !isStrictFalse(request.clean());
            JsonNode diff = request.diff();
            boolean incremental = "incremental".equals(request.mode()) && JsonValues.truthy(diff);
            String contentMode = ContentCheck.contentMode(env);

            // ⓪-1 模型一致性自检（仅告警）：抽样库里已有的一条 SceneText，用当前路由重算并比对。
            // 模型/端点切换会让新旧向量不可比；不阻断部署，但必须在日志中提示，避免误判召回质量下降。
            if (doVectors && clean) {
                probeEmbeddingConsistency(session, graphId, summary);
            }

            // 部署清单：增量前先确认「库里的向量是不是当前模型生成的」。
            // 读不到清单/指纹变化 → 本轮向量确定性全量重写（节点/边仍按增量写）。
            String targetKey = notEmpty(text(target.get("id"))) ? text(target.get("id")) : "neo4j";
            // 编排层只有在全量素材都重算过向量时才把 embeddedAll 置 true；缺省按全量兼容旧调用方。
            boolean embeddedAll = prebuilt == null || !prebuilt.has("embeddedAll")
                    || JsonValues.truthy(prebuilt.get("embeddedAll"));
            if (incremental) {
                ObjectNode fingerprint = DeployManifest.embeddingFingerprint(embeddingStatus());
                DeployManifest.ReadResult read = DeployManifest.readDeployManifest(
                        new DeployManifest.ReadArgs("neo4j", graphId, targetKey, null, session,
                                manifestFile(request)));
                // 基线门禁：基线计数与上次成功部署不符 → 增量结论不可信，本轮降级为全量。
                // 没有清单时不降级：那属于首次/清单丢失，走 rewriteAll 重写向量即可。
                DeployManifest.Gate gate =
                        DeployManifest.evaluateBaselineGate(read, request.baselineCounts(), graphId);
                DeployManifest.Decision decision = DeployManifest.decideVectorRewrite(read, fingerprint);
                if (!gate.ok() && embeddedAll) {
                    incremental = false;
                    decision = new DeployManifest.Decision(true, "baseline_untrusted");
                } else if (!gate.ok()) {
                    // 前置向量非全量：降级全量会把未重算的行写空，保持增量、只写待写行
                    decision = new DeployManifest.Decision(false, "baseline_untrusted:prebuilt_partial");
                } else if (decision.rewriteAll() && !embeddedAll) {
                    decision = new DeployManifest.Decision(false,
                            orNull(decision.reason()) == null ? "prebuilt_partial"
                                    : decision.reason() + ":prebuilt_partial");
                }
                GraphDeployDiff.applyVectorRewrite(diff, decision);
                ObjectNode manifestSummary = Json.obj();
                manifestSummary.put("source", read.source());
                manifestSummary.put("reason", orNull(read.reason()));
                manifestSummary.put("conflict", read.conflict());
                manifestSummary.put("rewriteAll", decision.rewriteAll());
                manifestSummary.put("rewriteReason", orNull(decision.reason()));
                manifestSummary.put("previousKey", read.manifest() == null ? null
                        : JsonValues.jsString(read.manifest().path("embedding").get("key")));
                manifestSummary.put("currentKey", JsonValues.jsString(fingerprint.get("key")));
                ObjectNode gateSummary = Json.obj();
                gateSummary.put("ok", gate.ok());
                gateSummary.put("reason", orNull(gate.reason()));
                gateSummary.set("counts", gate.counts() == null ? NullNode.getInstance() : gate.counts());
                gateSummary.set("expectedCounts",
                        gate.expectedCounts() == null ? NullNode.getInstance() : gate.expectedCounts());
                manifestSummary.set("gate", gateSummary);
                summary.set("manifest", manifestSummary);
                if (decision.rewriteAll()) {
                    LOG.warn("向量将全量重写", AppLog.fields()
                            .put("graphId", graphId)
                            .put("target", targetKey)
                            .put("reason", orNull(decision.reason()))
                            .put("previous", manifestSummary.get("previousKey"))
                            .put("current", JsonValues.jsString(fingerprint.get("key")))
                            .build());
                }
            }

            // ⓪ 同 graphId 旧数据预清理（幂等替换语义）。分批执行，逐批上报进度。
            // 增量模式跳过这一步：只删库里多出来、目标版本已不存在的节点（见下方 driftIds）
            if (clean && !incremental) {
                onProgress.onProgress("cleaning", Json.obj());
                ObjectNode cleaned = preClean(session, graphId, null, onProgress);
                summary.set("cleaned", cleaned);
                if (number(cleaned.get("deleted")) > 0d) {
                    LOG.info("预清理完成", AppLog.fields()
                            .put("graphId", graphId)
                            .put("deleted", number(cleaned.get("deleted")))
                            .put("rounds", number(cleaned.get("rounds")))
                            .build());
                }
            }
            if (incremental) {
                // 增量：只删「目标版本已不存在」的节点。按 cypherId 定位，分批 DETACH DELETE。
                // 不做全库清理，是为了保留未变数据的向量索引，避免重建索引的等待。
                onProgress.onProgress("cleaning", payload("mode", "incremental"));
                ObjectNode removed = deleteByCypherIds(session, graphId, diff.path("nodes").get("removed"), null,
                        (done, total) -> onProgress.onProgress("cleaning",
                                deleteEvent(done, total, "删除已移除节点")));
                // 漂移节点的**旧顶点**必须单独删：它们业务键还在（不在 nodes.removed 里），
                // 但顶点 id 已变，MERGE 匹配不到 → 会残留成同一业务节点的第二份，
                // 连带旧关系一起翻倍（实测 v3→v4 残留 524 个节点、1779 条边）。
                // 按 oldId 精确删，DELETE 是幂等的：库中若已没有该 id，删 0 条也不会出错。
                List<String> driftIds = new ArrayList<>();
                for (JsonNode drift : array(diff.get("nodeIdDrift"))) {
                    JsonNode oldId = drift.get("oldId");
                    if (JsonValues.truthy(oldId)) {
                        driftIds.add(JsonValues.jsString(oldId));
                    }
                }
                ObjectNode drift = driftIds.isEmpty() ? zeroDeleted()
                        : deleteByCypherIds(session, graphId, driftIds, null,
                        (done, total) -> onProgress.onProgress("cleaning",
                                deleteEvent(done, total, "删除 id 漂移的旧顶点")));
                // Scene / SceneText 不会随 FunctionNode 级联删除（DETACH DELETE 只删关系），
                // 必须按目标期望 id 全集做差分清理；否则旧版本场景与文本以孤儿残留，
                // 闭合校验会报「Scene=实际>期望」「空场景」「缺失 leaf_ref」。
                ObjectNode pruned = Json.obj();
                if (doVectors) {
                    Set<String> expectedTextIds = new LinkedHashSet<>();
                    Set<String> expectedSceneIds = new LinkedHashSet<>();
                    for (JsonNode row : array(prebuilt.get("vectorRows"))) {
                        if (JsonValues.truthy(row.get("textId"))) {
                            expectedTextIds.add(JsonValues.jsString(row.get("textId")));
                        }
                        if (JsonValues.truthy(row.get("sceneId"))) {
                            expectedSceneIds.add(JsonValues.jsString(row.get("sceneId")));
                        }
                    }
                    for (JsonNode row : sceneMeta == null ? Json.arr() : array(sceneMeta.get("rows"))) {
                        if (JsonValues.truthy(row.get("sceneId"))) {
                            expectedSceneIds.add(JsonValues.jsString(row.get("sceneId")));
                        }
                    }
                    // 先删文本再删场景：避免留下「场景已删、文本还在」的中间态
                    Map<String, Set<String>> plan = new LinkedHashMap<>();
                    plan.put("SceneText", expectedTextIds);
                    plan.put("Scene", expectedSceneIds);
                    for (Map.Entry<String, Set<String>> entry : plan.entrySet()) {
                        String label = entry.getKey();
                        Set<String> ids = entry.getValue();
                        if (ids.isEmpty()) {
                            continue;
                        }
                        ObjectNode result = pruneStaleNodes(session, label, graphId, ids,
                                new PruneOptions(null, null, data -> {
                                    ObjectNode event = Json.obj();
                                    event.put("mode", "incremental");
                                    event.put("label", label);
                                    event.set("done", data.get("done"));
                                    event.set("total", data.get("total"));
                                    onProgress.onProgress("cleaning", event);
                                }));
                        pruned.set(label, result.get("deleted"));
                        if (number(result.get("stale")) > 0d) {
                            LOG.debug("清理陈旧节点", AppLog.fields()
                                    .put("graphId", graphId)
                                    .put("label", label)
                                    .put("deleted", number(result.get("deleted")))
                                    .put("scanned", number(result.get("scanned")))
                                    .put("targets", (long) ids.size())
                                    .build());
                        }
                    }
                }
                ObjectNode cleaned = Json.obj();
                Json.putNumber(cleaned, "deleted",
                        number(removed.get("deleted")) + number(drift.get("deleted")));
                Json.putNumber(cleaned, "removedNodes", number(removed.get("deleted")));
                Json.putNumber(cleaned, "driftedNodes", number(drift.get("deleted")));
                cleaned.set("pruned", pruned);
                Json.putNumber(cleaned, "rounds", number(removed.get("rounds")) + number(drift.get("rounds")));
                cleaned.put("mode", "incremental");
                summary.set("cleaned", cleaned);
            }

            // ① RANGE(id) 索引先行（MERGE 走索引，避免全标签扫描）
            onProgress.onProgress("indexing", Json.obj());
            ArrayNode idIndexes = Json.arr();
            // 前置：先把存量节点补上图谱作用域标签，再预检。缺一个都必须中止，
            // 否则带作用域标签的 MERGE 会把同一个 id 再建一份（多标签不是"或"语义）。
            ObjectNode scopeLabels = Json.obj();
            for (String base : List.of("FunctionNode", "FunctionLeaf", "Scene", "SceneText")) {
                double labeled = backfillScopeLabels(session, base, graphId, batch);
                double missing = missingScopeLabels(session, base, graphId);
                if (missing > 0d) {
                    throw error("SCOPE_LABEL_INCOMPLETE",
                            base + " 仍有 " + JsNumbers.toString(missing) + " 个节点缺少图谱作用域标签");
                }
                Json.putNumber(scopeLabels, base, labeled);
            }
            summary.set("scopeLabels", scopeLabels);
            if (doVectors) {
                idIndexes.add(ensureScopedIdIndex(session, "SceneText", "scene_text", graphId).get("name"));
            }
            if (doVectors || doSceneMeta) {
                idIndexes.add(ensureScopedIdIndex(session, "Scene", "scene", graphId).get("name"));
            }
            if (doVectors || doTree) {
                idIndexes.add(ensureScopedIdIndex(session, "FunctionNode", "function_node", graphId)
                        .get("name"));
            }
            if (doTree) {
                idIndexes.add(ensureScopedIdIndex(session, "FunctionLeaf", "function_leaf", graphId)
                        .get("name"));
            }
            summary.set("idIndexes", idIndexes);

            // 增量不再过滤节点/边/场景：这三张都是小表（数千行），MERGE 幂等，耗时远低于
            // 数万条向量的重写。过滤会漏掉「节点类型变化导致顶点 id 漂移」的场景——
            // 旧顶点被删、旧边随 DETACH 消失，而边业务键没变，被判定 unchanged 就不会重写
            // （Node 实测丢 132 条父边）。只有向量（SceneText）仍按 pk+文案裁剪，那才是真正的大表。

            // ② 场景向量三层结构
            ArrayNode vectorRows = array(prebuilt.get("vectorRows"));
            if (doVectors) {
                JsonNode embedded = prebuilt.get("embedded");
                JsonNode stats = prebuilt.get("stats");
                if (!JsonValues.truthy(embedded) || !JsonValues.truthy(stats)) {
                    throw bare("缺少向量前置产物（prebuilt.embedded/stats）");
                }
                // 增量：只写需要重算向量的行（added ∪ textChanged，rewriteAll 时全量）。
                // metaChanged 复用已有向量，标量/引用差异交给下方 reconcile 阶段处理；
                // textId → materialKey 的反解口径收敛在 GraphDeployDiff，避免三处后端各写一套。
                List<JsonNode> rowsToWrite = listOf(vectorRows);
                int skipped = 0;
                if (incremental) {
                    Set<String> pending = GraphDeployDiff.needEmbeddingKeys(diff);
                    if (pending != null) {
                        rowsToWrite = new ArrayList<>();
                        for (JsonNode row : vectorRows) {
                            String key = GraphDeployDiff.materialKeyFromTextId(text(row.get("textId")));
                            // 口径异常时保守写入，绝不少写
                            if (!notEmpty(key) || pending.contains(key)) {
                                rowsToWrite.add(row);
                            }
                        }
                        skipped = vectorRows.size() - rowsToWrite.size();
                    }
                }
                if (!rowsToWrite.isEmpty()) {
                    // 按 text_kind 分组：kind 标签在写入时 SET，向量索引也按 kind 拆，
                    // 这样查询侧只在自己图谱、自己种类的小索引里做 ANN。
                    for (Map.Entry<String, List<JsonNode>> entry : groupByKind(rowsToWrite).entrySet()) {
                        runBatches(session, scopedVectorCypher(graphId, entry.getKey()), entry.getValue(),
                                batch, graphId, "vectors", "场景向量(" + entry.getKey() + ")", onProgress);
                    }
                }
                if (incremental) {
                    // 汇总事件（summary:true）只带说明字段，不带 label/done/total：
                    // 路由层的进度状态机会跳过它，避免与真实批次叠出翻倍的 total。
                    JsonNode diffVectors = diff == null ? null : diff.get("vectors");
                    ObjectNode event = Json.obj();
                    event.put("summary", true);
                    Json.putNumber(event, "skipped", skipped);
                    Json.putNumber(event, "pending", rowsToWrite.size());
                    Json.putNumber(event, "written", rowsToWrite.size());
                    event.put("rewriteAll", JsonValues.truthy(diffVectors)
                            && JsonValues.truthy(diffVectors.get("rewriteAll")));
                    event.put("rewriteReason", JsonValues.truthy(diffVectors)
                            && JsonValues.truthy(diffVectors.get("rewriteReason"))
                            ? JsonValues.jsString(diffVectors.get("rewriteReason")) : null);
                    onProgress.onProgress("vectors", event);
                }
                // 不导树时没有 TREE_LEAF 步骤，需在此补 FunctionLeaf 兼容标签（旧消费端按 FunctionLeaf 检索）
                if (!doTree) {
                    Set<String> seen = new LinkedHashSet<>();
                    List<JsonNode> anchors = new ArrayList<>();
                    for (JsonNode row : vectorRows) {
                        String leafId = text(row.get("leafId"));
                        if (leafId != null && seen.add(leafId)) {
                            ObjectNode anchor = Json.obj();
                            putRaw(anchor, "leafId", row.get("leafId"));
                            anchors.add(anchor);
                        }
                    }
                    if (!anchors.isEmpty()) {
                        runBatches(session, scopedVectorLeafLabelCypher(graphId), anchors, batch, graphId,
                                "vectors", "叶锚点标签", onProgress);
                    }
                }

                // ③ 向量索引最后物化：按 graph_id + text_kind 各建一个小索引
                onProgress.onProgress("vectorIndex", Json.obj());
                // 先给存量 SceneText 补 kind 标签（按 text_kind 值判定），再按种类建索引。
                Set<String> kinds = vectorKinds(vectorRows);
                ObjectNode kindLabels = Json.obj();
                ArrayNode vectorIndexes = Json.arr();
                for (String kind : kinds) {
                    Json.putNumber(kindLabels, kind, backfillKindLabel(session, graphId, kind, batch));
                    vectorIndexes.add(ensureKindVectorIndex(session, graphId, kind, vectorDim()).get("name"));
                }
                summary.set("kindLabels", kindLabels);
                summary.set("vectorIndexes", vectorIndexes);
                summary.put("vectorIndex", vectorIndexes.isEmpty() ? null
                        : JsonValues.jsString(vectorIndexes.get(0)));
                ObjectNode namespaces = Json.obj();
                for (String kind : kinds) {
                    namespaces.put(GraphNamespaces.vectorNamespace(graphId, kind),
                            GraphNamespaces.vectorIndex(graphId, kind));
                }
                summary.set("graphNamespaces", namespaces);
            }

            // ②.5 场景顶点本体 + 场景元数据：挪到 ④ 树结构之后执行。
            // 原因：Scene.leaf_ref 指向 FunctionNode，节点没写就建场景会留下悬空引用
            // （闭合校验的「缺失 leaf_ref」即由此而来）。顺序必须是
            // 向量 → 树节点 → 场景顶点/元数据 → 边。

            // ④ 树结构本体（LEAF 与向量锚点同 id 合并）
            if (doTree) {
                // 增量也全量重写节点与边（小表、MERGE 幂等），见上方说明
                ArrayNode allEdgeRows = array(tree.get("edgeRows"));
                List<JsonNode> leafRows = listOf(array(tree.get("leafRows")));
                List<JsonNode> treeRows = listOf(array(tree.get("treeRows")));
                if (!leafRows.isEmpty()) {
                    runBatches(session, scopedTreeLeafCypher(graphId),
                            leafRows, batch, graphId, "tree", "树LEAF", onProgress);
                }
                Map<String, List<JsonNode>> rowsByType = new LinkedHashMap<>();
                for (JsonNode row : treeRows) {
                    rowsByType.computeIfAbsent(text(row.get("type")), key -> new ArrayList<>()).add(row);
                }
                for (Map.Entry<String, List<JsonNode>> entry : rowsByType.entrySet()) {
                    String cypher = scopedTreeCypherForType(entry.getKey(), graphId);
                    runBatches(session, cypher, entry.getValue(), batch, graphId,
                            "tree", "树节点(" + entry.getKey() + ")", onProgress);
                }
                // 增量：先删「目标版本已没有」的边（MERGE 只加不删，重构树后旧父边会残留，
                // 闭合校验表现为 HAS_CHILD 超量、孤儿节点、关系边超量）。
                ObjectNode removedEdges = Json.obj();
                JsonNode byCypher = diff == null ? null : diff.path("edges").get("keyByCypher");
                if (incremental && JsonValues.isObject(byCypher)) {
                    Map<String, List<JsonNode>> byType = new LinkedHashMap<>();
                    for (JsonNode key : array(byCypher.get("removed"))) {
                        String[] parts = JsonValues.jsString(key).split("\\|", -1);
                        if (parts.length != 3 || parts[1].isEmpty() || parts[2].isEmpty()) {
                            continue;
                        }
                        if (!DEPLOYED_EDGE_LABELS.containsKey(parts[0])) {
                            continue;
                        }
                        ObjectNode row = Json.obj();
                        row.put("srcId", parts[1]);
                        row.put("dstId", parts[2]);
                        byType.computeIfAbsent(parts[0], k -> new ArrayList<>()).add(row);
                    }
                    for (Map.Entry<String, List<JsonNode>> entry : byType.entrySet()) {
                        String type = entry.getKey();
                        List<JsonNode> rows = entry.getValue();
                        runBatches(session, scopedEdgeDeleteCypher(type, graphId),
                                rows, batch, graphId, "tree",
                                "删除陈旧" + DEPLOYED_EDGE_LABELS.get(type) + "边", onProgress);
                        Json.putNumber(removedEdges, DEPLOYED_EDGE_LABELS.get(type), rows.size());
                    }
                }
                // 写全量边：不再按 diff 过滤，避免「业务键未变但顶点 id 变了」的边被漏写
                List<JsonNode> edgeRows = listOf(allEdgeRows);
                if (!edgeRows.isEmpty()) {
                    runBatches(session, scopedTreeEdgeCypher(graphId),
                            edgeRows, batch, graphId, "tree", "HAS_CHILD边", onProgress);
                }
                // 关系边增量整表重建：`SET r += row.props` 是覆盖语义，删不掉上一版有、这一版清空的属性
                // （如 confusable_note）；顺带清掉端点漂移后残留的旧关系。条数很小（数十条）。
                if (incremental) {
                    for (String label : RELATION_LABELS.values()) {
                        session.run("MATCH (:FunctionNode {graph_id:$gid})-[r:" + label
                                + "]->(:FunctionNode {graph_id:$gid}) DELETE r", params("gid", graphId));
                    }
                }
                List<JsonNode> relationRows = listOf(array(tree.get("relationRows")));
                ObjectNode relationCounts = Json.obj();
                for (Map.Entry<String, String> relation : RELATION_LABELS.entrySet()) {
                    List<JsonNode> rows = new ArrayList<>();
                    for (JsonNode row : relationRows) {
                        if (relation.getKey().equals(text(row.get("type")))) {
                            rows.add(row);
                        }
                    }
                    Json.putNumber(relationCounts, relation.getKey(), rows.size());
                    if (!rows.isEmpty()) {
                        String cypher = scopedRelationCypherForType(relation.getKey(), graphId);
                        runBatches(session, cypher, rows, batch, graphId,
                                "tree", relation.getValue() + "边", onProgress);
                    }
                }
                // 已下线属性清理：树节点每轮只 SET 当前字段，历史上写过、后来下线的属性
                // 不会自行消失。按登记表只清 deprecated，避免与同轮写入竞争。
                List<String> deprecatedFnProps = PropertyRegistry.deprecatedKeys("neo4j", "FunctionNode");
                if (incremental && !deprecatedFnProps.isEmpty()) {
                    session.run("MATCH (n:FunctionNode {graph_id:$gid}) REMOVE " + removeList("n.", deprecatedFnProps),
                            params("gid", graphId));
                }
                ObjectNode treeSummary = Json.obj();
                treeSummary.set("byType", orObject(tree.get("byType")).deepCopy());
                Json.putNumber(treeSummary, "edges", allEdgeRows.size());
                Json.putNumber(treeSummary, "edgeSkipped", number(tree.get("edgeSkipped")));
                treeSummary.set("relations", relationCounts);
                treeSummary.set("relationSkipped", orObject(tree.get("relationSkipped")).deepCopy());
                treeSummary.set("removedEdges", removedEdges);
                summary.set("tree", treeSummary);
            }

            // ④.5 场景顶点本体 + 元数据（必须在树节点之后：Scene.leaf_ref 指向 FunctionNode）
            ArrayNode sceneMetaRows = sceneMeta == null ? Json.arr() : array(sceneMeta.get("rows"));
            if (sceneMeta != null && !sceneMetaRows.isEmpty()) {
                // 增量也全量重写场景与元数据：
                //   · 场景内容变化不参与节点 diff（ignoreKeys:['scenes']），只写 changed 节点会让旧值永久残留；
                //   · SET s += props 不会删除已移除的属性，必须先按白名单清空元数据字段再写。
                // 场景表只有数千行，成本远低于向量。
                if (incremental) {
                    // 清理范围取登记表：当前 14 个元数据字段 + 已下线字段。
                    // 不能用 sceneMeta.fields 的键集：字段一旦从白名单下线，就永远不会再被清。
                    // 核心场景字段（scene_type/index/leaf_key/leaf_ref/title）由 SCENE_UPSERT 覆盖写，不预删。
                    List<String> managedProps = PropertyRegistry.sceneCleanupKeys("neo4j");
                    if (!managedProps.isEmpty()) {
                        session.run("MATCH (s:Scene {graph_id:$gid}) REMOVE " + removeList("s.", managedProps),
                                params("gid", graphId));
                    }
                    // 场景锚点漂移后，旧 HAS_SCENE 边不会随节点删除自动消失（Scene 顶点还在）。
                    // 与 HugeGraph 同等处理：增量下整表重建挂载边（数千条，成本远低于向量）。
                    session.run("MATCH (:FunctionNode {graph_id:$gid})-[r:HAS_SCENE]->(:Scene {graph_id:$gid}) "
                            + "DELETE r", params("gid", graphId));
                }
                List<JsonNode> metaRows = listOf(sceneMetaRows);
                if (!metaRows.isEmpty()) {
                    // 先 upsert 顶点，再 SET 元数据：scopedSceneMetaCypher 是 MATCH，
                    // 场景不存在时整批静默跳过（不报错也不计数），元数据会悄悄丢。
                    // anchorId 由 docNodeId → 顶点 id 的映射算出（与节点写入同口径）。
                    // steps.tree 关闭时 prebuilt.tree 可能为空，此时用向量行里的 leafRef 反查
                    // （向量行的 leafRef 已经是顶点 id），再不行就跳过该批场景顶点——
                    // 绝不拼裸 leafKey，那会写出空的 leaf_ref，让闭合校验失败。
                    Map<String, String> anchorByDocId = anchorMap(prebuilt.get("tree"));
                    if (anchorByDocId == null && !doTree) {
                        anchorByDocId = new LinkedHashMap<>();
                        // Node 原文在这里引用块级变量 vectorRows（steps.vectors=false 时是 ReferenceError），
                        // Java 读 prebuilt.vectorRows —— 显然的设计意图，偏离登记在 docs/01-module-mapping.md §6
                        for (JsonNode row : vectorRows) {
                            if (JsonValues.truthy(row.get("leafId")) && JsonValues.truthy(row.get("leafRef"))) {
                                anchorByDocId.put(JsonValues.jsString(row.get("leafRef")),
                                        JsonValues.jsString(row.get("leafId")));
                            }
                        }
                    }
                    List<JsonNode> upsertRows = new ArrayList<>();
                    List<String> skippedAnchors = new ArrayList<>();
                    for (JsonNode row : metaRows) {
                        ObjectNode upsert = row.deepCopy();
                        String docNodeId = JsonValues.truthy(row.get("docNodeId"))
                                ? JsonValues.jsString(row.get("docNodeId")) : "";
                        String anchorId = anchorByDocId == null ? "" : orEmpty(anchorByDocId.get(docNodeId));
                        upsert.put("anchorId", anchorId);
                        if (!anchorId.isEmpty()) {
                            upsertRows.add(upsert);
                        } else {
                            skippedAnchors.add(orFallbackText(row.get("sceneId"), row.get("docNodeId")));
                        }
                    }
                    if (!skippedAnchors.isEmpty()) {
                        // 不能静默丢弃：这类场景的 leaf_ref/title/HAS_SCENE 都不会更新，
                        // 闭合校验会因此失败；日志给出可定位的样例。
                        LOG.warn("场景锚点缺失，跳过场景顶点与挂载边更新", AppLog.fields()
                                .put("graphId", graphId)
                                .put("count", (long) skippedAnchors.size())
                                .list("sample", skippedAnchors.subList(0, Math.min(5, skippedAnchors.size())))
                                .build());
                        Json.putNumber(summary, "skippedSceneAnchors", skippedAnchors.size());
                    }
                    if (!upsertRows.isEmpty()) {
                        runBatches(session, scopedSceneUpsertCypher(graphId),
                                upsertRows, batch, graphId, "sceneMeta", "场景顶点", onProgress);
                    }
                    runBatches(session, scopedSceneMetaCypher(graphId),
                            metaRows, batch, graphId, "sceneMeta", "场景元数据", onProgress);
                }
            }

            // ④.5 增量对账：SceneText 引用/标题条件校准（elements 未变但锚点移动的行）。
            // 只更新有差异的行、不碰 embedding；全量模式在步骤计划里本就没有该阶段。
            if (incremental && doVectors && !vectorRows.isEmpty()) {
                runReconcileBatches(session, scopedSceneTextRefCypher(graphId),
                        listOf(vectorRows), batch, graphId, onProgress);
            }

            // ⑤ 落库闭合校验（Neo4j / HugeGraph 共用 closure 契约）
            onProgress.onProgress("closure", Json.obj());
            DeployClosure.Expected expected = DeployClosure.buildExpectedClosure(document, steps, tree,
                    prebuilt.get("vectorRows"), prebuilt.get("embedded"), sceneMeta, "neo4j");
            ObjectNode actual = Json.obj();
            // 内容 / 哈希 / 多余属性三类校验共用同一次全量回读，避免重复扫表
            boolean hashOn = !"off".equals(DeployClosure.hashMode(env));
            boolean propsOn = !"off".equals(DeployClosure.propsMode(env));
            ArrayNode sceneRecords = null;
            ArrayNode textRecords = null;
            ArrayNode treeEdgeRecords = null;
            ArrayNode nodeRecords = null;
            DeployClosure.ActualSide side = DeployClosure.ActualSide.none();

            if (doVectors) {
                double sceneText = scalar(session, "MATCH (t:SceneText {graph_id:$gid}) RETURN count(t)", graphId);
                double scene = scalar(session, "MATCH (s:Scene {graph_id:$gid}) RETURN count(s)", graphId);
                double leafAnchors = scalar(session,
                        "MATCH (l:FunctionLeaf {graph_id:$gid}) RETURN count(l)", graphId);
                double hasScene = scalar(session,
                        "MATCH (:FunctionNode {graph_id:$gid})-[r:HAS_SCENE]->(:Scene {graph_id:$gid}) RETURN count(r)",
                        graphId);
                double hasText = scalar(session,
                        "MATCH (:Scene {graph_id:$gid})-[r:HAS_TEXT]->(:SceneText {graph_id:$gid}) RETURN count(r)",
                        graphId);
                double missingEmbedding = scalar(session,
                        "MATCH (t:SceneText {graph_id:$gid}) WHERE t.embedding IS NULL RETURN count(t)", graphId);
                double[] sceneLeaf = refPair(session, SCENE_LEAF_REF_CYPHER, graphId);
                double[] textLeaf = refPair(session, TEXT_LEAF_REF_CYPHER, graphId);
                double[] textScene = refPair(session, TEXT_SCENE_REF_CYPHER, graphId);
                double scenesWithoutText = scalar(session,
                        "MATCH (s:Scene {graph_id:$gid}) WHERE NOT (s)-[:HAS_TEXT]->() RETURN count(s)", graphId);

                ObjectNode actualVectors = Json.obj();
                Json.putNumber(actualVectors, "sceneText", sceneText);
                Json.putNumber(actualVectors, "scene", scene);
                Json.putNumber(actualVectors, "hasScene", hasScene);
                Json.putNumber(actualVectors, "hasText", hasText);
                Json.putNumber(actualVectors, "leafAnchors", leafAnchors);
                Json.putNumber(actualVectors, "missingEmbedding", missingEmbedding);
                actual.set("vectors", actualVectors);
                ObjectNode references = Json.obj();
                Json.putNumber(references, "missingLeafRefs", sceneLeaf[1] + textLeaf[1]);
                Json.putNumber(references, "emptyLeafRefs", sceneLeaf[0] + textLeaf[0]);
                Json.putNumber(references, "missingSceneRefs", textScene[1]);
                Json.putNumber(references, "emptySceneRefs", textScene[0]);
                Json.putNumber(references, "scenesWithoutText", scenesWithoutText);
                actual.set("references", references);
                ObjectNode vector = Json.obj();
                Json.putNumber(vector, "count", sceneText);
                actual.set("vector", vector);

                // 标题与挂载端点：只校验「写进去的值」本身，计数对齐不代表内容正确
                // （上游那 19 条 Scene.title 空/旧值就是计数全对但内容错）。
                if (scene > 0) {
                    Neo4jDriver.Result titleRows = session.run(
                            "MATCH (s:Scene {graph_id:$gid}) RETURN s.title AS title", params("gid", graphId));
                    ArrayNode sceneTitles = Json.arr();
                    for (Neo4jDriver.Record record : titleRows.records()) {
                        JsonNode title = toJson(record.get("title"));
                        if (JsonValues.truthy(title)) {
                            sceneTitles.add(JsonValues.jsString(title));
                        }
                    }
                    if (!sceneTitles.isEmpty()) {
                        titlesOf(actual).set("scene", sceneTitles);
                    }
                    Neo4jDriver.Record anchorBad = session.run(
                            "MATCH (s:Scene {graph_id:$gid}) "
                                    + "OPTIONAL MATCH (n:FunctionNode {graph_id:$gid, id:s.leaf_ref})"
                                    + "-[r:HAS_SCENE]->(s) "
                                    + "RETURN count(CASE WHEN n IS NULL OR r IS NULL THEN 1 END) AS bad",
                            params("gid", graphId)).first();
                    if (anchorBad != null) {
                        double bad = numberOrZero(anchorBad.get("bad"));
                        Json.putNumber(actual, "hasSceneAnchorMismatch", bad);
                        Json.putNumber(references, "hasSceneAnchorMismatch", bad);
                    }
                }
                // HAS_TEXT 端点：SceneText.scene_ref 指向的 Scene 必须真的挂着这条文本。
                // 只比 HAS_TEXT 总数时，一条错挂 + 一条漏挂会互相抵消。
                if (sceneText > 0) {
                    Neo4jDriver.Record textAnchorBad = session.run(
                            "MATCH (t:SceneText {graph_id:$gid}) "
                                    + "OPTIONAL MATCH (s:Scene {graph_id:$gid, id:t.scene_ref})-[r:HAS_TEXT]->(t) "
                                    + "RETURN count(CASE WHEN s IS NULL OR r IS NULL THEN 1 END) AS badText",
                            params("gid", graphId)).first();
                    if (textAnchorBad != null) {
                        double bad = numberOrZero(textAnchorBad.get("badText"));
                        Json.putNumber(actual, "hasTextAnchorMismatch", bad);
                        Json.putNumber(references, "hasTextAnchorMismatch", bad);
                    }
                }
                // 向量维度：缺向量之外，维度不一致同样会让 Neo4j 向量索引失效
                double expectedDim = 0d;
                for (JsonNode material : array(prebuilt.get("embedded"))) {
                    JsonNode embedding = material.get("embedding");
                    if (JsonValues.isArray(embedding) && embedding.size() > 0) {
                        expectedDim = embedding.size();
                        break;
                    }
                }
                if (expectedDim > 0) {
                    Neo4jDriver.Record dimBad = session.run(
                            "MATCH (t:SceneText {graph_id:$gid}) WHERE t.embedding IS NOT NULL "
                                    + "AND size(t.embedding) <> $dim RETURN count(t) AS n",
                            params("gid", graphId, "dim", whole(expectedDim))).first();
                    if (dimBad != null) {
                        Json.putNumber(actualVectors, "embeddingDimMismatch", numberOrZero(dimBad.get("n")));
                    }
                }

                // 向量新鲜度抽样：固定抽样 + 复用本轮目标向量，不额外调用 embedding
                if (!"off".equals(DeployClosure.vectorFreshnessMode(env)) && !vectorRows.isEmpty()) {
                    ArrayNode sampleRows = VectorClosure.pickVectorSamples(vectorRows,
                            VectorClosure.DEFAULT_SAMPLE_SIZE);
                    ObjectNode stored = Json.obj();
                    List<String> ids = new ArrayList<>();
                    for (JsonNode row : sampleRows) {
                        ids.add(JsonValues.jsString(row.get("textId")));
                    }
                    for (int from = 0; from < ids.size(); from += 200) {
                        List<String> chunk = ids.subList(from, Math.min(from + 200, ids.size()));
                        ArrayNode idList = Json.arr();
                        chunk.forEach(idList::add);
                        Neo4jDriver.Result rows = session.run(
                                "MATCH (t:SceneText {graph_id:$gid}) WHERE t.id IN $ids "
                                        + "RETURN t.id AS id, t.embedding AS embedding",
                                params("gid", graphId, "ids", idList));
                        for (Neo4jDriver.Record record : rows.records()) {
                            stored.set(JsonValues.jsString(toJson(record.get("id"))),
                                    toJson(record.get("embedding")));
                        }
                    }
                    ObjectNode vectorStore = Json.obj();
                    Json.putNumber(vectorStore, "count", sceneText);
                    Json.putNumber(vectorStore, "expected", vectorRows.size());
                    vectorStore.set("missingPks", Json.arr());
                    vectorStore.set("extraPks", Json.arr());
                    Json.putNumber(vectorStore, "textMismatch", 0d);
                    vectorStore.putNull("scalars");
                    vectorStore.set("freshness", sampleRows.isEmpty()
                            ? VectorClosure.compareFreshness(Json.arr(), Json.obj(), 0d)
                            : VectorClosure.compareFreshness(sampleRows, stored, expectedDim));
                    actual.set("vectorStore", vectorStore);
                }

                // 内容 / 哈希共用一次回读：字段白名单来自 registry，绝不带 embedding
                if ((!"skip".equals(contentMode) || hashOn || propsOn) && scene > 0) {
                    sceneRecords = readPaged(session, graphId, "Scene",
                            hashOn ? ClosureHash.actualHashFields("neo4j", "Scene")
                                    : List.of("scene_type", "scene_index", "leaf_ref", "leaf_key"),
                            propsOn);
                    if (!"skip".equals(contentMode) && !sceneRecords.isEmpty()) {
                        ArrayNode sceneFields = Json.arr();
                        for (JsonNode record : sceneRecords) {
                            ObjectNode row = Json.obj();
                            row.put("id", JsonValues.jsString(record.get("id")));
                            putDefined(row, "scene_type", record.get("scene_type"));
                            Json.putNumber(row, "scene_index", numberOrZero(record.get("scene_index")));
                            putDefined(row, "leaf_ref", record.get("leaf_ref"));
                            putDefined(row, "leaf_key", record.get("leaf_key"));
                            sceneFields.add(row);
                        }
                        actual.set("sceneFields", sceneFields);
                    }
                }
                if ((!"skip".equals(contentMode) || hashOn || propsOn) && sceneText > 0) {
                    textRecords = readPaged(session, graphId, "SceneText",
                            hashOn ? ClosureHash.actualHashFields("neo4j", "SceneText")
                                    : List.of("text", "scene_ref"),
                            propsOn);
                    if (!"skip".equals(contentMode) && !textRecords.isEmpty()) {
                        ArrayNode textRows = Json.arr();
                        for (JsonNode record : textRecords) {
                            ObjectNode row = Json.obj();
                            row.put("id", JsonValues.jsString(record.get("id")));
                            putDefined(row, "text", record.get("text"));
                            textRows.add(row);
                        }
                        actual.set("texts", textRows);
                    }
                }

                JsonNode expectedVectors = expected.json().path("vectors");
                ObjectNode summaryVectors = Json.obj();
                Json.putNumber(summaryVectors, "sceneText", sceneText);
                Json.putNumber(summaryVectors, "scene", scene);
                Json.putNumber(summaryVectors, "leaf", leafAnchors);
                Json.putNumber(summaryVectors, "expectedLeaf", number(expectedVectors.get("leafAnchors")));
                Json.putNumber(summaryVectors, "sceneExpected", number(expectedVectors.get("scene")));
                Json.putNumber(summaryVectors, "hasScene", hasScene);
                Json.putNumber(summaryVectors, "expectedHasScene", number(expectedVectors.get("hasScene")));
                Json.putNumber(summaryVectors, "hasText", hasText);
                Json.putNumber(summaryVectors, "expectedHasText", number(expectedVectors.get("hasText")));
                Json.putNumber(summaryVectors, "missingEmbedding", missingEmbedding);
                summaryVectors.set("references", references.deepCopy());
                summaryVectors.put("edgesClosed", hasScene == number(expectedVectors.get("hasScene"))
                        && hasText == number(expectedVectors.get("hasText")));
                summary.set("vectors", summaryVectors);
            }

            ObjectNode expectedEdgeProps = Json.obj();
            if (doTree) {
                double root = scalar(session, "MATCH (n:FunctionNode:ROOT {graph_id:$gid}) RETURN count(n)", graphId);
                double domain = scalar(session,
                        "MATCH (n:FunctionNode:DOMAIN {graph_id:$gid}) RETURN count(n)", graphId);
                double category = scalar(session,
                        "MATCH (n:FunctionNode:CATEGORY {graph_id:$gid}) RETURN count(n)", graphId);
                double leaf = scalar(session,
                        "MATCH (n:FunctionNode:LEAF {graph_id:$gid}) RETURN count(n)", graphId);
                double leafAnchor = scalar(session, "MATCH (n:FunctionLeaf {graph_id:$gid}) RETURN count(n)", graphId);
                double total = scalar(session, "MATCH (n:FunctionNode {graph_id:$gid}) RETURN count(n)", graphId);
                double hasChild = scalar(session,
                        "MATCH (:FunctionNode {graph_id:$gid})-[r:HAS_CHILD]->(:FunctionNode {graph_id:$gid}) "
                                + "RETURN count(r)", graphId);
                // 孤儿定义收紧：只豁免「期望的 ROOT 顶点 id」，不再按 :ROOT 标签豁免——
                // 错误节点若自带 ROOT 副标签，按标签豁免会被漏掉。
                List<String> expectedRootIds = new ArrayList<>();
                for (JsonNode rootId : array(expected.json().get("rootIds"))) {
                    expectedRootIds.add(JsonValues.jsString(rootId));
                }
                double orphan = expectedRootIds.isEmpty()
                        ? scalar(session,
                        "MATCH (n:FunctionNode {graph_id:$gid}) WHERE NOT (n:ROOT) AND NOT ()-[:HAS_CHILD]->(n) "
                                + "RETURN count(n)", graphId)
                        : scalar(session,
                        "MATCH (n:FunctionNode {graph_id:$gid}) "
                                + "WHERE NOT (n.id IN $rootIds) AND NOT ()-[:HAS_CHILD]->(n) RETURN count(n)",
                        params("gid", graphId, "rootIds", expectedRootIds));
                ObjectNode relationActual = Json.obj();
                for (Map.Entry<String, String> relation : RELATION_LABELS.entrySet()) {
                    Json.putNumber(relationActual, relation.getKey(), scalar(session,
                            "MATCH (:FunctionNode {graph_id:$gid})-[r:" + relation.getValue()
                                    + "]->(:FunctionNode {graph_id:$gid}) RETURN count(r)", graphId));
                }
                ObjectNode actualNodes = Json.obj();
                Json.putNumber(actualNodes, "total", total);
                ObjectNode actualByType = Json.obj();
                Json.putNumber(actualByType, "ROOT", root);
                Json.putNumber(actualByType, "DOMAIN", domain);
                Json.putNumber(actualByType, "CATEGORY", category);
                Json.putNumber(actualByType, "LEAF", leaf);
                actualNodes.set("byType", actualByType);
                actual.set("nodes", actualNodes);
                ObjectNode actualEdges = Json.obj();
                Json.putNumber(actualEdges, "hasChild", hasChild);
                Json.putNumber(actualEdges, "sameAs", number(relationActual.get("same_as")));
                Json.putNumber(actualEdges, "confusableWith", number(relationActual.get("confusable_with")));
                actual.set("edges", actualEdges);
                Json.putNumber(actual, "orphans", orphan);
                // 关系/层级边端点身份（内容灰度）：数量相同但端点对调（A→B 变 B→A）时计数校验看不出来
                if (!"skip".equals(contentMode) || hashOn || propsOn) {
                    Neo4jDriver.Result pairRows = session.run(
                            "MATCH (a:FunctionNode {graph_id:$gid})-[r]->(b:FunctionNode {graph_id:$gid}) "
                                    + "WHERE type(r) IN ['HAS_CHILD', 'SAME_AS', 'CONFUSABLE_WITH'] "
                                    + "RETURN type(r) AS t, a.id AS src, b.id AS dst"
                                    + (hashOn || propsOn ? ", properties(r) AS props" : ""), params("gid", graphId));
                    ArrayNode edgePairs = Json.arr();
                    for (Neo4jDriver.Record record : pairRows.records()) {
                        edgePairs.add(JsonValues.jsString(toJson(record.get("t"))) + "::"
                                + JsonValues.jsString(toJson(record.get("src"))) + "::"
                                + JsonValues.jsString(toJson(record.get("dst"))));
                    }
                    if (!"skip".equals(contentMode)) {
                        actual.set("edgePairs", edgePairs);
                    }
                    if (hashOn || propsOn) {
                        treeEdgeRecords = Json.arr();
                        List<Neo4jDriver.Record> records = pairRows.records();
                        for (int index = 0; index < edgePairs.size(); index++) {
                            ObjectNode item = Json.obj();
                            item.put("key", JsonValues.jsString(edgePairs.get(index)));
                            Neo4jDriver.Record pair = records.get(index);
                            Object props = pair.has("props") ? pair.get("props") : null;
                            item.set("props", props == null ? Json.obj() : orObject(toJson(props)));
                            treeEdgeRecords.add(item);
                        }
                    }
                }
                // 节点标题内容校验：非 LEAF 节点的 title 过去从不刷新（只在向量写入的
                // ON CREATE 写过），计数闭合查不出来。这里按库内实际 title 与树行期望比对。
                if (total > 0) {
                    Neo4jDriver.Result titleRows = session.run(
                            "MATCH (n:FunctionNode {graph_id:$gid}) RETURN n.title AS title",
                            params("gid", graphId));
                    ArrayNode nodeTitles = Json.arr();
                    for (Neo4jDriver.Record record : titleRows.records()) {
                        JsonNode title = toJson(record.get("title"));
                        if (JsonValues.truthy(title)) {
                            nodeTitles.add(JsonValues.jsString(title));
                        }
                    }
                    if (!nodeTitles.isEmpty()) {
                        titlesOf(actual).set("node", nodeTitles);
                    }
                }
                // 边属性闭合：按「存在即有效」计数（空值在行构建阶段已剔除），
                // 与场景元数据同口径——比对的是「该写的条数」vs「库里真有该属性的条数」
                expectedEdgeProps = orObject(tree.get("edgeProps")).deepCopy();
                ObjectNode actualEdgeProps = Json.obj();
                List<String> propNames = fieldNames(expectedEdgeProps);
                if (!propNames.isEmpty()) {
                    for (String prop : propNames) {
                        double count = 0d;
                        for (String label : RELATION_LABELS.values()) {
                            count += scalar(session,
                                    "MATCH (:FunctionNode {graph_id:$gid})-[r:" + label
                                            + "]->(:FunctionNode {graph_id:$gid}) WHERE r." + prop
                                            + " IS NOT NULL RETURN count(r)", graphId);
                        }
                        Json.putNumber(actualEdgeProps, prop, count);
                    }
                }
                actual.set("edgeProps", actualEdgeProps);
                ObjectNode treeCounts = Json.obj();
                Json.putNumber(treeCounts, "root", root);
                Json.putNumber(treeCounts, "domain", domain);
                Json.putNumber(treeCounts, "category", category);
                Json.putNumber(treeCounts, "leaf", leaf);
                Json.putNumber(treeCounts, "leafAnchor", leafAnchor);
                Json.putNumber(treeCounts, "total", total);
                Json.putNumber(treeCounts, "hasChild", hasChild);
                Json.putNumber(treeCounts, "sameAs", number(relationActual.get("same_as")));
                Json.putNumber(treeCounts, "confusable", number(relationActual.get("confusable_with")));
                Json.putNumber(treeCounts, "orphan", orphan);
                treeCounts.set("edgeProps", expectedEdgeProps.deepCopy());
                summary.set("treeCounts", treeCounts);
            }

            // 场景元数据闭合：每个属性按「存在即有效」计数（空值在行构建阶段已剔除）
            if (sceneMeta != null) {
                List<String> propNames = fieldNames(sceneMeta.get("fields"));
                double actualScenes = 0d;
                ObjectNode actualFields = Json.obj();
                if (!sceneMetaRows.isEmpty()) {
                    StringBuilder cypher = new StringBuilder("MATCH (s:Scene {graph_id:$gid})\n")
                            .append("RETURN count(s) AS sceneMetaScenes");
                    for (String prop : propNames) {
                        cypher.append(", count(s.").append(prop).append(") AS ").append(prop);
                    }
                    Neo4jDriver.Record record = session.run(cypher.toString(), params("gid", graphId)).first();
                    if (record != null) {
                        actualScenes = numberOrZero(record.get("sceneMetaScenes"));
                        for (String prop : propNames) {
                            Json.putNumber(actualFields, prop, numberOrZero(record.get(prop)));
                        }
                    }
                }
                ObjectNode actualSceneMeta = Json.obj();
                Json.putNumber(actualSceneMeta, "scenes", actualScenes);
                actualSceneMeta.set("fields", actualFields);
                actual.set("sceneMeta", actualSceneMeta);
                ObjectNode summarySceneMeta = Json.obj();
                Json.putNumber(summarySceneMeta, "scenes", sceneMetaRows.size());
                summarySceneMeta.set("fields", orObject(sceneMeta.get("fields")).deepCopy());
                summarySceneMeta.set("unknownFields", array(sceneMeta.get("unknown")).deepCopy());
                summary.set("sceneMeta", summarySceneMeta);
            }

            // 逐 ID 内容哈希 + 多余属性：共用一次全量回读（字段白名单来自 registry）
            if (hashOn || propsOn) {
                if (doTree) {
                    nodeRecords = readPaged(session, graphId, "FunctionNode",
                            ClosureHash.actualHashFields("neo4j", "FunctionNode"), propsOn);
                }
                ObjectNode hashes = null;
                ObjectNode hashRecords = null;
                ObjectNode hashDigests = null;
                ObjectNode idSets = null;
                if (hashOn) {
                    ClosureHash.Bundle hashed = ClosureHash.buildActualHashes("neo4j",
                            nodeRecords == null ? Json.arr() : nodeRecords,
                            doVectors && sceneRecords != null ? sceneRecords : Json.arr(),
                            doVectors && textRecords != null ? textRecords : Json.arr(),
                            doTree && treeEdgeRecords != null ? treeEdgeRecords : Json.arr());
                    hashes = hashed.hashes();
                    hashRecords = hashed.records();
                    hashDigests = hashed.digests();
                    idSets = hashed.idSets();
                }
                ObjectNode propKeys = null;
                if (propsOn) {
                    propKeys = Json.obj();
                    propKeys.set("nodes", keySets(nodeRecords));
                    propKeys.set("scenes", doVectors ? keySets(sceneRecords) : Json.obj());
                    propKeys.set("texts", doVectors ? keySets(textRecords) : Json.obj());
                    ObjectNode edgeKeys = Json.obj();
                    for (JsonNode item : array(treeEdgeRecords)) {
                        ArrayNode names = Json.arr();
                        fieldNames(item.get("props")).forEach(names::add);
                        edgeKeys.set(JsonValues.jsString(item.get("key")), names);
                    }
                    propKeys.set("edges", edgeKeys);
                }
                side = new DeployClosure.ActualSide(hashes, hashRecords, hashDigests, idSets, propKeys);
            }

            ObjectNode closure = DeployClosure.evaluateClosure(steps, expected, actual,
                    new DeployClosure.Options(contentMode, DeployClosure.leafStrictMode(env),
                            // Neo4j 有 leaf_key；HugeGraph 没有，故按后端传字段白名单
                            stringArray("scene_type", "scene_index", "leaf_ref", "leaf_key"),
                            DeployClosure.hashMode(env), DeployClosure.idSetMode(env),
                            DeployClosure.vectorScalarsMode(env), DeployClosure.vectorFreshnessMode(env),
                            DeployClosure.propsMode(env)),
                    side);
            summary.set("closure", closure);
            // 三类隔离校验：作用域标签覆盖、kind 标签覆盖、索引全部 ONLINE。
            // 任一不满足都算闭合失败——否则查询侧会静默漏召回（标签/索引缺失不报错）。
            ObjectNode isolation = Json.obj();
            ArrayNode isoFailures = Json.arr();
            ObjectNode scopedCounts = Json.obj();
            for (String base : List.of("FunctionNode", "FunctionLeaf", "Scene", "SceneText")) {
                double baseCount = scalar(session,
                        "MATCH (n:" + base + " {graph_id:$gid}) RETURN count(n)", graphId);
                double scopedCount = scalar(session, scopeCountCypher(base, graphId), graphId);
                Json.putNumber(scopedCounts, base, scopedCount);
                if (baseCount != scopedCount) {
                    isoFailures.add(base + " 缺少作用域标签=" + JsNumbers.toString(baseCount - scopedCount));
                }
            }
            isolation.set("scopedCounts", scopedCounts);
            ObjectNode kindCounts = Json.obj();
            for (String kind : vectorKinds(array(prebuilt.get("vectorRows")))) {
                double missing = missingKindLabel(session, graphId, kind);
                Json.putNumber(kindCounts, kind, missing);
                if (missing > 0d) {
                    isoFailures.add("SceneText/" + kind + " 缺少 kind 标签=" + JsNumbers.toString(missing));
                }
            }
            isolation.set("kindMissing", kindCounts);
            ObjectNode indexStates = Json.obj();
            List<String> indexNames = new ArrayList<>();
            for (JsonNode name : idIndexes) {
                indexNames.add(JsonValues.jsString(name));
            }
            JsonNode createdVectorIndexes = summary.get("vectorIndexes");
            if (createdVectorIndexes != null && createdVectorIndexes.isArray()) {
                for (JsonNode name : createdVectorIndexes) {
                    indexNames.add(JsonValues.jsString(name));
                }
            }
            for (String name : indexNames) {
                List<Neo4jDriver.Record> rows =
                        session.run(SHOW_INDEX_STATE_CYPHER, params("name", name)).records();
                String state = rows.isEmpty() ? "MISSING" : text(rows.get(0).get("state"));
                indexStates.put(name, state);
                if (!"ONLINE".equals(state)) {
                    isoFailures.add("索引 " + name + " 状态 " + state);
                }
            }
            isolation.set("indexes", indexStates);
            summary.set("namespaceIsolation", isolation);
            if (!isoFailures.isEmpty()) {
                closure.put("ok", false);
                ArrayNode failures = array(closure.get("failures"));
                failures.addAll(isoFailures);
            }
            if (JsonValues.truthy(summary.get("skippedSceneAnchors"))) {
                array(closure.get("warnings")).add("场景锚点缺失 "
                        + JsNumbers.toString(number(summary.get("skippedSceneAnchors")))
                        + " 个：相关 Scene 的 leaf_ref/title/HAS_SCENE 未更新");
            }
            // 增量模式下闭合校验仍是「库中最终状态 == 目标版本全量」的口径，
            // 因此它顺带验证了「增量没漏写」——漏了必然对不上。这里标注模式便于结果解读。
            summary.put("mode", incremental ? "incremental" : "full");
            if (JsonValues.truthy(summary.get("vectors"))) {
                ((ObjectNode) summary.get("vectors")).put("closed",
                        JsonValues.truthy(closure.get("countsClosed"))
                                && JsonValues.truthy(closure.get("referencesClosed"))
                                && JsonValues.truthy(closure.get("vectorClosed")));
            }
            if (JsonValues.isObject(summary.get("sceneMeta"))) {
                ObjectNode summarySceneMeta = (ObjectNode) summary.get("sceneMeta");
                summarySceneMeta.put("closed", JsonValues.truthy(closure.get("sceneMetaClosed")));
                ArrayNode unknown = array(summarySceneMeta.get("unknownFields"));
                if (!unknown.isEmpty()) {
                    List<String> sample = new ArrayList<>();
                    for (JsonNode item : unknown) {
                        if (sample.size() >= 5) {
                            break;
                        }
                        sample.add(text(item.get("block")) + "." + text(item.get("key")));
                    }
                    String warning = "未纳管的场景字段 " + unknown.size() + " 个（" + String.join(", ", sample)
                            + (unknown.size() > 5 ? " …" : "") + "），已跳过落库";
                    array(closure.get("warnings")).add(warning);
                    LOG.warn("场景元数据存在未纳管字段，已跳过落库", AppLog.fields()
                            .put("graphId", graphId)
                            .put("count", (long) unknown.size())
                            .put("sample", String.join(", ", sample))
                            .build());
                    if ("true".equals(orEmpty(env.get("SCENE_META_STRICT")))) {
                        Json.putNumber(summary, "durationMs", clock.getAsLong() - startedAt);
                        // Node 把 summary 挂在 err.summary 上（不是 err.body）：编排层用
                        // `e.summary || e.body || null` 取「失败在哪一步」，两者都挂会让 shapeError 多写 body 键
                        throw error("SCENE_META_UNKNOWN_FIELDS",
                                "场景元数据存在未纳管字段: " + String.join(", ", sample)).withSummary(summary);
                    }
                }
            }
            if (!JsonValues.truthy(closure.get("ok"))) {
                Json.putNumber(summary, "durationMs", clock.getAsLong() - startedAt);
                List<String> failures = new ArrayList<>();
                for (JsonNode failure : array(closure.get("failures"))) {
                    failures.add(JsonValues.jsString(failure));
                }
                throw error("NEO4J_CLOSURE_FAILED",
                        "Neo4j 落库闭合失败: " + String.join(", ", failures)).withSummary(summary);
            }
            // 闭合通过才写清单：清单的语义是「这一轮已经验证成功」，失败轮次绝不能覆盖。
            // 计数取实际回读值（与闭合判定同源），不取目标文档预期值。
            if (doVectors) {
                summary.set("manifestWrite", DeployManifest.persistManifest(
                        new DeployManifest.PersistArgs("neo4j", graphId, targetKey, closure,
                                JsonValues.jsString(summary.get("mode")), session, null, manifestFile(request),
                                embeddingStatus(), summary.get("graphNamespaces"), clock)).toJson());
            }
        } finally {
            session.close();
            driver.close();
        }
        Json.putNumber(summary, "durationMs", clock.getAsLong() - startedAt);
        onProgress.onProgress("done", summary);
        return summary;
    }

    /**
     * 按 id 分页读取白名单字段（闭合哈希用；<b>绝不读 embedding</b>）。
     *
     * <p>字段名先过 {@link PropertyRegistry#SAFE_KEY} 白名单（防注入），再拼成
     * {@code n.<field> AS <field>} 列；{@code withKeys} 为真时追加 {@code keys(n) AS __propKeys}，
     * 供多余属性检测使用。页大小固定 1000，读满一页就继续翻，不足一页即结束。
     *
     * <p>Cypher 的 {@code SKIP}/{@code LIMIT} 只接受整数，因此这两个参数传 {@link Long}
     * （Node 用 {@code neo4j.int(...)} 表达的正是同一件事）。
     */
    private ArrayNode readPaged(Neo4jDriver.Session session, String graphId, String label,
                                List<String> fields, boolean withKeys) {
        List<String> safe = new ArrayList<>();
        for (String field : fields == null ? List.<String>of() : fields) {
            if (field != null && PropertyRegistry.SAFE_KEY.matcher(field).matches()) {
                safe.add(field);
            }
        }
        StringBuilder cols = new StringBuilder();
        for (String field : safe) {
            if (cols.length() > 0) {
                cols.append(", ");
            }
            cols.append("n.").append(field).append(" AS ").append(field);
        }
        ArrayNode out = Json.arr();
        int page = 1000;
        for (long skip = 0; ; skip += page) {
            String cypher = "MATCH (n:" + label + " {graph_id:$gid}) RETURN n.id AS id"
                    + (cols.length() > 0 ? ", " + cols : "")
                    + (withKeys ? ", keys(n) AS __propKeys" : "") + " "
                    + "ORDER BY n.id SKIP $skip LIMIT $limit";
            Neo4jDriver.Result rows = session.run(cypher,
                    params("gid", graphId, "skip", skip, "limit", (long) page));
            for (Neo4jDriver.Record record : rows.records()) {
                Object id = record.get("id");
                if (id == null) {
                    continue;
                }
                ObjectNode row = Json.obj();
                row.put("id", JsonValues.jsString(toJson(id)));
                for (String field : safe) {
                    // Neo4j Integer → number，避免与期望值（number）归一化口径漂移
                    putRaw(row, field, record.get(field));
                }
                if (withKeys) {
                    ArrayNode propKeys = Json.arr();
                    for (JsonNode key : array(toJson(record.get("__propKeys")))) {
                        propKeys.add(JsonValues.jsString(key));
                    }
                    row.set("__propKeys", propKeys);
                }
                out.add(row);
            }
            if (rows.records().size() < page) {
                break;
            }
        }
        return out;
    }

    /** 顶点 id → {@code keys(n)} 的属性键集合（多余属性检测用）。 */
    private static ObjectNode keySets(JsonNode rows) {
        ObjectNode out = Json.obj();
        for (JsonNode row : array(rows)) {
            JsonNode keys = row.get("__propKeys");
            out.set(JsonValues.jsString(row.get("id")), JsonValues.isArray(keys) ? keys : Json.arr());
        }
        return out;
    }

    /**
     * 部署清单的 L1 文件：调用方显式给了就用，否则按环境变量 {@code ORG_GRAPH_MANIFEST_PATH}
     * 解析，再回落 {@code <cwd>/data/deploy-manifests.json}（与 Node 的
     * {@code opts.manifestPath || defaultManifestPath()} 同口径）。
     */
    private Path manifestFile(DeployRequest request) {
        return request.manifestPath() != null ? request.manifestPath() : DeployManifest.defaultManifestPath(env);
    }

    /** ⓪-1 的抽样自检：整段只告警，任何失败都不能阻断部署。 */
    private void probeEmbeddingConsistency(Neo4jDriver.Session session, String graphId, ObjectNode summary) {
        try {
            Neo4jDriver.Record record = session.run(SAMPLE_TEXT_CYPHER, params("gid", graphId)).first();
            Object sampleText = record == null ? null : record.get("text");
            Object sampleVector = record == null ? null : record.get("embedding");
            String text = text(sampleText);
            if (notEmpty(text) && isArrayOfValues(sampleVector) && valueSize(sampleVector) > 0 && embedding != null) {
                ObjectNode check = embedding.verifyEmbeddingConsistency(text, toArray(sampleVector));
                summary.set("embeddingConsistency", check);
                if (!JsonValues.truthy(check.get("ok"))) {
                    String reason = JsonValues.truthy(check.get("reason"))
                            ? JsonValues.jsString(check.get("reason"))
                            : "余弦相似度 " + JsNumbers.toString(number(check.get("rounded")));
                    LOG.warn("向量模型一致性告警", AppLog.fields()
                            .put("graphId", graphId)
                            .put("detail", reason)
                            .build());
                }
            }
        } catch (RuntimeException failure) {
            LOG.warn("向量模型一致性自检跳过", AppLog.fields()
                    .put("graphId", graphId)
                    .error("error", failure)
                    .build());
        }
    }

    /** 批量写入：每批一个事务，批内失败必须回滚（否则事务内存不释放）。 */
    private void runBatches(Neo4jDriver.Session session, String cypher, List<JsonNode> rows, double batch,
                            String graphId, String phase, String label, DeployProgress onProgress) {
        int size = (int) batch;
        for (int from = 0; from < rows.size(); from += size) {
            List<JsonNode> chunk = rows.subList(from, Math.min(from + size, rows.size()));
            ArrayNode batchRows = Json.arr();
            batchRows.addAll(chunk);
            Neo4jDriver.Transaction tx = session.beginTransaction();
            try {
                tx.run(cypher, params("rows", batchRows, "gid", graphId));
                tx.commit();
            } catch (RuntimeException failure) {
                rollback(tx);
                throw failure;
            }
            ObjectNode event = Json.obj();
            Json.putNumber(event, "done", from + chunk.size());
            Json.putNumber(event, "total", rows.size());
            event.put("label", label);
            onProgress.onProgress(phase, event);
        }
    }

    /**
     * 作用域标签回填（隔离模式）：循环执行直到不再产生新标签，返回累计打标节点数。
     *
     * <p>每轮 {@code LIMIT} 控制事务规模；返回数小于上限即说明回填完毕。
     */
    private double backfillScopeLabels(Neo4jDriver.Session session, String baseLabel, String graphId,
                                       double batch) {
        long limit = Math.max(1L, (long) batch);
        double total = 0d;
        while (true) {
            Neo4jDriver.Transaction tx = session.beginTransaction();
            double labeled;
            try {
                Neo4jDriver.Record head = tx.run(scopeBackfillCypher(baseLabel, graphId),
                        params("gid", graphId, "limit", limit)).first();
                labeled = head == null ? 0d : numberOrZero(head.get(0));
                tx.commit();
            } catch (RuntimeException failure) {
                rollback(tx);
                throw failure;
            }
            total += labeled;
            if (labeled < limit) {
                return total;
            }
        }
    }

    /** 作用域标签缺失计数：非 0 说明回填没覆盖全部存量节点，必须中止（否则多标签 MERGE 会造重复点）。 */
    private double missingScopeLabels(Neo4jDriver.Session session, String baseLabel, String graphId) {
        Neo4jDriver.Record head = session.run(scopeMissingCypher(baseLabel, graphId),
                params("gid", graphId)).first();
        return head == null ? 0d : numberOrZero(head.get(0));
    }

    /** kind 标签回填（隔离模式）；返回累计打标数。 */
    private double backfillKindLabel(Neo4jDriver.Session session, String graphId, String kind, double batch) {
        long limit = Math.max(1L, (long) batch);
        double total = 0d;
        while (true) {
            Neo4jDriver.Transaction tx = session.beginTransaction();
            double labeled;
            try {
                Neo4jDriver.Record head = tx.run(kindBackfillCypher(graphId, kind),
                        params("gid", graphId, "kind", kind, "limit", limit)).first();
                labeled = head == null ? 0d : numberOrZero(head.get(0));
                tx.commit();
            } catch (RuntimeException failure) {
                rollback(tx);
                throw failure;
            }
            total += labeled;
            if (labeled < limit) {
                return total;
            }
        }
    }

    /** kind 标签缺失计数（闭合校验用）。 */
    private double missingKindLabel(Neo4jDriver.Session session, String graphId, String kind) {
        Neo4jDriver.Record head = session.run(kindMissingCypher(graphId, kind),
                params("gid", graphId, "kind", kind)).first();
        return head == null ? 0d : numberOrZero(head.get(0));
    }

    /** 隔离模式下向量行按 {@code kind} 分组；空 kind 归入 {@code UNKNOWN}，与标签命名口径一致。 */
    private static Map<String, List<JsonNode>> groupByKind(List<JsonNode> rows) {
        Map<String, List<JsonNode>> byKind = new LinkedHashMap<>();
        for (JsonNode row : rows) {
            String kind = orEmpty(text(row.get("kind")));
            byKind.computeIfAbsent(kind.isEmpty() ? "unknown" : kind, key -> new ArrayList<>()).add(row);
        }
        return byKind;
    }

    /** 部署涉及的文本种类（闭集，来自全量向量行）；索引必须覆盖这些种类，否则查询侧会漏召回。 */
    private static Set<String> vectorKinds(ArrayNode vectorRows) {
        Set<String> kinds = new LinkedHashSet<>();
        for (JsonNode row : vectorRows) {
            String kind = orEmpty(text(row.get("kind")));
            kinds.add(kind.isEmpty() ? "unknown" : kind);
        }
        return kinds;
    }

    /**
     * 对账批处理：与 {@link #runBatches} 同构，但取回每批 {@code repaired} 计数并累计上报。
     *
     * <p>进度事件走 {@code reconcile} 阶段：{@code done/total} 是检查行数，
     * {@code checked/repaired} 进 detail 供前端展示「检查了多少、修了多少」。
     */
    private void runReconcileBatches(Neo4jDriver.Session session, String cypher, List<JsonNode> rows,
                                     double batch, String graphId, DeployProgress onProgress) {
        int size = (int) batch;
        double repairedTotal = 0;
        for (int from = 0; from < rows.size(); from += size) {
            List<JsonNode> chunk = rows.subList(from, Math.min(from + size, rows.size()));
            ArrayNode batchRows = Json.arr();
            batchRows.addAll(chunk);
            Neo4jDriver.Transaction tx = session.beginTransaction();
            double repaired;
            try {
                Neo4jDriver.Record head = tx.run(cypher,
                        params("rows", batchRows, "gid", graphId)).first();
                repaired = head == null ? 0d : numberOrZero(head.get("repaired"));
                tx.commit();
            } catch (RuntimeException failure) {
                rollback(tx);
                throw failure;
            }
            repairedTotal += repaired;
            ObjectNode event = Json.obj();
            Json.putNumber(event, "done", from + chunk.size());
            Json.putNumber(event, "total", rows.size());
            Json.putNumber(event, "checked", from + chunk.size());
            Json.putNumber(event, "repaired", repairedTotal);
            event.put("label", "场景文本引用校准");
            onProgress.onProgress("reconcile", event);
        }
    }

    // ══════════════ 小工具 ══════════════

    /** {@code scalar(cypher)}：单列单值计数。 */
    private static double scalar(Neo4jDriver.Session session, String cypher, String graphId) {
        Neo4jDriver.Record record = session.run(cypher, params("gid", graphId)).first();
        return record == null ? 0d : numberOrZero(record.get(0));
    }

    /** {@code scalar(cypher, params)}：参数可自带 {@code gid} 之外的绑定（如孤儿判定的 {@code rootIds}）。 */
    private static double scalar(Neo4jDriver.Session session, String cypher, Map<String, Object> params) {
        Neo4jDriver.Record record = session.run(cypher, params).first();
        return record == null ? 0d : numberOrZero(record.get(0));
    }

    /** {@code actual.titles} 的惰性取值：Node 侧写的是 {@code Object.assign(actual.titles || {}, …)}。 */
    private static ObjectNode titlesOf(ObjectNode actual) {
        JsonNode titles = actual.get("titles");
        if (JsonValues.isObject(titles)) {
            return (ObjectNode) titles;
        }
        ObjectNode created = Json.obj();
        actual.set("titles", created);
        return created;
    }

    /** {@code list.map((p) => prefix + p).join(', ')}：拼 {@code REMOVE} 子句。 */
    private static String removeList(String prefix, List<String> props) {
        List<String> parts = new ArrayList<>();
        for (String prop : props) {
            parts.add(prefix + prop);
        }
        return String.join(", ", parts);
    }

    /** JS 的 {@code String(a || b || '')}。 */
    private static String orFallbackText(JsonNode first, JsonNode second) {
        if (JsonValues.truthy(first)) {
            return JsonValues.jsString(first);
        }
        return JsonValues.truthy(second) ? JsonValues.jsString(second) : "";
    }

    private static ArrayNode stringArray(String... values) {
        ArrayNode array = Json.arr();
        for (String value : values) {
            array.add(value);
        }
        return array;
    }

    /** {@code refPair(cypher)}：{@code {empty, missing}} 两列。 */
    private static double[] refPair(Neo4jDriver.Session session, String cypher, String graphId) {
        Neo4jDriver.Record record = session.run(cypher, params("gid", graphId)).first();
        if (record == null) {
            return new double[]{0d, 0d};
        }
        return new double[]{numberOrZero(record.get("empty")), numberOrZero(record.get("missing"))};
    }

    private static double deletedOf(Neo4jDriver.Result result) {
        Neo4jDriver.Record record = result.first();
        return record == null ? 0d : numberOrZero(record.get("deleted"));
    }

    private static ObjectNode indexInfo(boolean reused, String name) {
        ObjectNode info = Json.obj();
        info.put("reused", reused);
        if (name == null) {
            info.putNull("name");
        } else {
            info.put("name", name);
        }
        return info;
    }

    private static ObjectNode zeroDeleted() {
        ObjectNode node = Json.obj();
        Json.putNumber(node, "deleted", 0d);
        Json.putNumber(node, "rounds", 0d);
        return node;
    }

    private static ObjectNode deleteEvent(double done, double total, String label) {
        ObjectNode event = Json.obj();
        event.put("mode", "incremental");
        Json.putNumber(event, "done", done);
        Json.putNumber(event, "total", total);
        event.put("label", label);
        return event;
    }

    /** {@code undefined} 的键不写进 JSON（{@code JSON.stringify} 会把它整个丢掉）。 */
    private static void putDefined(ObjectNode target, String key, JsonNode value) {
        if (value != null && !value.isNull() && !value.isMissingNode()) {
            target.set(key, value);
        }
    }

    private static ObjectNode payload(String key, String value) {
        ObjectNode node = Json.obj();
        node.put(key, value);
        return node;
    }

    /** {@code prebuilt.tree.cypherIdByDocId} → 普通 Map；缺席时 null（调用方据此决定要不要反查）。 */
    private static Map<String, String> anchorMap(JsonNode prebuiltTree) {
        JsonNode anchors = JsonValues.isObject(prebuiltTree) ? prebuiltTree.get("cypherIdByDocId") : null;
        if (!JsonValues.isObject(anchors)) {
            return null;
        }
        Map<String, String> map = new LinkedHashMap<>();
        anchors.fields().forEachRemaining(entry -> map.put(entry.getKey(), JsonValues.jsString(entry.getValue())));
        return map;
    }

    /** {@code embeddingStatus().dim || 1024}：没接语义向量服务时按默认维度建索引。 */
    private double vectorDim() {
        if (embedding == null) {
            return 1024d;
        }
        JsonNode status = embedding.embeddingStatus();
        double dim = JsonValues.truthy(status) ? number(status.get("dim")) : 0d;
        return dim == 0d ? 1024d : dim;
    }

    private static ObjectNode mergeSteps(JsonNode steps) {
        ObjectNode merged = Json.obj();
        merged.put("vectors", true);
        merged.put("tree", true);
        if (JsonValues.isObject(steps)) {
            merged.setAll((ObjectNode) steps);
        }
        return merged;
    }

    private static JsonNode orBuild(JsonNode prebuiltValue, Supplier<JsonNode> build) {
        return JsonValues.truthy(prebuiltValue) ? prebuiltValue : build.get();
    }

    /** {@code (keys || []).map(String)}，falsy 项留成 null 交给 {@link #deleteByCypherIds} 过滤。 */
    private static List<String> truthyStrings(JsonNode keys) {
        List<String> values = new ArrayList<>();
        for (JsonNode item : array(keys)) {
            values.add(JsonValues.truthy(item) ? JsonValues.jsString(item) : null);
        }
        return values;
    }

    private static List<JsonNode> listOf(ArrayNode rows) {
        List<JsonNode> out = new ArrayList<>();
        rows.forEach(out::add);
        return out;
    }

    private static List<String> fieldNames(JsonNode value) {
        List<String> names = new ArrayList<>();
        if (JsonValues.isObject(value)) {
            value.fieldNames().forEachRemaining(names::add);
        }
        return names;
    }

    /** {@code x || null}：空串 / null 一律落 JSON null（摘要里这几个键恒存在）。 */
    private static String orNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    private static ArrayNode array(JsonNode value) {
        return JsonValues.isArray(value) ? (ArrayNode) value : Json.arr();
    }

    private static ObjectNode orObject(JsonNode value) {
        return JsonValues.isObject(value) ? (ObjectNode) value : Json.obj();
    }

    private static double number(JsonNode value) {
        return value == null || !value.isNumber() ? 0d : value.doubleValue();
    }

    private static Map<String, Object> params(Object... pairs) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int index = 0; index < pairs.length; index += 2) {
            map.put((String) pairs[index], pairs[index + 1]);
        }
        return map;
    }

    /** JS 的 {@code Number(x) || fallback}（NaN 与 0 都回落）。 */
    private static double orFallback(Double value, double fallback) {
        if (value == null) {
            return fallback;
        }
        double number = value;
        return Double.isNaN(number) || number == 0d ? fallback : number;
    }

    /** 整数参数：Cypher 的 {@code LIMIT} / {@code SKIP} 不接受浮点。 */
    private static Object whole(double value) {
        return JsonValues.isJsInteger(value) ? (Object) (long) value : (Object) value;
    }

    private static boolean isStrictFalse(JsonNode value) {
        return value != null && value.isBoolean() && !value.booleanValue();
    }

    /** driver 原始值的 JS truthy 判定（Node 的 {@code if (id) existing.push(String(id))}）。 */
    private static boolean truthyValue(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof JsonNode node) {
            return JsonValues.truthy(node);
        }
        if (value instanceof Boolean flag) {
            return flag;
        }
        if (value instanceof Number number) {
            double raw = number.doubleValue();
            return raw != 0d && !Double.isNaN(raw);
        }
        if (value instanceof CharSequence text) {
            return text.length() > 0;
        }
        return true;
    }

    private static boolean notEmpty(String value) {
        return value != null && !value.isEmpty();
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }

    private void sleep(long millis) {
        if (sleeper != null) {
            sleeper.accept(millis);
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static void rollback(Neo4jDriver.Transaction tx) {
        try {
            tx.rollback();
        } catch (RuntimeException ignored) {
            // Node: await tx.rollback().catch(() => {}) —— 回滚失败不能盖掉原始异常
        }
    }

    /** Node: {@code await driver.close().catch(() => {})}——关闭失败不能盖掉原始异常。 */
    private static void closeQuietly(Neo4jDriver driver) {
        try {
            driver.close();
        } catch (RuntimeException ignored) {
            // 忽略：见方法注释
        }
    }

    /** Node: {@code await session.close().catch(() => {})}。 */
    private static void closeQuietly(Neo4jDriver.Session session) {
        try {
            session.close();
        } catch (RuntimeException ignored) {
            // 忽略：见方法注释
        }
    }

    private static RemoteServiceException error(String code, String message) {
        return new RemoteServiceException("Error", code, message);
    }

    // ── driver 值的归一化：HTTP 通道给 Java 原生值，对拍用的假 driver 直接给 JsonNode ──

    /** {@code Number(value)}，非有限值一律 0（Node 的 {@code numberOrZero}）。 */
    private static double numberOrZero(Object value) {
        if (value == null) {
            return 0d;
        }
        if (value instanceof JsonNode node) {
            return node.isNull() || node.isMissingNode() ? 0d : finite(JsonValues.jsNumber(node));
        }
        if (value instanceof Number number) {
            return finite(number.doubleValue());
        }
        if (value instanceof Boolean flag) {
            return flag ? 1d : 0d;
        }
        if (value instanceof CharSequence text) {
            return finite(JsonValues.jsNumber(TextNode.valueOf(text.toString())));
        }
        return 0d;
    }

    private static double finite(double value) {
        return Double.isFinite(value) ? value : 0d;
    }

    /** {@code String(value)}，但 null / undefined 保持 null（调用方用 {@code ===} 比对状态字）。 */
    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof JsonNode node) {
            return node.isNull() || node.isMissingNode() ? null : JsonValues.jsString(node);
        }
        if (value instanceof String string) {
            return string;
        }
        if (value instanceof Double number) {
            return JsNumbers.toString(number);
        }
        return String.valueOf(value);
    }

    /** {@code Array.isArray(value)}：假 driver 给 {@code ArrayNode}，HTTP 通道给 {@code List}。 */
    private static boolean isArrayOfValues(Object value) {
        if (value instanceof JsonNode node) {
            return node.isArray();
        }
        return value instanceof List<?>;
    }

    private static int valueSize(Object value) {
        if (value instanceof JsonNode node) {
            return node.size();
        }
        return value instanceof List<?> list ? list.size() : 0;
    }

    private static ArrayNode toArray(Object value) {
        ArrayNode out = Json.arr();
        if (value instanceof JsonNode node) {
            for (JsonNode item : node) {
                out.add(item);
            }
            return out;
        }
        if (value instanceof List<?> list) {
            for (Object item : list) {
                out.add(item == null ? NullNode.getInstance() : toJson(item));
            }
        }
        return out;
    }

    private static void putRaw(ObjectNode target, String key, Object value) {
        target.set(key, value == null ? NullNode.getInstance() : toJson(value));
    }

    /**
     * {@code putRaw} 的 {@code undefined} 版：值为 Java {@code null}（= 属性不存在）时<b>整键不写</b>。
     *
     * <p>JS 里 {@code {title: sp.title}} 在 {@code sp.title === undefined} 时会被
     * {@code JSON.stringify} 丢掉整个键，而 {@code null} 会写成 {@code "title":null}。
     * 顶点属性走的是 {@code RETURN s} + {@code .properties}，缺失即 undefined，必须用本方法；
     * {@code RETURN n.x AS x} 拿到的是 null（Bolt 语义），仍走 {@link #putRaw}。
     */
    private static void putDefined(ObjectNode target, String key, Object value) {
        if (value != null) {
            target.set(key, toJson(value));
        }
    }

    /** driver 值 → JSON：数字走 {@link Json#putNumber} 口径（{@code 1.0} 写成 {@code 1}）。 */
    private static JsonNode toJson(Object value) {
        if (value == null) {
            return NullNode.getInstance();
        }
        if (value instanceof JsonNode node) {
            return node;
        }
        if (value instanceof String string) {
            return TextNode.valueOf(string);
        }
        if (value instanceof Boolean flag) {
            return BooleanNode.valueOf(flag);
        }
        if (value instanceof Number number) {
            ObjectNode box = Json.obj();
            Json.putNumber(box, "v", number.doubleValue());
            return box.get("v");
        }
        if (value instanceof List<?> list) {
            ArrayNode out = Json.arr();
            for (Object item : list) {
                out.add(item == null ? NullNode.getInstance() : toJson(item));
            }
            return out;
        }
        if (value instanceof Map<?, ?> map) {
            ObjectNode out = Json.obj();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                out.set(String.valueOf(entry.getKey()),
                        entry.getValue() == null ? NullNode.getInstance() : toJson(entry.getValue()));
            }
            return out;
        }
        return TextNode.valueOf(String.valueOf(value));
    }

    /** {@code ...(rec.get('props') || {})}：把关系属性平铺到边对象上。 */
    private static void spread(ObjectNode target, Object value) {
        JsonNode node = value == null ? null : toJson(value);
        if (JsonValues.isObject(node)) {
            ((ObjectNode) node).fields().forEachRemaining(entry -> target.set(entry.getKey(), entry.getValue()));
        }
    }

    /** {@code rec.get('s').properties}：Bolt 的节点值带一层 {@code properties}。 */
    private static Object propertiesOf(Object value) {
        Object node = fieldOf(value, "properties");
        return node == null ? value : node;
    }

    private static Object fieldOf(Object value, String key) {
        if (value instanceof JsonNode node) {
            JsonNode field = node.get(key);
            return field == null ? null : field;
        }
        if (value instanceof Map<?, ?> map) {
            return map.get(key);
        }
        return null;
    }

    /** 隔离模式的非叶节点语句：在图谱作用域标签基础上追加角色副标签。 */
    public static String scopedTreeCypherForType(String type, String graphId) {
        String value = String.valueOf(type);
        if (!TREE_TYPE_PATTERN.matcher(value).matches()) {
            throw bare("非法节点类型: " + value);
        }
        return scopedTreeNodeCypher(graphId).replace("SET n.name=", "SET n:" + value + ", n.name=");
    }

    private static Map<String, String> deployedEdgeLabels() {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("has_child", "HAS_CHILD");
        labels.put("same_as", "SAME_AS");
        labels.put("confusable_with", "CONFUSABLE_WITH");
        return Collections.unmodifiableMap(labels);
    }

    private static Map<String, String> relationLabels() {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("same_as", "SAME_AS");
        labels.put("confusable_with", "CONFUSABLE_WITH");
        return Collections.unmodifiableMap(labels);
    }

    private static ObjectNode buildCapabilities() {
        ObjectNode node = Json.obj();
        node.put("nativeVector", true);
        node.put("multiLabel", true);
        node.put("externalVector", false);
        return node;
    }

    /** Node 侧这两处抛的是裸 {@code new Error(msg)}（无 code），golden 的 error 只有 message 键。 */
    private static RemoteServiceException bare(String message) {
        return new RemoteServiceException("Error", null, message);
    }
}
