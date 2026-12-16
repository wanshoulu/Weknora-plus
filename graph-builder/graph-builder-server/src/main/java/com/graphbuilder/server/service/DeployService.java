package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.backend.ContentCheck;
import com.graphbuilder.core.backend.DeployManifest;
import com.graphbuilder.core.backend.TreeRows;
import com.graphbuilder.core.deploy.GraphDeployDiff;
import com.graphbuilder.core.embedding.EmbeddingService;
import com.graphbuilder.core.error.ErrorCodes;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.json.Timestamps;
import com.graphbuilder.core.logging.AppLog;
import com.graphbuilder.core.logging.AppLogger;
import com.graphbuilder.core.source.SceneMaterials;
import com.graphbuilder.server.config.GraphBuilderProperties;
import com.graphbuilder.server.store.AssetDefinition;
import com.graphbuilder.server.store.AssetRegistryStore;
import com.graphbuilder.server.store.AssetStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;

/**
 * 部署编排服务：目标解析、写路径编排、进度状态机与增量预演。
 *
 * <p>对应 Node 侧 {@code tools/graph-deployer.js} 的目标层与 {@code routes/org-graph.js} 的
 * {@code GET /deploy-targets}、{@code POST /deploy-graph}、{@code GET /deploy-preview}、
 * {@code GET /deploy-progress} 四个路由分支，以及 {@code runDeployJob} /
 * {@code applyTargetStep} / {@code initDeploySteps} 三个模块级函数。
 *
 * <p><b>同步返回、后台收敛</b>：{@code POST /deploy-graph} 立即回 {@code {status:'started', deployId}}，
 * 真正的「素材向量化 → 逐目标导入」在 {@link #jobExecutor} 上跑，进度写进
 * {@link DeployProgressRegistry}（内存态）供前端轮询。Node 侧是同一个形状
 * （{@code deployGraph(...).then(...)} 不 await），Java 用线程池代替微任务队列。
 *
 * <p><b>时钟与随机数都是注入的</b>：{@code deployId} 由 {@code Date.now().toString(36)} 与
 * {@code Math.random().toString(36)} 拼成，{@code startedAt / updatedAt / durationMs} 与审计里的
 * {@code at} 也都取自时钟。对拍要求这些值可复算，所以三个来源全部走 {@link LongSupplier} /
 * {@link DoubleSupplier}，生产装配是 {@code System::currentTimeMillis} 与 {@code Math::random}。
 */
@Service
public class DeployService {

    /**
     * 向量化服务：只被 {@code /deploy-preview} 用来算部署清单指纹（provider/model/dim/apiStyle）。
     * 可为 null（测试与只读半边的装配），此时按「未配置路由」的空状态计算。
     */
    private EmbeddingService embedding;

    /**
     * 未注入 {@code EmbeddingService} 时的兜底（只用于取默认路由的状态，从不发起请求）。
     * 空 env + 空缓存路径 ⇒ {@code embeddingStatus()} 是纯读，可安全共享一个实例。
     */
    private static final EmbeddingService UNCONFIGURED_EMBEDDING =
            new EmbeddingService(null, Map.of(), null, null);

    /** Node 的 {@code createLogger('org-graph')}：路由层与部署作业共用同一个模块名。 */
    private static final AppLogger LOG = AppLog.createLogger("org-graph");

    /** {@code GET /deploy-preview} 的 {@code note}（三段字符串拼接，逐字对齐 Node）。 */
    static final String PREVIEW_NOTE = "增量与全量都由你显式选择；系统不会自动切换。"
            + "增量固定回读服务器实际数据作为基线，能发现库里被手工改过或装过别的版本的情况；"
            + "读不到基线时按全量执行。";

    /** 读不到服务器基线时的 {@code hint}（逐字对齐 Node）。 */
    static final String NO_BASELINE_HINT =
            "服务器上读不到该 graph_id 的数据（库为空或连接失败）；增量没有对比起点，只能走全量";

    /** {@code ORG_GRAPH_DEPLOY_BASELINE_UNAVAILABLE} 的文案前缀（逐字对齐 Node）。 */
    static final String BASELINE_UNAVAILABLE_PREFIX = "增量同步缺少基线，已中止（不会自动降级为全量）：";

    /** {@code ORG_GRAPH_DEPLOY_BASELINE_UNAVAILABLE} 的文案后缀（逐字对齐 Node）。 */
    static final String BASELINE_UNAVAILABLE_SUFFIX = "。请先修复连接后重试，或显式改用全量模式。";

    /** 目标读不到基线时的逐目标明细（逐字对齐 Node）。 */
    static final String NO_BASELINE_DETAIL = "服务器上读不到该 graph_id 的数据";

    /** {@code ORG_GRAPH_DEPLOY_NO_TARGET} 的文案（逐字对齐 Node）。 */
    static final String NO_TARGET_MESSAGE = "所选部署目标均未配置连接（Neo4j 需 NEO4J_DEPLOY_URL 或 NEO4J_SSH_*；"
            + "HugeGraph/Milvus 需 HUGEGRAPH_DEPLOY_URL / MILVUS_URL 或对应 SSH_* 隧道配置）";

    private static final String MODE_FULL = "full";
    private static final String MODE_INCREMENTAL = "incremental";
    private static final String BASELINE_LABEL = "服务器实际数据";
    private static final String DEFAULT_TARGETS = "remote,hg-remote";

    private final GraphBuilderProperties properties;
    private final AssetRegistryStore registry;
    private final AssetStore assetStore;
    private final DeployTargets targets;
    private final DeployProgressRegistry progress;
    private final SshTunnels tunnels;
    private final ServerBaselineReader baselineReader;
    private final DeployOrchestrator orchestrator;
    private final LongSupplier clock;
    private final DoubleSupplier random;
    private final Executor jobExecutor;

    /**
     * 生产装配。{@code DeployTargets} / {@link DeployProgressRegistry} 是 Bean，
     * 其余三个可空的协作者（隧道、基线回读、编排器）缺失时相关能力按 Node 语义降级：
     * 隧道为 null → 502；基线回读为 null → 按「无基线」走全量。
     */
    @Autowired
    public DeployService(GraphBuilderProperties properties, AssetRegistryStore registry, AssetStore assetStore,
                         DeployTargets targets, SshTunnels tunnels, ServerBaselineReader baselineReader,
                         DeployOrchestrator orchestrator,
                         EmbeddingService embedding) {
        this(properties, registry, assetStore, targets, new DeployProgressRegistry(), tunnels,
                baselineReader, orchestrator, System::currentTimeMillis, Math::random, defaultExecutor());
        this.embedding = embedding;
    }

    /**
     * 不带 {@code EmbeddingService} 的装配（{@code /deploy-preview} 的清单指纹按空 env 计算，
     * 即 Node 侧 {@code embeddingStatus()} 在没有密钥时的产物：默认路由仍在，只是 {@code enabled=false}）。
     */
    public DeployService(GraphBuilderProperties properties, AssetRegistryStore registry, AssetStore assetStore,
                         DeployTargets targets, SshTunnels tunnels, ServerBaselineReader baselineReader,
                         DeployOrchestrator orchestrator) {
        this(properties, registry, assetStore, targets, new DeployProgressRegistry(), tunnels,
                baselineReader, orchestrator, System::currentTimeMillis, Math::random, defaultExecutor());
    }

