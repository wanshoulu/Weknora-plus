package com.graphbuilder.core.vector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.backend.LexiconRows;
import com.graphbuilder.core.backend.VectorProgress;
import com.graphbuilder.core.http.HttpTransport;
import com.graphbuilder.core.http.RemoteServiceException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * Milvus 关键词词表 collection 的存储层（docs/07-milvus-keyword-recall.md §5 / §7）。
 *
 * <p>与 {@link MilvusStore} 的分工：那边管主 collection {@code graph_scene_text}
 * （SceneText 粒度的稠密向量，走 ANN），这边管 {@code <collection>_lexicon}
 * （Scene 粒度的关键词 / 关键词组原文，<b>只全量拉取、永不 ANN</b>）。两者共用同一个
 * {@link MilvusClient} 与同一套 {@code target.vector.*} 连接配置。
 *
 * <p>⚠ <b>刻意不实现 {@code VectorStore} SPI</b>：词表没有向量语义（不做 ANN、不做 embedding），
 * 塞进 SPI 会污染 {@code external()} / {@code capabilities()} 的既有含义。
 *
 * <p><b>增量方案就是「全量 upsert + pruneStale + count 自校验」</b>（§6.1）：
 * 词表行每轮都能从文档整份重建，pk 又由 {@code (graphId, leafKey, sceneIndex)} 唯一确定，
 * 因此新增走 upsert 插入、修改走 upsert 整行覆盖、删除走 prune 差集，
 * <b>不需要</b> embedding 回填、标量对账或 hash 变更。
 */
public final class MilvusLexiconStore implements AutoCloseable {

    /** 摘要与进度事件里的 provider 标识（区别于主 collection 的 {@code milvus}）。 */
    public static final String PROVIDER = "milvus-lexicon";

    /** 单页上限；与 {@code MilvusStore.SCALAR_PAGE_LIMIT_MAX} 同值（Milvus 单次查询窗口 16384）。 */
    public static final double PAGE_LIMIT_MAX = 16_000d;

    /** offset 窗口上限：越过就必须改用 pk 游标续读，否则报 invalid max query result window。 */
    public static final double MAX_WINDOW = 16_384d;

    /** 翻页保护次数（防游标不前进时死循环）。 */
    public static final int PAGE_GUARD = 20_000;

    /** 408 是「单批太大」的典型表现，靠这个正则识别可减半重试的错误（与 {@code MilvusStore} 同口径）。 */
    private static final Pattern RETRIABLE_BATCH = Pattern.compile("408|timeout|deadline", Pattern.CASE_INSENSITIVE);

    /**
     * upsert 单批上限与缺省值。
     *
     * <p>⚠ 缺省取 <b>100</b> 而不是 {@code MilvusStore.create} 的 500：主链路的既定运维结论是
     * 「写死 500 在远端 Milvus 上必超时」（{@code HugeGraphBackend.java:812} 的
     * {@code clampBatch(envInt("MILVUS_UPSERT_BATCH", 100d), 500d)}），而词表行比 SceneText 行更重
     * （{@code desc} 上限 65535 字节 + 四个数组）。{@code MILVUS_UPSERT_BATCH} /
     * {@code target.vector.upsertBatch} 仍可覆盖，上限钳在 500。
     */
    private static final double UPSERT_BATCH_CAP = 500d;

    private static final double DEFAULT_UPSERT_BATCH = 100d;

    /** Array 字段在 REST 响应里的 proto-JSON 包裹层，按元素类型分方言（§7.3）。 */
    private static final String[] ARRAY_DATA_KINDS = {"StringData", "LongData", "FloatData", "DoubleData",
            "BoolData", "JsonData", "BinaryData"};

    private final MilvusClient client;
    private final String dbName;
    private final String collection;
    private final double dim;
    private final double upsertBatch;
    private final double pruneBatch;
    private final double numPartitions;

    /** {@link #ensure} 成功后记下的实际维度，供 {@link #sync} 构造占位向量用；未 ensure 时为 null。 */
    private ObjectNode ensured;

    public MilvusLexiconStore(MilvusClient client, String dbName, String collection, double dim,
                              double upsertBatch, double pruneBatch, double numPartitions) {
        this.client = client;
        this.dbName = dbName == null ? "" : dbName;
        this.collection = collection;
        this.dim = dim;
        this.upsertBatch = upsertBatch;
        this.pruneBatch = pruneBatch;
        this.numPartitions = numPartitions;
    }

