package com.graphbuilder.core.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.json.Timestamps;
import com.graphbuilder.core.logging.AppLog;
import com.graphbuilder.core.logging.AppLogger;
import com.graphbuilder.core.text.JsNumbers;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;

/**
 * 部署清单（Deploy Manifest）：记录「上一轮成功部署」无法从库内容反推的两类事实。
 *
 * <p>移植自 {@code tools/graph-backend/deploy-manifest.js}（上游 commit {@code f07499e}，
 * 边数口径修正来自 {@code e8b640e}）。
 *
 * <p>① 模型/维度/方言指纹：向量本身不记录由哪个模型生成，事后无法判断新旧；<br>
 * ② 上一轮确认成功的应有数量：用来判断本次回读到的基线是否完整。
 *
 * <p>存储两层（详见 {@code docs/modules/graph-database-sync.md} 的「部署清单」一节）：
 * <ul>
 *   <li>L2 目标库内 {@code DeployMeta} 顶点（权威，随库备份/迁移）；</li>
 *   <li>L1 {@code data/deploy-manifests.json}（快速读取、离线兜底）。</li>
 * </ul>
 *
 * <p>读取顺序 L2 → L1 → {@code manifest_missing}；写入顺序 L2 → L1（都发生在闭合 ok 之后）。
 * 任意一层失败都不阻断部署：最坏情况是下一轮读不到清单，触发一次保守的全量向量重写。
 *
 * <p><b>与 Node 的两处刻意偏离</b>：
 * <ul>
 *   <li>{@link #defaultManifestPath(Map)} 以<b>进程工作目录</b>为基准解析 {@code data/deploy-manifests.json}，
 *       Node 是以 {@code __dirname/../..}（仓库根）为基准。Java 侧没有 __dirname 概念，
 *       而服务进程的工作目录就是部署根目录，语义等价；单测/联调一律显式传
 *       {@code DeployRequest.manifestPath}（对应 Node 的 {@code ORG_GRAPH_MANIFEST_PATH}），不依赖默认值。</li>
 *   <li>{@link #readGraphMeta}/{@link #writeGraphMeta} 的 L2 通道用同包的
 *       {@link Neo4jDriver.Session} 与 {@link HugeGraphClient}，语句文本与 Node 逐字一致。</li>
 * </ul>
 */
public final class DeployManifest {

    /** 清单 schema 版本；不匹配一律按坏记录处理（{@code manifest_version_unsupported}）。 */
    public static final double SCHEMA_VERSION = 1d;

    /** L2 读取超时：清单只是加速信息，卡住连接不值得拖慢部署。 */
    public static final long GRAPH_META_TIMEOUT_MS = 3000L;

    /** 参与「两层一致性」与「基线门禁」比对的计数字段（顺序即报告里的字段顺序）。 */
    public static final List<String> COUNT_FIELDS = List.of("nodes", "edges", "scenes", "sceneTexts");

    /**
     * 基线只统计三类业务关系边。回读时还会带出 FunctionNode → Scene 的场景锚定边，
     * 它不进入清单计数；若一并统计，只要图里有场景，基线边数就会比清单多，
     * 门禁会永久报 {@code baseline_count_mismatch:edges}（上游 commit {@code e8b640e} 修的正是这个）。
     */
    public static final Set<String> COUNTED_EDGE_TYPES =
            new LinkedHashSet<>(List.of("HAS_CHILD", "SAME_AS", "CONFUSABLE_WITH"));

    private static final AppLogger LOG = AppLog.createLogger("deploy-manifest");