    /**
     * 只读半边的最小构造（{@code /deploy-targets} 与 {@code /deploy-progress} 不碰资产存储、
     * 也不碰图库），保留给批次 2C-1 的两个端点测试使用。
     */
    public DeployService(DeployTargets targets, DeployProgressRegistry progress) {
        this(null, null, null, targets, progress, null, null, null,
                System::currentTimeMillis, Math::random, Runnable::run);
    }

    public DeployService(GraphBuilderProperties properties, AssetRegistryStore registry, AssetStore assetStore,
                         DeployTargets targets, DeployProgressRegistry progress, SshTunnels tunnels,
                         ServerBaselineReader baselineReader, DeployOrchestrator orchestrator,
                         LongSupplier clock, DoubleSupplier random, Executor jobExecutor) {
        this.properties = properties;
        this.registry = registry;
        this.assetStore = assetStore;
        this.targets = targets;
        this.progress = progress == null ? new DeployProgressRegistry() : progress;
        this.tunnels = tunnels;
        this.baselineReader = baselineReader;
        this.orchestrator = orchestrator;
        this.clock = clock == null ? System::currentTimeMillis : clock;
        this.random = random == null ? Math::random : random;
        this.jobExecutor = jobExecutor == null ? Runnable::run : jobExecutor;
    }

    /**
     * 后台作业线程池：守护线程 + 有名字，便于宿主在线程转储里认出部署作业。
     * 刻意不设上限队列——部署是人工触发的低频操作，Node 侧同样不排队。
     */
    private static Executor defaultExecutor() {
        AtomicInteger sequence = new AtomicInteger();
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, "graph-deploy-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        return Executors.newCachedThreadPool(factory);
    }

    public DeployTargets targets() {
        return targets;
    }

    public DeployProgressRegistry progressRegistry() {
        return progress;
    }

    /** {@code GET /deploy-targets} 的 data：{@code {targets:[{id,label,backend,vector,available}]}}。 */
    public ObjectNode deployTargetsInfo() {
        ObjectNode data = Json.obj();
        data.set("targets", targets.deployTargetsInfo());
        return data;
    }

    /** {@code availableTargets()}：配置就绪的目标 id，供写路径做「所选目标是否可用」判定。 */
    public List<String> availableTargets() {
        return targets.availableTargets();
    }

    /**
     * {@code GET /deploy-progress} 的 data。
     *
     * <p>带 {@code deployId} 时精确取；不带时取该资产下 {@code startedAt} 最新的一条；
     * 都没有则回 {@code {status:'idle', asset, deployId}}——「没有进行中的部署」是正常状态，
     * 不是错误，所以给 200 而不是 404。
     *
     * @param asset    资产 id；缺失（空串）时 400 {@code ORG_GRAPH_ASSET_REQUIRED}
     * @param deployId 部署作业 id；可为空
     */
    public ObjectNode deployProgress(String asset, String deployId) {
        String assetId = asset == null ? "" : asset;
        String job = deployId == null ? "" : deployId;
        if (assetId.isEmpty()) {
            throw new GraphBuilderException(ErrorCodes.ASSET_REQUIRED, "缺少 asset 参数", 400);
        }
        ObjectNode record = job.isEmpty() ? progress.latestFor(assetId) : progress.get(assetId, job);
        if (record == null) {
            ObjectNode idle = Json.obj();
            idle.put("status", "idle");
            idle.put("asset", assetId);
            idle.put("deployId", job);
            return idle;
        }
        return record;
    }

    // ── POST /deploy-graph ──

    /**
     * 一键同步部署到远程图数据库（发布版本 → 树结构 + 场景向量一体导入）。
     *
     * <p>校验顺序与 Node 逐条对齐（顺序即错误优先级，改一步就会让 golden 的错误码错位）：
     * 资产 → manifest → 版本名 → 版本条目 → 版本文件 → mode → targets → 目标可用性 → 隧道。
     *
     * <p><b>部署方式由人显式选择</b>：full（全量，默认）/ incremental（增量，只写差异）。
     * 不做「变更率超阈值自动回落全量」这类隐式降级——需要提示的信息在
     * {@link #deployPreview} 里提前给出，由用户自己决定。
     *
     * @param body       请求体 {@code {asset, version, mode, targets}}
     * @param queryAsset {@code ?asset=} 查询参数（{@code body.asset} 优先）
     */
    public ObjectNode deployGraph(ObjectNode body, String queryAsset) {
        ObjectNode request = body == null ? Json.obj() : body;
        String assetId = firstText(request.get("asset"), queryAsset);
        AssetDefinition resolved = registry.resolve(assetId);
        ObjectNode manifest = assetStore.loadManifest(resolved);
        String version = JsonValues.trimmedField(request, "version");
        if (version.isEmpty()) {
            version = truthyText(manifest.get("active_version"));
        }
        if (version.isEmpty()) {
            throw new GraphBuilderException(ErrorCodes.NO_PUBLISHED_VERSION, "该资产尚无已发布版本，无可同步内容", 404);
        }
        JsonNode entry = findVersion(manifest.get("versions"), version);
        if (entry == null) {
            throw new GraphBuilderException(ErrorCodes.VERSION_NOT_FOUND, "版本不存在：" + version, 404);
        }
        String entryFile = JsonValues.jsString(entry.get("file"));
        Path versionFile = resolved.storageDir().resolve(entryFile);
        if (!Files.exists(versionFile)) {
            throw new GraphBuilderException(ErrorCodes.VERSION_FILE_MISSING, "版本文件缺失：" + entryFile, 500);
        }
        String mode = normalizeMode(request.get("mode"));
        if (!MODE_FULL.equals(mode) && !MODE_INCREMENTAL.equals(mode)) {
            throw new GraphBuilderException(ErrorCodes.DEPLOY_MODE_INVALID, "mode 只能是 full 或 incremental", 400);
        }
        List<String> wanted = wantedTargets(request.get("targets"));
        if (wanted.isEmpty()) {
            throw new GraphBuilderException(ErrorCodes.DEPLOY_TARGETS_REQUIRED,
                    "缺少 targets 字段（可选值 remote/hg-remote）", 400);
        }
        List<String> available = targets.availableTargets();
        List<String> chosen = new ArrayList<>();
        for (String id : wanted) {
            if (available.contains(id)) {
                chosen.add(id);
            }
        }
        if (chosen.isEmpty()) {
            throw new GraphBuilderException(ErrorCodes.DEPLOY_NO_TARGET, NO_TARGET_MESSAGE, 400);
        }

        // Neo4j 远程目标走进程内 SSH 隧道；HugeGraph/Milvus 配了直连 URL 时不建隧道
        Map<String, String> uriOverrides = new LinkedHashMap<>();
        if (chosen.contains(DeployTargets.REMOTE)) {
            String tunneled = ensureTunnel(SshTunnels.NEO4J, ErrorCodes.DEPLOY_TUNNEL_FAILED, "SSH 隧道建立失败: ");
            if (!tunneled.isEmpty()) {
                uriOverrides.put(DeployTargets.REMOTE, tunneled);
            }
        }
        String hugegraphUrl = null;
        String milvusUrl = null;
        if (chosen.contains(DeployTargets.HG_REMOTE)) {
            String tunneled = ensureTunnel(SshTunnels.HUGEGRAPH,
                    ErrorCodes.DEPLOY_HUGEGRAPH_TUNNEL_FAILED, "HugeGraph SSH 隧道建立失败: ");
            hugegraphUrl = tunneled.isEmpty() ? null : tunneled;
            String vector = ensureTunnel(SshTunnels.MILVUS,
                    ErrorCodes.DEPLOY_MILVUS_TUNNEL_FAILED, "Milvus SSH 隧道建立失败: ");
            milvusUrl = vector.isEmpty() ? null : vector;
        }

        JsonNode document = Json.read(versionFile);
        String graphId = graphIdOf(resolved, assetId);

        // 增量模式：逐目标回读服务器实际数据作为唯一基线。
        // 增量没有基线就无法「只写差异」：此前静默转全量会清空整图重写，与用户选择相悖，
        // 现在改为显式 409，让调用方先修连接或显式改选全量。
        ObjectNode baseDocuments = null;
        ObjectNode baseMaterials = null;
        ObjectNode baseSources = null;
        // 基线计数透传给后端做可信度门禁：与上次成功部署的清单不符 → 本轮降级全量
        ObjectNode baseCounts = null;
        ObjectNode baselines = Json.obj();
        if (MODE_INCREMENTAL.equals(mode)) {
            baseDocuments = Json.obj();
            baseMaterials = Json.obj();
            baseSources = Json.obj();
            baseCounts = Json.obj();
            List<String> noBaseline = new ArrayList<>();
            for (String id : chosen) {
                try {
                    ObjectNode got = readBaseline(id, graphId,
                            new ServerBaselineReader.Context(hugegraphUrl, milvusUrl, null));
                    // Node: if (got && got.document) —— 读到空壳（没有 document）同样算没有基线
                    if (got != null && JsonValues.truthy(got.get("document"))) {
                        baselines.put(id, BASELINE_LABEL);
                        baseSources.put(id, "server");
                        baseDocuments.set(id, got.get("document"));
                        if (JsonValues.truthy(got.get("materials"))) {
                            baseMaterials.set(id, got.get("materials"));
                        }
                        if (JsonValues.truthy(got.get("raw"))) {
                            baseCounts.set(id, DeployManifest
                                    .countsFromRaw(got.get("raw")));
                        }
                    } else {
                        noBaseline.add(id + "：" + NO_BASELINE_DETAIL);
                    }
                } catch (RuntimeException failure) {
                    noBaseline.add(id + "：" + messageOf(failure));
                    LOG.error("增量基线读取失败", AppLog.fields()
                            .put("asset", assetId)
                            .put("version", version)
                            .put("target", id)
                            .error("error", failure)
                            .build());
                }
            }
            if (!noBaseline.isEmpty()) {
                throw new GraphBuilderException(ErrorCodes.DEPLOY_BASELINE_UNAVAILABLE,
                        BASELINE_UNAVAILABLE_PREFIX + String.join("；", noBaseline)
                                + BASELINE_UNAVAILABLE_SUFFIX, 409);
            }
        }

        String deployId = newDeployId();
        LOG.info("收到一键部署请求", AppLog.fields()
                .put("deployId", deployId)
                .put("asset", assetId)
                .put("version", version)
                .put("graphId", graphId)
                .put("mode", mode)
                .list("targets", chosen)
                .put("baselines", baselines)
                .build());
        runDeployJob(new Job(deployId, assetId, version, graphId, document, chosen, uriOverrides,
                milvusUrl, hugegraphUrl, mode, baseDocuments, baseMaterials, baseSources, baseCounts,
                loadTemplateOrNull(resolved),
                "incremental".equals(mode) && vectorRewriteRequired(graphId, chosen)));

        ObjectNode data = Json.obj();
        data.put("status", "started");
        data.put("deployId", deployId);
        data.put("asset", assetId);
        data.put("version", version);
        data.put("graphId", graphId);
        data.set("targets", stringArray(chosen));
        data.put("mode", mode);
        data.set("baselines", baselines);
        return data;
    }