    /**
     * 配置口径与 {@link MilvusStore#create} 一致：每一项都是「显式值 &gt; 环境变量 &gt; 默认值」。
     *
     * <p>{@code options} 认的键：{@code client / url / token / user / password / dbName /
     * collection / baseCollection / dim / upsertBatch / pruneBatch / numPartitions}。
     * {@code collection} 缺席时按 {@code baseCollection + "_lexicon"} 派生（U-5：零新增必填配置）。
     */
    public static MilvusLexiconStore create(JsonNode options, Map<String, String> env, HttpTransport transport,
                                            LongSupplier clock, LongConsumer sleeper) {
        JsonNode opts = options == null ? Json.obj() : options;
        Map<String, String> environment = env == null ? Map.of() : env;
        ObjectNode merged = Json.obj();
        if (JsonValues.isObject(opts.get("client"))) {
            merged.setAll((ObjectNode) opts.get("client"));
        }
        putRaw(merged, "url", firstNode(opts.get("url"), merged.get("url")));
        putRaw(merged, "token", firstNode(opts.get("token"), merged.get("token")));
        putRaw(merged, "user", firstNode(opts.get("user"), merged.get("user")));
        putRaw(merged, "password", firstNode(opts.get("password"), merged.get("password")));
        String dbName = firstText(text(opts, "dbName"), text(merged, "dbName"),
                environment.get("MILVUS_DB"), "").trim();
        String baseCollection = firstText(text(opts, "baseCollection"), environment.get("MILVUS_COLLECTION"),
                "graph_scene_text");
        String collection = firstText(text(opts, "collection"), environment.get("MILVUS_LEXICON_COLLECTION"),
                deriveCollection(baseCollection));
        double dim = orZero(jsNumber(firstTruthy(opts.get("dim"), envNode(environment, "MILVUS_LEXICON_DIM"))),
                LexiconRows.DEFAULT_PLACEHOLDER_DIM);
        double upsertBatch = Math.max(1, orZero(jsNumber(
                firstTruthy(opts.get("upsertBatch"), envNode(environment, "MILVUS_UPSERT_BATCH"))),
                DEFAULT_UPSERT_BATCH));
        double pruneBatch = Math.max(1, orZero(jsNumber(
                firstTruthy(opts.get("pruneBatch"), envNode(environment, "MILVUS_PRUNE_BATCH"))), 500));
        double numPartitions = Math.max(1, orZero(jsNumber(opts.get("numPartitions")), 16));
        MilvusClient client = new MilvusClient(new MilvusClient.Options(
                text(merged, "url"),
                text(merged, "token"),
                text(merged, "user"),
                text(merged, "password"),
                dbName,
                null,
                null,
                transport,
                clock == null ? System::currentTimeMillis : clock,
                sleeper == null ? MilvusLexiconStore::sleepQuietly : sleeper));
        return new MilvusLexiconStore(client, dbName, collection, dim, upsertBatch, pruneBatch, numPartitions);
    }

    /**
     * 从部署目标创建：连接信息复用 {@code target.vector.*}（R4：不新增任何 HugeGraph 相关配置）。
     *
     * <p>词表专属的两个覆盖口是 {@code target.vector.lexiconCollection} / {@code lexiconDim}
     * 与 env {@code MILVUS_LEXICON_COLLECTION} / {@code MILVUS_LEXICON_DIM}；都不配也能跑
     * （派生名 + {@code dim=4}，U-5「零新增必填配置」）。⚠ 服务端部署目标目前不下发这两个键，
     * 因此生产路径恒用派生名与 {@code dim=4}。
     */
    public static MilvusLexiconStore fromTarget(JsonNode target, Map<String, String> env, HttpTransport transport,
                                                LongSupplier clock, LongConsumer sleeper) {
        JsonNode vector = target != null && JsonValues.isObject(target.get("vector"))
                ? target.get("vector") : Json.obj();
        Map<String, String> environment = env == null ? Map.of() : env;
        ObjectNode options = Json.obj();
        putRaw(options, "url", firstNode(vector.get("url"),
                target == null ? null : target.get("vectorUrl")));
        putRaw(options, "token", orEnv(vector, "token", environment, "MILVUS_TOKEN"));
        putRaw(options, "user", orEnv(vector, "user", environment, "MILVUS_USER"));
        putRaw(options, "password", orEnv(vector, "password", environment, "MILVUS_PASSWORD"));
        options.put("dbName", firstText(jsonText(vector.get("dbName")), environment.get("MILVUS_DB"), ""));
        options.put("baseCollection", firstText(jsonText(vector.get("collection")),
                environment.get("MILVUS_COLLECTION"), "graph_scene_text"));
        putRaw(options, "collection", orEnv(vector, "lexiconCollection", environment, "MILVUS_LEXICON_COLLECTION"));
        putRaw(options, "dim", firstNode(vector.get("lexiconDim"), envNode(environment, "MILVUS_LEXICON_DIM")));
        // ⚠ 刻意不转发 target.vector.upsertBatch / pruneBatch：生产部署目标上这两个值是 500，
        // 而主链路实际用的是 env MILVUS_UPSERT_BATCH 的缺省 100（HugeGraphBackend.java:812 的
        // clampBatch(envInt(…, 100d), 500d)）。词表行比 SceneText 行更重，跟 100 不跟 500。
        putRaw(options, "numPartitions", vector.get("numPartitions"));
        return create(options, environment, transport, clock, sleeper);
    }