    /** L2 超时用的守护线程池：读取走 {@code Future.get(timeout)}，超时立刻放弃。 */
    private static final ExecutorService META_POOL = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "deploy-manifest-meta");
        thread.setDaemon(true);
        return thread;
    });

    private DeployManifest() {
    }

    // ── 基础助手 ──

    /**
     * 默认清单文件；单测通过 {@code ORG_GRAPH_MANIFEST_PATH} 指向临时文件，避免污染 {@code data/}。
     */
    public static Path defaultManifestPath(Map<String, String> env) {
        String raw = env == null ? null : env.get("ORG_GRAPH_MANIFEST_PATH");
        String override = raw == null ? "" : JsonValues.jsTrim(raw);
        if (!override.isEmpty()) {
            return Paths.get(override).toAbsolutePath().normalize();
        }
        return Paths.get("data").resolve("deploy-manifests.json").toAbsolutePath().normalize();
    }

    /**
     * {@code new Date().toISOString()} 的等价物。
     *
     * <p>时钟由调用方注入（两个图后端本来就持有 {@code LongSupplier clock}），
     * null 时取系统时间——这样对拍 golden 里的 {@code deployedAt} / {@code updated_at}
     * 才是可复算的（Node 侧由 dump 脚本把全局 {@code Date} 钉住达到同样效果）。
     */
    private static String isoNow(LongSupplier clock) {
        return Timestamps.iso(clock == null
                ? java.time.Instant.now() : java.time.Instant.ofEpochMilli(clock.getAsLong()));
    }

    /** sha256 前 16 位：清单里只当「指纹」用，不需要全长。 */
    public static String sha16(String text) {
        return Json.sha256Hex(text).substring(0, 16);
    }

    /** 一张图在一个目标库上的清单键：{@code <graphId>::<targetId>}。 */
    public static String manifestKey(String graphId, String targetId) {
        return graphId + "::" + targetId;
    }

    /**
     * 当前向量化配置指纹：provider/model/dim/apiStyle 任一变化都意味着旧向量不可比。
     *
     * <p>键序 {@code version, provider, model, dim, apiStyle, key} 与 Node 一致；
     * {@code key} 的原文用 JS 的 {@code String()} 口径拼接（数字走 {@link JsNumbers#toString(double)}）。
     */
    public static ObjectNode embeddingFingerprint(JsonNode status) {
        JsonNode source = status == null ? Json.obj() : status;
        String apiStyleRaw = JsonValues.jsString(source.get("apiStyle"));
        String apiStyle = apiStyleRaw.isEmpty() ? "openai" : apiStyleRaw;
        String provider = JsonValues.jsString(source.get("provider"));
        String model = JsonValues.jsString(source.get("model"));
        String dim = JsNumbers.toString(JsonValues.jsNumber(source.get("dim")));
        ObjectNode fingerprint = Json.obj();
        fingerprint.put("version", "v1");
        fingerprint.set("provider", orNull(source.get("provider")));
        fingerprint.set("model", orNull(source.get("model")));
        fingerprint.set("dim", orNull(source.get("dim")));
        fingerprint.put("apiStyle", apiStyle);
        fingerprint.put("key", sha16(provider + "|" + model + "|" + dim + "|" + apiStyle));
        return fingerprint;
    }

    /** JS 的 {@code undefined} 值在 JSON 里落成 {@code null}（键必须保留，摘要口径依赖它）。 */
    private static JsonNode orNull(JsonNode value) {
        return value == null || value.isMissingNode() ? NullNode.getInstance() : value;
    }

    // ── 清单校验 / 构造 ──

    /**
     * 校验清单有效性：避免读到一条坏记录就当成有效。
     *
     * <p>{@code payload} 允许三种形态（与 Node 的 {@code typeof payload === 'string' ? JSON.parse(payload) : payload}
     * 对齐）：JSON 文本（Neo4j 的 {@code m.payload} 属性）、已解析的 {@link JsonNode}（HugeGraph 的
     * {@code valueMap} 行）、传输层给的 {@code Map}。
     */
    public static Parsed parseManifest(Object payload, String key) {
        JsonNode manifest;
        try {
            manifest = asNode(payload);
        } catch (RuntimeException failure) {
            return Parsed.failure("manifest_parse_error");
        }
        if (!JsonValues.truthy(manifest) || !JsonValues.isObject(manifest)) {
            return Parsed.failure("manifest_version_unsupported");
        }
        if (JsonValues.jsNumber(manifest.get("schemaVersion")) != SCHEMA_VERSION
                || !JsonValues.isFiniteNumber(manifest.get("schemaVersion"))) {
            return Parsed.failure("manifest_version_unsupported");
        }
        if (!key.equals(JsonValues.jsString(manifest.get("key")))) {
            return Parsed.failure("manifest_key_mismatch");
        }
        JsonNode embedding = manifest.get("embedding");
        if (!JsonValues.truthy(embedding) || !JsonValues.truthy(embedding.get("key"))) {
            return Parsed.failure("manifest_embedding_missing");
        }
        JsonNode counts = manifest.get("counts");
        for (String field : COUNT_FIELDS) {
            JsonNode value = counts == null ? null : counts.get(field);
            if (!JsonValues.isFiniteNumber(value) || JsonValues.jsNumber(value) < 0d) {
                return Parsed.failure("manifest_counts_invalid:" + field);
            }
        }
        return Parsed.success((ObjectNode) manifest);
    }

    /**
     * {@code JSON.parse} 的等价物；解析失败抛 {@link IllegalArgumentException}。
     *
     * <p>文本型 {@link JsonNode} 必须再解一层：HugeGraph 的 {@code valueMap(true)} 把
     * {@code payload} 当字符串返回（{@code TextNode}），预演复用基线连接时
     * {@code ServerBaselineReader.toJsonNode} 也只会包成 {@code TextNode}。
     * 少这一层会让 L2 清单一律被判成 {@code manifest_version_unsupported}，
     * 从而静默退回本地文件（表现为「图库元数据不可用」）。
     */
    private static JsonNode asNode(Object payload) {
        if (payload == null) {
            return NullNode.getInstance();
        }
        if (payload instanceof JsonNode node) {
            return node.isTextual() ? parseText(node.asText()) : node;
        }
        if (payload instanceof String text) {
            return parseText(text);
        }
        return Json.mapper().valueToTree(payload);
    }

    private static JsonNode parseText(String text) {
        try {
            return Json.parseStrict(text);
        } catch (RuntimeException failure) {
            throw new IllegalArgumentException(failure.getMessage(), failure);
        }
    }

    /** 载荷是否为「JS 意义上的真值」（空字符串 / null / undefined 都算读不到）。 */
    private static boolean truthyPayload(Object payload) {
        if (payload == null) {
            return false;
        }
        if (payload instanceof String text) {
            return !text.isEmpty();
        }
        if (payload instanceof JsonNode node) {
            return JsonValues.truthy(node);
        }
        return true;
    }

    /** 构建待写入的清单载荷（{@code schemaVersion} / {@code key} 统一在此补齐）。 */
    public static ObjectNode buildManifest(BuildSpec spec) {
        JsonNode embedding = orNull(spec.embedding());
        JsonNode counts = spec.counts() == null ? Json.obj() : spec.counts();
        ObjectNode manifest = Json.obj();
        manifest.put("key", spec.key());
        Json.putNumber(manifest, "schemaVersion", SCHEMA_VERSION);
        manifest.put("graphId", spec.graphId());
        manifest.put("targetId", spec.targetId());
        ObjectNode embeddingNode = Json.obj();
        embeddingNode.set("key", orNull(embedding.get("key")));
        embeddingNode.set("provider", orNull(embedding.get("provider")));
        embeddingNode.set("model", orNull(embedding.get("model")));
        embeddingNode.set("dim", orNull(embedding.get("dim")));
        manifest.set("embedding", embeddingNode);
        ObjectNode countsNode = Json.obj();
        for (String field : COUNT_FIELDS) {
            Json.putNumber(countsNode, field, numberOrZero(counts.get(field)));
        }
        manifest.set("counts", countsNode);
        String mode = spec.mode();
        manifest.put("mode", mode == null || mode.isEmpty() ? "incremental" : mode);
        String deployedAt = spec.deployedAt();
        manifest.put("deployedAt", deployedAt == null || deployedAt.isEmpty() ? isoNow(spec.clock()) : deployedAt);
        return manifest;
    }

    /** 两层清单语义是否一致（只比指纹与数量，{@code deployedAt} 每轮都不同）。 */
    public static boolean sameManifest(JsonNode left, JsonNode right) {
        if (!JsonValues.truthy(left) || !JsonValues.truthy(right)) {
            return false;
        }
        String leftKey = JsonValues.jsString(left.path("embedding").get("key"));
        String rightKey = JsonValues.jsString(right.path("embedding").get("key"));
        if (!leftKey.equals(rightKey)) {
            return false;
        }
        for (String field : COUNT_FIELDS) {
            if (JsonValues.jsNumber(left.path("counts").get(field))
                    != JsonValues.jsNumber(right.path("counts").get(field))) {
                return false;
            }
        }
        return true;
    }

    /**
     * 向量写入决策：
     * <ul>
     *   <li>读不到有效清单（missing/invalid）→ 无法证明库内向量由当前模型生成，确定性全量重写；</li>
     *   <li>指纹变化 → 模型/端点/维度/方言变了，旧向量与新向量不可比，全量重写；</li>
     *   <li>其余 → 按 {@code pendingKeys} 增量写。</li>
     * </ul>
     */
    public static Decision decideVectorRewrite(ReadResult read, JsonNode fingerprint) {
        if (read == null || read.manifest() == null) {
            String reason = read == null || read.reason() == null || read.reason().isEmpty()
                    ? "manifest_missing" : read.reason();
            return new Decision(true, reason);
        }
        String stored = JsonValues.jsString(read.manifest().path("embedding").get("key"));
        String current = JsonValues.jsString(fingerprint == null ? null : fingerprint.get("key"));
        if (!stored.equals(current)) {
            return new Decision(true, "embedding_changed");
        }
        return new Decision(false, null);
    }

    /** {@code countBusinessEdges}：只数三类业务关系边（见 {@link #COUNTED_EDGE_TYPES}）。 */
    public static double countBusinessEdges(JsonNode edges) {
        if (!JsonValues.isArray(edges)) {
            return 0d;
        }
        double counted = 0d;
        for (JsonNode edge : edges) {
            JsonNode label = edge == null ? null : edge.get("label");
            if (!JsonValues.truthy(label)) {
                label = edge == null ? null : edge.get("type");
            }
            String text = JsonValues.jsString(label).toUpperCase(Locale.ROOT);
            if (COUNTED_EDGE_TYPES.contains(text)) {
                counted += 1d;
            }
        }
        return counted;
    }

    /** 从回读的原始集合推导计数（基线门禁与清单写入共用同一口径）。 */
    public static ObjectNode countsFromRaw(JsonNode raw) {
        JsonNode source = raw == null ? Json.obj() : raw;
        ObjectNode counts = Json.obj();
        Json.putNumber(counts, "nodes", lengthOf(source.get("vertices")));
        Json.putNumber(counts, "edges", countBusinessEdges(source.get("edges")));
        Json.putNumber(counts, "scenes", lengthOf(source.get("scenes")));
        Json.putNumber(counts, "sceneTexts", lengthOf(source.get("sceneTexts")));
        return counts;
    }

    private static double lengthOf(JsonNode value) {
        return JsonValues.isArray(value) ? value.size() : 0d;
    }

    /** {@code Number(x) || 0}：NaN / 0 / 非数字一律落 0。 */
    private static double numberOrZero(JsonNode value) {
        if (!JsonValues.isFiniteNumber(value)) {
            return 0d;
        }
        double number = JsonValues.jsNumber(value);
        return number == 0d || Double.isNaN(number) ? 0d : number;
    }

    /**
     * 基线可信度门禁：比较「这次现场回读到的库」与「上次确认成功的库」。
     * 基线数量不落库——每次都能重新读出来，落库会制造第二个事实源。
     *
     * @param baseline {@code { raw }} 或 {@code { counts }}（路由侧已算好时用后者）
     */
    public static Gate baselineSane(JsonNode baseline, JsonNode manifest, String graphId) {
        if (!JsonValues.truthy(manifest)
                || (graphId != null && !graphId.isEmpty()
                        && !graphId.equals(JsonValues.jsString(manifest.get("graphId"))))) {
            return new Gate(false, "no_manifest", null, null);
        }
        JsonNode source = baseline == null ? Json.obj() : baseline;
        JsonNode counts = JsonValues.truthy(source.get("counts"))
                ? source.get("counts").deepCopy()
                : countsFromRaw(source.get("raw"));
        JsonNode expected = manifest.get("counts");
        for (String field : COUNT_FIELDS) {
            double actual = numberField(counts, field);
            double wanted = JsonValues.jsNumber(expected == null ? null : expected.get(field));
            if (Double.isNaN(actual) || actual != wanted) {
                return new Gate(false, "baseline_count_mismatch:" + field, counts, expected);
            }
        }
        return new Gate(true, null, counts, null);
    }

    /** {@code Number(counts[field])}：非数字保持 NaN，交由调用方判定「不符」。 */
    private static double numberField(JsonNode counts, String field) {
        JsonNode value = counts == null ? null : counts.get(field);
        if (value == null || value.isMissingNode() || value.isNull()) {
            return Double.NaN;
        }
        return JsonValues.jsNumber(value);
    }

    /**
     * 部署门禁：把「读清单结果 + 本次基线计数」翻译成降级决策。
     * <ul>
     *   <li>无有效清单 → 不降级（首次/清单丢失：走 {@code rewriteAll} 重写向量即可）；</li>
     *   <li>有清单但调用方没给计数 → 不降级（CLI 等场景无法判定）；</li>
     *   <li>有清单且计数不符 → 降级全量。</li>
     * </ul>
     */
    public static Gate evaluateBaselineGate(ReadResult read, JsonNode baselineCounts, String graphId) {
        if (read == null || read.manifest() == null) {
            return new Gate(true, "manifest_missing", null, null);
        }
        if (!JsonValues.truthy(baselineCounts)) {
            return new Gate(true, "baseline_counts_unavailable", null, null);
        }
        ObjectNode baseline = Json.obj();
        baseline.set("counts", baselineCounts);
        return baselineSane(baseline, read.manifest(), graphId);
    }

    // ── L1：本地 JSON 文件 ──

    /** 读本地清单里 {@code key} 对应的那条；文件不存在或损坏一律返回 {@code null}（由 L2 兜底）。 */
    public static JsonNode readManifestFile(Path filePath, String key) {
        Path file = filePath == null ? defaultManifestPath(null) : filePath;
        JsonNode parsed;
        try {
            parsed = Json.parseStrict(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException failure) {
            return null;
        }
        if (!JsonValues.isObject(parsed)) {
            return null;
        }
        JsonNode entry = parsed.get(key);
        return entry == null || entry.isMissingNode() || !JsonValues.truthy(entry) ? null : entry;
    }

    /** 原子写：临时文件 + rename，避免进程中断留下半个 JSON。 */
    private static void atomicWriteJson(Path filePath, JsonNode value) throws IOException {
        Path file = filePath == null ? defaultManifestPath(null) : filePath;
        Path parent = file.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tmp = file.resolveSibling(file.getFileName() + "." + ProcessHandle.current().pid() + ".tmp");
        Files.write(tmp, Json.writePretty(value).getBytes(StandardCharsets.UTF_8));
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
    }

    /** 写入/更新本地清单中的一条记录（首次写入或文件损坏时重建整份文件）。 */
    public static void writeManifestFile(Path filePath, String key, JsonNode payload) throws IOException {
        Path file = filePath == null ? defaultManifestPath(null) : filePath;
        ObjectNode current;
        try {
            JsonNode parsed = Json.parseStrict(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
            current = JsonValues.isObject(parsed) ? (ObjectNode) parsed : Json.obj();
        } catch (IOException | RuntimeException failure) {
            current = Json.obj();
        }
        current.set(key, payload == null ? NullNode.getInstance() : payload);
        atomicWriteJson(file, current);
    }

    // ── L2：目标库 DeployMeta 顶点 ──
    // meta_key 刻意不使用 graph_id：preClean 的 MATCH (n) WHERE n.graph_id = $gid
    // DETACH DELETE n 不会命中，清单不会随业务数据一起被清掉。

    /** Neo4j 读清单（语句与 Node 逐字一致）。 */
    public static final String NEO4J_READ_META =
            "MATCH (m:DeployMeta {meta_key: $key}) RETURN m.payload AS payload LIMIT 1";

    /** Neo4j 写清单（语句与 Node 逐字一致）。 */
    public static final String NEO4J_WRITE_META =
            "MERGE (m:DeployMeta {meta_key: $key}) SET m.payload = $payload, m.updated_at = $now";

    /** HugeGraph 读清单（Gremlin 脚本与 Node 逐字一致）。 */
    public static final String HUGEGRAPH_READ_META =
            "g.V().hasLabel('DeployMeta').has('meta_key', k).valueMap(true)";

    /**
     * HugeGraph 写清单（Gremlin 脚本与 Node 逐字一致）。
     *
     * <p>{@code DeployMeta} 在 schema 里是 {@code CUSTOMIZE_STRING} 主键策略：{@code addV}
     * 必须显式给 {@code T.id}，否则 HugeGraph 报 "Must customize vertex string id..."
     * （Node {@code 7a12af5}），清单永远写不进去。
     */
    public static final String HUGEGRAPH_WRITE_META =
            "g.V().hasLabel('DeployMeta').has('meta_key', k).fold().coalesce(unfold(), "
                    + "addV('DeployMeta').property(T.id, k)).property('meta_key', k)"
                    + ".property('payload', p).property('updated_at', t)";

    /**
     * 顺序敏感的参数表：{@code Map.of} 的迭代顺序带每 JVM 随机盐，会让假驱动录到的
     * {@code params} 键序在两次运行之间漂移，因此这里固定用插入序（与 Node 的对象字面量一致）。
     */
    private static Map<String, Object> orderedParams(Object... pairs) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int index = 0; index < pairs.length; index += 2) {
            map.put((String) pairs[index], pairs[index + 1]);
        }
        return map;
    }

    /** {@code Promise.race([task, timeout])} 的等价物：超时抛「DeployMeta 读取超时（3000ms）」。 */
    private static <T> T withTimeout(Callable<T> task) {
        Future<T> future = META_POOL.submit(task);
        try {
            return future.get(GRAPH_META_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException timeout) {
            future.cancel(true);
            throw new IllegalStateException("DeployMeta 读取超时（" + GRAPH_META_TIMEOUT_MS + "ms）");
        } catch (InterruptedException interrupted) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("DeployMeta 读取被中断", interrupted);
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException(cause == null ? failure.getMessage() : cause.getMessage(), cause);
        }
    }

    /**
     * 读 L2 的 {@code DeployMeta.payload}：Neo4j 走 session，HugeGraph 走 gremlin。
     * 未知后端 / 缺少通道 → {@code null}（与 Node 的 {@code return null} 一致）。
     */
    public static Object readGraphMeta(MetaArgs args) {
        if ("neo4j".equals(args.backend())) {
            if (args.session() == null) {
                return null;
            }
            Neo4jDriver.Result result =
                    withTimeout(() -> args.session().run(NEO4J_READ_META, orderedParams("key", args.key())));
            Neo4jDriver.Record record = result == null ? null : result.first();
            return record == null ? null : record.get("payload");
        }
        if ("hugegraph".equals(args.backend())) {
            if (args.client() == null) {
                return null;
            }
            ObjectNode bindings = Json.obj();
            bindings.put("k", args.key());
            JsonNode data = withTimeout(() -> args.client().gremlin(HUGEGRAPH_READ_META, bindings));
            JsonNode row = JsonValues.isArray(data) && data.size() > 0 ? data.get(0) : null;
            if (row == null) {
                return null;
            }
            JsonNode value = row.get("payload");
            if (JsonValues.isArray(value)) {
                return value.size() == 0 ? null : value.get(0);
            }
            return value == null || value.isMissingNode() ? null : value;
        }
        return null;
    }

    /** 写 L2 的 {@code DeployMeta}：失败必须抛出，由 {@link #writeDeployManifest} 降级成告警。 */
    public static void writeGraphMeta(MetaArgs args, Object payload) {
        String body = payload instanceof String text ? text : Json.stringify(asNode(payload));
        String now = isoNow(args.clock());
        if ("neo4j".equals(args.backend())) {
            if (args.session() == null) {
                throw new IllegalStateException("缺少 Neo4j session");
            }
            args.session().run(NEO4J_WRITE_META, orderedParams("key", args.key(), "payload", body, "now", now));
            return;
        }
        if ("hugegraph".equals(args.backend())) {
            if (args.client() == null) {
                throw new IllegalStateException("缺少 HugeGraph client");
            }
            ObjectNode bindings = Json.obj();
            bindings.put("k", args.key());
            bindings.put("p", body);
            bindings.put("t", now);
            args.client().gremlin(HUGEGRAPH_WRITE_META, bindings);
            return;
        }
        throw new IllegalStateException("未知后端: " + args.backend());
    }

    /**
     * 读取部署清单（对外唯一入口，调用方不感知两层细节）。
     *
     * <p>顺序 L2 → L1；两层都拿不到有效记录时 {@code source = missing}，
     * 并按「有没有报错」区分 {@code manifest_invalid} / {@code manifest_missing}。
     */
    public static ReadResult readDeployManifest(ReadArgs args) {
        String key = manifestKey(args.graphId(), args.targetId());
        ObjectNode manifest = null;
        String source = "missing";
        String graphError = null;
        String fileError = null;
        boolean conflict = false;

        // ① L2：目标库内 DeployMeta（权威）
        try {
            // 预置优先：预演没有可持续的 session/client（基线读完即关），
            // 但又不该因此丢掉 L2 ⇒ 由调用方在同一次连接里把 payload 带出来。
            Object payload = args.presetPresent()
                    ? args.presetGraphPayload()
                    : readGraphMeta(new MetaArgs(args.backend(), key, args.client(), args.session()));
            if (truthyPayload(payload)) {
                Parsed parsed = parseManifest(payload, key);
                if (parsed.ok()) {
                    manifest = parsed.manifest();
                    source = "graph";
                } else {
                    graphError = parsed.reason();
                }
            }
        } catch (RuntimeException failure) {
            // 连接失败 / 旧版本无 DeployMeta label / 超时：一律降级，不阻断部署
            graphError = failure.getMessage();
        }

        // ② L1：本地文件
        try {
            JsonNode payload = readManifestFile(args.filePath(), key);
            if (JsonValues.truthy(payload)) {
                Parsed parsed = parseManifest(payload, key);
                if (parsed.ok()) {
                    if (manifest == null) {
                        manifest = parsed.manifest();
                        source = "file";
                    } else if (!sameManifest(manifest, parsed.manifest())) {
                        conflict = true;
                    }
                } else {
                    fileError = parsed.reason();
                }
            }
        } catch (RuntimeException failure) {
            fileError = failure.getMessage();
        }

        // ③ 都没有 / 都不可用
        String reason = null;
        if (manifest == null) {
            source = "missing";
            reason = graphError != null || fileError != null ? "manifest_invalid" : "manifest_missing";
        }
        ReadResult result = new ReadResult(manifest, source, reason, graphError, fileError, conflict);
        if (conflict) {
            LOG.warn("manifest L2/L1 不一致，以图库 DeployMeta 为准", AppLog.fields()
                    .put("key", key)
                    .put("graph", JsonValues.jsString(manifest.path("embedding").get("key")))
                    .build());
        }
        return result;
    }

    /**
     * 写入部署清单：先 L2 后 L1，任意一层失败都不让部署失败。
     * 调用时机必须是闭合 {@code ok === true} 之后。
     */
    public static WriteResult writeDeployManifest(WriteArgs args) {
        ObjectNode payload = Json.obj();
        if (args.manifest() != null && args.manifest().isObject()) {
            payload.setAll((ObjectNode) args.manifest());
        }
        payload.put("key", args.key());
        Json.putNumber(payload, "schemaVersion", SCHEMA_VERSION);
        boolean graphOk = false;
        boolean fileOk = false;
        try {
            writeGraphMeta(new MetaArgs(args.backend(), args.key(), args.client(), args.session(), args.clock()),
                    payload);
            graphOk = true;
        } catch (RuntimeException failure) {
            LOG.warn("DeployMeta 写入失败，保留本地文件", AppLog.fields()
                    .put("key", args.key())
                    .put("error", failure.getMessage())
                    .build());
        }
        try {
            writeManifestFile(args.filePath(), args.key(), payload);
            fileOk = true;
        } catch (IOException | RuntimeException failure) {
            LOG.warn("manifest 本地文件写入失败", AppLog.fields()
                    .put("key", args.key())
                    .put("error", failure.getMessage())
                    .build());
        }
        return new WriteResult(graphOk, fileOk);
    }

    /**
     * 闭合通过后落清单：计数一律取「实际回读值」（与闭合判定同源）。
     * 失败轮次不会走到这里，因此清单始终代表最近一次验证成功的状态。
     */
    public static WriteResult persistManifest(PersistArgs args) {
        String key = manifestKey(args.graphId(), args.targetKey());
        JsonNode closure = args.closure() == null ? Json.obj() : args.closure();
        JsonNode actual = JsonValues.truthy(closure.get("actual")) ? closure.get("actual") : Json.obj();
        JsonNode nodes = JsonValues.truthy(actual.get("nodes")) ? actual.get("nodes") : Json.obj();
        JsonNode edges = JsonValues.truthy(actual.get("edges")) ? actual.get("edges") : Json.obj();
        JsonNode vectors = JsonValues.truthy(actual.get("vectors")) ? actual.get("vectors") : Json.obj();
        ObjectNode counts = Json.obj();
        Json.putNumber(counts, "nodes", numberOrZero(nodes.get("total")));
        Json.putNumber(counts, "edges", numberOrZero(edges.get("hasChild"))
                + numberOrZero(edges.get("sameAs")) + numberOrZero(edges.get("confusableWith")));
        Json.putNumber(counts, "scenes", numberOrZero(vectors.get("scene")));
        Json.putNumber(counts, "sceneTexts", numberOrZero(vectors.get("sceneText")));
        ObjectNode manifest = buildManifest(new BuildSpec(key, args.graphId(), args.targetKey(),
                embeddingFingerprint(args.embeddingStatus()), counts, args.mode(), null, args.clock()));
        JsonNode namespaces = args.graphNamespaces();
        if (namespaces != null && namespaces.isObject() && !namespaces.isEmpty()) {
            manifest.set("graphNamespaces", namespaces);
        }
        return writeDeployManifest(new WriteArgs(args.backend(), key, manifest,
                args.client(), args.session(), args.filePath(), args.clock()));
    }

    // ── 值对象 ──

    /** {@code parseManifest} 的结果：{@code ok} + 失败原因码 / 成功时的清单。 */
    public record Parsed(boolean ok, String reason, ObjectNode manifest) {

        static Parsed failure(String reason) {
            return new Parsed(false, reason, null);
        }

        static Parsed success(ObjectNode manifest) {
            return new Parsed(true, null, manifest);
        }
    }

    /** {@code decideVectorRewrite} 的结果：是否整表重写 + 原因码（可空）。 */
    public record Decision(boolean rewriteAll, String reason) {

        /** {@code { rewriteAll, reason }}，键序与 Node 一致。 */
        public ObjectNode toJson() {
            ObjectNode node = Json.obj();
            node.put("rewriteAll", rewriteAll);
            if (reason == null) {
                node.putNull("reason");
            } else {
                node.put("reason", reason);
            }
            return node;
        }
    }

    /** 基线门禁结果；{@code counts} / {@code expectedCounts} 缺省时不写键（对齐 Node 的对象字面量）。 */
    public record Gate(boolean ok, String reason, JsonNode counts, JsonNode expectedCounts) {

        /** {@code { ok, reason?, counts?, expectedCounts? }}，键序与 Node 一致。 */
        public ObjectNode toJson() {
            ObjectNode node = Json.obj();
            node.put("ok", ok);
            if (reason != null) {
                node.put("reason", reason);
            }
            if (counts != null) {
                node.set("counts", counts);
            }
            if (expectedCounts != null) {
                node.set("expectedCounts", expectedCounts);
            }
            return node;
        }
    }

    /** {@code readDeployManifest} 的结果。 */
    public record ReadResult(ObjectNode manifest, String source, String reason,
                             String graphError, String fileError, boolean conflict) {

        /**
         * {@code { manifest, source, graphError, fileError, conflict, reason? }}；
         * {@code reason} 是最后补写的键，因此排在末位（与 Node 的对象构造顺序一致）。
         */
        public ObjectNode toJson() {
            ObjectNode node = Json.obj();
            node.set("manifest", manifest == null ? NullNode.getInstance() : manifest);
            node.put("source", source);
            node.put("graphError", graphError);
            node.put("fileError", fileError);
            node.put("conflict", conflict);
            if (reason != null) {
                node.put("reason", reason);
            }
            return node;
        }
    }

    /** {@code writeDeployManifest} 的结果：两层各自是否写成功。 */
    public record WriteResult(boolean graphOk, boolean fileOk) {

        /** {@code { graphOk, fileOk }}，键序与 Node 一致。 */
        public ObjectNode toJson() {
            ObjectNode node = Json.obj();
            node.put("graphOk", graphOk);
            node.put("fileOk", fileOk);
            return node;
        }
    }

    /** {@code buildManifest} 的入参（Node 的解构对象）。 */
    public record BuildSpec(String key, String graphId, String targetId,
                            JsonNode embedding, JsonNode counts, String mode, String deployedAt,
                            LongSupplier clock) {

        /** 不带时钟的便捷构造（取系统时间）。 */
        public BuildSpec(String key, String graphId, String targetId,
                         JsonNode embedding, JsonNode counts, String mode, String deployedAt) {
            this(key, graphId, targetId, embedding, counts, mode, deployedAt, null);
        }
    }

    /** L2 通道参数：后端名 + 清单键 + 两条可选连接。 */
    public record MetaArgs(String backend, String key, HugeGraphClient client, Neo4jDriver.Session session,
                           LongSupplier clock) {

        /** 不带时钟的便捷构造（取系统时间）。 */
        public MetaArgs(String backend, String key, HugeGraphClient client, Neo4jDriver.Session session) {
            this(backend, key, client, session, null);
        }
    }

    /**
     * {@code readDeployManifest} 入参。
     *
     * <p>{@code presetPresent} 对应 Node 的 {@code presetGraphPayload !== undefined}：
     * 调用方（预演）已经用自己那条活连接读到 DeployMeta 原文，就把它预置进来，
     * 交给本方法统一做校验与降级；{@code presetPresent=false} 表示未预置，按原逻辑现读。
     * 预置但值为 {@code null} 表示「读过但没有」，同样会走 L1 兜底。
     */
    public record ReadArgs(String backend, String graphId, String targetId,
                           HugeGraphClient client, Neo4jDriver.Session session, Path filePath,
                           boolean presetPresent, Object presetGraphPayload) {

        /** 未预置（按原逻辑现读 L2）的便捷构造。 */
        public ReadArgs(String backend, String graphId, String targetId,
                        HugeGraphClient client, Neo4jDriver.Session session, Path filePath) {
            this(backend, graphId, targetId, client, session, filePath, false, null);
        }

        /** 预置 L2 原文的构造：{@code presetGraphPayload} 为 null 表示读过但没有。 */
        public static ReadArgs withPreset(String backend, String graphId, String targetId,
                                          HugeGraphClient client, Neo4jDriver.Session session,
                                          Path filePath, Object presetGraphPayload) {
            return new ReadArgs(backend, graphId, targetId, client, session, filePath, true, presetGraphPayload);
        }
    }

    /** {@code writeDeployManifest} 入参。 */
    public record WriteArgs(String backend, String key, JsonNode manifest,
                            HugeGraphClient client, Neo4jDriver.Session session, Path filePath,
                            LongSupplier clock) {

        /** 不带时钟的便捷构造（取系统时间）。 */
        public WriteArgs(String backend, String key, JsonNode manifest,
                         HugeGraphClient client, Neo4jDriver.Session session, Path filePath) {
            this(backend, key, manifest, client, session, filePath, null);
        }
    }

    /**
     * {@code persistManifest} 入参；{@code embeddingStatus} 是当前向量化状态（供指纹计算）。
     * {@code graphNamespaces} 是「图谱+kind → 向量命名空间」的登记表（隔离模式才有值）。
     */
    public record PersistArgs(String backend, String graphId, String targetKey, JsonNode closure, String mode,
                              Neo4jDriver.Session session, HugeGraphClient client, Path filePath,
                              JsonNode embeddingStatus, JsonNode graphNamespaces, LongSupplier clock) {
    }
}