    // ── GET /deploy-preview ──

    /**
     * 增量预演：只算差异，不写库。前端据此展示「本次会写多少、能省多少」，供人决定用哪种模式。
     *
     * <p>纯本地计算，不触碰任何数据库写入；唯一的出站是 {@link ServerBaselineReader} 回读基线，
     * 读不到就按全量给出提示，绝不因读失败而报错。
     *
     * @param asset   {@code ?asset=}
     * @param version {@code ?version=}，留空回落到 {@code manifest.active_version}
     * @param wanted  {@code ?targets=}，留空回落到 {@code remote,hg-remote}（逗号分隔，逐项 trim）
     */
    public ObjectNode deployPreview(String asset, String version, String wanted, String queryAsset) {
        String assetId = firstText(textNode(asset), queryAsset);
        AssetDefinition resolved = registry.resolve(assetId);
        ObjectNode manifest = assetStore.loadManifest(resolved);
        String previewVersion = version == null ? "" : version.trim();
        if (previewVersion.isEmpty()) {
            previewVersion = truthyText(manifest.get("active_version"));
        }
        if (previewVersion.isEmpty()) {
            throw new GraphBuilderException(ErrorCodes.NO_PUBLISHED_VERSION, "该资产尚无已发布版本，无可同步内容", 404);
        }
        JsonNode entry = findVersion(manifest.get("versions"), previewVersion);
        if (entry == null) {
            throw new GraphBuilderException(ErrorCodes.VERSION_NOT_FOUND, "版本不存在：" + previewVersion, 404);
        }
        String entryFile = JsonValues.jsString(entry.get("file"));
        Path versionFile = resolved.storageDir().resolve(entryFile);
        if (!Files.exists(versionFile)) {
            throw new GraphBuilderException(ErrorCodes.VERSION_FILE_MISSING, "版本文件缺失：" + entryFile, 500);
        }
        JsonNode document = Json.read(versionFile);

        // 逐目标回读服务器实际数据算差异；deployed 仅用于展示上次部署时间/模式
        JsonNode deployed = JsonValues.orObject(manifest.get("deployedVersions"));
        List<String> wantedTargets = splitTargets(wanted);
        // 服务器基线需要隧道/连接，预演时按需建立（与真实部署同一套）；失败静默降级为「无基线」
        String hugegraphUrl = null;
        if (wantedTargets.contains(DeployTargets.HG_REMOTE) && tunnels != null) {
            try {
                hugegraphUrl = nullToEmpty(tunnels.ensureHugeGraphTunnel());
            } catch (RuntimeException failure) {
                hugegraphUrl = null;
            }
        }
        String graphId = graphIdOf(resolved, assetId);
        // 目标版本的顶点 id 映射：把「文档节点 id」翻译成「图里真正的顶点 id」，
        // 边键过滤和漂移检测都依赖它。模板读不到时留空，diff 会自动退化为「保守全写」。
        JsonNode pvTemplate = null;
        Map<String, String> cypherTarget = null;
        try {
            pvTemplate = Json.read(resolved.templatePath());
            cypherTarget = TreeRows.buildTreeRows(document, graphId, pvTemplate).cypherIdByDocId();
        } catch (RuntimeException failure) {
            // Json.read 的 IO/解析失败一律包成 UncheckedIOException（RuntimeException 的子类），
            // 因此单 catch 就够——多写一个 UncheckedIOException 会触发「multi-catch 不能子类化关联」。
            LOG.warn("预演：目标版本 id 映射构建失败，边键翻译与漂移检测不可用",
                    AppLog.fields().error("error", failure).build());
        }
        // 内容体检期望侧：与真实落库同一套行构建口径（只读文档，不触发 embedding）
        ContentCheck.ExpectedContent pvExpectedContent = null;
        try {
            pvExpectedContent = buildPreviewContent(document, graphId, pvTemplate);
        } catch (RuntimeException failure) {
            LOG.warn("预演：目标版本内容期望构建失败，本次跳过内容体检",
                    AppLog.fields().error("error", failure).build());
        }

        ObjectNode perTarget = Json.obj();
        for (String id : wantedTargets) {
            JsonNode base = deployed.get(id);
            JsonNode baseDoc = null;
            JsonNode baseMaterials = null;
            JsonNode baseRaw = null;
            JsonNode baseManifestPayload = null;
            String baselineLabel = null;
            try {
                // 清单 key 一并传入：基线读取期间连接还活着，顺手把 DeployMeta 带回来，
                // 否则预演只能退回本地文件，把「库内清单可用」误报成「图库元数据不可用」。
                ObjectNode got = readBaseline(id, graphId,
                        ServerBaselineReader.Context.of(hugegraphUrl,
                                DeployManifest.manifestKey(graphId, id)));
                if (got != null) {
                    baseDoc = got.get("document");
                    baseMaterials = got.get("materials");
                    JsonNode raw = got.get("raw");
                    baseRaw = raw == null || raw.isNull() || raw.isMissingNode() ? null : raw;
                    JsonNode manifestPayload = got.get("manifestPayload");
                    baseManifestPayload = manifestPayload == null || manifestPayload.isMissingNode()
                            ? null : manifestPayload;
                    baselineLabel = BASELINE_LABEL;
                }
            } catch (RuntimeException failure) {
                // 读不到就按全量处理，但必须留下原因，不能静默
                LOG.warn("预演：服务器基线读取失败，将按全量执行", AppLog.fields()
                        .put("asset", assetId)
                        .put("target", id)
                        .error("error", failure)
                        .build());
            }
            if (!JsonValues.truthy(baseDoc)) {
                ObjectNode missing = Json.obj();
                missing.putNull("baseline");
                missing.put("hint", NO_BASELINE_HINT);
                missing.putNull("diff");
                perTarget.set(id, missing);
                continue;
            }
            // 传入两套 id 映射：目标版本的用于把边键翻译成顶点 id，
            // 基线版本的用于检测「业务键未变但顶点 id 变了」的漂移节点。
            Map<String, String> cypherBase = null;
            if (cypherTarget != null && pvTemplate != null) {
                try {
                    cypherBase = TreeRows.buildTreeRows(baseDoc, graphId, pvTemplate).cypherIdByDocId();
                } catch (RuntimeException failure) {
                    LOG.warn("预演：基线 id 映射构建失败，本次不检测顶点 id 漂移",
                            AppLog.fields().error("error", failure).build());
                }
            }
            JsonNode targetMaterials = SceneMaterials.collectSceneMaterials(document).get("materials");
            JsonNode effectiveBaseMaterials = JsonValues.truthy(baseMaterials)
                    ? baseMaterials : SceneMaterials.collectSceneMaterials(baseDoc).get("materials");
            ObjectNode diff = GraphDeployDiff.diffDocuments(baseDoc, document,
                    new GraphDeployDiff.Options(effectiveBaseMaterials, targetMaterials,
                            cypherTarget, cypherBase, GraphDeployDiffIgnoreKeys.SCENES));
            // 部署清单（L2 图库优先、L1 本地兜底）：L2 已在读基线时用同一连接带回。
            // 只有「确实读到清单且指纹不同」才提示整表重写，避免本地清单缺失造成误报。
            JsonNode manifestInfo = NullNode.getInstance();
            try {
                DeployManifest.ReadResult manifestRead =
                        DeployManifest.readDeployManifest(
                                DeployManifest.ReadArgs.withPreset(
                                        "remote".equals(id) ? "neo4j" : "hugegraph",
                                        graphId, id, null, null, previewManifestPath(),
                                        baseManifestPayload));
                ObjectNode fingerprint = DeployManifest
                        .embeddingFingerprint(previewEmbeddingStatus());
                DeployManifest.Decision decision =
                        DeployManifest.decideVectorRewrite(manifestRead, fingerprint);
                boolean known = !"missing".equals(manifestRead.source());
                if (known) {
                    GraphDeployDiff.applyVectorRewrite(diff, decision);
                }
                ObjectNode info = Json.obj();
                info.put("source", manifestRead.source());
                info.put("embeddingKey", JsonValues.jsString(fingerprint.get("key")));
                info.set("model", fingerprint.get("model"));
                info.set("dim", fingerprint.get("dim"));
                if (known) {
                    info.put("rewriteAll", decision.rewriteAll());
                    info.put("rewriteReason", decision.reason());
                }
                manifestInfo = info;
            } catch (RuntimeException failure) {
                LOG.warn("预演：部署清单读取失败，本次跳过向量重写提示", AppLog.fields()
                        .put("target", id)
                        .error("error", failure)
                        .build());
            }
            ObjectNode item = Json.obj();
            item.put("baseline", baselineLabel);
            putDeployedAt(item, base);
            item.put("lastMode", lastModeOf(base));
            item.set("diff", diff.get("summary"));
            ArrayNode hints = Json.arr();
            GraphDeployDiff.describeImpact(diff.get("summary")).forEach(hints::add);
            item.set("hints", hints);
            item.set("manifest", manifestInfo);
            // 内容体检：diff 只比文档语义，看不到库里标题/场景字段/文本/HAS_SCENE 的偏差
            if (baseRaw != null && pvExpectedContent != null) {
                ObjectNode options = Json.obj();
                options.set("sceneFields", previewSceneFields(id));
                item.set("content", ContentCheck.compareContent(pvExpectedContent, baseRaw, options));
            } else {
                item.putNull("content");
            }
            perTarget.set(id, item);
        }

        List<String> previewTargets = new ArrayList<>();
        perTarget.fields().forEachRemaining(previewEntry -> {
            JsonNode diff = previewEntry.getValue().get("diff");
            previewTargets.add(previewEntry.getKey() + ":"
                    + (JsonValues.truthy(diff) ? Json.stringify(diff) : "no-baseline"));
        });
        LOG.info("增量预演完成", AppLog.fields()
                .put("asset", assetId)
                .put("version", previewVersion)
                .list("targets", previewTargets)
                .build());

        ObjectNode data = Json.obj();
        data.put("asset", assetId);
        data.put("version", previewVersion);
        JsonNode activeVersion = manifest.get("active_version");
        if (activeVersion == null || activeVersion.isMissingNode()) {
            data.putNull("activeVersion");
        } else {
            data.set("activeVersion", activeVersion);
        }
        data.set("targets", perTarget);
        data.put("note", PREVIEW_NOTE);
        return data;
    }

