package com.graphbuilder.core.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;

/**
 * HugeGraph 图后端：结构写入 + 闭合校验。移植自 {@code tools/graph-backend/hugegraph-backend.js}（679 行）。
 *
 * <p>写入顺序（Node 的 PoC 修正后固定）：
 * {@code connecting → schema → cleaning → vertices → edges → [vectors → prune] → closure → done}。
 *
 * <p>关键约束（逐条与 Node 同源）：
 * <ul>
 *   <li>schema / index 必须先于 cleaning——{@code graph_id} 属性查询要求索引；</li>
 *   <li>顶点/边单批上限 500（{@link #MAX_BATCH}）；</li>
 *   <li>边必须带 {@code outVLabel} / {@code inVLabel}；</li>
 *   <li>日常部署不做 rebuild（索引增量维护）；</li>
 *   <li>边计数从顶点侧 {@code outE} 遍历（避免 {@code g.E()} 的 Big id 超限）；</li>
 *   <li>HugeGraph 无原生 ANN，向量写入必须由外部 {@link VectorStore}（Milvus）承担。</li>
 * </ul>
 *
 * <p><b>三处告警日志</b>（向量模型一致性告警、一致性自检跳过、未纳管场景字段）都是
 * 「不阻断部署但运维要看」的信号，统一走 {@code AppLog}（模块名 {@code hugegraph-backend}，
 * 与 Node 的 {@code createLogger('hugegraph-backend')} 同名）：级别 {@code warn}，
 * 上下文里带上 {@code graphId}，运维按图 ID 就能捞出这次部署的全部告警。
 */
public final class HugeGraphBackend implements GraphBackend {

    /** 顶点/边单批上限，与 Node 的 {@code MAX_BATCH} 同值。 */
    public static final double MAX_BATCH = 500d;

    /**
     * 增量下要整表清空的边类型（顺序即 drop 顺序）。
     *
     * <p>不含 {@code HAS_TEXT}：它的两端是 Scene → SceneText，SceneText 顶点整表重写后
     * 批量写幂等，残留的旧文本顶点已由 ③.5 的差分清理删掉，挂载边随之消失。
     */
    private static final List<String> DROPPABLE_EDGE_LABELS =
            List.of("HAS_CHILD", "SAME_AS", "CONFUSABLE_WITH", "HAS_SCENE");

    private static final AppLogger LOG = AppLog.createLogger("hugegraph-backend");

    /**
     * 能力声明。Node 用 {@code Object.freeze} 锁死这个对象；Jackson 的 {@link ObjectNode}
     * 没有不可变视图，Java 侧改为「返回共享常量实例 + 约定不得修改」，
     * 偏离登记在 docs/01-module-mapping.md §6。
     */
    private static final ObjectNode CAPABILITIES = buildCapabilities();

    private static ObjectNode buildCapabilities() {
        ObjectNode node = Json.obj();
        node.put("nativeVector", false);
        node.put("multiLabel", false);
        node.put("externalVector", true);
        return node;
    }

    private final HttpTransport transport;
    private final Map<String, String> env;
    private final LongSupplier clock;
    private final LongConsumer sleeper;
    private final EmbeddingService embedding;
    /** 未注入 {@code embedding} 时取配置状态用的只读兜底（见 {@link #embeddingStatus()}）。 */
    private final EmbeddingService statusFallback;

    public HugeGraphBackend(HttpTransport transport, Map<String, String> env) {
        this(transport, env, System::currentTimeMillis, null, null);
    }

    /**
     * @param transport 出站 HTTP 传输（{@code clientForTarget} 建客户端时注入）
     * @param env       环境变量视图（{@code HUGEGRAPH_*} / {@code MILVUS_UPSERT_BATCH} / {@code SCENE_META_STRICT}）
     * @param clock     毫秒时钟（{@code durationMs}）
     * @param sleeper   退避等待（{@code replaceEdgeWithProps} 的 300ms）
     * @param embedding 语义向量化服务，用于「取维度」「取配置状态」与「模型一致性自检」；
     *                  null 时前两者回落到按 {@code env} 现造的只读兜底实例（与 Node 的模块级
     *                  {@code embeddingStatus()} 同口径），自检整体跳过——这条差异登记在
     *                  docs/01-module-mapping.md §6
     */
    public HugeGraphBackend(HttpTransport transport, Map<String, String> env, LongSupplier clock,
                            LongConsumer sleeper, EmbeddingService embedding) {
        this.transport = transport;
        this.env = env == null ? Map.of() : env;
        this.clock = clock == null ? System::currentTimeMillis : clock;
        this.sleeper = sleeper;
        this.embedding = embedding;
        this.statusFallback = new EmbeddingService(null, this.env, null, null);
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
        return "hugegraph";
    }

    @Override
    public ObjectNode capabilities() {
        return CAPABILITIES;
    }

    // ══════════════ clientForTarget ══════════════

    public HugeGraphClient clientForTarget(JsonNode target) {
        return clientForTarget(target, null);
    }

    /**
     * {@code clientForTarget(target)}。
     *
     * <p>{@code injected} 对应 Node 的 {@code target.client}：那是一个活对象，塞不进
     * {@code JsonNode} 形态的 target，因此单独走一个形参（编排层复用连接时用）。
     *
     * <p>注意 <b>url 只从 target 取</b>——环境变量到 target 的解析在
     * {@code graph-deployer.targetFromEnv}（批次 2C-2c），这里只认 {@code target.url || target.uri}。
     * 环境变量影响的是 {@code graph / graphspace / user / password / apiStyle} 五项。
     */
    public HugeGraphClient clientForTarget(JsonNode target, HugeGraphClient injected) {
        if (injected != null) {
            return injected;
        }
        JsonNode node = target == null ? NullNode.getInstance() : target;
        String url = firstText(node.get("url"), node.get("uri")).trim();
        if (url.isEmpty()) {
            throw error("HUGEGRAPH_NOT_CONFIGURED",
                    "HugeGraph 目标缺少 url（需配置 HUGEGRAPH_DEPLOY_URL 或 HUGEGRAPH_SSH_*）");
        }
        String graphName = "";
        JsonNode explicitName = node.get("graphName");
        if (JsonValues.truthy(explicitName)) {
            graphName = JsonValues.jsString(explicitName);
        } else {
            // typeof target.graph === 'string' 才认：数字/对象一律当没配
            JsonNode graphField = node.get("graph");
            if (graphField != null && graphField.isTextual()) {
                graphName = graphField.textValue();
            }
        }
        if (graphName.isEmpty()) {
            graphName = orDefaultText(env.get("HUGEGRAPH_DEPLOY_GRAPH"), "hugegraph");
        }
        ObjectNode options = Json.obj();
        options.put("url", url);
        options.put("graph", graphName);
        options.put("graphspace", firstNonEmpty(
                textOrNull(node.get("graphspace")), env.get("HUGEGRAPH_DEPLOY_GRAPHSPACE"), "DEFAULT"));
        // Node 的判据是 target.user !== undefined：JSON 里没有 undefined，「键存在」即等价
        options.put("user", node.has("user") ? textOrNull(node.get("user"))
                : orEmpty(env.get("HUGEGRAPH_DEPLOY_USER")));
        options.put("password", node.has("password") ? textOrNull(node.get("password"))
                : orEmpty(env.get("HUGEGRAPH_DEPLOY_PASSWORD")));
        options.put("apiStyle", firstNonEmpty(
                textOrNull(node.get("apiStyle")), env.get("HUGEGRAPH_API_STYLE"), "legacy"));
        return HugeGraphClient.create(options, transport, clock, sleeper);
    }

    // ══════════════ buildHugeGraphRows ══════════════