    /** 派生词表 collection 名（U-5）：{@code <主 collection>_lexicon}。 */
    public static String deriveCollection(String baseCollection) {
        String base = baseCollection == null ? "" : baseCollection.trim();
        return (base.isEmpty() ? "graph_scene_text" : base) + LexiconRows.COLLECTION_SUFFIX;
    }

    public String dbName() {
        return dbName;
    }

    public String collection() {
        return collection;
    }

    public double dim() {
        return dim;
    }

    public MilvusClient client() {
        return client;
    }

    // ── collection 生命周期 ──

    /**
     * 确保词表 collection 存在、schema 与期望一致、且已载入。
     *
     * <p>schema 不符<b>不自愈</b>（不做 AddField）：本方案的上线口径是「一次性 drop 重建」（§9.1），
     * 悄悄改 schema 会让「库里到底有哪些字段」变得不可知。三类校验各自一个错误码：
     * <ul>
     *   <li>{@code MILVUS_SCHEMA_MISMATCH} —— 14 个字段名集合不符（含 {@code desc} 被手工改名的情况），
     *       或 {@code rp_*} 的 {@code max_capacity} 小于本版建的 {@link LexiconRows#ARRAY_MAX_CAPACITY}
     *       （128 → 512 的下限抬升：旧表装不下单场景 140 个别名，需 drop 重建）；</li>
     *   <li>{@code MILVUS_PARTITION_KEY_MISSING} —— {@code graph_id} 没设成 partition key（多图谱隔离靠它）；</li>
     *   <li>{@code MILVUS_DIM_MISMATCH} —— 占位向量维度不一致（改了它就得重写全部行）。</li>
     * </ul>
     */
    public ObjectNode ensure(ObjectNode args) {
        JsonNode opts = args == null ? Json.obj() : args;
        double targetDim = orZero(jsNumber(firstTruthy(opts.get("dim"), numberNode(dim))),
                LexiconRows.DEFAULT_PLACEHOLDER_DIM);
        List<String> collections = new ArrayList<>();
        client.listCollections().forEach(item -> collections.add(JsonValues.jsString(item)));
        boolean created = false;

        if (!collections.contains(collection)) {
            try {
                ObjectNode schemaOptions = Json.obj();
                schemaOptions.put("collectionName", collection);
                Json.putNumber(schemaOptions, "dim", targetDim);
                Json.putNumber(schemaOptions, "numPartitions", numPartitions);
                client.createCollection(MilvusClient.buildLexiconCollectionSchema(schemaOptions));
                created = true;
            } catch (RuntimeException failure) {
                // 并发创建：以最终是否存在为准
                List<String> again = new ArrayList<>();
                client.listCollections().forEach(item -> again.add(JsonValues.jsString(item)));
                if (!again.contains(collection)) {
                    throw failure;
                }
            }
        } else {
            JsonNode described = client.describeCollection(collection);
            JsonNode data = JsonValues.truthy(described.get("data")) ? described.get("data") : described;
            List<JsonNode> fields = listOf(data.get("fields"));
            List<String> missing = new ArrayList<>();
            for (String name : LexiconRows.LEXICON_ENTITY_FIELDS) {
                if (findField(fields, "name", name) == null) {
                    missing.add(name);
                }
            }
            if (!missing.isEmpty()) {
                ObjectNode body = Json.obj();
                body.put("collection", collection);
                ArrayNode missingNode = Json.arr();
                missing.forEach(missingNode::add);
                body.set("missing", missingNode);
                throw error("MILVUS_SCHEMA_MISMATCH",
                        "Milvus 词表 collection " + collection + " 字段不符: 缺少 " + String.join(", ", missing)
                                + "（处置：drop 后重新部署自动建表）",
                        body);
            }
            Integer actualCapacity = arrayCapacity(findField(fields, "name",
                    LexiconRows.LEXICON_ARRAY_FIELDS.get(0)));
            if (actualCapacity != null && actualCapacity < LexiconRows.ARRAY_MAX_CAPACITY) {
                ObjectNode body = Json.obj();
                body.put("collection", collection);
                body.put("field", LexiconRows.LEXICON_ARRAY_FIELDS.get(0));
                Json.putNumber(body, "actualCapacity", actualCapacity);
                Json.putNumber(body, "requiredCapacity", LexiconRows.ARRAY_MAX_CAPACITY);
                throw error("MILVUS_SCHEMA_MISMATCH",
                        "Milvus 词表 collection " + collection + " 的 rp_* max_capacity="
                                + actualCapacity + " 小于本版需要的 " + LexiconRows.ARRAY_MAX_CAPACITY
                                + "（处置：drop 该 collection 后重新部署，全量 upsert 会按新 schema 重建）",
                        body);
            }
            JsonNode graphField = findField(fields, "name", "graph_id");
            if (graphField == null || !isTrue(graphField.get("partitionKey"))) {
                throw error("MILVUS_PARTITION_KEY_MISSING",
                        "Milvus 词表 collection " + collection + " 的 graph_id 未设置 partition key", null);
            }
            Double actualDim = MilvusStore.fieldDim(findField(fields, "name", LexiconRows.PLACEHOLDER_VECTOR_FIELD));
            if (actualDim != null && actualDim != targetDim) {
                ObjectNode body = Json.obj();
                Json.putNumber(body, "actualDim", actualDim);
                Json.putNumber(body, "targetDim", targetDim);
                body.put("collection", collection);
                throw error("MILVUS_DIM_MISMATCH",
                        "Milvus 词表占位向量维度不一致: collection=" + JsonValues.jsString(numberNode(actualDim))
                                + " 期望=" + JsonValues.jsString(numberNode(targetDim)),
                        body);
            }
        }

        ObjectNode loaded = client.ensureLoaded(collection);
        ensured = Json.obj();
        Json.putNumber(ensured, "dim", targetDim);
        putRaw(ensured, "loadState", loaded.get("state"));

        ObjectNode result = Json.obj();
        result.put("provider", PROVIDER);
        result.put("collection", collection);
        result.put("created", created);
        Json.putNumber(result, "dim", targetDim);
        putRaw(result, "loadState", loaded.get("state"));
        putRaw(result, "polls", loaded.get("polls"));
        return result;
    }