    // ── runDeployJob ──

    /**
     * 一次部署作业的入参（{@code runDeployJob(opts)} 的 {@code opts}）。
     *
     * <p>{@code baseMaterialsByTarget} 与 {@code baseSources} 必须一并转发给编排层：
     * 只传 {@code baseDocuments} 时增量 diff 拿不到基线素材，与目标素材双双缺失后
     * {@code vectors.added/changed} 恒为空，SceneText 一条都写不进去。
     */
    public record Job(String deployId, String assetId, String version, String graphId, JsonNode document,
                      List<String> targets, Map<String, String> uriOverrides, String milvusUrl,
                      String hugegraphUrl, String mode, JsonNode baseDocuments, JsonNode baseMaterialsByTarget,
                      JsonNode baseSources, JsonNode baseCountsByTarget, JsonNode template,
                      boolean fullVectorRewrite) {
    }

    /**
     * 登记进度记录 → 后台跑编排 → 收敛状态 + 写审计，<b>同步返回进度对象</b>。
     *
     * <p>返回值就是登记进 {@link DeployProgressRegistry} 的那个对象引用（不是快照）：
     * 后台线程边跑边改，请求线程与轮询线程读到的是当下的中间态。
     */
    public ObjectNode runDeployJob(Job job) {
        long startedAt = clock.getAsLong();
        ObjectNode record = Json.obj();
        record.put("deployId", job.deployId());
        record.put("asset", job.assetId());
        record.put("version", job.version());
        record.put("graphId", job.graphId());
        record.put("status", "running");
        record.put("startedAt", startedAt);
        record.put("updatedAt", clock.getAsLong());
        record.putNull("embedding");
        record.set("targets", Json.obj());
        record.putNull("error");

        List<ObjectNode> resolvedTargets = resolveJobTargets(job);
        ObjectNode targetProgress = (ObjectNode) record.get("targets");
        for (ObjectNode target : resolvedTargets) {
            String id = JsonValues.jsString(target.get("id"));
            String backend = backendOf(target);
            String mode = job.mode() == null || job.mode().isEmpty() ? MODE_FULL : job.mode();
            ObjectNode item = Json.obj();
            item.put("status", "pending");
            item.put("mode", mode);
            item.put("backend", backend);
            item.putNull("phase");
            item.set("steps", DeployStepPlan.initDeploySteps(backend, mode));
            targetProgress.set(id, item);
        }
        progress.put(job.assetId(), job.deployId(), record);
        List<String> startedTargets = new ArrayList<>();
        for (ObjectNode target : resolvedTargets) {
            startedTargets.add(JsonValues.jsString(target.get("id")) + ":" + backendOf(target));
        }
        LOG.info("部署任务开始", AppLog.fields()
                .put("deployId", job.deployId())
                .put("asset", job.assetId())
                .put("version", job.version())
                .put("graphId", job.graphId())
                .put("mode", job.mode() == null || job.mode().isEmpty() ? MODE_FULL : job.mode())
                .list("targets", startedTargets)
                .build());

        ObjectNode opts = Json.obj();
        opts.set("document", job.document() == null ? com.fasterxml.jackson.databind.node.NullNode.getInstance()
                : job.document());
        opts.put("graphId", job.graphId());
        ArrayNode targetArray = Json.arr();
        resolvedTargets.forEach(targetArray::add);
        opts.set("targets", targetArray);
        // 边属性按模板 edge_types[type].fields 白名单提取：部署与建图必须用同一份模板
        opts.set("template", job.template() == null ? com.fasterxml.jackson.databind.node.NullNode.getInstance()
                : job.template());
        // full（默认）/ incremental：由调用方显式选择，编排层不擅自切换
        opts.put("mode", job.mode() == null || job.mode().isEmpty() ? MODE_FULL : job.mode());
        opts.set("baseDocuments", job.baseDocuments() == null
                ? com.fasterxml.jackson.databind.node.NullNode.getInstance() : job.baseDocuments());
        // 服务器基线素材与来源必须一并透传：只传 baseDocuments 时增量 diff 拿不到基线素材，
        // 与目标素材双双缺失后 vectors.added/changed 恒为空，SceneText 一条都写不进去。
        opts.set("baseMaterialsByTarget", job.baseMaterialsByTarget() == null
                ? com.fasterxml.jackson.databind.node.NullNode.getInstance() : job.baseMaterialsByTarget());
        opts.set("baseSources", job.baseSources() == null
                ? com.fasterxml.jackson.databind.node.NullNode.getInstance() : job.baseSources());
        opts.set("baseCountsByTarget", job.baseCountsByTarget() == null
                ? com.fasterxml.jackson.databind.node.NullNode.getInstance() : job.baseCountsByTarget());
        // 清单指纹与当前模型不一致（或读不到清单）时，后端会整表重写向量；
        // 编排层必须据此按全量素材向量化，否则未重算行没有 embedding 会被写空。
        opts.put("fullVectorRewrite", job.fullVectorRewrite());

        jobExecutor.execute(() -> executeJob(job, opts, record, startedAt));
        return record;
    }