    /**
     * 把树行 + 向量行转换为 HugeGraph 顶点/边载荷。默认不写 embedding（向量由 vectorStore 承担）。
     *
     * <p>返回键序固定：{@code functionRows / sceneRows / sceneTextRows / hasChildEdges /
     * relationEdges / hasSceneEdges / hasTextEdges}。
     */
    public static ObjectNode buildHugeGraphRows(String graphId, JsonNode tree, JsonNode vectorRows,
                                                boolean storeEmbedding, JsonNode sceneMeta) {
        ArrayNode functionRows = Json.arr();
        Set<String> seenFunction = new LinkedHashSet<>();
        // 场景元数据（semantic_definition / retrieval_profile / execution_binding）按 sceneId 合并到 Scene 顶点
        Map<String, JsonNode> sceneMetaById = new LinkedHashMap<>();
        for (JsonNode row : array(sceneMeta == null ? null : sceneMeta.get("rows"))) {
            if (JsonValues.isObject(row) && JsonValues.truthy(row.get("sceneId"))) {
                JsonNode props = row.get("props");
                sceneMetaById.put(JsonValues.jsString(row.get("sceneId")),
                        JsonValues.isObject(props) ? props : Json.obj());
            }
        }

        ArrayNode sceneRows = Json.arr();
        Set<String> sceneSeen = new LinkedHashSet<>();
        ArrayNode sceneTextRows = Json.arr();
        for (JsonNode row : array(vectorRows)) {
            String sceneId = JsonValues.jsString(row.get("sceneId"));
            if (!sceneSeen.contains(sceneId)) {
                sceneSeen.add(sceneId);
                ObjectNode properties = Json.obj();
                properties.put("graph_id", graphId);
                properties.put("biz_id", sceneId);
                properties.put("scene_type", firstText(row.get("sceneType")));
                double sceneIndex = JsonValues.jsNumber(row.get("sceneIndex"));
                Json.putNumber(properties, "scene_index",
                        Double.isNaN(sceneIndex) || sceneIndex == 0d ? 0d : sceneIndex);
                putDefined(properties, "leaf_ref", row.get("leafRef"));
                properties.put("title", firstText(row.get("leafTitle")));
                JsonNode extra = sceneMetaById.get(sceneId);
                if (extra != null && extra.isObject()) {
                    ((ObjectNode) properties).setAll((ObjectNode) extra);
                }
                ObjectNode scene = Json.obj();
                putDefined(scene, "id", row.get("sceneId"));
                scene.put("label", "Scene");
                scene.set("properties", properties);
                sceneRows.add(scene);
            }
            ObjectNode properties = Json.obj();
            properties.put("graph_id", graphId);
            putDefined(properties, "biz_id", row.get("textId"));
            properties.put("text", firstText(row.get("text")));
            String kind = row.get("kind") == null ? "" : firstText(row.get("kind"));
            properties.put("text_kind", JsonValues.truthy(row.get("kind")) ? kind : "alias");
            putDefined(properties, "scene_ref", row.get("sceneId"));
            putDefined(properties, "leaf_ref", row.get("leafRef"));
            properties.put("title", firstText(row.get("leafTitle")));
            if (storeEmbedding && JsonValues.isArray(row.get("embedding"))) {
                properties.set("embedding", row.get("embedding").deepCopy());
            }
            ObjectNode text = Json.obj();
            putDefined(text, "id", row.get("textId"));
            text.put("label", "SceneText");
            text.set("properties", properties);
            sceneTextRows.add(text);
        }

        JsonNode sourceTree = JsonValues.isObject(tree) ? tree : Json.obj();
        for (JsonNode row : array(sourceTree.get("treeRows"))) {
            pushFunction(functionRows, seenFunction, row, jsText(row.get("type")), graphId);
        }
        for (JsonNode row : array(sourceTree.get("leafRows"))) {
            pushFunction(functionRows, seenFunction, row, "LEAF", graphId);
        }

        ArrayNode hasChildEdges = Json.arr();
        for (JsonNode edge : array(sourceTree.get("edgeRows"))) {
            hasChildEdges.add(mountEdge("HAS_CHILD", edge.get("srcId"), "FunctionNode",
                    edge.get("dstId"), "FunctionNode", graphId, null));
        }

        ArrayNode relationEdges = Json.arr();
        for (JsonNode edge : array(sourceTree.get("relationRows"))) {
            String label = RELATION_LABELS.get(jsText(edge.get("type")));
            if (label == null) {
                continue;
            }
            ObjectNode properties = Json.obj();
            properties.put("graph_id", graphId);
            JsonNode props = edge.get("props");
            if (JsonValues.isObject(props)) {
                // 业务属性（confusable_note 等）已由 buildTreeRows 按模板白名单裁剪好，与 Neo4j 同源
                properties.setAll((ObjectNode) props);
            }
            relationEdges.add(mountEdge(label, edge.get("srcId"), "FunctionNode",
                    edge.get("dstId"), "FunctionNode", graphId, properties));
        }

        ArrayNode hasSceneEdges = Json.arr();
        Set<String> hasSceneSeen = new LinkedHashSet<>();
        ArrayNode hasTextEdges = Json.arr();
        for (JsonNode row : array(vectorRows)) {
            String key = JsonValues.jsString(row.get("leafRef")) + "\u0000" + JsonValues.jsString(row.get("sceneId"));
            if (!hasSceneSeen.contains(key)) {
                hasSceneSeen.add(key);
                hasSceneEdges.add(mountEdge("HAS_SCENE", row.get("leafRef"), "FunctionNode",
                        row.get("sceneId"), "Scene", graphId, null));
            }
            hasTextEdges.add(mountEdge("HAS_TEXT", row.get("sceneId"), "Scene",
                    row.get("textId"), "SceneText", graphId, null));
        }

        ObjectNode result = Json.obj();
        result.set("functionRows", functionRows);
        result.set("sceneRows", sceneRows);
        result.set("sceneTextRows", sceneTextRows);
        result.set("hasChildEdges", hasChildEdges);
        result.set("relationEdges", relationEdges);
        result.set("hasSceneEdges", hasSceneEdges);
        result.set("hasTextEdges", hasTextEdges);
        return result;
    }

    /** 横切关系 → HugeGraph 边 label（白名单，与 Neo4j 侧同源）。 */
    private static final Map<String, String> RELATION_LABELS = relationLabels();

    private static Map<String, String> relationLabels() {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("same_as", "SAME_AS");
        labels.put("confusable_with", "CONFUSABLE_WITH");
        return labels;
    }

    private static void pushFunction(ArrayNode target, Set<String> seen, JsonNode row,
                                     String nodeType, String graphId) {
        if (!JsonValues.isObject(row) || !JsonValues.truthy(row.get("cypherId"))) {
            return;
        }
        String cypherId = JsonValues.jsString(row.get("cypherId"));
        if (seen.contains(cypherId)) {
            return;
        }
        seen.add(cypherId);
        JsonNode properties0 = row.get("properties");
        ObjectNode properties = Json.obj();
        properties.put("graph_id", graphId);
        properties.put("biz_id", firstText(row.get("docId"), TextNode.valueOf(cypherId)));
        properties.put("node_type", nodeType);
        properties.put("name", firstText(row.get("name"), row.get("title")));
        properties.put("title", firstText(row.get("title"), row.get("name")));
        properties.put("node_role", firstText(row.get("node_role")));
        properties.put("func_id", firstText(row.get("func_id")));
        properties.put("menu", firstText(row.get("menu")));
        properties.set("scope_in", JsonValues.isArray(row.get("scope_in"))
                ? row.get("scope_in").deepCopy() : Json.arr());
        properties.set("navigation_terms", JsonValues.isArray(row.get("navigation_terms"))
                ? row.get("navigation_terms").deepCopy() : Json.arr());
        properties.put("description", firstText(row.get("description")));
        ObjectNode vertex = Json.obj();
        vertex.put("id", cypherId);
        vertex.put("label", "FunctionNode");
        vertex.set("properties", properties);
        target.add(vertex);
    }

    /** 组一条边载荷；{@code properties} 为 null 时按 {@code {graph_id}} 建。 */
    private static ObjectNode mountEdge(String label, JsonNode outV, String outVLabel,
                                        JsonNode inV, String inVLabel, String graphId, ObjectNode properties) {
        ObjectNode edge = Json.obj();
        edge.put("label", label);
        putDefined(edge, "outV", outV);
        edge.put("outVLabel", outVLabel);
        putDefined(edge, "inV", inV);
        edge.put("inVLabel", inVLabel);
        if (properties == null) {
            properties = Json.obj();
            properties.put("graph_id", graphId);
        }
        edge.set("properties", properties);
        return edge;
    }

    // ══════════════ collectCounts ══════════════

    /** 八个计数，键序即 Node 的对象字面量顺序。 */
    public static ObjectNode collectCounts(HugeGraphClient client, String graphId) {
        ObjectNode counts = Json.obj();
        Json.putNumber(counts, "functionNode", client.countVerticesByGraph("FunctionNode", graphId));
        Json.putNumber(counts, "scene", client.countVerticesByGraph("Scene", graphId));
        Json.putNumber(counts, "sceneText", client.countVerticesByGraph("SceneText", graphId));
        Json.putNumber(counts, "hasChild", client.countEdgesFromVertices("FunctionNode", "HAS_CHILD", graphId));
        Json.putNumber(counts, "sameAs", client.countEdgesFromVertices("FunctionNode", "SAME_AS", graphId));
        Json.putNumber(counts, "confusableWith",
                client.countEdgesFromVertices("FunctionNode", "CONFUSABLE_WITH", graphId));
        Json.putNumber(counts, "hasScene", client.countEdgesFromVertices("FunctionNode", "HAS_SCENE", graphId));
        Json.putNumber(counts, "hasText", client.countEdgesFromVertices("Scene", "HAS_TEXT", graphId));
        return counts;
    }

    // ══════════════ deployDocument ══════════════