    // ── 同步 ──

    /**
     * 全量同步词表（§5.2）：{@code ensure → build + 校验 → 分批 upsert → pruneStale → count 自校验}。
     *
     * <p>{@code args} 认的键：{@code graphId}（必填）、{@code document}、{@code sceneMetaRows}、
     * {@code cypherIdByDocId}、{@code batch}、{@code pruneBatch}、{@code dim}。
     *
     * <p>⚠ 校验发生在<b>发任何写请求之前</b>：超长 / 超容量直接抛错，库里保持上一版词表不变（U-6）。
     * ⚠ 任何失败都<b>原样上抛</b>，由 {@code GraphDeployer} 的逐目标 try/catch 收成该 target 的
     * {@code failed}（U-4：不静默吞错）。
     *
     * @return {@code {provider, collection, created, dim, expected, upserted, batches, effectiveBatch,
     *     pruned, examined, remaining}}；无文档可建时返回 {@code {…, skipped:"no-document"}}
     */
    public ObjectNode sync(ObjectNode args, VectorProgress progress) {
        String graphId = requiredGraphId(args, "sync");
        JsonNode opts = args == null ? Json.obj() : args;
        ObjectNode result = Json.obj();
        result.put("provider", PROVIDER);
        result.put("collection", collection);

        JsonNode document = opts.get("document");
        JsonNode sceneMetaRows = opts.get("sceneMetaRows");
        boolean hasDocument = JsonValues.isObject(document) && JsonValues.isArray(document.get("nodes"));
        boolean hasRows = JsonValues.isArray(sceneMetaRows);
        if (!hasDocument && !hasRows) {
            // 宁可不更新，也不能把词表清空：无输入时既不写也不 prune（§5.3）
            result.put("skipped", "no-document");
            return result;
        }

        ObjectNode ensuredNow = ensure(args);
        result.put("created", ensuredNow.get("created"));
        Json.putNumber(result, "dim", jsNumber(ensuredNow.get("dim")));

        Map<String, String> anchors = anchorMap(opts.get("cypherIdByDocId"));
        ArrayNode entities = LexiconRows.build(hasDocument ? document : null, graphId,
                hasRows ? sceneMetaRows : null, anchors, (int) orZero(jsNumber(ensuredNow.get("dim")), dim));

        Set<String> expected = new LinkedHashSet<>();
        for (JsonNode entity : entities) {
            expected.add(JsonValues.jsString(entity.get("pk")));
        }
        ObjectNode written = upsert(graphId, entities, opts, progress);
        Json.putNumber(result, "expected", entities.size());
        Json.putNumber(result, "upserted", jsNumber(written.get("upserted")));
        Json.putNumber(result, "batches", jsNumber(written.get("batches")));
        Json.putNumber(result, "effectiveBatch", jsNumber(written.get("effectiveBatch")));

        ObjectNode pruned = pruneStale(graphId, expected, opts);
        Json.putNumber(result, "pruned", jsNumber(pruned.get("deleted")));
        Json.putNumber(result, "examined", jsNumber(pruned.get("examined")));

        // 自校验：这是本 collection 的「闭合校验等价物」。不接进 DeployClosure（避免扰动既有 golden），
        // 但在同步内部硬失败 —— upsert / delete 都返回 200 却少了行，只有 count 能发现。
        double remaining = client.count(collection, "graph_id == " + Json.quote(graphId));
        Json.putNumber(result, "remaining", remaining);
        if (remaining != entities.size()) {
            ObjectNode body = Json.obj();
            body.put("collection", collection);
            Json.putNumber(body, "expected", entities.size());
            Json.putNumber(body, "actual", remaining);
            throw error("MILVUS_LEXICON_MISMATCH",
                    "Milvus 词表行数自校验不符: collection=" + collection
                            + " 期望=" + entities.size() + " 实际=" + JsonValues.jsString(numberNode(remaining)),
                    body);
        }
        return result;
    }