    private void executeJob(Job job, ObjectNode opts, ObjectNode record, long startedAt) {
        try {
            ObjectNode result = orchestrator.deployGraph(opts, event -> applyProgress(job, event),
                    target -> refreshTargetUri(job, target));
            ObjectNode current = progress.get(job.assetId(), job.deployId());
            long now = clock.getAsLong();
            boolean failed = false;
            if (current != null) {
                current.put("updatedAt", now);
                failed = JsonValues.truthy(result.get("failed"));
                current.put("status", failed ? "failed" : "done");
                current.put("durationMs", now - startedAtOf(current, startedAt));
                if (failed) {
                    current.put("error", "失败目标: " + joinFailures(result.get("failures")));
                }
            }
            List<String> finishedTargets = new ArrayList<>();
            JsonNode results = result.get("results");
            if (JsonValues.isObject(results)) {
                results.fields().forEachRemaining(entry -> finishedTargets.add(entry.getKey() + ":"
                        + JsonValues.jsString(entry.getValue().get("status"))));
            }
            AppLog.Fields fields = AppLog.fields()
                    .put("deployId", job.deployId())
                    .put("asset", job.assetId())
                    .put("version", job.version())
                    .put("graphId", job.graphId())
                    .put("status", current == null ? "unknown" : JsonValues.jsString(current.get("status")))
                    .put("durationMs", current == null
                            ? now - startedAtOf(record, startedAt) : JsonValues.jsNumber(current.get("durationMs")))
                    .list("targets", finishedTargets)
                    .put("failures", result.get("failures"));
            if (failed) {
                LOG.error("部署任务结束", fields.build());
            } else {
                LOG.info("部署任务结束", fields.build());
            }
            writeAudit(job, result);
        } catch (RuntimeException failure) {
            ObjectNode current = progress.get(job.assetId(), job.deployId());
            long now = clock.getAsLong();
            if (current != null) {
                current.put("status", "failed");
                current.put("error", messageOf(failure));
                current.put("updatedAt", now);
                current.put("durationMs", now - startedAtOf(current, startedAt));
            }
            // 整体失败此前完全静默，只能靠前端进度判断：带 asset/version/targets 便于直接定位
            LOG.error("部署任务异常中止", AppLog.fields()
                    .put("deployId", job.deployId())
                    .put("asset", job.assetId())
                    .put("version", job.version())
                    .put("graphId", job.graphId())
                    .put("mode", job.mode() == null || job.mode().isEmpty() ? MODE_FULL : job.mode())
                    .list("targets", job.targets())
                    .put("durationMs", now - startedAt)
                    .error("error", failure)
                    .build());
        }
    }

