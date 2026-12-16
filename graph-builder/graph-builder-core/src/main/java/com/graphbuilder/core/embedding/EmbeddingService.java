package com.graphbuilder.core.embedding;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.JsErrorName;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.logging.AppLog;
import com.graphbuilder.core.logging.AppLogger;
import com.graphbuilder.core.text.JsNumbers;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * 公共语义向量化服务。移植自 {@code tools/embedding-service.js}。
 *
 * <p>草稿试问 / 发布导出 / 图谱部署三处复用同一份实现与同一份磁盘缓存
 * （{@code data/embeddings-cache.json}，键是 {@code sha256(model + '\u0000' + text)}）。
 *
 * <p>几处必须逐字对齐的语义（都是 Node 侧踩过坑后写死在注释里的）：
 * <ul>
 *   <li><b>加载与落盘同方向</b>：{@link #latestEntries} 取尾部 N 条。历史上加载曾用
 *       {@code slice(0, n)}（头部最旧）而落盘用 {@code slice(-n)}（尾部最新），方向相反，
 *       条目超上限后会「加载最旧、保存最新」来回丢弃有效缓存；</li>
 *   <li><b>加载上限取磁盘/内存更严的一个</b>：只按磁盘上限（50000）截断的话，重启后会把
 *       超出内存上限的历史条目全读回来、下次落盘又原样写回，配置的上限永远不生效；</li>
 *   <li><b>{@code limit <= 0} 一律返回空</b>：{@code slice(-0) === slice(0)} 会返回全部，是个易踩的坑；</li>
 *   <li><b>同批去重</b>：同一份素材里重复文本只请求一次，第二遍按 key 重放回填。</li>
 * </ul>
 *
 * <p><b>日志</b>：模块名 {@code embedding}（与 Node 的 {@code createLogger('embedding')} 同名）。
 * 配置非法与落盘失败这两条既是日志又是<b>可观测量</b>——Node 的对拍脚本打桩
 * {@code console.warn} 收集整行文本，因此 {@link #configWarning()} / {@link #flushError()}
 * 返回的是 {@code AppLog} 渲染后的<b>完整一行</b>（含时间戳、级别、模块与结构化上下文），
 * 由 {@link #captureLog} 在写出的同时截一份下来，绝不在 Java 侧另拼一遍。
 *
 * <p><b>与 Node 的一处实现差异</b>：Node 用 {@code Promise.all} 两两并发，进度事件在各组的
 * 微任务里发出；Java 侧同样两两并发（{@link #CONCURRENCY} 线程），但把进度事件推迟到
 * 这一对<b>都完成之后</b>按组序发出。因为 {@code done} 是累加值，两种写法产出的事件序列
 * 完全一致，而 Java 版不依赖线程调度，对拍可复现。
 */
public final class EmbeddingService {

    /** 磁盘缓存条目上限（超出时截断保留最新）。 */
    public static final int DISK_CACHE_LIMIT = 50_000;

    /** 内存缓存条目上限的缺省值。 */
    public static final int MEM_CACHE_LIMIT_DEFAULT = 20_000;

    /** {@code options.cache} 认的三个值；其它值一律报「未知的向量缓存模式」。 */
    public static final Set<String> CACHE_MODES =
            Collections.unmodifiableSet(new LinkedHashSet<>(List.of("readwrite", "read", "off")));

    /** 落盘去抖窗口：{@code setTimeout(flushDiskCache, 2000)}。 */
    private static final long FLUSH_DELAY_MS = 2_000L;

    /** 批量请求的并发度（Node 是 {@code for (i += 2) Promise.all(slice(i, i+2))}）。 */
    private static final int CONCURRENCY = 2;

    /** Node 的 {@code createLogger('embedding')}。 */
    private static final String MODULE = "embedding";

    private static final AppLogger LOG = AppLog.createLogger(MODULE);

    private final Path cachePath;
    private final Map<String, String> env;
    private final EmbeddingClient client;
    private final EmbeddingRoute hookRoute;
    private final int memCacheLimit;
    private final int cacheLoadLimit;
    private final String configWarning;
    private final Map<String, ArrayNode> memCache = Collections.synchronizedMap(new LinkedHashMap<>());

    private boolean diskLoaded;
    private boolean diskDirty;
    private String flushError;
    private ScheduledExecutorService scheduler;
    private ScheduledFuture<?> saveTimer;

    /** 一次待请求的文本。{@code key} 是缓存键，{@code text} 是 trim 后的原文。 */
    private record Missing(String key, String text) {
    }

    /**
     * @param cachePath    磁盘缓存文件（Node 是 {@code <repo>/data/embeddings-cache.json}）
     * @param env          环境变量视图，用于路由选择与 {@code EMBEDDING_CACHE_MAX_ENTRIES}
     * @param client       传输实现（公网 {@link HttpEmbeddingClient} / Phase 3 的内网适配层）
     * @param hookRoute    外部向量化通道的伪路由（私有化部署由对接团队提供，见 {@link EmbeddingRoutes}）；
     *                     null 表示用内置路由表
     */
    public EmbeddingService(Path cachePath, Map<String, String> env, EmbeddingClient client,
                            EmbeddingRoute hookRoute) {
        this.cachePath = cachePath;
        this.env = env == null ? Map.of() : env;
        this.client = client;
        this.hookRoute = hookRoute;
        String rawLimit = this.env.get("EMBEDDING_CACHE_MAX_ENTRIES");
        String warning = null;
        int limit = parseCacheMaxEntries(rawLimit);
        if (limit == MEM_CACHE_LIMIT_DEFAULT && isInvalidLimit(rawLimit)) {
            warning = captureLog("warn", "EMBEDDING_CACHE_MAX_ENTRIES 非法值，已回落默认值", AppLog.fields()
                    .put("value", rawLimit)
                    .put("fallback", (long) MEM_CACHE_LIMIT_DEFAULT)
                    .build());
        }
        this.configWarning = warning;
        this.memCacheLimit = limit;
        // 取更严的一个，否则配置的上限永远不生效（见类注释）
        this.cacheLoadLimit = Math.min(DISK_CACHE_LIMIT, limit);
    }

    public int memCacheLimit() {
        return memCacheLimit;
    }

    /** {@code _limits}：{@code {disk, mem}}，供测试锁定两个上限的关系。 */
    public ObjectNode limits() {
        ObjectNode limits = Json.obj();
        Json.putNumber(limits, "disk", DISK_CACHE_LIMIT);
        Json.putNumber(limits, "mem", memCacheLimit);
        return limits;
    }

    /** 配置非法时那条 {@code warn} 日志的完整一行；配置合法时为 null。 */
    public String configWarning() {
        return configWarning;
    }

    /** 最近一次落盘失败那条 {@code error} 日志的完整一行；成功时为 null。 */
    public String flushError() {
        return flushError;
    }

    /** 当前内存缓存条数（{@code embeddingStatus().cached}）。 */
    public int cachedSize() {
        return memCache.size();
    }

    // ── 纯函数（Node 侧以 _cacheKey / _parseVectors / _latestEntries 导出，golden 直接对拍）──

    /** {@code sha256(model + '\u0000' + text)} 的 hex；分隔符是 NUL，避免 model 与 text 拼接歧义。 */
    public static String cacheKey(String model, String text) {
        return Json.sha256Hex((model == null ? "" : model) + '\u0000' + (text == null ? "" : text));
    }

    /**
     * 取「最近 N 条」——加载与落盘共用，确保方向永远一致。
     *
     * <p>{@code entries} 是对象形态的条目表（{@code Object.fromEntries} 的等价物），
     * 返回值保留<b>尾部</b> N 个键，键序不变。
     */
    public static ObjectNode latestEntries(ObjectNode entries, double limit) {
        ObjectNode out = Json.obj();
        if (entries == null) {
            return out;
        }
        List<String> keys = new ArrayList<>();
        entries.fieldNames().forEachRemaining(keys::add);
        for (String key : latestKeys(keys, limit)) {
            out.set(key, entries.get(key));
        }
        return out;
    }

    /** {@link #latestEntries} 的键序版：返回应保留的键（尾部 N 个）。 */
    public static List<String> latestKeys(List<String> keys, double limit) {
        double count = Math.floor(limit);
        if (!Double.isFinite(count) || count <= 0 || keys.isEmpty()) {
            return List.of();
        }
        int keep = keys.size() <= count ? keys.size() : (int) count;
        return keys.subList(keys.size() - keep, keys.size());
    }

    /**
     * 请求体方言：{@code apiStyle='texts'} 为百炼原生 embedding 服务（{@code input.texts} 包装），
     * 其余为 OpenAI / DashScope compatible-mode（{@code input} 裸数组）。
     */
    public static ObjectNode buildBody(EmbeddingRoute route, List<String> texts) {
        ObjectNode body = Json.obj();
        body.put("model", route.model());
        ArrayNode input = Json.arr();
        for (String text : texts) {
            input.add(text);
        }
        if (route.textsStyle()) {
            ObjectNode wrapper = Json.obj();
            wrapper.set("texts", input);
            body.set("input", wrapper);
        } else {
            body.set("input", input);
        }
        // dimensions 只在路由显式声明时下发：固定维度模型传它会被服务端拒 400
        if (route.dimensions() != null && route.dimensions() != 0d) {
            Json.putNumber(body, "dimensions", route.dimensions());
        }
        return body;
    }

    /**
     * 响应解析：统一按序号还原（批量返回顺序不保证），返回与输入顺序一致的向量数组。
     *
     * <p>两种方言：
     * <ul>
     *   <li>{@code apiStyle='texts'} —— {@code output.embeddings[].text_index}。百炼原生给
     *       {@code text_index}，部分私有 MaaS 网关改为 {@code index}（2026-10 实测），两者都接受；
     *       排序后还要求序号连续（{@code 0..n-1}），不连续说明服务端漏了一条；</li>
     *   <li>compatible-mode —— {@code data[].index}，按 index 稳定排序后直接取。</li>
     * </ul>
     */
    public static ArrayNode parseVectors(EmbeddingRoute route, JsonNode response, int expectedCount) {
        ArrayNode out = Json.arr();
        if (route != null && route.textsStyle()) {
            JsonNode output = response == null ? null : response.get("output");
            JsonNode embeddings = JsonValues.isObject(output) ? output.get("embeddings") : null;
            JsonNode raw = JsonValues.truthy(embeddings) ? embeddings : Json.arr();
            if (!JsonValues.isArray(raw) || raw.size() != expectedCount) {
                throw new IllegalStateException("语义向量数量不一致");
            }
            List<JsonNode[]> indexed = new ArrayList<>();
            for (JsonNode item : raw) {
                JsonNode vec = JsonValues.isObject(item) ? item.get("embedding") : null;
                if (!JsonValues.isArray(vec) || vec.isEmpty()) {
                    throw new IllegalStateException("语义向量为空");
                }
                JsonNode rawIndex = null;
                if (JsonValues.isObject(item)) {
                    JsonNode textIndex = item.get("text_index");
                    rawIndex = textIndex != null && !textIndex.isNull() ? textIndex : item.get("index");
                }
                double index = rawIndex == null || rawIndex.isMissingNode()
                        ? Double.NaN : JsonValues.jsNumber(rawIndex);
                if (!JsonValues.isJsInteger(index) || index < 0 || index >= expectedCount) {
                    throw new IllegalStateException("语义向量 text_index 无效");
                }
                indexed.add(new JsonNode[]{numberNode(index), vec});
            }
            indexed.sort(Comparator.comparingDouble(entry -> entry[0].doubleValue()));
            for (int position = 0; position < indexed.size(); position++) {
                if (indexed.get(position)[0].doubleValue() != position) {
                    throw new IllegalStateException("语义向量 text_index 不连续");
                }
            }
            for (JsonNode[] entry : indexed) {
                out.add(entry[1]);
            }
            return out;
        }
        JsonNode data = response == null ? null : response.get("data");
        JsonNode rows = JsonValues.truthy(data) ? data : Json.arr();
        if (!JsonValues.isArray(rows) || rows.size() != expectedCount) {
            throw new IllegalStateException("语义向量数量不一致");
        }
        List<JsonNode> ordered = new ArrayList<>();
        rows.forEach(ordered::add);
        ordered.sort(Comparator.comparingDouble(EmbeddingService::indexHint));
        for (JsonNode item : ordered) {
            JsonNode vec = JsonValues.isObject(item) ? item.get("embedding") : null;
            if (!JsonValues.isArray(vec) || vec.isEmpty()) {
                throw new IllegalStateException("语义向量为空");
            }
            out.add(vec);
        }
        return out;
    }

    /** 余弦相似度；任一入参不是等长非空数组时返回 0（而不是抛异常——调用方拿它做告警判定）。 */
    public static double cosine(JsonNode left, JsonNode right) {
        if (!JsonValues.isArray(left) || !JsonValues.isArray(right)
                || left.size() != right.size() || left.isEmpty()) {
            return 0d;
        }
        double dot = 0d;
        double normLeft = 0d;
        double normRight = 0d;
        for (int index = 0; index < left.size(); index++) {
            double first = JsonValues.jsNumber(left.get(index));
            double second = JsonValues.jsNumber(right.get(index));
            dot += first * second;
            normLeft += first * first;
            normRight += second * second;
        }
        return isTruthyNumber(normLeft) && isTruthyNumber(normRight)
                ? dot / (Math.sqrt(normLeft) * Math.sqrt(normRight))
                : 0d;
    }

    /**
     * 解析 {@code EMBEDDING_CACHE_MAX_ENTRIES}：非法值/非正数回落默认（配成 0 等于禁用缓存），
     * 并对真填错的值告警。
     *
     * <p>1024 维向量单条 JSON 约 21KB，2 万条就是 ~400MB，而加载时要先整份读成字符串再解析，
     * 峰值会顶穿小内存机器的默认堆上限（1g 容器约 512MB）→ 进程直接退出，这不是可捕获的异常，
     * 前端只会看到网关 502。经验公式：条数 × 21KB × 1.4 &lt; 堆上限；
     * 1g 内存的容器建议 2000~3000（≈ 一次发布的 ~2500 条素材）。
     */
    public static int parseCacheMaxEntries(String raw) {
        double limit = toNumber(raw);
        boolean unset = raw == null || raw.isEmpty();
        if (unset || !Double.isFinite(limit) || limit <= 0) {
            return MEM_CACHE_LIMIT_DEFAULT;
        }
        return (int) Math.floor(limit);
    }

    // ── 对外能力 ──

    /** {@code embedTexts(texts, options)} 的选项包。 */
    public record Options(String cache, EmbeddingProgress progress, ObjectNode stats) {

        public static Options defaults() {
            return new Options(null, null, null);
        }

        public static Options of(EmbeddingProgress progress) {
            return new Options(null, progress, null);
        }
    }

    /**
     * 批量向量化（对齐输入顺序返回；命中缓存零请求）。
     *
     * @param texts 待向量化文本；非字符串元素按空串处理，空串在结果里对应 {@code null}
     * @return 与输入等长的数组，元素是向量或 {@code null}
     */
    public ArrayNode embedTexts(JsonNode texts, Options options) {
        List<JsonNode> items = new ArrayList<>();
        if (JsonValues.isArray(texts)) {
            texts.forEach(items::add);
        } else if (texts != null && !texts.isMissingNode() && !texts.isNull()) {
            items.add(texts);
        }
        Options opts = options == null ? Options.defaults() : options;
        EmbeddingRoute route = currentRoute();
        if (route == null || !route.available()) {
            throw new IllegalStateException("未配置语义向量模型（QWEN_KEY）");
        }
        AppLogger.Timer timer = LOG.timer();
        String cacheMode = opts.cache() == null || opts.cache().isEmpty() ? "readwrite" : opts.cache();
        if (!CACHE_MODES.contains(cacheMode)) {
            throw new IllegalStateException("未知的向量缓存模式：" + cacheMode);
        }
        boolean readCache = !"off".equals(cacheMode);
        boolean writeCache = "readwrite".equals(cacheMode);
        if (readCache) {
            loadDiskCache();
        }
        String model = route.model();
        ArrayNode result = Json.arr();
        for (int index = 0; index < items.size(); index++) {
            result.add(NullNode.getInstance());
        }
        List<Missing> missing = new ArrayList<>();
        // 不写缓存时暂存本次请求结果，仅用于回填（向量质检任务的数据必须随任务彻底删除）
        Map<String, ArrayNode> fresh = Collections.synchronizedMap(new LinkedHashMap<>());
        List<Integer> hitIndexes = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();

        for (int index = 0; index < items.size(); index++) {
            String text = trimmedText(items.get(index));
            if (text.isEmpty()) {
                continue;
            }
            String key = cacheKey(model, text);
            if (readCache) {
                ArrayNode cached = memCache.get(key);
                if (cached != null) {
                    result.set(index, cached);
                    hitIndexes.add(index);
                    continue;
                }
            }
            if (!seen.add(key)) {
                continue;
            }
            missing.add(new Missing(key, text));
        }

        double batchSize = route.batchSize() == 0d ? 10d : route.batchSize();
        List<List<Missing>> groups = new ArrayList<>();
        for (int start = 0; start < missing.size(); start += (int) batchSize) {
            groups.add(new ArrayList<>(missing.subList(start,
                    (int) Math.min(missing.size(), start + (long) batchSize))));
        }
        double progressDone = 0d;
        EmbeddingProgress progress = opts.progress();
        if (progress != null) {
            progress.onProgress(0, missing.size());
        }
        for (int start = 0; start < groups.size(); start += CONCURRENCY) {
            List<List<Missing>> pair = groups.subList(start, Math.min(groups.size(), start + CONCURRENCY));
            progressDone += runPair(route, pair, writeCache, fresh, progress, progressDone, missing.size());
        }

        // 统一重放缓存（含同批重复文本）
        for (int index = 0; index < items.size(); index++) {
            JsonNode existing = result.get(index);
            if (existing != null && !existing.isNull()) {
                continue;
            }
            String text = trimmedText(items.get(index));
            if (text.isEmpty()) {
                continue;
            }
            String key = cacheKey(model, text);
            ArrayNode value = fresh.get(key);
            if (value == null) {
                value = memCache.get(key);
            }
            if (value != null) {
                result.set(index, value);
            }
        }

        if (JsonValues.isObject(opts.stats())) {
            ObjectNode stats = opts.stats();
            Json.putNumber(stats, "cacheHits", hitIndexes.size());
            Json.putNumber(stats, "fetched", missing.size());
            ArrayNode hits = Json.arr();
            for (Integer hit : hitIndexes) {
                Json.putNumber(hits, hit);
            }
            stats.set("hitIndexes", hits);
        }
        timer.info("批量向量化完成", AppLog.fields()
                .put("provider", route.provider())
                .put("model", model)
                .put("inputTexts", (long) items.size())
                .put("cacheHits", (long) hitIndexes.size())
                .put("fetched", (long) missing.size())
                .put("batches", (long) groups.size())
                .put("cacheMode", cacheMode)
                .build());
        if (!writeCache) {
            return result;
        }
        synchronized (memCache) {
            int drop = memCache.size() - memCacheLimit;
            if (drop > 0) {
                // 从队首淘汰最旧：memCache 的语义是「尾部最新」
                List<String> keys = new ArrayList<>(memCache.keySet());
                for (String key : keys.subList(0, drop)) {
                    memCache.remove(key);
                }
            }
        }
        if (!missing.isEmpty()) {
            scheduleFlush();
        }
        return result;
    }

    /** {@link #embedTexts(JsonNode, Options)} 的字符串列表便捷入口。 */
    public ArrayNode embedTexts(List<String> texts, Options options) {
        ArrayNode array = Json.arr();
        if (texts != null) {
            texts.forEach(array::add);
        }
        return embedTexts(array, options);
    }

    /** 绕过磁盘/内存缓存直接请求（一致性自检专用，不读不写缓存）。 */
    public ArrayNode embedFresh(JsonNode texts) {
        EmbeddingRoute route = currentRoute();
        if (route == null || !route.available()) {
            throw new IllegalStateException("未配置语义向量模型（QWEN_KEY）");
        }
        List<String> list = new ArrayList<>();
        if (JsonValues.isArray(texts)) {
            texts.forEach(item -> list.add(trimmedText(item)));
        } else {
            list.add(trimmedText(texts));
        }
        if (list.isEmpty() || list.stream().anyMatch(String::isEmpty)) {
            throw new IllegalStateException("待向量化文本不能为空");
        }
        ObjectNode body = buildBody(route, list);
        // 单次重试，避免网络抖动误判配置不一致
        JsonNode response;
        try {
            response = client.postJson(route, body, EmbeddingClient.DEFAULT_TIMEOUT_MILLIS);
        } catch (RuntimeException first) {
            LOG.warn("一致性自检向量化失败，重试一次", AppLog.fields()
                    .put("model", route.model())
                    .put("texts", (long) list.size())
                    .putIfPresent("statusCode", statusCodeOf(first))
                    .error("error", first)
                    .build());
            response = client.postJson(route, body, EmbeddingClient.DEFAULT_TIMEOUT_MILLIS);
        }
        return parseVectors(route, response, list.size());
    }

    public ArrayNode embedFresh(List<String> texts) {
        ArrayNode array = Json.arr();
        if (texts != null) {
            texts.forEach(array::add);
        }
        return embedFresh(array);
    }

    /**
     * 配置一致性自检：任取一条文本单独重算一次，与库内（即将写入）向量比较。
     *
     * <p>余弦相似度四舍五入到 4 位小数必须为 1.0000——差一位即视为端点/模型/参数不一致。
     * 四条出口的对象键序各不相同（缺 dim、缺 text），对拍时按 Node 原样输出。
     */
    public ObjectNode verifyEmbeddingConsistency(String text, JsonNode expectedVector) {
        String trimmed = text == null ? "" : text.trim();
        if (trimmed.isEmpty()) {
            return consistency(false, "待验证文本为空", null, 0d, 0d, null);
        }
        if (!JsonValues.isArray(expectedVector) || expectedVector.isEmpty()) {
            return consistency(false, "库内向量为空", null, 0d, 0d, null);
        }
        ArrayNode vectors = embedFresh(List.of(trimmed));
        JsonNode fresh = vectors.isEmpty() ? null : vectors.get(0);
        if (!JsonValues.isArray(fresh) || fresh.size() != expectedVector.size()) {
            double dim = JsonValues.isArray(fresh) ? fresh.size() : 0d;
            return consistency(false,
                    "向量维度不一致（库内 " + expectedVector.size() + " / 重算 " + JsNumbers.toString(dim) + "）",
                    null, 0d, 0d, dim);
        }
        double similarity = cosine(expectedVector, fresh);
        double rounded = JsNumbers.toFixedNumber(similarity, 4);
        return consistency(rounded == 1d, null, trimmed, similarity, rounded, (double) fresh.size());
    }

    /** {@code embeddingStatus()}：是否可用 + 模型 + 维度 + 缓存条数 + provider + 请求方言。 */
    public ObjectNode embeddingStatus() {
        EmbeddingRoute route = currentRoute();
        boolean enabled = route != null && route.available();
        // 与 Node 一致：这里会触发一次磁盘缓存加载，因此 cached 反映的是「重启后仍在的条目数」
        loadDiskCache();
        ObjectNode status = Json.obj();
        status.put("enabled", enabled);
        status.put("model", route == null ? "" : route.model());
        Json.putNumber(status, "dim", route != null && route.dim() != 0d ? route.dim() : 1024d);
        Json.putNumber(status, "cached", cachedSize());
        status.put("provider", route == null || route.provider() == null ? "" : route.provider());
        // 请求方言参与模型指纹：同一模型换方言（texts / openai）也可能产出不可比向量
        status.put("apiStyle", route == null || route.apiStyle() == null || route.apiStyle().isEmpty()
                ? "openai" : route.apiStyle());
        return status;
    }

    /** 当前生效的路由（未配置时仍返回路由对象，由调用方按 {@code available()} 判定）。 */
    public EmbeddingRoute currentRoute() {
        return EmbeddingRoutes.resolve(env, hookRoute);
    }

    /** 立即落盘（{@code graph-deployer} 在向量化结束后显式调一次，避免等去抖窗口）。 */
    public void flushDiskCache() {
        synchronized (this) {
            if (!diskDirty) {
                return;
            }
            diskDirty = false;
        }
        try {
            List<String> keys;
            synchronized (memCache) {
                keys = new ArrayList<>(memCache.keySet());
            }
            if (cachePath != null) {
                Path parent = cachePath.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                writeCacheFile(latestKeys(keys, DISK_CACHE_LIMIT));
            }
            synchronized (this) {
                flushError = null;
            }
        } catch (Exception failure) {
            int entries;
            synchronized (memCache) {
                entries = memCache.size();
            }
            String line = captureLog("error", "向量缓存落盘失败", AppLog.fields()
                    .put("path", String.valueOf(cachePath))
                    .put("entries", (long) entries)
                    .error("error", failure)
                    .build());
            synchronized (this) {
                flushError = line;
            }
        }
    }

    /**
     * 逐条把截断后的缓存写出去，<b>不</b>先把整份 JSON 拼成一个 String。
     *
     * <p><b>为什么绕开 {@link Json#stringify}</b>：磁盘上限 50000 条、内存上限
     * 默认 20000 条，1024 维向量单条 JSON 约 21KB ⇒ 整份字符串是几百 MB，
     * 而 {@code StringBuilder} 每次扩容还要再复制一份，峰值是文件体积的 2~3 倍。Node 侧
     * {@code JSON.stringify + writeFileSync} 是同一个峰值（{@code tools/embedding-service.js} 的注释
     * 就写着「1g 容器约 512MB 会被顶穿」），但 JVM 的默认最大堆只有物理内存的 1/4，撞得更早：
     * 实测 4GB 内存的机器上一次部署就在 {@code Json.stringify} 里 {@code OutOfMemoryError}。
     *
     * <p>逐条写产出的字节与 {@code Json.stringify(payload)} <b>完全相同</b>——对象分支本来就是
     * <code>{</code> + 每个字段 {@code quote(key) + ":" + stringify(value)} 用逗号相连 + <code>}</code>，
     * 由 {@code EmbeddingRoutesTest.flushWritesSameBytesAsStringify} 钉住（缓存文件格式是数据契约，
     * 差一个字节「导出 → 导入」往返后的摘要就漂了）。
     *
     * <p>⚠ <b>先写 {@code .tmp} 再 move</b>：流式写的整个过程都可能被 OOM / kill 打断，直接写目标文件
     * 会留下半份 JSON，而 {@link #loadDiskCache} 对损坏文件是「静默当空缓存」⇒ 全部向量重算。
     * {@code tmp + rename} 是本仓已有的写法（{@code review-store.js} / {@code ReviewStore}）。
     */
    private void writeCacheFile(List<String> keys) throws IOException {
        Path temporary = cachePath.resolveSibling(cachePath.getFileName() + ".tmp");
        try (BufferedWriter writer = Files.newBufferedWriter(temporary, StandardCharsets.UTF_8)) {
            writer.write('{');
            boolean first = true;
            for (String key : keys) {
                if (!first) {
                    writer.write(',');
                }
                first = false;
                writer.write(Json.quote(key));
                writer.write(':');
                writer.write(Json.stringify(memCache.get(key)));
            }
            writer.write('}');
        } catch (IOException | RuntimeException failure) {
            deleteQuietly(temporary);
            throw failure;
        }
        Files.move(temporary, cachePath, StandardCopyOption.REPLACE_EXISTING);
    }

    private static void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignore) {
            // 临时文件清不掉不影响结论：下一次落盘会覆盖它
        }
    }

    // ── 内部 ──

    /**
     * 跑一对分组：两组并发提交，等两组都结束后按组序发进度。
     *
     * @return 这一对实际处理的文本条数（失败时抛异常，不返回）
     */
    private double runPair(EmbeddingRoute route, List<List<Missing>> pair, boolean writeCache,
                           Map<String, ArrayNode> fresh, EmbeddingProgress progress,
                           double progressDone, double total) {
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(CONCURRENCY, pair.size()), runnable -> {
            Thread thread = new Thread(runnable, "embedding-batch");
            thread.setDaemon(true);
            return thread;
        });
        List<Future<Integer>> futures = new ArrayList<>();
        try {
            for (List<Missing> group : pair) {
                futures.add(pool.submit(() -> runGroup(route, group, writeCache, fresh)));
            }
        } finally {
            pool.shutdown();
        }
        RuntimeException failure = null;
        double done = progressDone;
        for (Future<Integer> future : futures) {
            int size;
            try {
                size = future.get();
            } catch (InterruptedException interrupt) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("向量化被中断", interrupt);
            } catch (ExecutionException execution) {
                Throwable cause = execution.getCause();
                if (failure == null) {
                    failure = cause instanceof RuntimeException runtime
                            ? runtime
                            : new IllegalStateException(cause == null ? execution.getMessage() : cause.getMessage(), cause);
                }
                continue;
            }
            done += size;
            if (progress != null && failure == null) {
                progress.onProgress(done, total);
            }
        }
        if (failure != null) {
            throw failure;
        }
        return done - progressDone;
    }

    private int runGroup(EmbeddingRoute route, List<Missing> group, boolean writeCache,
                         Map<String, ArrayNode> fresh) {
        List<String> texts = new ArrayList<>();
        for (Missing entry : group) {
            texts.add(entry.text());
        }
        ObjectNode body = buildBody(route, texts);
        JsonNode response;
        try {
            response = client.postJson(route, body, EmbeddingClient.DEFAULT_TIMEOUT_MILLIS);
        } catch (RuntimeException first) {
            // 首次失败必须留痕：只重试不记录时，最终报错看不出是限流、超时还是鉴权
            LOG.warn("向量化请求失败，重试一次", AppLog.fields()
                    .put("provider", route.provider())
                    .put("model", route.model())
                    .put("batchSize", (long) group.size())
                    .putIfPresent("statusCode", statusCodeOf(first))
                    .error("error", first)
                    .build());
            try {
                // 单次重试：向量化服务的偶发 5xx / 超时不该让整次部署失败
                response = client.postJson(route, body, EmbeddingClient.DEFAULT_TIMEOUT_MILLIS);
            } catch (RuntimeException retry) {
                LOG.error("向量化请求重试仍失败", AppLog.fields()
                        .put("provider", route.provider())
                        .put("model", route.model())
                        .put("batchSize", (long) group.size())
                        .putIfPresent("statusCode", statusCodeOf(retry))
                        .putIfPresent("responseSnippet", responseSnippetOf(retry))
                        .error("error", retry)
                        .build());
                throw retry;
            }
        }
        ArrayNode vectors = parseVectors(route, response, group.size());
        Map<String, ArrayNode> target = writeCache ? memCache : fresh;
        for (int index = 0; index < group.size(); index++) {
            JsonNode vector = vectors.get(index);
            target.put(group.get(index).key(), JsonValues.isArray(vector) ? (ArrayNode) vector : Json.arr());
        }
        return group.size();
    }

    /** {@code err.statusCode}（Node 用 {@code Object.assign} 挂在 error 上）。 */
    private static Integer statusCodeOf(Throwable error) {
        return error instanceof JsErrorName named ? named.jsStatus() : null;
    }

    /** {@code err.responseSnippet}：只有 HTTP 非 200 那条支路会挂。 */
    private static String responseSnippetOf(Throwable error) {
        return error instanceof EmbeddingClient.HttpStatusException status ? status.responseSnippet() : null;
    }

    /**
     * 写一条日志并把 {@code AppLog} 渲染出的整行返回；被级别阈值滤掉时返回 null。
     *
     * <p>只给 {@link #configWarning()} / {@link #flushError()} 这两个<b>可观测量</b>用：
     * Node 的对拍脚本打桩 {@code console.warn} 收整行文本，Java 侧必须交出同一行，
     * 自己再拼一遍等于把行格式（时间戳、级别左对齐、meta 键序）复制两份。
     */
    private static String captureLog(String level, String message, JsonNode meta) {
        String[] captured = new String[1];
        AppLogger probe = AppLog.createLogger(MODULE, (name, line) -> {
            captured[0] = line;
            AppLog.defaultSink().write(name, line);
        });
        if ("error".equals(level)) {
            probe.error(message, meta);
        } else {
            probe.warn(message, meta);
        }
        return captured[0];
    }

    private void loadDiskCache() {
        synchronized (this) {
            if (diskLoaded) {
                return;
            }
            diskLoaded = true;
        }
        try {
            JsonNode parsed = cachePath == null ? null : Json.read(cachePath);
            if (!JsonValues.isObject(parsed)) {
                return;
            }
            ObjectNode entries = (ObjectNode) parsed;
            List<String> keys = new ArrayList<>();
            entries.fieldNames().forEachRemaining(keys::add);
            for (String key : latestKeys(keys, cacheLoadLimit)) {
                JsonNode value = entries.get(key);
                if (JsonValues.isArray(value)) {
                    memCache.put(key, (ArrayNode) value);
                }
            }
        } catch (RuntimeException failure) {
            // 首次运行或缓存损坏 → 空缓存（Node 的 catch 分支同样静默）
        }
    }

    private void scheduleFlush() {
        synchronized (this) {
            diskDirty = true;
            if (saveTimer != null) {
                return;
            }
            if (scheduler == null || scheduler.isShutdown()) {
                scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
                    Thread thread = new Thread(runnable, "embedding-cache-flush");
                    thread.setDaemon(true);
                    return thread;
                });
            }
            saveTimer = scheduler.schedule(() -> {
                synchronized (EmbeddingService.this) {
                    saveTimer = null;
                }
                flushDiskCache();
            }, FLUSH_DELAY_MS, TimeUnit.MILLISECONDS);
        }
    }

    /** 进程退出前把未落盘的缓存写掉（对应 Node 的 {@code process.on('exit')} 语义）。 */
    public void shutdown() {
        synchronized (this) {
            if (saveTimer != null) {
                saveTimer.cancel(false);
                saveTimer = null;
            }
        }
        flushDiskCache();
        synchronized (this) {
            if (scheduler != null) {
                scheduler.shutdownNow();
                scheduler = null;
            }
        }
    }

    private static ObjectNode consistency(boolean ok, String reason, String text,
                                          double similarity, double rounded, Double dim) {
        ObjectNode result = Json.obj();
        result.put("ok", ok);
        if (reason != null) {
            result.put("reason", reason);
        }
        if (text != null) {
            result.put("text", text);
        }
        Json.putNumber(result, "similarity", similarity);
        Json.putNumber(result, "rounded", rounded);
        if (dim != null) {
            Json.putNumber(result, "dim", dim);
        }
        return result;
    }

    /** {@code a && a.index != null ? Number(a.index) : 0}。 */
    private static double indexHint(JsonNode item) {
        if (!JsonValues.isObject(item)) {
            return 0d;
        }
        JsonNode index = item.get("index");
        return index == null || index.isNull() ? 0d : JsonValues.jsNumber(index);
    }

    private static String trimmedText(JsonNode value) {
        return value != null && value.isTextual() ? value.textValue().trim() : "";
    }

    private static boolean isTruthyNumber(double value) {
        return !Double.isNaN(value) && value != 0d;
    }

    private static boolean isInvalidLimit(String raw) {
        return raw != null && !raw.trim().isEmpty();
    }

    /** {@code Number(raw)}：null/undefined → NaN，空串 → 0，非数字 → NaN。 */
    private static double toNumber(String raw) {
        if (raw == null) {
            return Double.NaN;
        }
        String text = raw.trim();
        if (text.isEmpty()) {
            return 0d;
        }
        try {
            return Double.parseDouble(text);
        } catch (NumberFormatException failure) {
            return Double.NaN;
        }
    }

    private static JsonNode numberNode(double value) {
        ObjectNode holder = Json.obj();
        Json.putNumber(holder, "value", value);
        return holder.get("value");
    }
}