    /**
     * 分批 upsert，408 时批大小减半、<b>用更小的批重试同一起点</b>（与 {@code MilvusStore.upsert} 同范式）。
     *
     * <p>减半而不是整次失败：408 在 Milvus 侧是「单批太大」的典型表现，
     * 否则全量同步会永远卡在这一步。减半时透 {@code {downshift:<新批大小>}} 给进度回调。
     */
    private ObjectNode upsert(String graphId, ArrayNode entities, JsonNode opts, VectorProgress progress) {
        ObjectNode result = Json.obj();
        if (entities.isEmpty()) {
            Json.putNumber(result, "upserted", 0);
            Json.putNumber(result, "batches", 0);
            Json.putNumber(result, "effectiveBatch", batchOf(opts));
            return result;
        }
        double effective = batchOf(opts);
        double upserted = 0;
        double batches = 0;
        int index = 0;
        while (index < entities.size()) {
            ArrayNode chunk = Json.arr();
            int end = (int) Math.min(entities.size(), index + (long) effective);
            for (int cursor = index; cursor < end; cursor++) {
                chunk.add(entities.get(cursor));
            }
            try {
                client.upsertRows(collection, chunk);
            } catch (RuntimeException failure) {
                String message = failure.getMessage() == null ? "" : failure.getMessage();
                String code = failure instanceof RemoteServiceException remote ? remote.code() : null;
                boolean retriable = "MV_HTTP_408".equals(code) || RETRIABLE_BATCH.matcher(message).find();
                if (!retriable || effective <= 1) {
                    throw failure;
                }
                effective = Math.max(1, Math.floor(effective / 2));
                if (progress != null) {
                    ObjectNode extra = Json.obj();
                    Json.putNumber(extra, "downshift", effective);
                    progress.onProgress(upserted, entities.size(), batches, extra);
                }
                continue;
            }
            upserted += chunk.size();
            batches++;
            index += chunk.size();
            if (progress != null) {
                progress.onProgress(upserted, entities.size(), batches, null);
            }
        }
        Json.putNumber(result, "upserted", upserted);
        Json.putNumber(result, "batches", batches);
        Json.putNumber(result, "effectiveBatch", effective);
        return result;
    }