    /**
     * Node 的 {@code refreshTargetUri}：每目标连接前重新解析 Neo4j 隧道地址。
     *
     * <p>部署先跑向量化（分钟级），入口处拿到的监听地址可能已因 SSH keepalive 超时失效；
     * {@link SshTunnels#ensure} 会校验存活并按需重建。只有 {@code remote} 走隧道，
     * 其余目标原样返回。重建失败时异常由编排层按「该目标失败」收口，不会空连。
     */
    private void refreshTargetUri(Job job, ObjectNode target) {
        if (tunnels == null || !DeployTargets.REMOTE.equals(JsonValues.jsString(target.get("id")))) {
            return;
        }
        target.put("uri", nullToEmpty(tunnels.ensure(SshTunnels.NEO4J)));
    }

    /** {@code deployGraph} 的 {@code onProgress}：把事件累积进进度记录。 */
    private void applyProgress(Job job, ObjectNode event) {
        ObjectNode record = progress.get(job.assetId(), job.deployId());
        if (record == null) {
            return;
        }
        record.put("updatedAt", clock.getAsLong());
        String type = JsonValues.jsString(event.get("type"));
        if ("embedding".equals(type)) {
            ObjectNode embedding = Json.obj();
            embedding.set("status", event.get("status"));
            embedding.set("done", event.get("done"));
            embedding.set("total", event.get("total"));
            embedding.set("materials", event.get("materials"));
            // pending/requested/cacheHits：增量时 pending 才是真正要重算的条数；全量/旧事件没有这三个键时不补 null
            for (String field : List.of("pending", "requested", "cacheHits")) {
                JsonNode value = event.get(field);
                if (value != null && !value.isMissingNode()) {
                    embedding.set(field, value);
                }
            }
            record.set("embedding", embedding);
            return;
        }
        if (!"target".equals(type)) {
            return;
        }
        JsonNode targetsNode = record.get("targets");
        JsonNode item = targetsNode == null ? null : targetsNode.get(JsonValues.jsString(event.get("target")));
        if (!JsonValues.isObject(item)) {
            return;
        }
        ObjectNode targetProgress = (ObjectNode) item;
        String status = JsonValues.jsString(event.get("status"));
        if ("running".equals(status) || "ok".equals(status) || "failed".equals(status)) {
            targetProgress.put("status", status);
        }
        if (JsonValues.truthy(event.get("phase"))) {
            targetProgress.put("phase", JsonValues.jsString(event.get("phase")));
            DeployStepPlan.applyTargetStep(targetProgress, event);
        }
        if (JsonValues.truthy(event.get("data"))) {
            targetProgress.set("data", event.get("data"));
        }
        if (JsonValues.truthy(event.get("error"))) {
            targetProgress.set("error", event.get("error"));
        }
        if (JsonValues.truthy(event.get("summary"))) {
            targetProgress.set("summary", event.get("summary"));
        }
        if ("ok".equals(status)) {
            DeployStepPlan.markFinished(targetProgress, true);
            LOG.info("部署目标完成", AppLog.fields()
                    .put("deployId", job.deployId())
                    .put("target", JsonValues.jsString(event.get("target")))
                    .put("backend", JsonValues.jsString(targetProgress.get("backend")))
                    .put("durationMs", clock.getAsLong() - startedAtOf(record, 0L))
                    .build());
        } else if ("failed".equals(status)) {
            DeployStepPlan.markFinished(targetProgress, false);
            LOG.error("部署目标失败", AppLog.fields()
                    .put("deployId", job.deployId())
                    .put("target", JsonValues.jsString(event.get("target")))
                    .put("backend", JsonValues.jsString(targetProgress.get("backend")))
                    .put("phase", JsonValues.asText(event.get("phase")))
                    .put("error", JsonValues.truthy(event.get("error"))
                            ? JsonValues.jsString(event.get("error")) : "未知错误")
                    .build());
        } else {
            LOG.debug("部署阶段切换", AppLog.fields()
                    .put("deployId", job.deployId())
                    .put("target", JsonValues.jsString(event.get("target")))
                    .put("status", status)
                    .put("phase", JsonValues.asText(event.get("phase")))
                    .put("data", event.get("data"))
                    .build());
        }
    }

    /**
     * 审计留痕（失败也记——同步结果可追溯）+ 部署基线登记。
     *
     * <p>基线只写<b>成功</b>的目标：失败的目标库里仍是旧版本，不能把新版本记成基线，
     * 否则下一次增量会拿一个从未真正落库的版本当对比起点。
     */
    private void writeAudit(Job job, ObjectNode result) {
        try {
            assetStore.withLock(job.assetId(), () -> {
                AssetDefinition asset = registry.resolve(job.assetId());
                ObjectNode manifest = assetStore.loadManifest(asset);
                ObjectNode detail = Json.obj();
                detail.put("deployId", job.deployId());
                detail.put("version", job.version());
                detail.put("graphId", job.graphId());
                detail.set("targets", stringArray(job.targets()));
                detail.put("mode", job.mode() == null || job.mode().isEmpty() ? MODE_FULL : job.mode());
                ObjectNode backends = Json.obj();
                ObjectNode vectorProviders = Json.obj();
                for (String id : job.targets()) {
                    ObjectNode target = targets.targetFromEnv(id);
                    backends.put(id, target == null ? "neo4j" : backendOf(target));
                    vectorProviders.put(id, vectorProviderOf(target));
                }
                detail.set("backends", backends);
                detail.set("vectorProviders", vectorProviders);
                detail.set("results", result.get("results"));
                assetStore.appendAudit(manifest, "deploy_graph", detail);

                ObjectNode deployedVersions = JsonValues.objectField(manifest, "deployedVersions", true);
                JsonNode results = result.get("results");
                String at = Timestamps.iso(Instant.ofEpochMilli(clock.getAsLong()));
                if (JsonValues.isObject(results)) {
                    results.fields().forEachRemaining(entry -> {
                        JsonNode value = entry.getValue();
                        if (JsonValues.isObject(value) && "ok".equals(JsonValues.jsString(value.get("status")))) {
                            ObjectNode baseline = Json.obj();
                            baseline.put("version", job.version());
                            baseline.put("deployId", job.deployId());
                            baseline.put("graphId", job.graphId());
                            baseline.put("mode", job.mode() == null || job.mode().isEmpty()
                                    ? MODE_FULL : job.mode());
                            baseline.put("at", at);
                            deployedVersions.set(entry.getKey(), baseline);
                        }
                    });
                }
                assetStore.saveManifest(asset, manifest);
                return null;
            });
        } catch (RuntimeException failure) {
            LOG.warn("部署审计写入失败", AppLog.fields()
                    .put("deployId", job.deployId())
                    .put("asset", job.assetId())
                    .error("error", failure)
                    .build());
        }
    }

    /**
     * {@code opts.targets.map(targetFromEnv)} + URI 覆盖 + 「有地址才算数」过滤。
     *
     * <p>{@code hg-remote} 的 {@code url} / {@code vector.url} 会被部署前建好的隧道地址覆盖：
     * {@link DeployTargets} 只按配置<b>推导</b>出 {@code 127.0.0.1:<listenPort>}，
     * 真正的监听端口要等 {@link SshTunnels#ensure} 之后才确定（端口被占用时会换）。
     */
    private List<ObjectNode> resolveJobTargets(Job job) {
        List<ObjectNode> resolved = new ArrayList<>();
        for (String id : job.targets()) {
            ObjectNode source = targets.targetFromEnv(id);
            ObjectNode target = source == null ? Json.obj() : source.deepCopy();
            String override = job.uriOverrides() == null ? null : job.uriOverrides().get(id);
            if (override != null && !override.isEmpty()) {
                target.put("uri", override);
            }
            if (DeployTargets.HG_REMOTE.equals(id) && job.hugegraphUrl() != null && !job.hugegraphUrl().isEmpty()) {
                target.put("url", job.hugegraphUrl());
            }
            if (DeployTargets.HG_REMOTE.equals(id) && job.milvusUrl() != null && !job.milvusUrl().isEmpty()
                    && JsonValues.isObject(target.get("vector"))) {
                ObjectNode vector = ((ObjectNode) target.get("vector")).deepCopy();
                vector.put("url", job.milvusUrl());
                target.set("vector", vector);
            }
            if (JsonValues.truthy(target.get("uri")) || JsonValues.truthy(target.get("url"))) {
                resolved.add(target);
            }
        }
        return resolved;
    }

