package com.graphbuilder.core.deploy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.backend.DeployProgress;
import com.graphbuilder.core.backend.DeployRequest;
import com.graphbuilder.core.backend.GraphBackend;
import com.graphbuilder.core.backend.GraphBackends;
import com.graphbuilder.core.backend.TreeRows;
import com.graphbuilder.core.backend.VectorProgress;
import com.graphbuilder.core.backend.VectorStore;
import com.graphbuilder.core.http.RemoteServiceException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.logging.AppLog;
import com.graphbuilder.core.logging.AppLogger;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.source.SceneMaterials;
import com.graphbuilder.core.vector.MilvusLexiconStore;
import com.graphbuilder.core.vector.VectorStores;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 图谱一键部署编排层：发布版本 JSON → 多目标（Neo4j / HugeGraph + Milvus）。
 *
 * <p>移植自 {@code tools/graph-deployer.js} 的编排半边（{@code resolveDeployDocument} /
 * {@code buildPrebuiltVectorRows} / {@code deployDocumentToTarget} / {@code deployGraph}）。
 * 目标解析那半边（{@code DEPLOY_TARGET_META / targetFromEnv / availableTargets /
 * deployTargetsInfo}）在 {@code server} 侧的 {@code DeployTargets}——它要读配置，
 * 而 {@code core} 刻意不碰 Spring 与环境变量。
 *
 * <p>本类只负责四件事，与 Node 的模块注释一一对应：
 * <ol>
 *   <li>解析发布版本（{@link #resolveDeployDocument}）；</li>
 *   <li>素材收集 + 向量化（多目标共用一次）；</li>
 *   <li>按 {@code target.backend} / {@code target.vector.provider} 解析后端与向量存储；</li>
 *   <li>分发到各后端并聚合结果 / 进度。</li>
 * </ol>
 *
 * <p><b>进度事件就是契约</b>：{@code onProgress} 收到的对象形状（{@code type:'embedding'} 的
 * {@code status/done/total/materials}，{@code type:'target'} 的 {@code target/status/phase/data/
 * error/summary}）被 {@code server} 侧的进度状态机逐键消费，键序也进 golden，改一处前端进度条就错乱。
 *
 * <p>同步返回而不是 {@code CompletableFuture}：Node 侧是 async 函数，但 Java 的调用方
 * （{@code DeployService.runDeployJob}）本来就在后台线程里跑，再套一层 future 只会把
 * 「事件回调所在线程」搞成两回事。异常一律 {@link RemoteServiceException}，
 * message 与 Node 的裸 {@code new Error(msg)} 逐字一致。
 */
public final class GraphDeployer {

    /** {@code deployGraph} 的默认批量（Node: {@code Number(opts.batch) || 300}）。 */
    public static final double DEFAULT_BATCH = 300d;

    /** 批量下限（Node: {@code Math.max(1, ...)}）。 */
    public static final double MIN_BATCH = 1d;

    /** 增量比对时节点上不参与比对的键：场景语义在素材层比，还原端只能给占位符。 */
    public static final List<String> DIFF_IGNORE_KEYS = List.of("scenes");

    /** Node 的 {@code createLogger('deployer')}：编排层的开始 / 素材 / 向量化 / 每目标 / 收尾五组日志。 */
    private static final AppLogger LOG = AppLog.createLogger("deployer");

    private final Path dataDir;
    private final GraphBackends backends;
    private final VectorStores vectorStores;
    private final SceneMaterials.Embedder embedder;
    private final Runnable diskCacheFlush;

    /**
     * @param dataDir        Node 的 {@code DATA_DIR}（{@code <repo>/data}）；{@code resolveDeployDocument}
     *                       按 {@code <dataDir>/graphs/org/custom/<assetId>} 定位版本文件
     * @param backends       图后端注册表（内建 neo4j / hugegraph + 宿主自定义）
     * @param vectorStores   向量存储注册表
     * @param embedder       向量化入口（生产侧接 {@code EmbeddingService::embedTexts}）
     * @param diskCacheFlush Node 的 {@code flushDiskCache()}；向量化结束后把磁盘缓存落盘。可为 null
     */
    public GraphDeployer(Path dataDir, GraphBackends backends, VectorStores vectorStores,
                         SceneMaterials.Embedder embedder, Runnable diskCacheFlush) {
        this.dataDir = dataDir;
        this.backends = backends;
        this.vectorStores = vectorStores;
        this.embedder = embedder;
        this.diskCacheFlush = diskCacheFlush == null ? () -> {
        } : diskCacheFlush;
    }

    // ── resolveDeployDocument ──

    /**
     * {@code resolveDeployDocument({assetId, source})} 的返回值。
     *
     * @param document {@code payload.nodes ? payload : payload.document}——历史上存过两种包裹形态
     * @param source   {@code 'draft'} 或 {@code 'active'}
     * @param version  {@code 'draft'}、显式版本名，或 {@code manifest.active_version}
     */
    public record ResolvedDocument(JsonNode document, String source, String version) {

        /** Node 侧返回值的 JSON 形态（键序即对象字面量顺序）。 */
        public ObjectNode toJson() {
            ObjectNode node = Json.obj();
            node.set("document", document == null ? NullNode.getInstance() : document);
            node.put("source", source);
            node.put("version", version);
            return node;
        }
    }

    /**
     * 解析待部署的版本文件（CLI 场景；路由侧用自身 manifest 逻辑后直接传 document）。
     *
     * <p>{@code source} 支持 {@code draft} / {@code active}，或显式版本名（如 {@code org-graph-v1}）。
     * <b>manifest 读不到不抛</b>——按「没有 active 版本」处理并回落到草稿，这与路由侧
     * {@code loadManifest} 的严格口径刻意不同（CLI 允许在没发布过的资产上直接部署草稿）。
     *
     * @param dataDir 数据根目录（Node 的 {@code DATA_DIR}）
     * @param assetId 资产 id
     * @param source  {@code null} / 空串按 {@code 'active'} 处理
     */
    public static ResolvedDocument resolveDeployDocument(Path dataDir, String assetId, String source) {
        Path baseDir = dataDir.resolve("graphs").resolve("org").resolve("custom")
                .resolve(assetId == null ? "undefined" : assetId);
        JsonNode manifest = readJsonOrNull(baseDir.resolve("org-graph-manifest.json"));
        String activeFile = null;
        if (JsonValues.truthy(manifest == null ? null : manifest.get("active_version"))
                && JsonValues.truthy(manifest.get("versions"))) {
            JsonNode active = manifest.get("active_version");
            JsonNode entry = findVersion(manifest.get("versions"), active);
            activeFile = entry == null ? null : textOrNull(entry.get("file"));
        }
        String explicitVersion = source != null && !source.isEmpty()
                && !"draft".equals(source) && !"active".equals(source) ? source : null;
        if (explicitVersion != null) {
            JsonNode versions = manifest == null ? null : manifest.get("versions");
            JsonNode entry = findVersion(versions, Json.mapper().getNodeFactory().textNode(explicitVersion));
            String file = entry == null ? null : textOrNull(entry.get("file"));
            if (entry == null || file == null || file.isEmpty()) {
                throw error("版本不存在: " + (assetId == null ? "undefined" : assetId) + "@" + explicitVersion);
            }
            Path path = baseDir.resolve(file);
            if (!Files.exists(path)) {
                throw error("源文件不存在: " + path);
            }
            JsonNode payload = readJson(path);
            return new ResolvedDocument(unwrap(payload), "active", explicitVersion);
        }
        boolean isDraft = "draft".equals(source) || activeFile == null || activeFile.isEmpty();
        Path sourceFile = isDraft
                ? baseDir.resolve("drafts").resolve("org-graph-draft.json")
                : baseDir.resolve(activeFile);
        if (!Files.exists(sourceFile)) {
            throw error("源文件不存在: " + sourceFile);
        }
        JsonNode payload = readJson(sourceFile);
        String version = isDraft ? "draft" : JsonValues.jsString(manifest.get("active_version"));
        return new ResolvedDocument(unwrap(payload), isDraft ? "draft" : "active", version);
    }

    /** {@code payload.nodes ? payload : payload.document}。 */
    private static JsonNode unwrap(JsonNode payload) {
        return JsonValues.truthy(payload == null ? null : payload.get("nodes"))
                ? payload : (payload == null ? null : payload.get("document"));
    }

    private static JsonNode findVersion(JsonNode versions, JsonNode version) {
        if (!JsonValues.isArray(versions)) {
            return null;
        }
        for (JsonNode entry : versions) {
            if (entry != null && JsonValues.jsString(entry.get("version")).equals(JsonValues.jsString(version))) {
                return entry;
            }
        }
        return null;
    }

    private static String textOrNull(JsonNode value) {
        return value != null && value.isTextual() ? value.textValue() : null;
    }

    private static JsonNode readJsonOrNull(Path path) {
        try {
            return readJson(path);
        } catch (RuntimeException error) {
            return null;
        }
    }

    private static JsonNode readJson(Path path) {
        return Json.read(path);
    }

    // ── 行构建 ──

    /**
     * 向量行构建：有树产物时用 {@code docNodeId → 顶点 id} 映射对齐锚点，否则退回按 leafKey 拼 id。
     * 两个图后端共用同一份行（Neo4j 与 HugeGraph 拓扑必须一致）。
     *
     * @param tree {@link TreeRows#buildTreeRows} 的产物；null 表示 {@code steps.tree} 关着
     */
    public static ArrayNode buildPrebuiltVectorRows(JsonNode embedded, String graphId, TreeRows.TreeResult tree) {
        return tree != null
                ? TreeRows.buildVectorRowsWithAnchors(embedded, graphId, tree.cypherIdByDocId())
                : TreeRows.buildVectorRows(embedded, graphId);
    }

    // ── deployDocumentToTarget ──

    /**
     * 单目标部署：解析后端与向量存储后分发。
     *
     * <p>{@code opts} 的键与后端契约一致（{@code document / graphId / target / batch / steps /
     * prebuilt / clean / diff / mode / template}）。Node 侧是
     * {@code backend.deployDocument(Object.assign({}, opts, {backend, vectorStore}))}——
     * 即 opts 原样透传再补两个活对象；Java 侧翻成 {@link DeployRequest}。
     *
     * <p>{@code resolveBackend} / {@code resolveVectorStore} 的失败（未知后端 / 未知向量存储）
     * 在这里抛出，由 {@link #deployGraph} 的逐目标 try/catch 收成该目标的 failed 结果——
     * 一个目标配错不会拖垮另一个目标。
     */
    public ObjectNode deployDocumentToTarget(JsonNode opts, DeployProgress onProgress) {
        JsonNode target = opts == null ? null : opts.get("target");
        GraphBackend backend = backends.resolveBackend(target);
        VectorStore vectorStore = vectorStores.resolveVectorStore(target);
        DeployRequest.Builder builder = DeployRequest.builder()
                .document(opts.get("document"))
                .graphId(JsonValues.jsString(opts.get("graphId")))
                .target(target)
                .steps(opts.get("steps"))
                .prebuilt(opts.get("prebuilt"))
                .vectorStore(vectorStore)
                .onProgress(onProgress)
                .clean(opts.get("clean"))
                .diff(opts.get("diff"))
                .template(opts.get("template"))
                .baselineCounts(opts.get("baselineCounts"))
                .mode(JsonValues.jsString(opts.get("mode")));
        JsonNode batch = opts.get("batch");
        if (batch != null && !batch.isMissingNode()) {
            builder.batch(JsonValues.jsNumber(batch));
        }
        JsonNode manifestPath = opts.get("manifestPath");
        if (JsonValues.truthy(manifestPath)) {
            builder.manifestPath(java.nio.file.Paths.get(JsonValues.jsString(manifestPath)));
        }
        ObjectNode summary = backend.deployDocument(builder.build());
        // 词表同步放在「图 + 主 collection」部署成功之后：图库失败就不写词表，
        // 避免出现「图库是旧版、词表是新版」的错配（docs/07-milvus-keyword-recall.md §5.1）。
        syncLexicon(opts, target, summary, onProgress);
        return summary;
    }

    /**
     * 关键词词表同步（docs/07-milvus-keyword-recall.md §5.1 ~ §5.4）。
     *
     * <p>⚠ <b>R2</b>：接线点在这里（编排层）而不是 {@code HugeGraphBackend} 里，
     * 因此图后端是 neo4j 时词表照写；⚠ <b>R1</b>：入参只有 {@code opts} 里的内存产物
     * （{@code document} + {@code prebuilt.sceneMeta.rows} + {@code prebuilt.tree.cypherIdByDocId}），
     * 全程不向图库发任何请求。
     *
     * <p>跳过时（{@code provider != milvus}，或宿主自定义了 {@code milvus} 实现）
     * <b>不在摘要里写 {@code lexicon} 键</b>：跳过是常态，多一个键就会动既有部署结果的键序契约。
     *
     * <p>失败处置（U-4）：异常<b>原样上抛</b>，由 {@link #deployGraph} 的逐目标 try/catch 收成
     * 该 target 的 {@code failed}——静默吞错正是要避免的既存缺陷。
     */
    private void syncLexicon(JsonNode opts, JsonNode target, ObjectNode summary, DeployProgress onProgress) {
        MilvusLexiconStore store = vectorStores.resolveLexiconStore(target);
        if (store == null) {
            return;
        }
        try {
            String graphId = JsonValues.jsString(opts.get("graphId"));
            JsonNode document = opts.get("document");
            JsonNode prebuilt = JsonValues.orObject(opts.get("prebuilt"));
            JsonNode sceneMeta = prebuilt.get("sceneMeta");
            JsonNode rows = JsonValues.isArray(sceneMeta == null ? null : sceneMeta.get("rows"))
                    ? sceneMeta.get("rows") : null;
            if (rows == null && JsonValues.isObject(document)) {
                // R3：词表不依赖 steps.sceneMeta —— 缺席时自行重建，纯图结构部署也能收敛
                rows = TreeRows.buildSceneRows(document, graphId).rows();
            }
            ObjectNode args = Json.obj();
            args.put("graphId", graphId);
            args.set("document", document == null || document.isMissingNode() ? NullNode.getInstance() : document);
            args.set("sceneMetaRows", rows == null ? NullNode.getInstance() : rows);
            JsonNode tree = prebuilt.get("tree");
            args.set("cypherIdByDocId", tree == null || tree.get("cypherIdByDocId") == null
                    ? NullNode.getInstance() : tree.get("cypherIdByDocId"));

            DeployProgress emit = DeployProgress.orNoop(onProgress);
            // 复用既有 vectors 阶段发事件：DeployStepPlan 的键序即前端渲染契约，
            // 新增阶段名会被追加到末尾、打乱进度条顺序（§5.4）。
            VectorProgress progress = (done, total, batches, extra) -> {
                ObjectNode payload = Json.obj();
                payload.put("provider", MilvusLexiconStore.PROVIDER);
                Json.putNumber(payload, "done", done);
                Json.putNumber(payload, "total", total);
                emit.onProgress("vectors", payload);
            };
            LOG.info("同步关键词词表", AppLog.fields()
                    .put("graphId", graphId)
                    .put("collection", store.collection())
                    .build());
            summary.set("lexicon", store.sync(args, progress));
        } finally {
            store.close();
        }
    }

    // ── deployGraph ──

    /**
     * 编排：素材收集 / 向量化一次 → 多目标依次导入。
     *
     * @param opts       {@code {document} 或 {assetId, source}} 二选一，另含
     *                   {@code graphId / targets / batch / steps / template / mode / clean /
     *                   baseDocuments / baseMaterialsByTarget / baseSources}
     * @param onProgress 进度事件回调；null 等价于 Node 的 {@code () => {}}
     * @return {@code {graphId, results, failed, failures}}
     */
    public ObjectNode deployGraph(JsonNode opts, Consumer<ObjectNode> onProgress) {
        return deployGraph(opts, onProgress, null);
    }

    /**
     * 带「每目标连接前刷新地址」钩子的重载。
     *
     * @param refreshTargetUri Node 的 {@code opts.refreshTargetUri}；null 等价于「没传这个键」
     */
    public ObjectNode deployGraph(JsonNode opts, Consumer<ObjectNode> onProgress,
                                  TargetUriRefresher refreshTargetUri) {
        ObjectNode options = JsonValues.isObject(opts) ? (ObjectNode) opts : Json.obj();
        Consumer<ObjectNode> progress = onProgress == null ? event -> {
        } : onProgress;

        // Object.assign({vectors:true, tree:true}, opts.steps)
        ObjectNode steps = Json.obj();
        steps.put("vectors", true);
        steps.put("tree", true);
        JsonNode stepsOption = options.get("steps");
        if (JsonValues.isObject(stepsOption)) {
            stepsOption.fields().forEachRemaining(entry -> steps.set(entry.getKey(), entry.getValue().deepCopy()));
        }
        // 场景元数据依赖 Scene 节点：默认随向量导入开启；显式传入时以调用方为准。
        // Node 的判据是 `=== undefined`（键不存在），因此 JSON null 不算「没传」。
        if (!steps.has("sceneMeta")) {
            steps.put("sceneMeta", JsonValues.truthy(steps.get("vectors")));
        }

        JsonNode document = options.get("document");
        ResolvedDocument resolved = null;
        if (!JsonValues.truthy(document)) {
            String source = JsonValues.truthy(options.get("source"))
                    ? JsonValues.jsString(options.get("source")) : "active";
            resolved = resolveDeployDocument(dataDir, jsStringOrUndefined(options.get("assetId")), source);
            document = resolved.document();
        }

        String graphId = firstTruthy(options.get("graphId"), options.get("assetId")).trim();
        if (graphId.isEmpty()) {
            throw error("缺少 graphId");
        }
        // 目标可用性：Neo4j 用 uri，HugeGraph 用 url，P4 扩展可用 graph.url
        List<JsonNode> targets = filterTargets(options.get("targets"));
        if (targets.isEmpty()) {
            throw error("无可用的部署目标");
        }
        double batch = resolveBatch(options.get("batch"));
        AppLogger.Timer timer = LOG.timer();
        List<String> backends = new ArrayList<>();
        for (JsonNode target : targets) {
            backends.add(orText(target.get("id"), "?") + ":" + orText(target.get("backend"), "neo4j"));
        }
        LOG.info("部署编排开始", AppLog.fields()
                .put("graphId", graphId)
                .put("mode", orText(options.get("mode"), "full"))
                .list("backends", backends)
                .put("nodes", (long) arraySize(document.get("nodes")))
                .put("edges", (long) arraySize(document.get("edges")))
                .put("batch", batch)
                .build());

        // 前置产物：多目标共用（素材收集 + 向量化 + 行构建只做一次）。
        // 树要最先建：它的 docNodeId→cypherId 映射是 diff 把「文档边键」翻译成「顶点边键」的依据。
        ObjectNode prebuilt = Json.obj();
        TreeRows.TreeResult tree = null;
        if (JsonValues.truthy(steps.get("tree"))) {
            tree = TreeRows.buildTreeRows(document, graphId, options.get("template"));
            prebuilt.set("tree", tree.toJson());
        }

        // 目标素材必须早于 diff 收集：diff 靠 targetMaterials 建立「目标侧 pk → 文案」全集，
        // 缺了它 vectors.added / changed 恒为空，增量会把全部 SceneText 判成「无需写入」而一条不写
        // （闭合校验于是报 SceneText=0/N、空场景=N）。收集一次，向量化阶段直接复用，避免重复解析。
        JsonNode sceneMaterials = null;
        JsonNode sceneStats = null;
        if (JsonValues.truthy(steps.get("vectors"))) {
            ObjectNode collectedMaterials = SceneMaterials.collectSceneMaterials(document);
            JsonNode materials = collectedMaterials.get("materials");
            if (materials == null || materials.size() == 0) {
                throw error("该文档没有可向量化的场景素材（无 LEAF.scenes）");
            }
            sceneMaterials = materials;
            sceneStats = collectedMaterials.get("stats");
            LOG.info("部署素材收集完成", AppLog.fields()
                    .put("graphId", graphId)
                    .put("materials", (long) sceneMaterials.size())
                    .put("stats", sceneStats)
                    .build());
        }

        boolean incremental = "incremental".equals(textOrNull(options.get("mode")));
        JsonNode baseDocuments = orEmptyObject(options.get("baseDocuments"));
        JsonNode baseMaterialsByTarget = orEmptyObject(options.get("baseMaterialsByTarget"));
        JsonNode baseSources = orEmptyObject(options.get("baseSources"));
        Map<String, JsonNode> diffs = new LinkedHashMap<>();
        // 有目标没有基线时会退回全量：此时向量必须全量重算，不能按 other targets 的差异裁剪。
        boolean hasFullTarget = false;
        if (incremental) {
            // 每个 target 的基线可能不同，逐目标算差异；无基线的目标退回全量（并明确告知）
            for (JsonNode target : targets) {
                String targetId = JsonValues.jsString(target.get("id"));
                JsonNode baseDoc = baseDocuments.get(targetId);
                if (!JsonValues.truthy(baseDoc)) {
                    hasFullTarget = true;
                    ObjectNode fullFallback = Json.obj();
                    fullFallback.put("mode", "full");
                    fullFallback.put("reason", "该目标无部署基线，本次按全量执行");
                    progress.accept(targetEvent(targetId, phaseData("diff", fullFallback)));
                    continue;
                }
                Map<String, String> cypherIdByDocId = tree == null ? null : tree.cypherIdByDocId();
                // 基线自己的 id 映射：用于检测「业务键未变但顶点 id 变了」的漂移节点。
                // 必须单独构建——目标映射里没有基线节点的 docNodeId，拿它查恒为空。
                Map<String, String> cypherIdByBaseDocId = tree == null ? null
                        : TreeRows.buildTreeRows(baseDoc, graphId, options.get("template")).cypherIdByDocId();
                ObjectNode diff = GraphDeployDiff.diffDocuments(baseDoc, document,
                        new GraphDeployDiff.Options(baseMaterialsByTarget.get(targetId), sceneMaterials,
                                cypherIdByDocId, cypherIdByBaseDocId, DIFF_IGNORE_KEYS));
                String baselineSource = JsonValues.truthy(baseSources.get(targetId))
                        ? JsonValues.jsString(baseSources.get(targetId)) : "server";
                diff.put("baselineSource", baselineSource);
                diffs.put(targetId, diff);

                ObjectNode payload = Json.obj();
                payload.put("mode", "incremental");
                payload.put("baselineSource", baselineSource);
                JsonNode summary = diff.get("summary");
                if (JsonValues.isObject(summary)) {
                    summary.fields().forEachRemaining(entry -> payload.set(entry.getKey(), entry.getValue().deepCopy()));
                }
                progress.accept(targetEvent(targetId, phaseData("diff", payload)));
            }
        }

        if (JsonValues.truthy(steps.get("sceneMeta"))) {
            prebuilt.set("sceneMeta", TreeRows.buildSceneRows(document, graphId).toJson());
        }
        if (JsonValues.truthy(steps.get("vectors"))) {
            JsonNode materials = sceneMaterials;
            int total = materials == null ? 0 : materials.size();
            // 增量只重算 added ∪ textChanged 的向量；metaChanged 复用旧向量（标量由对账阶段补）。
            // 但「全量目标」或部署清单要求整表重写（fullVectorRewrite）时必须全量，
            // 否则后端 rewriteAll 会把没有 embedding 的行写空。
            boolean forceFull = JsonValues.truthy(options.get("fullVectorRewrite")) || hasFullTarget;
            Set<String> embeddingKeys = null;
            if (incremental && !forceFull) {
                Set<String> union = new LinkedHashSet<>();
                for (JsonNode diff : diffs.values()) {
                    Set<String> keys = GraphDeployDiff.needEmbeddingKeys(diff);
                    if (keys == null) {
                        union = null;
                        break;
                    }
                    union.addAll(keys);
                }
                embeddingKeys = union;
            }

            List<GraphDeployDiff.MaterialKey> allKeys = GraphDeployDiff.materialKeys(materials);
            ArrayNode subset = Json.arr();
            List<GraphDeployDiff.MaterialKey> subsetKeys = new ArrayList<>();
            for (int index = 0; index < total; index++) {
                if (embeddingKeys != null && !embeddingKeys.contains(allKeys.get(index).key())) {
                    continue;
                }
                subset.add(materials.get(index));
                subsetKeys.add(allKeys.get(index));
            }
            int pending = subset.size();

            int[] requestedSeen = {0};
            SceneMaterials.VectorizeResult vectorized = null;
            if (pending == 0) {
                // 没有需要重算的向量：直接收口为 done（0/0），前端据此展示「已跳过」。
                progress.accept(embeddingEvent("done", 0, 0, total, 0, 0));
            } else {
                progress.accept(embeddingEvent("running", 0, pending, total, pending, 0));
                AppLogger.Timer embedTimer = LOG.timer();
                vectorized = SceneMaterials.vectorizeMaterials(subset, embedder,
                        (done, requested) -> {
                            requestedSeen[0] = (int) requested;
                            progress.accept(embeddingEvent("running", done, pending, total, pending,
                                    requestedSeen[0]));
                        });
                diskCacheFlush.run();
                if (vectorized.failed() != 0) {
                    embedTimer.error("部署向量化失败，中止导入", AppLog.fields()
                            .put("graphId", graphId)
                            .put("materials", (long) total)
                            .put("pending", (long) pending)
                            .put("failed", (long) vectorized.failed())
                            .build());
                    // 与发布链路（降级为 degraded、可补跑脚本）不同：部署要直接写库，且闭合校验要求
                    // SceneText 数 === embedded 数；半量导入会让线上图谱长期处于不一致状态，故任何失败立即中止。
                    throw error("向量化失败 " + vectorized.failed() + " 条，中止导入");
                }
                embedTimer.info("部署向量化完成", AppLog.fields()
                        .put("graphId", graphId)
                        .put("materials", (long) total)
                        .put("pending", (long) pending)
                        .put("embedded", (long) vectorized.embedded().size())
                        .put("cacheHits", (long) Math.max(0, pending - requestedSeen[0]))
                        .build());
                if (vectorized.embedded().size() != pending) {
                    throw error("向量化不闭合: " + vectorized.embedded().size() + "/" + pending);
                }
                progress.accept(embeddingEvent("done", pending, pending, total, pending, requestedSeen[0]));
            }

            // 合并回全量素材：prune 期望全集、闭合 sceneText 计数、维度检测都依赖全量行；
            // 未重算的行没有 embedding，闭合抽样会跳过它们（VectorClosure.pickVectorSamples）。
            Map<String, JsonNode> embeddingByKey = new HashMap<>();
            if (vectorized != null) {
                for (int index = 0; index < vectorized.embedded().size(); index++) {
                    JsonNode embedding = vectorized.embedded().get(index).get("embedding");
                    if (embedding != null && !embedding.isNull()) {
                        embeddingByKey.put(subsetKeys.get(index).key(), embedding);
                    }
                }
            }
            ArrayNode mergedEmbedded = Json.arr();
            for (int index = 0; index < total; index++) {
                ObjectNode row = (ObjectNode) materials.get(index).deepCopy();
                JsonNode embedding = embeddingByKey.get(allKeys.get(index).key());
                if (embedding != null) {
                    row.set("embedding", embedding.deepCopy());
                }
                mergedEmbedded.add(row);
            }
            prebuilt.set("embedded", mergedEmbedded);
            // 供后端判断能否整表重写：只有全量都带向量时才允许 rewriteAll 覆盖所有行。
            prebuilt.put("embeddedAll", embeddingKeys == null);
            prebuilt.set("stats", sceneStats);
            prebuilt.set("vectorRows", buildPrebuiltVectorRows(mergedEmbedded, graphId, tree));
        }

        ObjectNode results = Json.obj();
        List<String> failures = new ArrayList<>();
        for (JsonNode target : targets) {
            String targetId = JsonValues.jsString(target.get("id"));
            String targetBackend = JsonValues.truthy(target.get("backend"))
                    ? JsonValues.jsString(target.get("backend")) : "neo4j";
            AppLogger.Timer targetTimer = LOG.timer();
            DeployProgress emit = (phase, payload) -> {
                // Node: data || {} —— null / undefined / 空串 / 0 都回落成空对象（数组也是 object）
                ObjectNode fallback = Json.obj();
                progress.accept(targetEvent(targetId, phaseData(phase,
                        JsonValues.truthy(payload) && (payload.isObject() || payload.isArray())
                                ? (ObjectNode) (payload.isObject() ? payload : arrayToObject(payload))
                                : fallback)));
            };
            ObjectNode connecting = Json.obj();
            connecting.put("type", "target");
            connecting.put("target", targetId);
            connecting.put("status", "running");
            connecting.put("phase", "connecting");
            progress.accept(connecting);
            try {
                // 连接前刷新地址：前面的向量化可能耗时数分钟，入口处解析的隧道地址此刻可能已失效
                if (refreshTargetUri != null) {
                    refreshTargetUri.refresh((ObjectNode) target);
                }
                ObjectNode request = Json.obj();
                request.set("document", document == null ? NullNode.getInstance() : document);
                request.put("graphId", graphId);
                request.set("target", target);
                Json.putNumber(request, "batch", batch);
                request.set("steps", steps);
                request.set("prebuilt", prebuilt);
                if (options.has("clean")) {
                    request.set("clean", options.get("clean"));
                }
                JsonNode diff = diffs.get(targetId);
                request.set("diff", diff == null ? NullNode.getInstance() : diff);
                request.put("mode", diff != null ? "incremental" : "full");
                // 基线计数：后端读清单后做可信度门禁，不符则本轮降级全量
                JsonNode baseCounts = JsonValues.truthy(options.get("baseCountsByTarget"))
                        ? options.get("baseCountsByTarget").get(targetId) : null;
                request.set("baselineCounts", JsonValues.truthy(baseCounts) ? baseCounts : NullNode.getInstance());
                // 刻意不转发 template：Node 的入参字面量里没有这个键（`opts.template` 只用于
                // 上面的 buildTreeRows），后端只在 prebuilt.tree 缺席时才回落去读它，
                // 因此转发反而会让 steps.tree=false 的部署多出一份 Node 侧不存在的模板裁剪。
                ObjectNode summary = deployDocumentToTarget(request, emit);
                if (!JsonValues.truthy(summary.get("backend"))) {
                    String fallback = JsonValues.truthy(target.get("backend"))
                            ? JsonValues.jsString(target.get("backend")) : "neo4j";
                    summary.put("backend", fallback);
                }
                ObjectNode ok = Json.obj();
                ok.put("status", "ok");
                ok.set("summary", summary);
                results.set(targetId, ok);
                targetTimer.info("部署目标成功", AppLog.fields()
                        .put("graphId", graphId)
                        .put("target", targetId)
                        .put("backend", targetBackend)
                        .put("mode", diffs.get(targetId) != null ? "incremental" : "full")
                        .build());

                ObjectNode event = Json.obj();
                event.put("type", "target");
                event.put("target", targetId);
                event.put("status", "ok");
                event.set("summary", summary);
                progress.accept(event);
            } catch (RuntimeException failure) {
                JsonNode summary = failure instanceof RemoteServiceException remote
                        ? remote.summaryOrBody() : null;
                String message = failure.getMessage();
                ObjectNode failed = Json.obj();
                failed.put("status", "failed");
                failed.put("error", message);
                failed.set("summary", summary == null ? NullNode.getInstance() : summary);
                results.set(targetId, failed);
                failures.add(targetId);
                targetTimer.error("部署目标失败", AppLog.fields()
                        .put("graphId", graphId)
                        .put("target", targetId)
                        .put("backend", targetBackend)
                        .put("mode", diffs.get(targetId) != null ? "incremental" : "full")
                        .error("error", failure)
                        .build());

                ObjectNode event = Json.obj();
                event.put("type", "target");
                event.put("target", targetId);
                event.put("status", "failed");
                event.put("error", message);
                event.set("summary", summary == null ? NullNode.getInstance() : summary);
                progress.accept(event);
            }
        }

        if (!failures.isEmpty()) {
            timer.error("部署编排结束（存在失败目标）", AppLog.fields()
                    .put("graphId", graphId)
                    .list("failures", failures)
                    .build());
        } else {
            List<String> done = new ArrayList<>();
            results.fieldNames().forEachRemaining(done::add);
            timer.info("部署编排完成", AppLog.fields()
                    .put("graphId", graphId)
                    .list("targets", done)
                    .build());
        }
        ObjectNode result = Json.obj();
        result.put("graphId", graphId);
        result.set("results", results);
        result.put("failed", !failures.isEmpty());
        ArrayNode failureList = Json.arr();
        failures.forEach(failureList::add);
        result.set("failures", failureList);
        return result;
    }

    // ── 事件构造 ──

    /**
     * {@code type:'embedding'} 事件。
     *
     * @param done      embedding API 已完成的条数
     * @param total     本轮需要重算的素材条数（{@code pending}；不再用全量素材数冒充）
     * @param materials 全量素材条数（用于展示「本图谱共 N 条场景文本」）
     * @param pending   本轮需要重算的条数（{@code total} 同值，保留独立字段便于前端明确语义）
     * @param requested 实际发往 embedding 服务的条数（缓存未命中的部分）
     */
    private static ObjectNode embeddingEvent(String status, double done, double total, int materials,
                                             int pending, int requested) {
        ObjectNode event = Json.obj();
        event.put("type", "embedding");
        event.put("status", status);
        Json.putNumber(event, "done", done);
        Json.putNumber(event, "total", total);
        event.put("materials", materials);
        event.put("pending", pending);
        event.put("requested", requested);
        event.put("cacheHits", Math.max(0, pending - requested));
        return event;
    }

    private static ObjectNode targetEvent(String targetId, ObjectNode payload) {
        ObjectNode event = Json.obj();
        event.put("type", "target");
        event.put("target", targetId);
        event.setAll(payload);
        return event;
    }

    private static ObjectNode phaseData(String phase, ObjectNode payload) {
        ObjectNode event = Json.obj();
        event.put("phase", phase);
        event.set("data", payload);
        return event;
    }

    /** {@code Object.assign({}, arr)}：数组的自有可枚举属性就是下标键，与 Node 同口径。 */
    private static ObjectNode arrayToObject(JsonNode array) {
        ObjectNode node = Json.obj();
        for (int index = 0; index < array.size(); index += 1) {
            node.set(String.valueOf(index), array.get(index));
        }
        return node;
    }

    // ── JS 语义小工具 ──

    /** {@code (opts.targets || []).filter(t => t && (t.uri || t.url || (t.graph && t.graph.url)))}。 */
    static List<JsonNode> filterTargets(JsonNode targets) {
        List<JsonNode> result = new ArrayList<>();
        if (!JsonValues.isArray(targets)) {
            return result;
        }
        for (JsonNode target : targets) {
            if (!JsonValues.truthy(target)) {
                continue;
            }
            boolean reachable = JsonValues.truthy(target.get("uri")) || JsonValues.truthy(target.get("url"));
            if (!reachable) {
                JsonNode graph = target.get("graph");
                reachable = JsonValues.isObject(graph) && JsonValues.truthy(graph.get("url"));
            }
            if (reachable) {
                result.add(target);
            }
        }
        return result;
    }

    /** {@code Math.max(1, Number(opts.batch) || 300)}：0 / NaN 回落默认，负数被下限夹到 1。 */
    static double resolveBatch(JsonNode batch) {
        double raw = JsonValues.jsNumber(batch);
        double value = raw == 0d || Double.isNaN(raw) ? DEFAULT_BATCH : raw;
        return Math.max(MIN_BATCH, value);
    }

    /** {@code (value || []).length}：缺失 / null / 非数组都算 0。 */
    private static int arraySize(JsonNode value) {
        return JsonValues.isArray(value) ? value.size() : 0;
    }

    /** {@code String(node || fallback)}：假值（缺失 / null / 空串 / 0）回落。 */
    private static String orText(JsonNode value, String fallback) {
        return JsonValues.truthy(value) ? JsonValues.jsString(value) : fallback;
    }

    /** {@code String(a || b || '')}。 */
    private static String firstTruthy(JsonNode... values) {
        for (JsonNode value : values) {
            if (JsonValues.truthy(value)) {
                return JsonValues.jsString(value);
            }
        }
        return "";
    }

    /** {@code opts.assetId}：缺失时 Node 拼出字面量 {@code "undefined"}（模板插值口径）。 */
    private static String jsStringOrUndefined(JsonNode value) {
        return value == null || value.isMissingNode() ? null : JsonValues.jsString(value);
    }

    private static JsonNode orEmptyObject(JsonNode value) {
        return JsonValues.isObject(value) ? value : Json.obj();
    }

    private static RemoteServiceException error(String message) {
        return new RemoteServiceException("Error", null, message);
    }

    /**
     * Node 的 {@code opts.refreshTargetUri(target)}：每个目标<b>连接前</b>刷新一次连接地址。
     *
     * <p>为什么需要：部署先跑向量化（分钟级），入口处解析出来的 SSH 隧道监听地址可能已经因为
     * keepalive 超时被静默断开。这里按需重建，重建失败就让该目标直接失败，而不是空连一个
     * 没人监听的本地端口（ECONNREFUSED）。
     *
     * <p>回调直接改 {@code target} 上的 {@code uri} 键（Node 侧写的是 {@code t.uri = ...}）。
     */
    @FunctionalInterface
    public interface TargetUriRefresher {

        void refresh(ObjectNode target);
    }
}