    @Override
    public ObjectNode deployDocument(DeployRequest request) {
        JsonNode document = request.document();
        String graphId = orEmpty(request.graphId()).trim();
        if (graphId.isEmpty()) {
            throw error("HUGEGRAPH_GRAPH_ID_REQUIRED", "缺少 graphId");
        }
        ObjectNode steps = mergeSteps(request.steps());
        // 场景元数据挂在 Scene 顶点上：默认随向量导入开启；显式传入时以调用方为准
        if (!steps.has("sceneMeta")) {
            steps.put("sceneMeta", JsonValues.truthy(steps.get("vectors")));
        }
        if (!JsonValues.truthy(steps.get("vectors")) && !JsonValues.truthy(steps.get("tree"))) {
            throw error("HG_NOTHING_TO_DEPLOY", "steps.vectors 与 steps.tree 不能同时为 false");
        }
        if (JsonValues.truthy(steps.get("vectors")) && !JsonValues.truthy(steps.get("tree"))) {
            throw error("HG_TREE_REQUIRED_FOR_VECTORS",
                    "HugeGraph 通道暂不支持仅导入场景向量：必须同时导入树结构（steps.tree=true）");
        }
        if (JsonValues.truthy(steps.get("sceneMeta")) && !JsonValues.truthy(steps.get("vectors"))) {
            throw error("HG_SCENE_META_REQUIRES_VECTORS",
                    "HugeGraph 场景元数据依赖 Scene 顶点：需同时导入向量（steps.vectors=true）");
        }
        JsonNode target = request.target();
        HugeGraphClient client = request.client() != null ? request.client() : clientForTarget(target);
        DeployProgress onProgress = request.onProgress();
        long startedAt = clock.getAsLong();
        ObjectNode summary = Json.obj();
        JsonNode targetId = target.get("id");
        if (JsonValues.truthy(targetId)) {
            summary.put("targetId", JsonValues.jsString(targetId));
        } else {
            summary.putNull("targetId");
        }
        summary.put("backend", "hugegraph");
        Json.putNumber(summary, "durationMs", 0d);

        onProgress.onProgress("connecting", payload("url", client.url(), "graph", client.graph()));
        JsonNode version = client.versions();
        if (JsonValues.isObject(version) && JsonValues.truthy(version.get("versions"))) {
            summary.set("server", version.get("versions").deepCopy());
        } else {
            summary.putNull("server");
        }

        // ① schema：必须先于 cleaning（属性查询要求索引）
        onProgress.onProgress("schema", Json.obj());
        // 逻辑隔离：先清掉早期版本遗留的 (graph_id, biz_id) 复合索引。
        // HugeGraph 不允许同 base type 上前缀重复的二级索引，留着会让 schema 必需的
        // (graph_id) 单列索引创建失败（Repeated new index label ...）。
        summary.set("legacyIsolationIndexes", HugeGraphSchema.dropLegacyIsolationIndexes(client,
                event -> onProgress.onProgress("schema", event)));
        ObjectNode schemaResult = HugeGraphSchema.ensureSchema(client, Json.obj(),
                event -> onProgress.onProgress("schema", event));
        ObjectNode schema = Json.obj();
        schema.set("created", sizes(schemaResult.get("created")));
        schema.set("reused", sizes(schemaResult.get("reused")));
        schema.set("appended", sizes(schemaResult.get("appended")));
        Json.putNumber(schema, "tasks", array(schemaResult.get("tasks")).size());
        summary.set("schema", schema);

        // ② 预清理：按 graph_id 分批 drop，顶点级联边。
        // 增量模式跳过整库清理，改为「只删目标版本已不存在的顶点」（见下）
        JsonNode diff = request.diff();
        boolean incremental = "incremental".equals(request.mode()) && JsonValues.truthy(diff);
        // 编排层只在「全量素材都重新算过向量」时才把 embeddedAll 置 true；缺省仍按全量兼容旧调用方。
        // 非全量时绝不能整表重写：未重算的行没有 embedding，写进去会把库内旧向量覆盖成空。
        boolean embeddedAll = request.prebuilt() == null || !request.prebuilt().has("embeddedAll")
                || JsonValues.truthy(request.prebuilt().get("embeddedAll"));
        // 部署清单：增量前确认库内向量是否由当前模型生成；读不到/指纹变化 → 向量全量重写
        String targetKey = JsonValues.truthy(target.get("id")) ? JsonValues.jsString(target.get("id")) : "hg-remote";
        if (incremental) {
            ObjectNode fingerprint = DeployManifest.embeddingFingerprint(embeddingStatus());
            DeployManifest.ReadResult read = DeployManifest.readDeployManifest(
                    new DeployManifest.ReadArgs("hugegraph", graphId, targetKey, client, null,
                            manifestFile(request)));
            // 基线门禁：计数与上次成功部署不符 → 本轮降级全量（无清单时不降级）
            DeployManifest.Gate gate =
                    DeployManifest.evaluateBaselineGate(read, request.baselineCounts(), graphId);
            DeployManifest.Decision decision = DeployManifest.decideVectorRewrite(read, fingerprint);
            if (!gate.ok() && embeddedAll) {
                incremental = false;
                decision = new DeployManifest.Decision(true, "baseline_untrusted");
            } else if (!gate.ok()) {
                // 前置向量非全量：不能降级全量（会清库后用空向量重建），保持增量并只写待写行
                decision = new DeployManifest.Decision(false, "baseline_untrusted:prebuilt_partial");
            } else if (decision.rewriteAll() && !embeddedAll) {
                decision = new DeployManifest.Decision(false,
                        orNullText(decision.reason()) == null ? "prebuilt_partial"
                                : decision.reason() + ":prebuilt_partial");
            }
            com.graphbuilder.core.deploy.GraphDeployDiff.applyVectorRewrite(diff, decision);
            ObjectNode manifestSummary = Json.obj();
            manifestSummary.put("source", read.source());
            manifestSummary.put("reason", orNullText(read.reason()));
            manifestSummary.put("conflict", read.conflict());
            manifestSummary.put("rewriteAll", decision.rewriteAll());
            manifestSummary.put("rewriteReason", orNullText(decision.reason()));
            manifestSummary.put("previousKey", read.manifest() == null ? null
                    : JsonValues.jsString(read.manifest().path("embedding").get("key")));
            manifestSummary.put("currentKey", JsonValues.jsString(fingerprint.get("key")));
            ObjectNode gateSummary = Json.obj();
            gateSummary.put("ok", gate.ok());
            gateSummary.put("reason", orNullText(gate.reason()));
            gateSummary.set("counts", gate.counts() == null ? NullNode.getInstance() : gate.counts());
            gateSummary.set("expectedCounts",
                    gate.expectedCounts() == null ? NullNode.getInstance() : gate.expectedCounts());
            manifestSummary.set("gate", gateSummary);
            summary.set("manifest", manifestSummary);
            if (decision.rewriteAll()) {
                LOG.warn("向量将全量重写", AppLog.fields()
                        .put("graphId", graphId)
                        .put("target", targetKey)
                        .put("reason", orNullText(decision.reason()))
                        .put("previous", manifestSummary.get("previousKey"))
                        .put("current", JsonValues.jsString(fingerprint.get("key")))
                        .build());
            }
        }
        String contentMode = ContentCheck.contentMode(env);
        boolean clean = !isStrictFalse(request.clean());
        if (clean && !incremental) {
            onProgress.onProgress("cleaning", Json.obj());
            double cleanBatch = clampBatch(envInt("HUGEGRAPH_CLEAN_BATCH", 100d), 1000d);
            ObjectNode cleaned = Json.obj();
            for (String label : CLEAN_ORDER) {
                ObjectNode options = Json.obj();
                options.put("graphId", graphId);
                Json.putNumber(options, "batch", cleanBatch);
                ObjectNode dropped = client.dropVertices(label, options);
                cleaned.set(label, dropped);
                ObjectNode event = Json.obj();
                event.put("label", label);
                Json.putNumber(event, "dropped", number(dropped.get("dropped")));
                onProgress.onProgress("cleaning", event);
            }
            summary.set("cleaned", cleaned);
        }
        if (incremental) {
            // HugeGraph 的 batch 写是属性覆盖语义（不会自动清旧数据），所以消失的顶点必须显式删。
            // 顶点 id 由 graphId + func_id/docNodeId 派生，可直接按业务键 drop。
            onProgress.onProgress("cleaning", payload("mode", "incremental"));
            ArrayNode removedIds = stringArray(diff.path("nodes").get("removed"));
            // 漂移节点的旧顶点：业务键还在但顶点 id 变了（层级调整），必须按旧 id 精确删，
            // 否则库里会残留同一业务节点的两份。deleteBy 走 hasId，幂等。
            List<String> driftIds = new ArrayList<>();
            for (JsonNode drift : array(diff.get("nodeIdDrift"))) {
                JsonNode oldId = drift.get("oldId");
                if (JsonValues.truthy(oldId)) {
                    driftIds.add(JsonValues.jsString(oldId));
                }
            }
            ObjectNode dropped = Json.obj();
            Json.putNumber(dropped, "FunctionNode", 0d);
            Json.putNumber(dropped, "Scene", 0d);
            Json.putNumber(dropped, "SceneText", 0d);
            // 先删 SceneText / Scene（挂在功能节点下的下游），再删 FunctionNode，避免中间态引用悬空
            for (String label : CLEAN_ORDER) {
                ArrayNode ids = stringArray(diff.path("nodes").get("removed"));
                if ("FunctionNode".equals(label)) {
                    for (String drift : driftIds) {
                        ids.add(drift);
                    }
                }
                ObjectNode options = Json.obj();
                options.put("graphId", graphId);
                options.set("ids", ids);
                ObjectNode result = client.dropVerticesByIds(label, options, (done, total, batches) -> {
                    ObjectNode event = Json.obj();
                    event.put("mode", "incremental");
                    event.put("label", label);
                    Json.putNumber(event, "done", done);
                    Json.putNumber(event, "total", total);
                    onProgress.onProgress("cleaning", event);
                });
                Json.putNumber(dropped, label, number(result.get("dropped")));
            }
            ObjectNode cleaned = Json.obj();
            cleaned.put("mode", "incremental");
            cleaned.setAll(dropped);
            Json.putNumber(cleaned, "driftedNodes", driftIds.size());
            summary.set("cleaned", cleaned);
        }

        // ③ 行构建：树 + 向量三层（锚点 id 用树映射对齐）
        JsonNode tree = null;
        if (JsonValues.truthy(steps.get("tree"))) {
            JsonNode prebuiltTree = request.prebuilt() == null ? null : request.prebuilt().get("tree");
            tree = JsonValues.truthy(prebuiltTree)
                    ? prebuiltTree
                    : TreeRows.buildTreeRows(document, graphId, request.template()).toJson();
        }
        ArrayNode vectorRows = Json.arr();
        if (JsonValues.truthy(steps.get("vectors"))) {
            JsonNode embedded = request.prebuilt() == null ? null : request.prebuilt().get("embedded");
            if (!JsonValues.isArray(embedded) || embedded.size() == 0) {
                throw error("HG_EMBEDDING_MISSING", "缺少向量前置产物（prebuilt.embedded）");
            }
            JsonNode prebuiltRows = request.prebuilt().get("vectorRowsByAnchor");
            vectorRows = JsonValues.truthy(prebuiltRows)
                    ? array(prebuiltRows).deepCopy()
                    : TreeRows.buildVectorRowsWithAnchors(embedded, graphId, tree.get("cypherIdByDocId"));
        }

        boolean storeEmbedding = isStrictTrue(request.storeEmbedding())
                || "true".equals(orEmpty(env.get("HUGEGRAPH_STORE_EMBEDDING")));
        JsonNode sceneMeta = null;
        if (JsonValues.truthy(steps.get("sceneMeta"))) {
            JsonNode prebuiltMeta = request.prebuilt() == null ? null : request.prebuilt().get("sceneMeta");
            sceneMeta = JsonValues.truthy(prebuiltMeta)
                    ? prebuiltMeta
                    : TreeRows.buildSceneRows(document, graphId).toJson();
        }
        ObjectNode rows = buildHugeGraphRows(graphId, tree, vectorRows, storeEmbedding, sceneMeta);

        // ③.5 增量差分清理：Scene / SceneText 不随 FunctionNode 级联删除（HugeGraph 删点只删关系），
        // 旧版本场景与文本会以孤儿残留，闭合校验报「实际 > 期望」。按目标期望 id 全集清掉多余项。
        if (incremental) {
            Set<String> expectedScenes = idSet(array(rows.get("sceneRows")));
            Set<String> expectedTexts = idSet(array(rows.get("sceneTextRows")));
            ObjectNode prunedStale = Json.obj();
            // 先清文本再清场景，避免留下「场景已删、文本还在」的中间态
            Map<String, Set<String>> plan = new LinkedHashMap<>();
            plan.put("SceneText", expectedTexts);
            plan.put("Scene", expectedScenes);
            for (Map.Entry<String, Set<String>> entry : plan.entrySet()) {
                String label = entry.getKey();
                Set<String> expected = entry.getValue();
                if (expected.isEmpty()) {
                    Json.putNumber(prunedStale, label, 0);
                    continue;
                }
                List<String> stale = new ArrayList<>();
                for (String id : client.readVertexIds(label, graphId)) {
                    if (!expected.contains(id)) {
                        stale.add(id);
                    }
                }
                if (stale.isEmpty()) {
                    Json.putNumber(prunedStale, label, 0);
                    continue;
                }
                ObjectNode options = Json.obj();
                options.put("graphId", graphId);
                ArrayNode ids = Json.arr();
                stale.forEach(ids::add);
                options.set("ids", ids);
                ObjectNode result = client.dropVerticesByIds(label, options, (done, total, batches) -> {
                    ObjectNode event = Json.obj();
                    event.put("mode", "incremental");
                    event.put("label", label);
                    Json.putNumber(event, "done", done);
                    Json.putNumber(event, "total", total);
                    onProgress.onProgress("cleaning", event);
                });
                prunedStale.set(label, result.get("dropped"));
            }
            // Object.assign(summary.cleaned || {}, { prunedStale })
            JsonNode existingCleaned = summary.get("cleaned");
            ObjectNode cleaned = JsonValues.isObject(existingCleaned)
                    ? (ObjectNode) existingCleaned : Json.obj();
            cleaned.set("prunedStale", prunedStale);
            summary.set("cleaned", cleaned);
        }

        double batch = clampBatch(orDefault(request.batch(), 300d), MAX_BATCH);
        double vertexBatch = clampBatch(envInt("HUGEGRAPH_BATCH_VERTICES", batch), MAX_BATCH);
        double edgeBatch = clampBatch(envInt("HUGEGRAPH_BATCH_EDGES", batch), MAX_BATCH);
        double sceneTextBatch = storeEmbedding ? Math.min(vertexBatch, 50d) : vertexBatch;

        // ④ 顶点：FunctionNode → Scene → SceneText
        // 增量也全量重写这三类顶点（小表、属性覆盖写幂等）；只有 Milvus 里的向量按 diff 裁剪。
        // 节点跨层级移动时顶点 id 会变，只写 changed 节点会漏掉「业务键未变」的那部分；
        // SceneText 的 pk 也不含锚点 id，不整表重写会留下指向已删除锚点的旧 leaf_ref。
        ArrayNode functionRows = array(rows.get("functionRows")).deepCopy();
        ArrayNode sceneRows = array(rows.get("sceneRows")).deepCopy();
        ArrayNode sceneTextRows = array(rows.get("sceneTextRows")).deepCopy();
        // 场景元数据「先清后写」：属性覆盖写不会删掉目标版本已移除的字段（如删掉的别名），
        // 必须先按登记表（当前字段 + 已下线字段）清空，再由后面的 Scene 整表重写补齐。
        if (incremental && JsonValues.truthy(steps.get("sceneMeta")) && sceneMeta != null) {
            ArrayNode metaKeys = Json.arr();
            PropertyRegistry.sceneCleanupKeys("hugegraph").forEach(metaKeys::add);
            if (!metaKeys.isEmpty()) {
                client.dropVertexProperties("Scene", graphId, metaKeys);
            }
        }
        ObjectNode fnWrite = writeVertex(client, onProgress, "FunctionNode", functionRows, vertexBatch);
        ObjectNode sceneWrite = writeVertex(client, onProgress, "Scene", sceneRows, vertexBatch);
        ObjectNode sceneTextWrite = writeVertex(client, onProgress, "SceneText", sceneTextRows, sceneTextBatch);
        // 已下线属性清理：顶点是覆盖写，历史上写过、后来下线的属性不会自行消失
        List<String> deprecatedFnProps = PropertyRegistry.deprecatedKeys("hugegraph", "FunctionNode");
        if (incremental && !deprecatedFnProps.isEmpty()) {
            ArrayNode deprecated = Json.arr();
            deprecatedFnProps.forEach(deprecated::add);
            client.dropVertexProperties("FunctionNode", graphId, deprecated);
        }
        ObjectNode vertices = Json.obj();
        Json.putNumber(vertices, "functionNode", number(fnWrite.get("written")));
        Json.putNumber(vertices, "scene", number(sceneWrite.get("written")));
        Json.putNumber(vertices, "sceneText", number(sceneTextWrite.get("written")));
        summary.set("vertices", vertices);
        summary.put("mode", incremental ? "incremental" : "full");

        // ⑤ 边：HAS_CHILD → SAME_AS → CONFUSABLE_WITH → HAS_SCENE → HAS_TEXT
        ObjectNode childWrite;
        ObjectNode sameAsWrite;
        ObjectNode confusableWrite;
        // 增量：先清空这几类边再全量重写。
        // HugeGraph 的批量边只做幂等新增，不会删除「目标版本已没有」的旧边；
        // 树重构（re-parent / 类型变化）后旧父边与旧关系会残留（Node 实测 HAS_CHILD 2626/2266）。
        // 边表规模只有数千条，整表重写比逐条 diff 删除更稳、更简单。
        ObjectNode droppedEdges = Json.obj();
        if (incremental) {
            for (String label : DROPPABLE_EDGE_LABELS) {
                client.dropEdgesByLabel(label, graphId);
                droppedEdges.put(label, true);
            }
        }
        childWrite = writeEdge(client, onProgress, "HAS_CHILD", array(rows.get("hasChildEdges")), edgeBatch);
        ArrayNode sameAsRows = filterByLabel(rows.get("relationEdges"), "SAME_AS");
        ArrayNode confusableRows = filterByLabel(rows.get("relationEdges"), "CONFUSABLE_WITH");
        // 关系边带属性：增量已经整表清空过，只需逐条写（批量接口对属性不可靠）
        sameAsWrite = incremental
                ? replaceEdgeWithProps(client, onProgress, sameAsRows, "SAME_AS", true)
                : writeEdge(client, onProgress, "SAME_AS", sameAsRows, edgeBatch);
        confusableWrite = incremental
                ? replaceEdgeWithProps(client, onProgress, confusableRows, "CONFUSABLE_WITH", true)
                : writeEdge(client, onProgress, "CONFUSABLE_WITH", confusableRows, edgeBatch);
        // HAS_SCENE / HAS_TEXT 挂载边：增量下 Scene / FunctionNode / SceneText 顶点都已全量写过，
        // 两端引用必然存在，直接全量重写（HAS_SCENE 前面已整表清空，HAS_TEXT 批量写幂等）。
        ArrayNode sceneEdges = array(rows.get("hasSceneEdges")).deepCopy();
        ArrayNode textEdges = array(rows.get("hasTextEdges")).deepCopy();
        ObjectNode sceneEdgeWrite = writeEdge(client, onProgress, "HAS_SCENE", sceneEdges, edgeBatch);
        ObjectNode textEdgeWrite = writeEdge(client, onProgress, "HAS_TEXT", textEdges, edgeBatch);
        ObjectNode edgesSummary = Json.obj();
        Json.putNumber(edgesSummary, "hasChild", number(childWrite.get("written")));
        Json.putNumber(edgesSummary, "sameAs", number(sameAsWrite.get("written")));
        Json.putNumber(edgesSummary, "confusableWith", number(confusableWrite.get("written")));
        Json.putNumber(edgesSummary, "hasScene", number(sceneEdgeWrite.get("written")));
        Json.putNumber(edgesSummary, "hasText", number(textEdgeWrite.get("written")));
        edgesSummary.set("dropped", droppedEdges);
        summary.set("edges", edgesSummary);

        // ⑥ 向量：HugeGraph 无原生 ANN，必须由外部 vectorStore 承担
        if (JsonValues.truthy(steps.get("vectors"))) {
            VectorStore store = request.vectorStore();
            if (store == null || !store.external()) {
                throw error("HG_VECTOR_STORE_REQUIRED", "HugeGraph 通道的向量写入需要外部向量存储（如 Milvus）");
            }
            if (!incremental) {
                onProgress.onProgress("vectors", vectorEvent(store, 0d, vectorRows.size(), null));
            }
            // Node：const dim = (embeddingStatus() && embeddingStatus().dim) || 1024;
            double dim = 1024d;
            JsonNode dimStatus = embeddingStatus();
            if (JsonValues.truthy(dimStatus)) {
                dim = orDefault(number(dimStatus.get("dim")), 1024d);
            }
            ObjectNode ensureArgs = Json.obj();
            ensureArgs.put("graphId", graphId);
            Json.putNumber(ensureArgs, "dim", dim);
            ensureArgs.put("metric", "COSINE");
            store.ensure(ensureArgs);
            // 模型一致性自检（仅告警）：抽样外部向量库里已有的一条记录，用当前路由重算并比对。
            // 模型/端点切换会让新旧向量不可比，不阻断部署但需在日志中提示。
            if (embedding != null) {
                try {
                    ObjectNode sampleArgs = Json.obj();
                    sampleArgs.put("graphId", graphId);
                    JsonNode sample = store.sample(sampleArgs);
                    if (JsonValues.isObject(sample) && JsonValues.truthy(sample.get("text"))
                            && JsonValues.isArray(sample.get("embedding")) && sample.get("embedding").size() > 0) {
                        ObjectNode check = embedding.verifyEmbeddingConsistency(
                                JsonValues.jsString(sample.get("text")), sample.get("embedding"));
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
            } else {
                ObjectNode sampleArgs = Json.obj();
                sampleArgs.put("graphId", graphId);
                store.sample(sampleArgs);
            }
            // 增量：只 upsert 需要重算向量的行（added ∪ textChanged）；rewriteAll 时全量。
            // metaChanged 复用已有向量，标量差异交给下方 Milvus 对账阶段处理。
            ArrayNode vectorRowsToWrite = vectorRows;
            int vectorSkipped = 0;
            if (incremental) {
                Set<String> pending = com.graphbuilder.core.deploy.GraphDeployDiff.needEmbeddingKeys(diff);
                if (pending != null) {
                    vectorRowsToWrite = Json.arr();
                    for (JsonNode row : vectorRows) {
                        String key = com.graphbuilder.core.deploy.GraphDeployDiff
                                .materialKeyFromTextId(jsText(row.get("textId")));
                        if (key == null || key.isEmpty() || pending.contains(key)) {
                            vectorRowsToWrite.add(row);
                        }
                    }
                    vectorSkipped = vectorRows.size() - vectorRowsToWrite.size();
                }
                // 初始进度只在确实有写入时发：否则会先亮出 0/全量，随后没有任何批次更新，
                // 收口时被标成「完成」却停在 0/N（问题 3 的根因）。
                if (!vectorRowsToWrite.isEmpty()) {
                    onProgress.onProgress("vectors", vectorEvent(store, 0d, vectorRowsToWrite.size(), null));
                }
            }
            // 批大小走配置（MILVUS_UPSERT_BATCH）：写死 500 在远端 Milvus 上必超时，
            // 默认取 100 更稳（配合 store 内的 408 自动降半重试，双重保险）
            double milvusBatch = clampBatch(envInt("MILVUS_UPSERT_BATCH", 100d), 500d);
            JsonNode upsert;
            if (vectorRowsToWrite.size() > 0) {
                ObjectNode upsertArgs = Json.obj();
                upsertArgs.put("graphId", graphId);
                upsertArgs.set("rows", vectorRowsToWrite);
                Json.putNumber(upsertArgs, "batch", milvusBatch);
                upsert = store.upsert(upsertArgs, (done, total, batches, extra) ->
                        onProgress.onProgress("vectors", vectorEvent(store, done, total, null)));
            } else {
                upsert = Json.obj();
                Json.putNumber((ObjectNode) upsert, "upserted", 0d);
            }
            if (incremental) {
                // 汇总事件（summary:true）只带说明字段，不带 done/total——路由层会跳过进度累加；
                // 这样「本次没有需要写的向量」不会先亮 0/N 再被收口成完成。
                JsonNode diffVectors = diff == null ? null : diff.get("vectors");
                ObjectNode event = Json.obj();
                event.put("summary", true);
                event.put("provider", store.provider());
                Json.putNumber(event, "skipped", vectorSkipped);
                Json.putNumber(event, "pending", vectorRowsToWrite.size());
                Json.putNumber(event, "written", JsonValues.isObject(upsert)
                        ? number(upsert.get("upserted")) : 0d);
                event.put("rewriteAll", JsonValues.truthy(diffVectors)
                        && JsonValues.truthy(diffVectors.get("rewriteAll")));
                event.put("rewriteReason", JsonValues.truthy(diffVectors)
                        && JsonValues.truthy(diffVectors.get("rewriteReason"))
                        ? JsonValues.jsString(diffVectors.get("rewriteReason")) : null);
                onProgress.onProgress("vectors", event);
            }
            // Node 这一条事件只有 provider 一个键（没有 done/total），前端据此切到「清理陈旧向量」文案
            onProgress.onProgress("prune", payload("provider", store.provider()));
            // pruneStale 按「期望 pk 全集」做差分清理，增量下仍传全量 expectedPks：
            // 它只删「库里有但目标版本没有」的，正是增量该做的删除动作。
            ArrayNode expectedPks = Json.arr();
            for (JsonNode row : vectorRows) {
                putDefined(expectedPks, row.get("textId"));
            }
            ObjectNode pruneArgs = Json.obj();
            pruneArgs.put("graphId", graphId);
            pruneArgs.set("expectedPks", expectedPks);
            Json.putNumber(pruneArgs, "batch", 500d);
            JsonNode pruned = store.pruneStale(pruneArgs);
            // Milvus 标量对账（仅增量）：图库自愈后基线看到的是新值，文档 diff 发现不了
            // 向量库里的旧标量，必须直接读向量库逐 pk 比对后补写。
            JsonNode scalars = NullNode.getInstance();
            if (incremental && store.supports(VectorStore.CAP_RECONCILE_SCALARS)) {
                onProgress.onProgress("reconcile", payload("provider", store.provider()));
                try {
                    ObjectNode reconcileArgs = Json.obj();
                    reconcileArgs.put("graphId", graphId);
                    reconcileArgs.set("rows", vectorRows);
                    Json.putNumber(reconcileArgs, "batch", milvusBatch);
                    ObjectNode result = store.reconcileScalars(reconcileArgs);
                    scalars = result;
                    ObjectNode event = Json.obj();
                    event.put("provider", store.provider());
                    Json.putNumber(event, "done", number(result.get("checked")));
                    Json.putNumber(event, "total", number(result.get("checked")));
                    Json.putNumber(event, "repaired", number(result.get("repaired")));
                    onProgress.onProgress("reconcile", event);
                } catch (RuntimeException failure) {
                    // 对账失败不阻断部署：闭合校验会以最终状态判定，失败原因写入摘要便于排查
                    ObjectNode failed = Json.obj();
                    failed.put("error", failure.getMessage());
                    scalars = failed;
                    LOG.warn("Milvus 标量对账失败", AppLog.fields()
                            .put("graphId", graphId)
                            .put("error", failure.getMessage())
                            .build());
                }
            }
            double count = store.count(countArgs(graphId));
            ObjectNode vector = Json.obj();
            vector.put("provider", store.provider());
            Json.putNumber(vector, "expected", expectedPks.size());
            Json.putNumber(vector, "count", count);
            if (JsonValues.isObject(upsert) && upsert.has("upserted") && !upsert.get("upserted").isNull()) {
                Json.putNumber(vector, "upserted", number(upsert.get("upserted")));
            } else {
                vector.putNull("upserted");
            }
            if (JsonValues.truthy(pruned)) {
                vector.set("pruned", pruned.deepCopy());
            } else {
                vector.putNull("pruned");
            }
            Json.putNumber(vector, "pending",
                    incremental ? vectorRowsToWrite.size() : expectedPks.size());
            JsonNode diffVectors = diff == null ? null : diff.get("vectors");
            vector.put("rewriteAll", JsonValues.truthy(diffVectors)
                    && JsonValues.truthy(diffVectors.get("rewriteAll")));
            vector.put("rewriteReason", JsonValues.truthy(diffVectors)
                    && JsonValues.truthy(diffVectors.get("rewriteReason"))
                    ? JsonValues.jsString(diffVectors.get("rewriteReason")) : null);
            vector.set("scalars", scalars);
            summary.set("vector", vector);
        }

        // ⑦ 闭合校验（Neo4j / HugeGraph 共用 closure 契约）
        onProgress.onProgress("closure", Json.obj());
        ObjectNode counts = collectCounts(client, graphId);

        // 孤儿定义收紧：只豁免「期望的 ROOT 顶点 id」（来自树行），不再按 node_type=ROOT 豁免——
        // 错误节点若自带 ROOT 属性会被漏掉。无树产物时才退回属性反查。
        ArrayNode expectedRootIds = Json.arr();
        for (JsonNode row : tree == null ? Json.arr() : array(tree.get("treeRows"))) {
            JsonNode type = row.get("type");
            if (type != null && type.isTextual() && "ROOT".equals(type.textValue())
                    && JsonValues.truthy(row.get("cypherId"))) {
                expectedRootIds.add(JsonValues.jsString(row.get("cypherId")));
            }
        }
        ArrayNode rootIds = Json.arr();
        if (!expectedRootIds.isEmpty()) {
            rootIds.addAll(expectedRootIds);
        } else {
            for (JsonNode id : client.idsByProperty("FunctionNode", "node_type", "ROOT")) {
                if (JsonValues.jsString(id).startsWith(graphId + ":")) {
                    rootIds.add(JsonValues.jsString(id));
                }
            }
        }
        ArrayNode childIds = Json.arr();
        JsonNode childData = client.gremlin("g.V().hasLabel('FunctionNode').has('graph_id', "
                + Json.quote(graphId) + ").out('HAS_CHILD').id()");
        for (JsonNode id : array(childData)) {
            childIds.add(JsonValues.jsString(id));
        }
        ArrayNode functionIds = client.ids("FunctionNode", graphId);
        Set<String> functionIdSet = new LinkedHashSet<>();
        for (JsonNode id : functionIds) {
            functionIdSet.add(JsonValues.jsString(id));
        }
        ArrayNode orphans = computeOrphans(functionIds, rootIds, childIds);

        // 节点类型分布：与 Neo4j 的 ROOT/DOMAIN/CATEGORY/LEAF 保持一致
        ObjectNode byType = Json.obj();
        for (String type : DeployClosure.TREE_TYPES) {
            int matched = 0;
            for (JsonNode id : client.idsByProperty("FunctionNode", "node_type", type)) {
                if (JsonValues.jsString(id).startsWith(graphId + ":")) {
                    matched++;
                }
            }
            Json.putNumber(byType, type, matched);
        }

        ArrayNode leafRefs = Json.arr();
        leafRefs.addAll(client.values("Scene", "leaf_ref", graphId));
        leafRefs.addAll(client.values("SceneText", "leaf_ref", graphId));
        ArrayNode sceneRefs = client.values("SceneText", "scene_ref", graphId);
        ArrayNode missingLeafRefs = missingRefs(leafRefs, functionIdSet);
        Set<String> sceneIds = new LinkedHashSet<>();
        for (JsonNode id : client.ids("Scene", graphId)) {
            sceneIds.add(JsonValues.jsString(id));
        }
        ArrayNode missingSceneRefs = missingRefs(sceneRefs, sceneIds);
        Set<String> textSceneRefs = new LinkedHashSet<>();
        for (JsonNode ref : sceneRefs) {
            if (!isEmptyRef(ref)) {
                textSceneRefs.add(JsonValues.jsString(ref));
            }
        }
        int scenesWithoutText = 0;
        for (String sceneId : sceneIds) {
            if (!textSceneRefs.contains(sceneId)) {
                scenesWithoutText++;
            }
        }
        int emptyLeafRefs = countEmpty(leafRefs);
        int emptySceneRefs = countEmpty(sceneRefs);

        boolean doVectors = JsonValues.truthy(steps.get("vectors"));
        DeployClosure.Expected expected = DeployClosure.buildExpectedClosure(document, steps, tree, vectorRows,
                request.prebuilt() == null ? null : request.prebuilt().get("embedded"), sceneMeta, "hugegraph");
        ObjectNode actual = Json.obj();
        ObjectNode actualNodes = Json.obj();
        Json.putNumber(actualNodes, "total", number(counts.get("functionNode")));
        actualNodes.set("byType", byType);
        actual.set("nodes", actualNodes);
        ObjectNode actualVectors = Json.obj();
        Json.putNumber(actualVectors, "sceneText", number(counts.get("sceneText")));
        Json.putNumber(actualVectors, "scene", number(counts.get("scene")));
        Json.putNumber(actualVectors, "hasScene", number(counts.get("hasScene")));
        Json.putNumber(actualVectors, "hasText", number(counts.get("hasText")));
        actual.set("vectors", actualVectors);
        ObjectNode actualEdges = Json.obj();
        Json.putNumber(actualEdges, "hasChild", number(counts.get("hasChild")));
        Json.putNumber(actualEdges, "sameAs", number(counts.get("sameAs")));
        Json.putNumber(actualEdges, "confusableWith", number(counts.get("confusableWith")));
        actual.set("edges", actualEdges);
        Json.putNumber(actual, "orphans", orphans.size());
        actual.set("references", references(missingLeafRefs, emptyLeafRefs, missingSceneRefs,
                emptySceneRefs, scenesWithoutText));
        if (JsonValues.truthy(steps.get("vectors"))) {
            ObjectNode vectorActual = Json.obj();
            Json.putNumber(vectorActual, "count",
                    summary.has("vector") ? number(summary.path("vector").get("count")) : 0d);
            actual.set("vector", vectorActual);
        } else {
            actual.putNull("vector");
        }

        // 标题内容校验：计数对齐不代表标题正确（Neo4j 曾出现 19 条 Scene.title 为空/旧值）。
        // 顶点属性多重集比对即可发现「数量相同但值不同」，无需逐 id 对齐。
        ObjectNode actualTitles = Json.obj();
        if (number(counts.get("functionNode")) > 0) {
            actualTitles.set("node", nonEmpty(client.values("FunctionNode", "title", graphId)));
        }
        if (number(counts.get("scene")) > 0) {
            actualTitles.set("scene", nonEmpty(client.values("Scene", "title", graphId)));
        }
        actual.set("titles", actualTitles);
        // 内容级校验（灰度）：Scene 业务字段 + SceneText 文本
        // 哈希开启时复用同一次回读（字段为哈希白名单的超集），避免重复扫全表
        boolean hashOn = !"off".equals(DeployClosure.hashMode(env));
        boolean propsOn = !"off".equals(DeployClosure.propsMode(env));
        ArrayNode nodeRecords = null;
        ArrayNode sceneRecords = null;
        ArrayNode textRecords = null;
        if (hashOn || propsOn) {
            nodeRecords = JsonValues.truthy(steps.get("tree"))
                    ? readHashFields(client, "FunctionNode", graphId, propsOn) : Json.arr();
            sceneRecords = number(counts.get("scene")) > 0
                    ? readHashFields(client, "Scene", graphId, propsOn) : Json.arr();
            textRecords = number(counts.get("sceneText")) > 0
                    ? readHashFields(client, "SceneText", graphId, propsOn) : Json.arr();
        }
        if (!"skip".equals(contentMode)) {
            if (number(counts.get("scene")) > 0) {
                actual.set("sceneFields", sceneRecords != null ? sceneRecords
                        : client.readVertexFields("Scene", graphId,
                                stringArray("scene_type", "scene_index", "leaf_ref")));
            }
            if (number(counts.get("sceneText")) > 0) {
                // scene_ref 一并读回：HAS_TEXT 端点校验需要，避免再扫一遍顶点
                actual.set("texts", textRecords != null ? textRecords
                        : client.readVertexFields("SceneText", graphId, stringArray("text", "scene_ref")));
            }
        }
        // 边端点校验：一次读回挂载边与关系边（elementMap），供下面三项校验复用
        ArrayNode edgeElementMaps = client.readEdges(graphId,
                stringArray("HAS_SCENE", "HAS_TEXT", "HAS_CHILD", "SAME_AS", "CONFUSABLE_WITH"));
        ObjectNode actualReferences = (ObjectNode) actual.get("references");
        // HAS_SCENE：Scene.leaf_ref 指向的节点必须真的是挂载边的 OUT 端
        if (JsonValues.truthy(steps.get("vectors")) && number(counts.get("scene")) > 0) {
            Set<String> anchorPairs = edgePairsOf(edgeElementMaps, "HAS_SCENE");
            JsonNode anchorRows = JsonValues.truthy(actual.get("sceneFields"))
                    ? actual.get("sceneFields")
                    : client.readVertexFields("Scene", graphId, stringArray("leaf_ref"));
            int anchorBad = 0;
            for (JsonNode scene : array(anchorRows)) {
                String leafRef = scene.get("leaf_ref") == null || scene.get("leaf_ref").isNull()
                        ? "" : JsonValues.jsString(scene.get("leaf_ref"));
                if (!anchorPairs.contains(JsonValues.jsString(scene.get("id")) + '\u0000' + leafRef)) {
                    anchorBad += 1;
                }
            }
            Json.putNumber(actual, "hasSceneAnchorMismatch", anchorBad);
            Json.putNumber(actualReferences, "hasSceneAnchorMismatch", anchorBad);
        }
        // HAS_TEXT：SceneText.scene_ref 指向的 Scene 必须真的是挂载边的 OUT 端（文本是 IN 端）。
        // 只比 HAS_TEXT 总数时，一条错挂 + 一条漏挂会互相抵消。
        if (JsonValues.truthy(steps.get("vectors")) && number(counts.get("sceneText")) > 0) {
            Set<String> anchorPairs = edgePairsOf(edgeElementMaps, "HAS_TEXT");
            JsonNode textRows = JsonValues.truthy(actual.get("texts"))
                    ? actual.get("texts")
                    : client.readVertexFields("SceneText", graphId, stringArray("scene_ref"));
            int anchorBad = 0;
            for (JsonNode text : array(textRows)) {
                String sceneRef = text.get("scene_ref") == null || text.get("scene_ref").isNull()
                        ? "" : JsonValues.jsString(text.get("scene_ref"));
                if (!anchorPairs.contains(JsonValues.jsString(text.get("id")) + '\u0000' + sceneRef)) {
                    anchorBad += 1;
                }
            }
            Json.putNumber(actual, "hasTextAnchorMismatch", anchorBad);
            Json.putNumber(actualReferences, "hasTextAnchorMismatch", anchorBad);
            // 与 Neo4j 口径统一：空场景按「Scene 没有任何 HAS_TEXT 边」判定，
            // 而不是看 SceneText.scene_ref 属性（文本未挂边时属性口径会漏报）
            Set<String> scenesWithText = new LinkedHashSet<>();
            for (JsonNode edge : edgeElementMaps) {
                if (!"HAS_TEXT".equals(edgeLabel(edge))) {
                    continue;
                }
                String outId = outEndpoint(edge);
                if (!outId.isEmpty()) {
                    scenesWithText.add(outId);
                }
            }
            int withoutText = 0;
            for (String sceneId : sceneIds) {
                if (!scenesWithText.contains(sceneId)) {
                    withoutText += 1;
                }
            }
            Json.putNumber(actualReferences, "scenesWithoutText", withoutText);
        }
        // 关系/层级边端点身份（内容灰度）：数量相同但端点对调（A→B 变 B→A）时计数校验看不出来
        if (!"skip".equals(contentMode) && JsonValues.truthy(steps.get("tree"))) {
            ArrayNode actualEdgePairs = Json.arr();
            for (JsonNode edge : edgeElementMaps) {
                String label = edgeLabel(edge);
                if (!"HAS_CHILD".equals(label) && !"SAME_AS".equals(label) && !"CONFUSABLE_WITH".equals(label)) {
                    continue;
                }
                actualEdgePairs.add(label + "::" + outEndpoint(edge) + "::" + inEndpoint(edge));
            }
            actual.set("edgePairs", actualEdgePairs);
        }

        // 边属性闭合：按属性存在性计数（空值在写入端已剔除，存在即有效），
        // 与 Neo4j 侧口径一致——横切关系边从 FunctionNode 的 outE 侧统计
        ObjectNode expectedEdgeProps = tree == null || !JsonValues.isObject(tree.get("edgeProps"))
                ? Json.obj() : (ObjectNode) tree.get("edgeProps");
        if (expectedEdgeProps.size() > 0) {
            ObjectNode actualEdgeProps = Json.obj();
            for (String prop : JsonValues.jsObjectKeys(fieldNames(expectedEdgeProps))) {
                double count = 0d;
                for (String label : RELATION_LABELS.values()) {
                    count += client.countEdgesWithProperty("FunctionNode", label, prop, graphId);
                }
                Json.putNumber(actualEdgeProps, prop, count);
            }
            actual.set("edgeProps", actualEdgeProps);
            // Node 原文在此处写 summary.counts.edgeProps，但 summary.counts 要到下面才赋值——
            // 这条分支在 Node 里恒不生效，忠实保留（见 docs/03-parity-testing.md §7 #110）
            if (JsonValues.truthy(summary.get("counts"))) {
                ((ObjectNode) summary.get("counts")).set("edgeProps", expectedEdgeProps.deepCopy());
            }
        }

        // 场景元数据闭合：按属性存在性计数（空值在写入端已剔除，存在即有效）
        if (JsonValues.truthy(sceneMeta)) {
            ObjectNode actualFields = Json.obj();
            ArrayNode metaRows = array(sceneMeta.get("rows"));
            if (metaRows.size() > 0) {
                for (String prop : JsonValues.jsObjectKeys(fieldNames(sceneMeta.get("fields")))) {
                    Json.putNumber(actualFields, prop,
                            client.countVerticesWithProperty("Scene", prop, graphId));
                }
            }
            ObjectNode actualSceneMeta = Json.obj();
            Json.putNumber(actualSceneMeta, "scenes", number(counts.get("scene")));
            actualSceneMeta.set("fields", actualFields);
            actual.set("sceneMeta", actualSceneMeta);
            ObjectNode summarySceneMeta = Json.obj();
            Json.putNumber(summarySceneMeta, "scenes", metaRows.size());
            summarySceneMeta.set("fields", sceneMeta.get("fields").deepCopy());
            summarySceneMeta.set("unknownFields", array(sceneMeta.get("unknown")).deepCopy());
            summary.set("sceneMeta", summarySceneMeta);
        }

        // 逐 ID 内容哈希 + 多余属性：共用同一份 elementMap 回读
        DeployClosure.ActualSide side = DeployClosure.ActualSide.none();
        if (hashOn || propsOn) {
            ArrayNode edgeRecords = Json.arr();
            if (JsonValues.truthy(steps.get("tree"))) {
                for (JsonNode edge : edgeElementMaps) {
                    String type = edgeLabel(edge);
                    if (!HASHED_EDGE_LABELS.contains(type)) {
                        continue;
                    }
                    String outId = outEndpoint(edge);
                    String inId = inEndpoint(edge);
                    if (outId.isEmpty() || inId.isEmpty()) {
                        continue;
                    }
                    ObjectNode props = Json.obj();
                    for (String key : fieldNames(edge)) {
                        if (EDGE_STRUCTURAL_FIELDS.contains(key)) {
                            continue;
                        }
                        props.set(key, edge.get(key));
                    }
                    ObjectNode item = Json.obj();
                    item.put("key", type + "::" + outId + "::" + inId);
                    item.set("props", props);
                    edgeRecords.add(item);
                }
            }
            ObjectNode hashes = null;
            ObjectNode hashRecords = null;
            ObjectNode hashDigests = null;
            ObjectNode idSets = null;
            if (hashOn) {
                ClosureHash.Bundle hashed = ClosureHash.buildActualHashes("hugegraph",
                        nodeRecords == null ? Json.arr() : nodeRecords,
                        doVectors && sceneRecords != null ? sceneRecords : Json.arr(),
                        doVectors && textRecords != null ? textRecords : Json.arr(),
                        edgeRecords);
                hashes = hashed.hashes();
                hashRecords = hashed.records();
                hashDigests = hashed.digests();
                idSets = hashed.idSets();
            }
            ObjectNode propKeys = null;
            if (propsOn) {
                propKeys = Json.obj();
                propKeys.set("nodes", JsonValues.truthy(steps.get("tree")) ? keySetsOf(nodeRecords) : Json.obj());
                propKeys.set("scenes", doVectors ? keySetsOf(sceneRecords) : Json.obj());
                propKeys.set("texts", doVectors ? keySetsOf(textRecords) : Json.obj());
                ObjectNode edgeKeys = Json.obj();
                for (JsonNode item : edgeRecords) {
                    ArrayNode names = Json.arr();
                    fieldNames(item.get("props")).forEach(names::add);
                    edgeKeys.set(JsonValues.jsString(item.get("key")), names);
                }
                propKeys.set("edges", edgeKeys);
            }
            side = new DeployClosure.ActualSide(hashes, hashRecords, hashDigests, idSets, propKeys);
        }

        // 向量库闭合：直接读 Milvus 最终状态，不再依赖「文档 diff 是否看见」
        VectorStore closureStore = request.vectorStore();
        if (doVectors && closureStore != null
                && (!"off".equals(DeployClosure.vectorScalarsMode(env))
                        || !"off".equals(DeployClosure.vectorFreshnessMode(env)) || propsOn)) {
            double expectedDim = 0d;
            for (JsonNode row : vectorRows) {
                JsonNode rowEmbedding = row.get("embedding");
                if (JsonValues.isArray(rowEmbedding) && rowEmbedding.size() > 0) {
                    expectedDim = rowEmbedding.size();
                    break;
                }
            }
            ObjectNode verified = VectorClosure.verifyVectorStore(new VectorClosure.Args(
                    closureStore, graphId, vectorRows, expectedDim,
                    DeployClosure.vectorFreshnessMode(env), VectorClosure.DEFAULT_SAMPLE_SIZE));
            actual.set("vectorStore", verified == null ? NullNode.getInstance() : verified);
        }

        ObjectNode closure = DeployClosure.evaluateClosure(steps, expected, actual,
                new DeployClosure.Options(contentMode, DeployClosure.leafStrictMode(env),
                        // HugeGraph 没有 leaf_key，不参与该字段比较
                        stringArray("scene_type", "scene_index", "leaf_ref"),
                        DeployClosure.hashMode(env), DeployClosure.idSetMode(env),
                        DeployClosure.vectorScalarsMode(env), DeployClosure.vectorFreshnessMode(env),
                        DeployClosure.propsMode(env)),
                side);
        ObjectNode summaryCounts = Json.obj();
        summaryCounts.setAll(counts);
        Json.putNumber(summaryCounts, "orphan", orphans.size());
        summary.set("counts", summaryCounts);
        // 直接汇总实际采集口径：scenesWithoutText 已按边口径校准，端点异常仅在采集时出现
        summary.set("references", actualReferences.deepCopy());
        summary.set("closure", closure);
        if (JsonValues.isObject(summary.get("sceneMeta"))) {
            ObjectNode summarySceneMeta = (ObjectNode) summary.get("sceneMeta");
            summarySceneMeta.put("closed", JsonValues.truthy(closure.get("sceneMetaClosed")));
            ArrayNode unknown = array(summarySceneMeta.get("unknownFields"));
            if (unknown.size() > 0) {
                List<String> sample = new ArrayList<>();
                for (JsonNode item : unknown) {
                    if (sample.size() >= 5) {
                        break;
                    }
                    sample.add(jsText(item.get("block")) + "." + jsText(item.get("key")));
                }
                String warning = "未纳管的场景字段 " + unknown.size() + " 个（" + String.join(", ", sample)
                        + (unknown.size() > 5 ? " …" : "") + "），已跳过落库";
                array(closure.get("warnings")).add(warning);
                LOG.warn("场景元数据存在未纳管字段，已跳过落库", AppLog.fields()
                        .put("graphId", graphId)
                        .put("detail", warning)
                        .build());
                if ("true".equals(orEmpty(env.get("SCENE_META_STRICT")))) {
                    throw error("SCENE_META_UNKNOWN_FIELDS", "场景元数据存在未纳管字段: " + String.join(", ", sample),
                            summary).withSummary(summary);
                }
            }
        }
        if (!JsonValues.truthy(closure.get("ok"))) {
            List<String> failures = new ArrayList<>();
            for (JsonNode failure : array(closure.get("failures"))) {
                failures.add(JsonValues.jsString(failure));
            }
            throw error("HG_CLOSURE_FAILED", "HugeGraph 落库闭合失败: " + String.join(", ", failures), summary)
                    .withSummary(summary);
        }
        // 闭合通过才写清单（最近一次验证成功的状态）
        if (doVectors) {
            summary.set("manifestWrite", DeployManifest.persistManifest(
                    new DeployManifest.PersistArgs("hugegraph", graphId, targetKey, closure,
                            incremental ? "incremental" : "full", null, client, manifestFile(request),
                            embeddingStatus(), null, clock)).toJson());
        }

        Json.putNumber(summary, "durationMs", clock.getAsLong() - startedAt);
        onProgress.onProgress("done", summary);
        return summary;
    }

    /** 清理顺序：先删下游（SceneText / Scene）再删 FunctionNode，避免中间态引用悬空。 */
    private static final List<String> CLEAN_ORDER = List.of("SceneText", "Scene", "FunctionNode");

    // ── 写入助手 ──

    private static ObjectNode writeVertex(HugeGraphClient client, DeployProgress onProgress,
                                          String label, ArrayNode list, double batchSize) {
        if (list.isEmpty()) {
            return written(0d, 0d);
        }
        ObjectNode start = Json.obj();
        start.put("label", label);
        Json.putNumber(start, "done", 0d);
        Json.putNumber(start, "total", list.size());
        onProgress.onProgress("vertices", start);
        ObjectNode options = Json.obj();
        Json.putNumber(options, "batch", batchSize);
        return client.writeVertices(list, options, (done, total, batches) -> {
            ObjectNode event = Json.obj();
            event.put("label", label);
            Json.putNumber(event, "done", done);
            Json.putNumber(event, "total", total);
            onProgress.onProgress("vertices", event);
        });
    }

    private static ObjectNode writeEdge(HugeGraphClient client, DeployProgress onProgress,
                                        String label, ArrayNode list, double batchSize) {
        if (list.isEmpty()) {
            return written(0d, 0d);
        }
        ObjectNode start = Json.obj();
        start.put("label", label);
        Json.putNumber(start, "done", 0d);
        Json.putNumber(start, "total", list.size());
        onProgress.onProgress("edges", start);
        ObjectNode options = Json.obj();
        Json.putNumber(options, "batch", batchSize);
        return client.writeEdges(list, options, (done, total, batches) -> {
            ObjectNode event = Json.obj();
            event.put("label", label);
            Json.putNumber(event, "done", done);
            Json.putNumber(event, "total", total);
            onProgress.onProgress("edges", event);
        });
    }

    /**
     * 带业务属性的关系边写入。
     *
     * <p>HugeGraph 的批量边接口对已存在的同 {@code (label,outV,inV)} 边是幂等跳过、
     * <b>不覆盖属性</b>（Node 实测：把 {@code confusable_note} 写入一条已存在的边，读回仍为空），
     * 所以属性边必须逐条写。只处理有属性的关系边（HAS_CHILD 无属性，不受影响）。
     *
     * @param alreadyDropped 增量下这几类边已整表清空（{@link #DROPPABLE_EDGE_LABELS}），
     *                       无需再逐条 drop，也省掉那次 300ms 等待
     */
    private ObjectNode replaceEdgeWithProps(HugeGraphClient client, DeployProgress onProgress,
                                            ArrayNode list, String edgeLabel, boolean alreadyDropped) {
        if (list.isEmpty()) {
            return written(0d, 0d);
        }
        if (!alreadyDropped) {
            // 逐条 drop 更稳：union 里的 where 语义在部分 HugeGraph 版本上不生效
            for (JsonNode edge : list) {
                client.gremlin("g.V(" + Json.quote(jsText(edge.get("outV"))) + ").outE("
                        + Json.quote(edgeLabel) + ").where(inV().hasId("
                        + Json.quote(jsText(edge.get("inV"))) + ")).drop()");
            }
            if (sleeper != null) {
                sleeper.accept(300L);
            }
        }
        // 必须逐条走 POST /graph/edges：批量接口对边属性不可靠
        // （Node 实测 batch 返回成功，但 confusable_note 读回为空）
        double written = 0d;
        for (JsonNode edge : list) {
            client.writeEdgeOne(edge);
            written += 1d;
            ObjectNode event = Json.obj();
            event.put("label", edgeLabel + "(属性补写)");
            Json.putNumber(event, "done", written);
            Json.putNumber(event, "total", list.size());
            onProgress.onProgress("edges", event);
        }
        ObjectNode result = Json.obj();
        Json.putNumber(result, "written", written);
        Json.putNumber(result, "batches", list.size());
        return result;
    }

    private static ObjectNode written(double written, double batches) {
        ObjectNode result = Json.obj();
        Json.putNumber(result, "written", written);
        Json.putNumber(result, "batches", batches);
        return result;
    }

    private static ArrayNode filterByLabel(JsonNode list, String label) {
        ArrayNode result = Json.arr();
        for (JsonNode edge : array(list)) {
            if (label.equals(jsText(edge.get("label")))) {
                result.add(edge);
            }
        }
        return result;
    }

    private static Set<String> idSet(ArrayNode rows) {
        Set<String> ids = new LinkedHashSet<>();
        for (JsonNode row : rows) {
            ids.add(jsText(row.get("id")));
        }
        return ids;
    }

    // ── 闭合校验助手 ──

    /**
     * 孤儿 = 既不是期望 ROOT、也没有任何 HAS_CHILD 入边的 FunctionNode。
     *
     * <p>按「期望 ROOT id 集合」豁免，而不是按 {@code node_type=ROOT} 属性豁免，
     * 否则带错误 ROOT 属性的游离节点会被漏掉。
     *
     * <p>保留 {@code functionIds} 的原序且<b>不去重</b>（Node 侧是 {@code Array.filter}）。
     */
    public static ArrayNode computeOrphans(JsonNode functionIds, JsonNode expectedRootIds, JsonNode childIds) {
        Set<String> expectedRoots = stringSet(expectedRootIds);
        Set<String> children = stringSet(childIds);
        ArrayNode orphans = Json.arr();
        for (JsonNode id : functionIds == null ? Json.arr() : array(functionIds)) {
            String text = JsonValues.jsString(id);
            if (!expectedRoots.contains(text) && !children.contains(text)) {
                orphans.add(text);
            }
        }
        return orphans;
    }

    private static Set<String> stringSet(JsonNode values) {
        Set<String> set = new LinkedHashSet<>();
        for (JsonNode value : values == null ? Json.arr() : array(values)) {
            set.add(JsonValues.jsString(value));
        }
        return set;
    }

    /** {@code (list || []).map((v) => v == null ? '' : String(v)).filter(Boolean)}。 */
    private static ArrayNode nonEmpty(ArrayNode values) {
        ArrayNode out = Json.arr();
        for (JsonNode value : values == null ? Json.arr() : values) {
            String text = value == null || value.isNull() || value.isMissingNode() ? "" : JsonValues.jsString(value);
            if (!text.isEmpty()) {
                out.add(text);
            }
        }
        return out;
    }

    private static ArrayNode stringArray(String... values) {
        ArrayNode array = Json.arr();
        for (String value : values) {
            array.add(value);
        }
        return array;
    }

    /** {@code String(edge.label || edge.type).toUpperCase()}。 */
    private static String edgeLabel(JsonNode edge) {
        JsonNode label = JsonValues.truthy(edge.get("label")) ? edge.get("label") : edge.get("type");
        return JsonValues.jsString(label).toUpperCase(Locale.ROOT);
    }

    /** {@code endpointId(edge.OUT || edge.outV || edge.out)}。 */
    private static String outEndpoint(JsonNode edge) {
        return GraphServerBaseline.endpointId(firstTruthy(edge, "OUT", "outV", "out"));
    }

    /** {@code endpointId(edge.IN || edge.inV || edge.in)}。 */
    private static String inEndpoint(JsonNode edge) {
        return GraphServerBaseline.endpointId(firstTruthy(edge, "IN", "inV", "in"));
    }

    private static JsonNode firstTruthy(JsonNode owner, String... keys) {
        for (String key : keys) {
            JsonNode value = owner.get(key);
            if (JsonValues.truthy(value)) {
                return value;
            }
        }
        return null;
    }

    /**
     * 某一类边的「IN 端 → OUT 端」配对集合（{@code inId + '\u0000' + outId}）。
     *
     * <p>用不可见分隔符而不是 {@code "::"}：顶点 id 自身就含冒号，拼普通分隔符会撞车。
     */
    /** 参与逐 ID 哈希的关系边标签（场景锚定边 HAS_SCENE 不在内）。 */
    private static final Set<String> HASHED_EDGE_LABELS =
            new LinkedHashSet<>(List.of("HAS_CHILD", "SAME_AS", "CONFUSABLE_WITH"));

    /** elementMap 里属于「结构信息」的键：不算业务属性，因此不进哈希、也不算多余属性。 */
    private static final Set<String> EDGE_STRUCTURAL_FIELDS =
            new LinkedHashSet<>(List.of("id", "label", "type", "OUT", "IN", "outV", "inV"));

    /**
     * 按哈希白名单回读顶点字段；{@code withKeys} 为真时附带 {@code __propKeys}
     * （elementMap 的全部键），供多余属性检测使用。
     */
    private static ArrayNode readHashFields(HugeGraphClient client, String label, String graphId,
                                            boolean withKeys) {
        ArrayNode fields = Json.arr();
        ClosureHash.actualHashFields("hugegraph", label).forEach(fields::add);
        ObjectNode options = Json.obj();
        options.put("withKeys", withKeys);
        return client.readVertexFields(label, graphId, fields, options);
    }

    /** 顶点 id → {@code __propKeys}（缺失时给空数组）。 */
    private static ObjectNode keySetsOf(JsonNode rows) {
        ObjectNode out = Json.obj();
        for (JsonNode row : rows == null ? Json.arr() : rows) {
            JsonNode keys = row.get("__propKeys");
            out.set(JsonValues.jsString(row.get("id")), JsonValues.isArray(keys) ? keys : Json.arr());
        }
        return out;
    }

    /**
     * 部署清单的 L1 文件：调用方显式给了就用，否则按环境变量 {@code ORG_GRAPH_MANIFEST_PATH}
     * 解析，再回落 {@code <cwd>/data/deploy-manifests.json}。
     */
    private Path manifestFile(DeployRequest request) {
        return request.manifestPath() != null ? request.manifestPath() : DeployManifest.defaultManifestPath(env);
    }

    /** {@code x || null}：空串 / null 一律落 JSON null（摘要里这几个键恒存在）。 */
    private static String orNullText(String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    private static Set<String> edgePairsOf(ArrayNode edges, String label) {
        Set<String> pairs = new LinkedHashSet<>();
        for (JsonNode edge : edges == null ? Json.arr() : edges) {
            if (!label.equals(edgeLabel(edge))) {
                continue;
            }
            String outId = outEndpoint(edge);
            String inId = inEndpoint(edge);
            if (!outId.isEmpty() && !inId.isEmpty()) {
                pairs.add(inId + '\u0000' + outId);
            }
        }
        return pairs;
    }

    private static ObjectNode references(ArrayNode missingLeafRefs, int emptyLeafRefs,
                                         ArrayNode missingSceneRefs, int emptySceneRefs, int scenesWithoutText) {
        ObjectNode node = Json.obj();
        node.set("missingLeafRefs", missingLeafRefs.deepCopy());
        Json.putNumber(node, "emptyLeafRefs", emptyLeafRefs);
        node.set("missingSceneRefs", missingSceneRefs.deepCopy());
        Json.putNumber(node, "emptySceneRefs", emptySceneRefs);
        Json.putNumber(node, "scenesWithoutText", scenesWithoutText);
        return node;
    }

    private static ArrayNode missingRefs(ArrayNode refs, Set<String> knownIds) {
        ArrayNode result = Json.arr();
        Set<String> seen = new LinkedHashSet<>();
        for (JsonNode ref : refs) {
            if (isEmptyRef(ref)) {
                continue;
            }
            String text = JsonValues.jsString(ref);
            if (!knownIds.contains(text) && seen.add(text)) {
                result.add(ref.deepCopy());
            }
        }
        return result;
    }

    /** {@code String(value === undefined || value === null ? '' : value).trim() === ''} */
    private static boolean isEmptyRef(JsonNode value) {
        if (value == null || value.isMissingNode() || value.isNull()) {
            return true;
        }
        return JsonValues.jsString(value).trim().isEmpty();
    }

    private static int countEmpty(ArrayNode refs) {
        int total = 0;
        for (JsonNode ref : refs) {
            if (isEmptyRef(ref)) {
                total++;
            }
        }
        return total;
    }

    // ── JS 语义助手 ──

    /** {@code Object.assign({vectors:true, tree:true}, opts.steps)}。 */
    private static ObjectNode mergeSteps(JsonNode steps) {
        ObjectNode merged = Json.obj();
        merged.put("vectors", true);
        merged.put("tree", true);
        if (JsonValues.isObject(steps)) {
            merged.setAll((ObjectNode) steps);
        }
        return merged;
    }

    private static ObjectNode sizes(JsonNode grouped) {
        ObjectNode result = Json.obj();
        if (JsonValues.isObject(grouped)) {
            for (String kind : JsonValues.jsObjectKeys(fieldNames(grouped))) {
                Json.putNumber(result, kind, array(grouped.get(kind)).size());
            }
        }
        return result;
    }

    private static ObjectNode vectorEvent(VectorStore store, double done, double total, JsonNode extra) {
        ObjectNode event = Json.obj();
        event.put("provider", store.provider());
        Json.putNumber(event, "done", done);
        Json.putNumber(event, "total", total);
        return event;
    }

    private static ObjectNode countArgs(String graphId) {
        ObjectNode args = Json.obj();
        args.put("graphId", graphId);
        return args;
    }

    private static ObjectNode payload(String key, String value, String key2, String value2) {
        ObjectNode node = Json.obj();
        node.put(key, value);
        node.put(key2, value2);
        return node;
    }

    private static ObjectNode payload(String key, String value) {
        ObjectNode node = Json.obj();
        node.put(key, value);
        return node;
    }

    private static ArrayNode stringArray(JsonNode value) {
        ArrayNode result = Json.arr();
        for (JsonNode item : array(value)) {
            result.add(JsonValues.jsString(item));
        }
        return result;
    }

    private static void putDefined(ObjectNode target, String key, JsonNode value) {
        if (value == null || value.isMissingNode()) {
            return;
        }
        target.set(key, value.deepCopy());
    }

    private static void putDefined(ArrayNode target, JsonNode value) {
        if (value == null || value.isMissingNode()) {
            target.addNull();
            return;
        }
        target.add(value.deepCopy());
    }

    /** {@code a || b || …|| ''} 的字符串口径：取第一个 truthy 值的 {@code String()}。 */
    private static String firstText(JsonNode... values) {
        for (JsonNode value : values) {
            if (JsonValues.truthy(value)) {
                return JsonValues.jsString(value);
            }
        }
        return "";
    }

    private static String jsText(JsonNode value) {
        return value == null || value.isMissingNode() ? "" : JsonValues.jsString(value);
    }

    private static String textOrNull(JsonNode value) {
        return JsonValues.truthy(value) ? JsonValues.jsString(value) : "";
    }

    private static String firstNonEmpty(String... values) {
        for (String value : values) {
            if (value != null && !value.isEmpty()) {
                return value;
            }
        }
        return "";
    }

    /** 数组视图：非数组（含 null / 缺键）回落成一个新的空数组，绝不为 null。 */
    private static ArrayNode array(JsonNode value) {
        ArrayNode live = JsonValues.asArray(value);
        return live != null ? live : Json.arr();
    }

    private static List<String> fieldNames(JsonNode value) {
        List<String> names = new ArrayList<>();
        if (JsonValues.isObject(value)) {
            value.fieldNames().forEachRemaining(names::add);
        }
        return names;
    }

    private static double number(JsonNode value) {
        return value == null || value.isMissingNode() || value.isNull() ? 0d : value.asDouble();
    }

    private static double orDefault(double value, double fallback) {
        return Double.isNaN(value) || value == 0d ? fallback : value;
    }

    /** {@code Number(value) || fallback}（null / NaN / 0 一律回落到 fallback，负数照透）。 */
    private static double orDefault(Double value, double fallback) {
        return value == null || Double.isNaN(value) || value == 0d ? fallback : value;
    }

    /** {@code Number(process.env[name])}；{@code Number.isFinite(value) && value > 0} 才采纳。 */
    private double envInt(String name, double fallback) {
        String raw = env.get(name);
        double value = raw == null ? Double.NaN : JsonValues.jsNumber(TextNode.valueOf(raw));
        return Double.isFinite(value) && value > 0d ? value : fallback;
    }

    /** {@code Math.min(Math.max(1, Number(value) || 1), max)}。 */
    private static double clampBatch(Double value, double max) {
        double number = value == null || Double.isNaN(value) || value == 0d ? 1d : value;
        return Math.min(Math.max(1d, number), max);
    }

    private static boolean isStrictFalse(JsonNode value) {
        return value != null && value.isBoolean() && !value.booleanValue();
    }

    private static boolean isStrictTrue(JsonNode value) {
        return value != null && value.isBoolean() && value.booleanValue();
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String orDefaultText(String value, String fallback) {
        return value == null || value.isEmpty() ? fallback : value;
    }

    private static RemoteServiceException error(String code, String message) {
        return new RemoteServiceException(HugeGraphClient.ERROR_NAME, code, message);
    }

    private static RemoteServiceException error(String code, String message, JsonNode body) {
        return new RemoteServiceException(HugeGraphClient.ERROR_NAME, code, message, null, null, body);
    }
}