    // ── 小工具 ──

    /** {@code 'deploy-' + Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 6)}。 */
    String newDeployId() {
        return "deploy-" + Long.toString(clock.getAsLong(), 36) + "-" + randomSuffix(random.getAsDouble());
    }

    /**
     * {@code Math.random().toString(36).slice(2, 6)} 的等价物：把 0–1 的小数按 36 进制展开，
     * 去掉末尾的 {@code '0'}（JS 只输出「能round-trip 的最短表示」），再取前 4 位。
     *
     * <p>与 {@code EnhanceProposals.randomSuffix()} 的 6 位定长口径<b>刻意不同</b>：那边切的是
     * {@code slice(2, 8)}，这边是 {@code slice(2, 6)}，而且 golden 钉住了 {@code 0.5 → "i"}
     * 这个「不足 4 位就照短」的行为，补零会让 deployId 与 Node 不一致。
     *
     * <p>{@code public} 是因为 {@code server.js} 的 {@code X-Request-Id} 用的是同一个
     * {@code slice(2, 6)} 口径（{@code RequestLogFilter}），两边必须逐字一致。
     */
    public static String randomSuffix(double value) {
        if (!(value > 0d) || value >= 1d) {
            return "";
        }
        StringBuilder digits = new StringBuilder();
        double fraction = value;
        for (int index = 0; index < 12; index += 1) {
            fraction *= 36d;
            int digit = (int) Math.floor(fraction);
            if (digit > 35) {
                digit = 35;
            }
            digits.append(Character.forDigit(digit, 36));
            fraction -= digit;
            if (fraction <= 0d) {
                break;
            }
        }
        int end = digits.length();
        while (end > 0 && digits.charAt(end - 1) == '0') {
            end -= 1;
        }
        return digits.substring(0, Math.min(end, 4));
    }

    /** {@code String(env.SCENE_VECTOR_GRAPH_ID || assetIdOf(a) || assetId).trim()}。 */
    private String graphIdOf(AssetDefinition asset, String assetId) {
        String forced = properties == null ? "" : nullToEmpty(properties.getDeploy().getSceneVectorGraphId());
        if (!forced.isEmpty()) {
            return forced.trim();
        }
        String fromAsset = assetIdOf(asset);
        if (!fromAsset.isEmpty()) {
            return fromAsset.trim();
        }
        return nullToEmpty(assetId).trim();
    }

    /** {@code a.registry && a.registry.assetId ? a.registry.assetId : path.basename(a.storageDir) || 'unknown'}。 */
    static String assetIdOf(AssetDefinition asset) {
        JsonNode registryNode = asset == null ? null : asset.registry();
        if (JsonValues.isObject(registryNode) && JsonValues.truthy(registryNode.get("assetId"))) {
            return JsonValues.jsString(registryNode.get("assetId"));
        }
        Path storageDir = asset == null ? null : asset.storageDir();
        Path fileName = storageDir == null ? null : storageDir.getFileName();
        String base = fileName == null ? "" : fileName.toString();
        return base.isEmpty() ? "unknown" : base;
    }

    /** {@code try { return loadTemplate(a); } catch (e) { return null; }}——模板缺失不阻断部署。 */
    private JsonNode loadTemplateOrNull(AssetDefinition asset) {
        try {
            return assetStore.loadTemplate(asset);
        } catch (RuntimeException failure) {
            return null;
        }
    }

    /**
     * 预演内容体检的期望侧：按真实落库口径把目标版本文档构造成内容期望。
     *
     * <p>不调用 embedding（向量值不参与内容比对），{@code embedding} 传空数组只为复用同一套 id 规则。
     *
     * @param template 资产模板；null 时 {@link TreeRows#buildTreeRows} 不做属性裁剪，与 Node 一致
     */
    static ContentCheck.ExpectedContent buildPreviewContent(JsonNode document, String graphId, JsonNode template) {
        TreeRows.TreeResult tree = TreeRows.buildTreeRows(document, graphId, template);
        TreeRows.SceneResult sceneMeta = TreeRows.buildSceneRows(document, graphId);
        JsonNode materials = SceneMaterials.collectSceneMaterials(document).get("materials");
        ArrayNode blanked = Json.arr();
        for (JsonNode material : JsonValues.isArray(materials) ? materials : Json.arr()) {
            ObjectNode copy = JsonValues.isObject(material) ? ((ObjectNode) material).deepCopy() : Json.obj();
            copy.set("embedding", Json.arr());
            blanked.add(copy);
        }
        ArrayNode vectorRows = TreeRows.buildVectorRowsWithAnchors(blanked, graphId, tree.cypherIdByDocId());
        return ContentCheck.buildExpectedContent(tree.toJson(), vectorRows, sceneMeta.rows());
    }

    /**
     * 场景字段比对白名单：Neo4j 有 {@code leaf_key}，HugeGraph 没有。
     *
     * <p>Node 侧是一张 {@code PREVIEW_SCENE_FIELDS} 表（{@code remote} / {@code hg-remote} 两条），
     * 未命中的 targetId 回落到三字段——与 {@code hg-remote} 完全同值，因此这里收敛成一个分支。
     */
    static ArrayNode previewSceneFields(String targetId) {
        List<String> fields = DeployTargets.REMOTE.equals(targetId)
                ? List.of("scene_type", "scene_index", "leaf_ref", "leaf_key")
                : List.of("scene_type", "scene_index", "leaf_ref");
        return stringArray(fields);
    }

    private ObjectNode readBaseline(String targetId, String graphId, ServerBaselineReader.Context context) {
        if (baselineReader == null) {
            return null;
        }
        return baselineReader.read(targetId, graphId, context);
    }

    private String ensureTunnel(SshTunnels.Descriptor descriptor, String code, String prefix) {
        if (tunnels == null) {
            throw new GraphBuilderException(code, prefix + descriptor.product() + " SSH 隧道不可用（未装配隧道传输层）", 502);
        }
        try {
            return nullToEmpty(tunnels.ensure(descriptor));
        } catch (RuntimeException failure) {
            throw new GraphBuilderException(code, prefix + messageOf(failure), 502);
        }
    }