    private double batchOf(JsonNode opts) {
        return Math.min(Math.max(1, orZero(jsNumber(opts.get("batch")), upsertBatch)), UPSERT_BATCH_CAP);
    }

    /**
     * 删除「库里有、本轮期望里没有」的陈旧行（§5.2 步骤 5）。
     *
     * <p>必须先把库里的 pk 全量读回来再做差集：只清「本次算出来的旧 pk」在增量部署下会漏
     * （重命名 / 移动会换 pk，旧 pk 不在任何本轮产物里）。
     */
    public ObjectNode pruneStale(String graphId, Set<String> expectedPks, JsonNode opts) {
        double pageSize = orZero(jsNumber(opts == null ? null : opts.get("pageSize")), 500);
        ArrayNode actual = client.listPks(collection, graphId, pageSize);
        ArrayNode stale = Json.arr();
        for (JsonNode pk : actual) {
            if (!expectedPks.contains(JsonValues.jsString(pk))) {
                stale.add(pk);
            }
        }
        ObjectNode result = Json.obj();
        if (stale.isEmpty()) {
            Json.putNumber(result, "deleted", 0);
            Json.putNumber(result, "examined", actual.size());
            Json.putNumber(result, "batches", 0);
            return result;
        }
        double batch = orZero(jsNumber(opts == null ? null : opts.get("pruneBatch")), pruneBatch);
        ObjectNode deleted = client.deleteByPks(collection, stale, batch);
        Json.putNumber(result, "deleted", jsNumber(deleted.get("deleted")));
        Json.putNumber(result, "examined", actual.size());
        Json.putNumber(result, "batches", jsNumber(deleted.get("batches")));
        return result;
    }

    public double count(ObjectNode args) {
        String graphId = requiredGraphId(args, "count");
        return client.count(collection, "graph_id == " + Json.quote(graphId));
    }

    public ArrayNode listPks(ObjectNode args) {
        String graphId = requiredGraphId(args, "listPks");
        JsonNode opts = args == null ? Json.obj() : args;
        return client.listPks(collection, graphId, orZero(jsNumber(opts.get("pageSize")), 500));
    }

    // ── 全量读取（检索侧同构实现，供自测 / 对账）──

    /**
     * 拉回某 {@code graph_id} 下的<b>全部</b>词表行（§7.3 的消费契约）。
     *
     * <p>翻页方式与 {@code MilvusStore.readScalars} 一致：offset 在单次查询窗口内翻页，
     * {@code offset + limit} 将要越过 16384 时改用 pk 游标续读并把 offset 归零。
     * ⚠ {@code consistencyLevel=Strong} 是必须的，否则读不到刚写入的行（自校验会假失败）。
     *
     * <p>⚠ 四个 {@code rp_*} 必须过 {@link #unwrapArray}：Milvus 2.6.0 的 REST {@code entities/query}
     * 对 Array 字段返回<b>嵌套 proto-JSON</b>（{@code {"Data":{"StringData":{"data":[…]}}}}，
     * 空数组是 {@code {"Data":null}}），不 unwrap 一个词都读不出来（§7.3、单测 L17）。
     */
    public ArrayNode readAll(ObjectNode args) {
        String graphId = requiredGraphId(args, "readAll");
        JsonNode opts = args == null ? Json.obj() : args;
        double limit = Math.min(Math.max(1, orZero(jsNumber(opts.get("pageSize")), 1_000d)), PAGE_LIMIT_MAX);
        String filterBase = "graph_id == " + Json.quote(graphId);
        ArrayNode out = Json.arr();
        Set<String> seen = new LinkedHashSet<>();
        double offset = 0;
        String cursor = null;
        for (int guard = 0; guard < PAGE_GUARD; guard++) {
            String filter = cursor == null ? filterBase : filterBase + " and pk > " + Json.quote(cursor);
            ObjectNode query = Json.obj();
            query.put("collectionName", collection);
            query.put("filter", filter);
            ArrayNode fields = Json.arr();
            LexiconRows.LEXICON_FIELDS.forEach(fields::add);
            query.set("outputFields", fields);
            Json.putNumber(query, "limit", limit);
            Json.putNumber(query, "offset", offset);
            query.put("consistencyLevel", "Strong");
            List<JsonNode> rows = listOf(client.query(query).get("data"));
            List<ObjectNode> page = new ArrayList<>();
            for (JsonNode row : rows) {
                ObjectNode item = rowOf(row);
                page.add(item);
                if (seen.add(JsonValues.jsString(item.get("pk")))) {
                    out.add(item);
                }
            }
            if (rows.size() < limit) {
                break;
            }
            offset += limit;
            if (offset + limit > MAX_WINDOW) {
                for (ObjectNode item : page) {
                    String pk = JsonValues.jsString(item.get("pk"));
                    if (cursor == null || pk.compareTo(cursor) > 0) {
                        cursor = pk;
                    }
                }
                offset = 0;
            }
        }
        return out;
    }