    /** {@code String(body.mode || 'full').trim().toLowerCase()}。 */
    private static String normalizeMode(JsonNode mode) {
        String raw = JsonValues.truthy(mode) ? JsonValues.jsString(mode) : MODE_FULL;
        return raw.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * {@code (Array.isArray(body.targets) ? body.targets : ['remote','hg-remote'])
     * .filter(t => t === 'remote' || t === 'hg-remote')}。
     *
     * <p>非数组（含字符串 {@code 'remote'}）整体回落到两个目标；数组里的非法项逐个丢弃。
     * 严格相等意味着数字 {@code 1} 不等于字符串 {@code '1'}，因此只有文本项能通过。
     */
    private static List<String> wantedTargets(JsonNode raw) {
        List<String> wanted = new ArrayList<>();
        if (JsonValues.isArray(raw)) {
            for (JsonNode item : raw) {
                if (item != null && item.isTextual() && isKnownTarget(item.textValue())) {
                    wanted.add(item.textValue());
                }
            }
            return wanted;
        }
        wanted.add(DeployTargets.REMOTE);
        wanted.add(DeployTargets.HG_REMOTE);
        return wanted;
    }

    /** {@code String(param || 'remote,hg-remote').split(',').map(trim).filter(Boolean)}。 */
    private static List<String> splitTargets(String raw) {
        String value = raw == null || raw.isEmpty() ? DEFAULT_TARGETS : raw;
        List<String> wanted = new ArrayList<>();
        for (String part : value.split(",", -1)) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                wanted.add(trimmed);
            }
        }
        return wanted;
    }

    private static boolean isKnownTarget(String id) {
        return DeployTargets.REMOTE.equals(id) || DeployTargets.HG_REMOTE.equals(id);
    }

    /** {@code (manifest.versions || []).find(v => v.version === version)}（严格相等：只认文本）。 */
    private static JsonNode findVersion(JsonNode versions, String version) {
        if (!JsonValues.isArray(versions)) {
            return null;
        }
        for (JsonNode entry : versions) {
            JsonNode candidate = entry == null ? null : entry.get("version");
            if (candidate != null && candidate.isTextual() && candidate.textValue().equals(version)) {
                return entry;
            }
        }
        return null;
    }

    /** {@code deployedAt: base && base.at}——{@code base} 缺失时整个键都不出现。 */
    private static void putDeployedAt(ObjectNode item, JsonNode base) {
        if (base == null || base.isMissingNode()) {
            return;
        }
        if (base.isNull()) {
            item.putNull("deployedAt");
            return;
        }
        if (JsonValues.isObject(base)) {
            JsonNode at = base.get("at");
            if (at != null && !at.isMissingNode()) {
                item.set("deployedAt", at);
            }
        }
    }

    /** {@code (base && base.mode) || 'full'}。 */
    private static String lastModeOf(JsonNode base) {
        JsonNode mode = JsonValues.isObject(base) ? base.get("mode") : null;
        return JsonValues.truthy(mode) ? JsonValues.jsString(mode) : MODE_FULL;
    }

    /**
     * 增量部署前判断是否至少有一个目标需要整表重写向量。
     *
     * <p>后端的 {@code decideVectorRewrite} 在清单读不到或 embedding 指纹变化时会
     * {@code rewriteAll=true}；此时它要写全部 {@code vectorRows}。编排层必须提前按全量素材
     * 向量化，否则未重算的行没有 embedding，写库会把旧向量覆盖成空。
     *
     * <p>这里读 L1 本地清单（与后端 {@code defaultManifestPath} 同源）做前置判断：
     * 读不到就保守按「需要全量」处理（多算一轮缓存命中，不会破坏数据）。
     */
    private boolean vectorRewriteRequired(String graphId, List<String> targets) {
        if (targets == null || targets.isEmpty()) {
            return false;
        }
        try {
            Path file = previewManifestPath();
            String current = JsonValues.jsString(
                    DeployManifest.embeddingFingerprint(previewEmbeddingStatus()).get("key"));
            for (String id : targets) {
                JsonNode stored = DeployManifest.readManifestFile(file,
                        DeployManifest.manifestKey(graphId, id));
                JsonNode embedding = JsonValues.truthy(stored) ? stored.get("embedding") : null;
                String saved = JsonValues.truthy(embedding)
                        ? JsonValues.jsString(embedding.get("key")) : "";
                if (!current.equals(saved)) {
                    return true;
                }
            }
            return false;
        } catch (RuntimeException failure) {
            // 清单解析异常：保守按全量处理
            return true;
        }
    }

    /**
     * 预演用的清单 L1 路径：配了 {@code ORG_GRAPH_MANIFEST_PATH} 就用它，
     * 否则交给 {@code DeployManifest.defaultManifestPath}（{@code <cwd>/data/deploy-manifests.json}）。
     */
    private Path previewManifestPath() {
        String configured = properties == null ? null : properties.getDeploy().getGraphManifestPath();
        if (configured == null || configured.trim().isEmpty()) {
            return null;
        }
        return Paths.get(configured.trim()).toAbsolutePath().normalize();
    }

    /**
     * 预演用的向量化状态：有 {@code EmbeddingService} 就取真值，没有就取空 env 下的真值。
     *
     * <p>⚠ 这里<b>不能</b>手搓一份「{@code provider/model} 都为空」的状态：Node 侧
     * {@code embeddingStatus()} 永远调真函数，而 {@code embeddingRoute()} 在没有任何密钥时
     * 仍会回落到<b>默认路由</b>（{@code provider=siliconflow} / {@code model=Qwen/Qwen3-Embedding-4B}），
     * 只有 {@code enabled} 是 false。清单指纹取的是 {@code provider|model|dim|apiStyle}，
     * 手搓空值会让指纹与 Node 差一整位（{@code a4cd3b6b…} vs {@code 8d49ffb8…}），
     * 预演给出的「是否需要整表重写」也就跟着错。
     */
    private JsonNode previewEmbeddingStatus() {
        return (embedding == null ? UNCONFIGURED_EMBEDDING : embedding).embeddingStatus();
    }

    private static String backendOf(JsonNode target) {
        return JsonValues.truthy(target == null ? null : target.get("backend"))
                ? JsonValues.jsString(target.get("backend")) : "neo4j";
    }

    private static String vectorProviderOf(JsonNode target) {
        JsonNode vector = target == null ? null : target.get("vector");
        return JsonValues.truthy(vector) ? JsonValues.jsString(vector.get("provider")) : "neo4j-native";
    }

    private static long startedAtOf(ObjectNode record, long fallback) {
        JsonNode startedAt = record.get("startedAt");
        return startedAt != null && startedAt.isNumber() ? startedAt.asLong() : fallback;
    }

    private static String joinFailures(JsonNode failures) {
        if (!JsonValues.isArray(failures)) {
            return "";
        }
        List<String> items = new ArrayList<>();
        failures.forEach(item -> items.add(JsonValues.jsString(item)));
        return String.join(", ", items);
    }

    private static ArrayNode stringArray(List<String> values) {
        ArrayNode array = Json.arr();
        values.forEach(array::add);
        return array;
    }

    private static String firstText(JsonNode value, String fallback) {
        return JsonValues.truthy(value) ? JsonValues.jsString(value) : nullToEmpty(fallback);
    }

    private static JsonNode textNode(String value) {
        return value == null ? null : Json.mapper().getNodeFactory().textNode(value);
    }

    private static String truthyText(JsonNode value) {
        return JsonValues.truthy(value) ? JsonValues.jsString(value) : "";
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String messageOf(Throwable failure) {
        String message = failure == null ? null : failure.getMessage();
        return message == null ? String.valueOf(failure) : message;
    }

    /** {@code ignoreKeys: ['scenes']}（{@code GraphDeployDiff} 的调用点口径）。 */
    private static final class GraphDeployDiffIgnoreKeys {
        private static final List<String> SCENES = List.of("scenes");

        private GraphDeployDiffIgnoreKeys() {
        }
    }
}