    /** 一行 query 结果 → 12 个字段的对象（数组形态按 {@link LexiconRows#LEXICON_FIELDS} 顺序还原）。 */
    public static ObjectNode rowOf(JsonNode row) {
        ObjectNode out = Json.obj();
        if (JsonValues.isArray(row)) {
            for (int index = 0; index < LexiconRows.LEXICON_FIELDS.size(); index++) {
                putField(out, LexiconRows.LEXICON_FIELDS.get(index), index < row.size() ? row.get(index) : null);
            }
            return out;
        }
        for (String field : LexiconRows.LEXICON_FIELDS) {
            putField(out, field, row == null ? null : row.get(field));
        }
        return out;
    }

    private static void putField(ObjectNode out, String field, JsonNode value) {
        if (LexiconRows.LEXICON_ARRAY_FIELDS.contains(field)) {
            out.set(field, unwrapArray(value));
            return;
        }
        if ("scene_index".equals(field)) {
            double number = JsonValues.jsNumber(value);
            Json.putNumber(out, field, Double.isFinite(number) ? number : 0d);
            return;
        }
        out.put(field, value == null || value.isNull() || value.isMissingNode() ? "" : JsonValues.jsString(value));
    }

    /**
     * Array 字段的 proto-JSON unwrap（§7.3）。
     *
     * <p>三种输入都归一成纯数组：已经是数组 → 原样（兼容未来版本直接返回数组）；
     * {@code {"Data":null}} → {@code []}；{@code {"Data":{"StringData":{"data":[…]}}}} → 内层数组。
     * 元素类型方言（{@code LongData} / {@code FloatData} / {@code JsonData} …）一并兼容，
     * 以防将来把某个 {@code rp_*} 换成非字符串元素。
     */
    public static ArrayNode unwrapArray(JsonNode value) {
        ArrayNode out = Json.arr();
        if (JsonValues.isArray(value)) {
            value.forEach(item -> out.add(item.deepCopy()));
            return out;
        }
        if (!JsonValues.isObject(value)) {
            return out;
        }
        JsonNode data = value.get("Data");
        if (data == null || data.isMissingNode()) {
            data = value.get("data");
        }
        if (data == null || data.isNull() || data.isMissingNode()) {
            return out;
        }
        if (JsonValues.isArray(data)) {
            data.forEach(item -> out.add(item.deepCopy()));
            return out;
        }
        if (!JsonValues.isObject(data)) {
            return out;
        }
        for (String kind : ARRAY_DATA_KINDS) {
            JsonNode typed = data.get(kind);
            JsonNode items = JsonValues.isObject(typed) ? typed.get("data") : null;
            if (JsonValues.isArray(items)) {
                items.forEach(item -> out.add(item.deepCopy()));
                return out;
            }
        }
        return out;
    }

    @Override
    public void close() {
        client.close();
    }

    // ── 内部工具 ──

    /** {@code prebuilt.tree.cypherIdByDocId} 的对象形态 → Map（缺席 ⇒ 空 Map，{@code leaf_ref} 回落拼 id）。 */
    private static Map<String, String> anchorMap(JsonNode value) {
        Map<String, String> anchors = new java.util.LinkedHashMap<>();
        if (JsonValues.isObject(value)) {
            value.fields().forEachRemaining(entry -> anchors.put(entry.getKey(), JsonValues.jsString(entry.getValue())));
        }
        return anchors;
    }

    private String requiredGraphId(ObjectNode args, String operation) {
        String graphId = trimmedText(args == null ? null : args.get("graphId"));
        if (graphId.isEmpty()) {
            throw error("MILVUS_GRAPH_ID_REQUIRED", operation + " 缺少 graphId", null);
        }
        return graphId;
    }

    private static RemoteServiceException error(String code, String message, JsonNode body) {
        return new RemoteServiceException(MilvusClient.ERROR_NAME, code, message, null, null, body);
    }

    private static List<JsonNode> listOf(JsonNode value) {
        List<JsonNode> items = new ArrayList<>();
        if (JsonValues.isArray(value)) {
            value.forEach(items::add);
        }
        return items;
    }

    private static JsonNode findField(List<JsonNode> fields, String key, String expected) {
        for (JsonNode field : fields) {
            if (JsonValues.isObject(field) && expected.equals(JsonValues.jsString(field.get(key)))) {
                return field;
            }
        }
        return null;
    }

    /**
     * 数组字段的 {@code max_capacity}（元素个数）。
     *
     * <p>兼容两种 describe 方言：{@code params:[{key,value}]}（Milvus 2.6.0 REST 实测）与
     * {@code elementTypeParams:{…}}（与建表载荷同形）。取不到返回 {@code null}，此时不做判断
     * —— 交给 upsert 阶段由 Milvus 自己拒，避免在旧服务端上误报。
     */
    private static Integer arrayCapacity(JsonNode field) {
        if (field == null || !JsonValues.isObject(field)) {
            return null;
        }
        JsonNode params = JsonValues.truthy(field.get("params"))
                ? field.get("params") : field.get("elementTypeParams");
        JsonNode value = null;
        if (JsonValues.isArray(params)) {
            for (JsonNode item : params) {
                if (JsonValues.isObject(item)
                        && "max_capacity".equals(JsonValues.jsString(item.get("key")))) {
                    value = item.get("value");
                    break;
                }
            }
        } else if (JsonValues.isObject(params)) {
            value = params.get("max_capacity");
        }
        double capacity = jsNumber(value);
        return Double.isFinite(capacity) ? Integer.valueOf((int) capacity) : null;
    }

    private static boolean isTrue(JsonNode value) {
        return value != null && value.isBoolean() && value.booleanValue();
    }

    private static String trimmedText(JsonNode value) {
        return JsonValues.truthy(value) ? JsonValues.jsString(value).trim() : "";
    }

    private static String text(JsonNode parent, String field) {
        JsonNode value = parent == null ? null : parent.get(field);
        return JsonValues.truthy(value) ? JsonValues.jsString(value) : null;
    }

    private static String jsonText(JsonNode value) {
        return JsonValues.truthy(value) ? JsonValues.jsString(value) : null;
    }

    /** {@code a || b || c}：取第一个 JS 真值；全假则返回最后一个候选（可能是 null）。 */
    private static JsonNode firstTruthy(JsonNode... candidates) {
        for (JsonNode candidate : candidates) {
            if (JsonValues.truthy(candidate)) {
                return candidate;
            }
        }
        return candidates.length == 0 ? null : candidates[candidates.length - 1];
    }

    private static String firstText(String... candidates) {
        for (String candidate : candidates) {
            if (candidate != null && !candidate.isEmpty()) {
                return candidate;
            }
        }
        return "";
    }

    private static JsonNode firstNode(JsonNode... candidates) {
        for (JsonNode candidate : candidates) {
            if (JsonValues.truthy(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    private static JsonNode orEnv(JsonNode vector, String field, Map<String, String> env, String key) {
        JsonNode value = vector.get(field);
        if (JsonValues.truthy(value)) {
            return value;
        }
        return envNode(env, key);
    }

    private static JsonNode envNode(Map<String, String> env, String key) {
        String value = env == null ? null : env.get(key);
        return value == null ? null : textNode(value);
    }

    private static JsonNode textNode(String value) {
        return value == null ? null : Json.obj().textNode(value);
    }

    private static JsonNode numberNode(double value) {
        ObjectNode holder = Json.obj();
        Json.putNumber(holder, "value", value);
        return holder.get("value");
    }

    private static double jsNumber(JsonNode value) {
        return value == null || value.isMissingNode() ? Double.NaN : JsonValues.jsNumber(value);
    }

    /** {@code Number(x) || fallback}：NaN 与 0 都回落（负数照透，与 JS 真值语义一致）。 */
    private static double orZero(double value, double fallback) {
        return Double.isNaN(value) || value == 0d ? fallback : value;
    }

    private static void putRaw(ObjectNode target, String field, JsonNode value) {
        if (value != null && !value.isMissingNode()) {
            target.set(field, value);
        }
    }

    private static void sleepQuietly(long millis) {
        if (millis <= 0) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupt) {
            Thread.currentThread().interrupt();
        }
    }
}
