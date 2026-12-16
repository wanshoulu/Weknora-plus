package com.graphbuilder.core.vector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.backend.ContentHash;
import com.graphbuilder.core.backend.VectorProgress;
import com.graphbuilder.core.backend.VectorStore;
import com.graphbuilder.core.http.HttpTransport;
import com.graphbuilder.core.http.RemoteServiceException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * Milvus 向量存储：collection 生命周期、upsert、计数、差集清理、检索。
 * 移植自 {@code tools/vector-store/milvus-store.js}。
 *
 * <p>与图后端的分工：HugeGraph 只存结构与文本，embedding 的权威存储是 Milvus；
 * {@code pk = SceneText id}，{@code graph_id} 作为 partition key，多图谱共用一个 collection。
 *
 * <p>Neo4j 通道不用本类（向量写在 SceneText 节点上），见 {@link Neo4jNativeVectorStore}。
 */
public final class MilvusStore implements VectorStore {

    /**
     * VarChar 字段的 {@code max_length} 上限，单位是 <b>UTF-8 字节</b>（Milvus 2.6.0 实测口径）。
     *
     * <p>可选展示字段超长按字节截断（{@link #clip}）；身份字段（pk / graph_id）与 {@code text}
     * 超长直接报错（{@link #required} / {@link #fit}）——text 被截断会让库里的文本与用原文算出的
     * embedding 对不上。
     */
    public static final Map<String, Integer> MAX_FIELD_LENGTH = buildFieldLengths();

    /** search 默认返回的标量字段（Node 侧同名数组，顺序即 outputFields 的顺序）。 */
    public static final List<String> DEFAULT_OUTPUT_FIELDS = List.of(
            "pk", "graph_id", "scene_id", "leaf_id", "leaf_title", "func_id",
            "menu", "scene_type", "text_kind", "text");

    /**
     * 标量对账字段（不含 embedding）：与 {@link #toEntity} 的非向量字段一一对应。
     * 顺序即 Milvus {@code outputFields} 的顺序，也决定了数组形态行的还原顺序。
     */
    public static final List<String> SCALAR_FIELDS = List.of(
            "pk", "scene_id", "leaf_id", "leaf_title", "func_id", "menu", "scene_type", "text_kind", "text");

    /** {@code readScalars} 的单页上限；与 {@code listPks} 同值（Milvus 单次查询窗口 16384）。 */
    private static final double SCALAR_PAGE_LIMIT_MAX = 16_000d;

    /** {@code readScalars} 的 offset 窗口上限：越过就改用 pk 游标续读。 */
    private static final double SCALAR_MAX_WINDOW = 16_384d;

    /** {@code readScalars} 的翻页保护次数（防脏数据导致死循环）。 */
    private static final int SCALAR_PAGE_GUARD = 20_000;

    /** {@code readEmbeddings} 的单批 pk 数：只取抽样 pk，批不必大。 */
    private static final int EMBEDDING_READ_BATCH = 100;

    /** 408 是「单批太大」的典型表现，靠这个正则识别可减半重试的错误。 */
    private static final Pattern RETRIABLE_BATCH = Pattern.compile("408|timeout|deadline", Pattern.CASE_INSENSITIVE);

    private static final double DEFAULT_UPSERT_BATCH_CAP = 2_000d;

    private final MilvusClient client;
    private final String dbName;
    private final String collection;
    private final double dim;
    private final String metric;
    private final String indexType;
    private final double upsertBatch;
    private final double pruneBatch;
    private final double numPartitions;

    /** {@code ensure()} 成功后记下的实际维度/度量，供 {@code upsert()} 校验维度用；未 ensure 时为 null。 */
    private ObjectNode ensured;

    public MilvusStore(MilvusClient client, String dbName, String collection, double dim, String metric,
                       String indexType, double upsertBatch, double pruneBatch, double numPartitions) {
        this.client = client;
        this.dbName = dbName == null ? "" : dbName;
        this.collection = collection;
        this.dim = dim;
        this.metric = metric;
        this.indexType = indexType;
        this.upsertBatch = upsertBatch;
        this.pruneBatch = pruneBatch;
        this.numPartitions = numPartitions;
    }

    /**
     * 对应 {@code createMilvusStore(options)}。
     *
     * <p>{@code options} 认的键：{@code client / url / token / user / password / dbName /
     * collection / dim / metric / indexType / upsertBatch / pruneBatch / numPartitions}。
     * 每一项都是「显式值 &gt; 环境变量 &gt; 默认值」，与 Node 的 {@code ||} 链逐字一致。
     *
     * @param env 环境变量视图（Node 是 {@code options.env || process.env}）；
     *            Java 侧由 server 模块把 {@code System.getenv()} 或配置投影进来，测试可注入假 env
     */
    public static MilvusStore create(JsonNode options, Map<String, String> env, HttpTransport transport,
                                     LongSupplier clock, LongConsumer sleeper) {
        JsonNode opts = options == null ? Json.obj() : options;
        Map<String, String> environment = env == null ? Map.of() : env;
        String dbName = firstText(text(opts, "dbName"), environment.get("MILVUS_DB"), "").trim();
        String collection = firstText(text(opts, "collection"), environment.get("MILVUS_COLLECTION"),
                "graph_scene_text");
        double dim = jsNumber(firstTruthy(opts.get("dim"), envNode(environment, "MILVUS_DIM"), numberNode(1024)));
        String metric = firstText(text(opts, "metric"), environment.get("MILVUS_METRIC"), "COSINE").toUpperCase();
        String indexType = firstText(text(opts, "indexType"), environment.get("MILVUS_INDEX"), "HNSW").toUpperCase();
        double upsertBatch = Math.max(1, orZero(jsNumber(
                firstTruthy(opts.get("upsertBatch"), envNode(environment, "MILVUS_UPSERT_BATCH"))), 500));
        double pruneBatch = Math.max(1, orZero(jsNumber(
                firstTruthy(opts.get("pruneBatch"), envNode(environment, "MILVUS_PRUNE_BATCH"))), 500));
        double numPartitions = Math.max(1, orZero(jsNumber(opts.get("numPartitions")), 16));
        // url 必须由调用方传入（MILVUS_URL 直连地址，或 SSH 隧道监听地址）
        MilvusClient client = new MilvusClient(new MilvusClient.Options(
                text(opts, "url"),
                text(opts, "token"),
                text(opts, "user"),
                text(opts, "password"),
                dbName,
                null,
                null,
                transport,
                clock == null ? System::currentTimeMillis : clock,
                sleeper == null ? MilvusStore::sleepQuietly : sleeper));
        return new MilvusStore(client, dbName, collection, dim, metric, indexType,
                upsertBatch, pruneBatch, numPartitions);
    }

    /**
     * 从部署目标创建（{@code target.vector} 优先，其次环境变量）。
     * 对应 {@code createMilvusStoreFromTarget(target)}。
     */
    public static MilvusStore fromTarget(JsonNode target, Map<String, String> env, HttpTransport transport,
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
        options.put("collection", firstText(jsonText(vector.get("collection")),
                environment.get("MILVUS_COLLECTION"), "graph_scene_text"));
        putRaw(options, "dim", firstNode(vector.get("dim"), envNode(environment, "MILVUS_DIM"), numberNode(1024)));
        putRaw(options, "metric", firstNode(vector.get("metric"),
                envNode(environment, "MILVUS_METRIC"), textNode("COSINE")));
        putRaw(options, "indexType", firstNode(vector.get("indexType"),
                envNode(environment, "MILVUS_INDEX"), textNode("HNSW")));
        putRaw(options, "upsertBatch", firstNode(vector.get("upsertBatch"),
                envNode(environment, "MILVUS_UPSERT_BATCH")));
        putRaw(options, "pruneBatch", firstNode(vector.get("pruneBatch"),
                envNode(environment, "MILVUS_PRUNE_BATCH")));
        putRaw(options, "numPartitions", vector.get("numPartitions"));
        return create(options, environment, transport, clock, sleeper);
    }

    @Override
    public String provider() {
        return "milvus";
    }

    @Override
    public String mode() {
        return "external-ann";
    }

    @Override
    public boolean external() {
        return true;
    }

    @Override
    public ObjectNode capabilities() {
        ObjectNode capabilities = Json.obj();
        capabilities.put("ann", "external");
        capabilities.put("provider", "milvus");
        capabilities.put("groupMode", "client");
        return capabilities;
    }

    /**
     * 本 provider 实现了向量库闭合需要的全部可选能力（标量读、向量读、schema 读、标量对账）。
     * 对应 Node 的四个 {@code typeof store.X === 'function'} 判断。
     */
    @Override
    public boolean supports(String capability) {
        return CAP_READ_SCALARS.equals(capability)
                || CAP_READ_EMBEDDINGS.equals(capability)
                || CAP_READ_SCHEMA_FIELDS.equals(capability)
                || CAP_RECONCILE_SCALARS.equals(capability);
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

    public String metric() {
        return metric;
    }

    public MilvusClient client() {
        return client;
    }

    /**
     * 确保 collection 存在、schema 与期望一致、且已载入。
     *
     * <p>五类 schema 校验各自一个错误码，都不做隐式变更——维度/度量不一致时改 collection
     * 等于让已有向量全部失效，必须由运维显式处理：
     * <ul>
     *   <li>{@code MILVUS_SCHEMA_MISMATCH} —— 没有 embedding 字段，或既有 VarChar 的
     *       {@code max_length} 小于本版写入上限（body 带 actualLength/requiredLength）；</li>
     *   <li>{@code MILVUS_DIM_MISMATCH} —— 维度不一致（body 带 actualDim/targetDim/collection）；</li>
     *   <li>{@code MILVUS_PARTITION_KEY_MISSING} —— graph_id 没设成 partition key（多图谱隔离靠它）；</li>
     *   <li>{@code MILVUS_METRIC_MISMATCH} —— embedding 索引的 metricType 不一致。</li>
     * </ul>
     */
    @Override
    public ObjectNode ensure(ObjectNode args) {
        JsonNode opts = args == null ? Json.obj() : args;
        double targetDim = orZero(jsNumber(firstTruthy(opts.get("dim"), numberNode(dim))), 1024);
        String targetMetric = JsonValues.jsString(firstTruthy(opts.get("metric"), textNode(metric))).toUpperCase();
        List<String> collections = new ArrayList<>();
        client.listCollections().forEach(item -> collections.add(JsonValues.jsString(item)));
        boolean created = false;

        if (!collections.contains(collection)) {
            try {
                ObjectNode schemaOptions = Json.obj();
                schemaOptions.put("collectionName", collection);
                Json.putNumber(schemaOptions, "dim", targetDim);
                schemaOptions.put("metric", targetMetric);
                schemaOptions.put("indexType", indexType);
                Json.putNumber(schemaOptions, "numPartitions", numPartitions);
                client.createCollection(MilvusClient.buildCollectionSchema(schemaOptions));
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
            JsonNode embeddingField = findField(fields, "name", "embedding");
            if (embeddingField == null) {
                throw error("MILVUS_SCHEMA_MISMATCH",
                        "Milvus collection " + collection + " 缺少 embedding 字段", null);
            }
            Double actualDim = fieldDim(embeddingField);
            if (actualDim != null && actualDim != targetDim) {
                ObjectNode body = Json.obj();
                Json.putNumber(body, "actualDim", actualDim);
                Json.putNumber(body, "targetDim", targetDim);
                body.put("collection", collection);
                throw error("MILVUS_DIM_MISMATCH",
                        "Milvus 维度不一致: collection=" + JsonValues.jsString(numberNode(actualDim))
                                + " 期望=" + JsonValues.jsString(numberNode(targetDim)),
                        body);
            }
            JsonNode graphField = findField(fields, "name", "graph_id");
            if (graphField == null || !isTrue(graphField.get("partitionKey"))) {
                throw error("MILVUS_PARTITION_KEY_MISSING",
                        "Milvus collection " + collection + " 的 graph_id 未设置 partition key", null);
            }
            // 既有 collection 的 max_length 必须容得下本版写入上限，否则 upsert 会被服务端整批拒绝。
            // 字段或参数缺失时跳过（旧版 describe 可能不回报 max_length）。
            for (Map.Entry<String, Integer> entry : MAX_FIELD_LENGTH.entrySet()) {
                JsonNode field = findField(fields, "name", entry.getKey());
                Double actualLength = fieldParam(field, "max_length");
                if (actualLength == null || actualLength >= entry.getValue()) {
                    continue;
                }
                ObjectNode body = Json.obj();
                body.put("collection", collection);
                body.put("field", entry.getKey());
                Json.putNumber(body, "actualLength", actualLength);
                Json.putNumber(body, "requiredLength", entry.getValue());
                throw error("MILVUS_SCHEMA_MISMATCH",
                        "Milvus collection " + collection + " 的 " + entry.getKey() + " max_length="
                                + JsonValues.jsString(numberNode(actualLength)) + " 小于本版写入上限 "
                                + entry.getValue() + "（处置：drop 该 collection 后重新部署，全量 upsert 会按新 schema 重建）",
                        body);
            }
            List<JsonNode> indexes = listOf(data.get("indexes"));
            JsonNode embeddingIndex = findField(indexes, "fieldName", "embedding");
            if (embeddingIndex != null && JsonValues.truthy(embeddingIndex.get("metricType"))
                    && !JsonValues.jsString(embeddingIndex.get("metricType")).toUpperCase().equals(targetMetric)) {
                throw error("MILVUS_METRIC_MISMATCH",
                        "Milvus 度量不一致: collection=" + JsonValues.jsString(embeddingIndex.get("metricType"))
                                + " 期望=" + targetMetric,
                        null);
            }
        }

        ObjectNode loaded = client.ensureLoaded(collection);
        ensured = Json.obj();
        Json.putNumber(ensured, "dim", targetDim);
        ensured.put("metric", targetMetric);
        putRaw(ensured, "loadState", loaded.get("state"));

        ObjectNode result = Json.obj();
        result.put("provider", "milvus");
        result.put("collection", collection);
        result.put("created", created);
        Json.putNumber(result, "dim", targetDim);
        result.put("metric", targetMetric);
        result.put("textKindIndex", ensureTextKindIndex());
        putRaw(result, "loadState", loaded.get("state"));
        putRaw(result, "polls", loaded.get("polls"));
        return result;
    }

    /**
     * 确保 {@code text_kind} 有 INVERTED 标量索引，返回 {@code created/reused}。
     *
     * <p>Milvus 对「索引已存在」报错而非幂等成功，因此失败时用 {@code indexes/describe}
     * 复核：能查到就视为 reused；查不到才把原错误抛出去（不能把真失败吞成 reused）。
     */
    private String ensureTextKindIndex() {
        String indexName = collection + "_text_kind";
        try {
            client.createScalarIndex(collection, "text_kind", "INVERTED");
            return "created";
        } catch (RuntimeException failure) {
            try {
                JsonNode described = client.describeIndex(collection, indexName);
                if (JsonValues.truthy(described)) {
                    return "reused";
                }
            } catch (RuntimeException ignored) {
                // 复核也失败：以下抛出的是原始失败，保留第一现场
            }
            throw failure;
        }
    }

    /**
     * 批量 upsert。
     *
     * <p>408（请求超时）在 Milvus 侧是「单批太大」的典型表现：实测 500 条/批必超时、
     * 50 条/批稳定（约 1.1s/批）。遇到 408 就把批大小减半、<b>用更小的批重试同一起点</b>，
     * 而不是让整次部署失败——否则全量同步永远卡在这步。减半时透 {@code {downshift:<新批大小>}}
     * 给进度回调，前端能解释「进度为什么突然变慢」。
     */
    @Override
    public ObjectNode upsert(ObjectNode args, VectorProgress progress) {
        JsonNode opts = args == null ? Json.obj() : args;
        String graphId = trimmedText(opts.get("graphId"));
        if (graphId.isEmpty()) {
            throw error("MILVUS_GRAPH_ID_REQUIRED", "upsert 缺少 graphId", null);
        }
        List<JsonNode> rows = listOf(opts.get("rows"));
        ObjectNode result = Json.obj();
        if (rows.isEmpty()) {
            Json.putNumber(result, "upserted", 0);
            Json.putNumber(result, "batches", 0);
            result.put("collection", collection);
            return result;
        }
        double expectedDim = ensured != null ? orZero(jsNumber(ensured.get("dim")), dim) : dim;
        ArrayNode entities = Json.arr();
        for (JsonNode row : rows) {
            ObjectNode entity = toEntity(graphId, row);
            int actual = entity.get("embedding").size();
            if (actual != expectedDim) {
                throw error("MILVUS_VECTOR_DIM_MISMATCH",
                        "向量维度不一致: pk=" + entity.get("pk").asText()
                                + " 实际=" + actual + " 期望=" + JsonValues.jsString(numberNode(expectedDim)),
                        null);
            }
            entities.add(entity);
        }

        double batch = Math.min(Math.max(1, orZero(jsNumber(opts.get("batch")), upsertBatch)),
                DEFAULT_UPSERT_BATCH_CAP);
        double upserted = 0;
        double batches = 0;
        double effective = batch;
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
        result.put("collection", collection);
        Json.putNumber(result, "effectiveBatch", effective);
        return result;
    }

    @Override
    public double count(ObjectNode args) {
        String graphId = requiredGraphId(args, "count");
        return client.count(collection, "graph_id == " + Json.quote(graphId));
    }

    @Override
    public ArrayNode listPks(ObjectNode args) {
        String graphId = requiredGraphId(args, "listPks");
        JsonNode opts = args == null ? Json.obj() : args;
        double pageSize = orZero(jsNumber(opts.get("pageSize")), 1000);
        return client.listPks(collection, graphId, pageSize);
    }

    /** 抽样一条已有向量（模型一致性自检用），无数据返回 null。 */
    @Override
    public JsonNode sample(ObjectNode args) {
        String graphId = requiredGraphId(args, "sample");
        ObjectNode query = Json.obj();
        query.put("collectionName", collection);
        query.put("filter", "graph_id == " + Json.quote(graphId));
        ArrayNode fields = Json.arr();
        fields.add("text");
        fields.add("embedding");
        query.set("outputFields", fields);
        Json.putNumber(query, "limit", 1);
        query.put("consistencyLevel", "Strong");
        JsonNode json = client.query(query);
        List<JsonNode> rows = listOf(json.get("data"));
        if (rows.isEmpty() || rows.get(0).isArray()) {
            return null;
        }
        ObjectNode sample = Json.obj();
        putRaw(sample, "text", rows.get(0).get("text"));
        putRaw(sample, "embedding", rows.get(0).get("embedding"));
        return sample;
    }

    /**
     * 按 pk 读取若干条向量（新鲜度抽样用），返回 {@code pk → embedding} 的有序映射。
     * 只取抽样 pk，避免把 1024 维全量向量拉回来；每批 100 条。
     */
    @Override
    public ObjectNode readEmbeddings(ObjectNode args) {
        String graphId = requiredGraphId(args, "readEmbeddings");
        JsonNode opts = args == null ? Json.obj() : args;
        List<String> pks = new ArrayList<>();
        for (JsonNode pk : listOf(opts.get("pks"))) {
            String text = JsonValues.jsString(pk);
            if (!text.isEmpty()) {
                pks.add(text);
            }
        }
        ObjectNode out = Json.obj();
        if (pks.isEmpty()) {
            return out;
        }
        for (int start = 0; start < pks.size(); start += EMBEDDING_READ_BATCH) {
            List<String> chunk = pks.subList(start, Math.min(start + EMBEDDING_READ_BATCH, pks.size()));
            StringBuilder listed = new StringBuilder();
            for (int index = 0; index < chunk.size(); index++) {
                if (index > 0) {
                    listed.append(", ");
                }
                listed.append(Json.quote(chunk.get(index)));
            }
            ObjectNode query = Json.obj();
            query.put("collectionName", collection);
            query.put("filter", "graph_id == " + Json.quote(graphId) + " and pk in [" + listed + "]");
            ArrayNode fields = Json.arr();
            fields.add("pk");
            fields.add("embedding");
            query.set("outputFields", fields);
            Json.putNumber(query, "limit", chunk.size());
            query.put("consistencyLevel", "Strong");
            for (JsonNode row : listOf(queryData(client.query(query)))) {
                if (row.isArray()) {
                    continue;
                }
                JsonNode pk = row.get("pk");
                if (pk == null || pk.isMissingNode() || pk.isNull()) {
                    continue;
                }
                JsonNode embedding = row.get("embedding");
                out.set(JsonValues.jsString(pk), JsonValues.isArray(embedding) ? embedding : Json.arr());
            }
        }
        return out;
    }

    /** {@code (json && Array.isArray(json.data)) ? json.data : []}。 */
    private static JsonNode queryData(JsonNode json) {
        return json == null ? null : json.get("data");
    }

    /**
     * 删除不在 {@code expectedPks} 里的陈旧向量。
     *
     * <p>必须先把库里的 pk 全量读回来（{@link #listPks} 的双游标翻页）再做差集——
     * 只清「本次算出来的旧 pk」在增量部署下会漏，残留让闭合校验报
     * 「向量=33143/24492」（Node 侧同一处注释记录的真实事故）。
     */
    @Override
    public ObjectNode pruneStale(ObjectNode args) {
        String graphId = requiredGraphId(args, "pruneStale");
        JsonNode opts = args == null ? Json.obj() : args;
        Set<String> expected = new LinkedHashSet<>();
        for (JsonNode pk : listOf(opts.get("expectedPks"))) {
            expected.add(JsonValues.jsString(pk));
        }
        ObjectNode listArgs = Json.obj();
        listArgs.put("graphId", graphId);
        ArrayNode actual = listPks(listArgs);
        ArrayNode stale = Json.arr();
        for (JsonNode pk : actual) {
            if (!expected.contains(JsonValues.jsString(pk))) {
                stale.add(pk);
            }
        }
        ObjectNode result = Json.obj();
        if (stale.isEmpty()) {
            Json.putNumber(result, "deleted", 0);
            Json.putNumber(result, "examined", actual.size());
            return result;
        }
        double batch = orZero(jsNumber(opts.get("batch")), pruneBatch);
        ObjectNode deleted = client.deleteByPks(collection, stale, batch);
        Json.putNumber(result, "deleted", jsNumber(deleted.get("deleted")));
        Json.putNumber(result, "examined", actual.size());
        Json.putNumber(result, "batches", jsNumber(deleted.get("batches")));
        return result;
    }

    /**
     * 读取某 {@code graph_id} 下全部行的标量（不含 embedding）。
     *
     * <p>分页方式与 {@code listPks} 一致：offset 在单次查询窗口内翻页，越界后改用 pk 游标续读。
     * 标量对账只读 9 个字段，7337 行量级约 1–3s。
     */
    @Override
    public ArrayNode readScalars(ObjectNode args) {
        String graphId = requiredGraphId(args, "readScalars");
        JsonNode opts = args == null ? Json.obj() : args;
        double limit = Math.min(Math.max(1, orZero(jsNumber(opts.get("pageSize")), 1_000d)), SCALAR_PAGE_LIMIT_MAX);
        String filterBase = "graph_id == " + Json.quote(graphId);
        ArrayNode out = Json.arr();
        Set<String> seen = new LinkedHashSet<>();
        double offset = 0;
        String cursor = null;
        for (int guard = 0; guard < SCALAR_PAGE_GUARD; guard++) {
            String filter = cursor == null ? filterBase : filterBase + " and pk > " + Json.quote(cursor);
            ObjectNode query = Json.obj();
            query.put("collectionName", collection);
            query.put("filter", filter);
            ArrayNode fields = Json.arr();
            SCALAR_FIELDS.forEach(fields::add);
            query.set("outputFields", fields);
            Json.putNumber(query, "limit", limit);
            Json.putNumber(query, "offset", offset);
            query.put("consistencyLevel", "Strong");
            List<JsonNode> rows = listOf(queryData(client.query(query)));
            List<ObjectNode> objs = new ArrayList<>();
            for (JsonNode row : rows) {
                ObjectNode scalars = scalarsOfRow(row);
                objs.add(scalars);
                String pk = JsonValues.jsString(scalars.get("pk"));
                if (seen.add(pk)) {
                    out.add(scalars);
                }
            }
            if (rows.size() < limit) {
                break;
            }
            offset += limit;
            if (offset + limit > SCALAR_MAX_WINDOW) {
                cursor = objs.isEmpty() ? cursor : JsonValues.jsString(objs.get(0).get("pk"));
                for (ObjectNode obj : objs) {
                    String pk = JsonValues.jsString(obj.get("pk"));
                    if (cursor == null || pk.compareTo(cursor) > 0) {
                        cursor = pk;
                    }
                }
                offset = 0;
            }
        }
        return out;
    }

    /**
     * 标量对账：逐 pk 比对「本轮期望标量」与「Milvus 实际标量」，只补写差异行。
     *
     * <p>这是旧标量残留的主修复点——图库自愈后基线看到的是新值，文档 diff 不可能再发现
     * Milvus 里的旧值，必须直接读向量库比对。期望里没有的 pk 属于多余行，
     * 由 {@link #pruneStale} 负责，不在这里补写。
     */
    @Override
    public ObjectNode reconcileScalars(ObjectNode args, VectorProgress progress) {
        String graphId = requiredGraphId(args, "reconcileScalars");
        JsonNode opts = args == null ? Json.obj() : args;
        List<JsonNode> rows = listOf(opts.get("rows"));
        Map<String, ObjectNode> expected = new LinkedHashMap<>();
        for (JsonNode row : rows) {
            ObjectNode scalars = expectedScalars(row);
            String pk = JsonValues.jsString(scalars.get("pk"));
            if (!pk.isEmpty()) {
                expected.put(pk, scalars);
            }
        }
        ObjectNode readArgs = Json.obj();
        readArgs.put("graphId", graphId);
        putRaw(readArgs, "pageSize", opts.get("pageSize"));
        ArrayNode actual = readScalars(readArgs);
        ArrayNode mismatched = Json.arr();
        for (JsonNode row : actual) {
            String pk = JsonValues.jsString(row.get("pk"));
            ObjectNode want = expected.get(pk);
            if (want == null) {
                continue;
            }
            if (!ContentHash.recordHash(row).equals(ContentHash.recordHash(want))) {
                mismatched.add(pk);
            }
        }
        ObjectNode result = Json.obj();
        Json.putNumber(result, "checked", actual.size());
        if (mismatched.isEmpty()) {
            Json.putNumber(result, "repaired", 0);
            result.set("mismatched", mismatched);
            return result;
        }
        Set<String> wantSet = new LinkedHashSet<>();
        mismatched.forEach(pk -> wantSet.add(JsonValues.jsString(pk)));
        ArrayNode repairRows = Json.arr();
        for (JsonNode row : rows) {
            String key = JsonValues.jsString(firstTruthy(row.get("textId"), row.get("pk")));
            if (wantSet.contains(key)) {
                repairRows.add(row);
            }
        }
        if (!repairRows.isEmpty()) {
            ObjectNode upsertArgs = Json.obj();
            upsertArgs.put("graphId", graphId);
            upsertArgs.set("rows", repairRows);
            putRaw(upsertArgs, "batch", opts.get("batch"));
            upsert(upsertArgs, progress);
        }
        Json.putNumber(result, "repaired", repairRows.size());
        result.set("mismatched", mismatched);
        return result;
    }

    /**
     * ANN 检索。
     *
     * <p>{@code searchParams.params.ef} 会按实际 limit 自动抬高到 {@code max(ef, limit + 32)}：
     * HNSW 要求 {@code ef > k}，否则大候选窗口的搜索会直接失败。
     */
    @Override
    public ArrayNode search(ObjectNode args) {
        String graphId = requiredGraphId(args, "search");
        JsonNode opts = args == null ? Json.obj() : args;
        String extra = JsonValues.truthy(opts.get("filter")) ? " and (" + JsonValues.jsString(opts.get("filter")) + ")" : "";
        JsonNode limitNode = firstTruthy(opts.get("topK"), opts.get("limit"), numberNode(10));
        double limit = jsNumber(limitNode);
        ObjectNode baseSearchParams = JsonValues.isObject(opts.get("searchParams"))
                ? (ObjectNode) opts.get("searchParams")
                : MilvusClient.defaultSearchParams();
        ObjectNode searchParams = Json.obj();
        searchParams.setAll(baseSearchParams);
        ObjectNode params = Json.obj();
        if (JsonValues.isObject(baseSearchParams.get("params"))) {
            params.setAll((ObjectNode) baseSearchParams.get("params"));
        }
        double baseEf = baseSearchParams.get("params") == null
                ? Double.NaN : jsNumber(baseSearchParams.get("params").get("ef"));
        Json.putNumber(params, "ef", Math.max(orZero(baseEf, 128), limit + 32));
        searchParams.set("params", params);

        ObjectNode searchOptions = Json.obj();
        searchOptions.put("collectionName", collection);
        putRaw(searchOptions, "vector", opts.get("vector"));
        searchOptions.set("limit", limitNode);
        searchOptions.put("filter", "graph_id == " + Json.quote(graphId) + extra);
        if (JsonValues.isArray(opts.get("outputFields"))) {
            searchOptions.set("outputFields", opts.get("outputFields"));
        } else {
            ArrayNode fields = Json.arr();
            DEFAULT_OUTPUT_FIELDS.forEach(fields::add);
            searchOptions.set("outputFields", fields);
        }
        searchOptions.set("searchParams", searchParams);
        putRaw(searchOptions, "groupByField", opts.get("groupByField"));
        putRaw(searchOptions, "groupSize", opts.get("groupSize"));
        JsonNode level = opts.get("consistencyLevel");
        if (JsonValues.truthy(level)) {
            searchOptions.set("consistencyLevel", level);
        } else {
            searchOptions.put("consistencyLevel", "Bounded");
        }

        ArrayNode out = Json.arr();
        for (JsonNode hit : client.search(searchOptions)) {
            JsonNode entity = hit.get("entity");
            ObjectNode item = Json.obj();
            putRaw(item, "score", hit.get("score"));
            putRaw(item, "pk", entity.get("pk"));
            JsonNode storedGraphId = entity.get("graph_id");
            if (JsonValues.truthy(storedGraphId)) {
                item.set("graphId", storedGraphId);
            } else {
                item.put("graphId", graphId);
            }
            putRaw(item, "sceneId", entity.get("scene_id"));
            putRaw(item, "leafId", entity.get("leaf_id"));
            putRaw(item, "leafTitle", entity.get("leaf_title"));
            putRaw(item, "funcId", entity.get("func_id"));
            putRaw(item, "menu", entity.get("menu"));
            putRaw(item, "sceneType", entity.get("scene_type"));
            putRaw(item, "textKind", entity.get("text_kind"));
            putRaw(item, "text", entity.get("text"));
            item.set("entity", entity);
            out.add(item);
        }
        return out;
    }

    /**
     * 读 collection 的 schema 字段名（多余属性检测）。与行数据无关，
     * 只用于发现「登记表之外多出来的字段」造成的 schema 漂移。
     */
    @Override
    public ArrayNode readSchemaFields() {
        JsonNode described = client.describeCollection(collection);
        JsonNode data = described != null && JsonValues.truthy(described.get("data"))
                ? described.get("data") : described;
        ArrayNode names = Json.arr();
        for (JsonNode field : listOf(data == null ? null : data.get("fields"))) {
            String name = JsonValues.jsString(field == null ? null : field.get("name"));
            if (!name.isEmpty()) {
                names.add(name);
            }
        }
        return names;
    }

    @Override
    public void close() {
        client.close();
    }

    // ── 实体映射 ──

    /**
     * 向量行 → Milvus 实体。
     *
     * <p>字段名两套都认（camelCase 是行构建端 {@code buildVectorRows} 的产物，
     * snake_case 是直接从库里读回来的形态），因此每个字段都是 {@code a || b} 链。
     * pk / graph_id 缺失或超长、{@code text} 超长直接报错（{@code text} 截断会让库里文本
     * 与原文算出的 embedding 对不上）；其余展示字段超长按 UTF-8 字节静默截断（{@link #clip}）。
     */
    public static ObjectNode toEntity(String graphId, JsonNode row) {
        JsonNode source = row == null ? Json.obj() : row;
        JsonNode embedding = source.get("embedding");
        String label = JsonValues.jsString(firstTruthy(source.get("textId"), source.get("pk"), textNode("?")));
        if (!JsonValues.isArray(embedding) || embedding.isEmpty()) {
            throw error("MILVUS_VECTOR_MISSING", "向量行缺少 embedding: " + label, null);
        }
        for (JsonNode value : embedding) {
            if (!Double.isFinite(jsNumber(value))) {
                throw error("MILVUS_VECTOR_INVALID", "向量含非有限数值: " + label, null);
            }
        }
        ObjectNode entity = Json.obj();
        entity.put("pk", required(firstTruthy(source.get("textId"), source.get("pk")), "pk", MAX_FIELD_LENGTH.get("pk")));
        entity.put("graph_id", required(textNode(graphId), "graph_id", MAX_FIELD_LENGTH.get("graph_id")));
        entity.put("scene_id", clip(firstTruthy(source.get("sceneId"), source.get("scene_id")), MAX_FIELD_LENGTH.get("scene_id")));
        entity.put("leaf_id", clip(firstTruthy(source.get("leafRef"), source.get("leafId"), source.get("leaf_id")), MAX_FIELD_LENGTH.get("leaf_id")));
        entity.put("leaf_title", clip(firstTruthy(source.get("leafTitle"), source.get("leaf_title")), MAX_FIELD_LENGTH.get("leaf_title")));
        entity.put("func_id", clip(firstTruthy(source.get("funcId"), source.get("func_id")), MAX_FIELD_LENGTH.get("func_id")));
        entity.put("menu", clip(source.get("menu"), MAX_FIELD_LENGTH.get("menu")));
        entity.put("scene_type", clip(firstTruthy(source.get("sceneType"), source.get("scene_type")), MAX_FIELD_LENGTH.get("scene_type")));
        entity.put("text_kind", clip(firstTruthy(source.get("kind"), source.get("textKind"), source.get("text_kind")), MAX_FIELD_LENGTH.get("text_kind")));
        entity.put("text", fit(source.get("text"), "text", MAX_FIELD_LENGTH.get("text")));
        ArrayNode vector = Json.arr();
        for (JsonNode value : embedding) {
            Json.putNumber(vector, jsNumber(value));
        }
        entity.set("embedding", vector);
        return entity;
    }

    /**
     * 期望标量：必须与 {@link #toEntity} 用同一套 {@link #clip}，否则超长字段会造成永久「假不一致」。
     *
     * <p>与 {@code toEntity} 的唯一差别是 pk 走 {@code clip} 而不是 {@code required}——
     * 对账要的是「库里应该是什么值」，不该在这里因为空 pk 抛错（空 pk 由调用方跳过）。
     */
    public static ObjectNode expectedScalars(JsonNode row) {
        JsonNode source = row == null ? Json.obj() : row;
        ObjectNode scalars = Json.obj();
        scalars.put("pk", clip(firstTruthy(source.get("textId"), source.get("pk")), MAX_FIELD_LENGTH.get("pk")));
        scalars.put("scene_id", clip(firstTruthy(source.get("sceneId"), source.get("scene_id")), MAX_FIELD_LENGTH.get("scene_id")));
        scalars.put("leaf_id", clip(firstTruthy(source.get("leafRef"), source.get("leafId"), source.get("leaf_id")), MAX_FIELD_LENGTH.get("leaf_id")));
        scalars.put("leaf_title", clip(firstTruthy(source.get("leafTitle"), source.get("leaf_title")), MAX_FIELD_LENGTH.get("leaf_title")));
        scalars.put("func_id", clip(firstTruthy(source.get("funcId"), source.get("func_id")), MAX_FIELD_LENGTH.get("func_id")));
        scalars.put("menu", clip(source.get("menu"), MAX_FIELD_LENGTH.get("menu")));
        scalars.put("scene_type", clip(firstTruthy(source.get("sceneType"), source.get("scene_type")), MAX_FIELD_LENGTH.get("scene_type")));
        scalars.put("text_kind", clip(firstTruthy(source.get("kind"), source.get("textKind"), source.get("text_kind")), MAX_FIELD_LENGTH.get("text_kind")));
        scalars.put("text", clip(source.get("text"), MAX_FIELD_LENGTH.get("text")));
        return scalars;
    }

    /**
     * Milvus query 在指定 {@code outputFields} 时可能返回数组行，按 {@link #SCALAR_FIELDS} 顺序还原。
     * {@code undefined} / {@code null} 一律落空串（与 Node 的 {@code String(...)} 归一一致）。
     */
    public static ObjectNode scalarsOfRow(JsonNode row) {
        ObjectNode out = Json.obj();
        if (JsonValues.isArray(row)) {
            for (int index = 0; index < SCALAR_FIELDS.size(); index++) {
                JsonNode value = index < row.size() ? row.get(index) : null;
                out.put(SCALAR_FIELDS.get(index), scalarText(value));
            }
            return out;
        }
        for (String field : SCALAR_FIELDS) {
            out.put(field, scalarText(row == null ? null : row.get(field)));
        }
        return out;
    }

    private static String scalarText(JsonNode value) {
        return value == null || value.isNull() || value.isMissingNode() ? "" : JsonValues.jsString(value);
    }

    /**
     * {@code clip(value, max)}：null/undefined → 空串；超长按 <b>UTF-8 字节</b>截断到 max。
     *
     * <p>Milvus 的 {@code max_length} 按 UTF-8 字节计，而 {@code String.length()} 是 UTF-16
     * 字符数（汉字 3 字节只算 1），按字符截断会送出超长实体。这里累计码点字节数，截断点
     * 一定落在字符边界上，不会切出半个汉字。
     */
    public static String clip(JsonNode value, int max) {
        String text = scalarText(value);
        if (utf8Length(text) <= max) {
            return text;
        }
        int bytes = 0;
        int index = 0;
        while (index < text.length()) {
            int codePoint = text.codePointAt(index);
            int size = utf8Size(codePoint);
            if (bytes + size > max) {
                break;
            }
            bytes += size;
            index += Character.charCount(codePoint);
        }
        return text.substring(0, index);
    }

    /** {@code required(value, name, max)}：空 → {@code MILVUS_ENTITY_INVALID}；超长 → {@code MILVUS_ENTITY_TOO_LONG}。 */
    public static String required(JsonNode value, String name, int max) {
        String text = scalarText(value);
        if (text.isEmpty()) {
            throw error("MILVUS_ENTITY_INVALID", "Milvus 实体缺少 " + name, null);
        }
        requireBytes(text, name, max);
        return text;
    }

    /**
     * {@code fit(value, name, max)}：与 {@link #clip} 同口径（UTF-8 字节），但不做截断——超长直接报错。
     * 用于 {@code text} 这类「截断后语义就错了」的字段。
     */
    public static String fit(JsonNode value, String name, int max) {
        String text = scalarText(value);
        requireBytes(text, name, max);
        return text;
    }

    private static void requireBytes(String text, String name, int max) {
        int size = utf8Length(text);
        if (size > max) {
            throw error("MILVUS_ENTITY_TOO_LONG",
                    "Milvus 实体 " + name + " 超长（" + size + " > " + max + " 字节）", null);
        }
    }

    /** UTF-8 字节数（与 Milvus {@code max_length} 同口径）。 */
    static int utf8Length(String text) {
        int bytes = 0;
        for (int index = 0; index < text.length(); ) {
            int codePoint = text.codePointAt(index);
            bytes += utf8Size(codePoint);
            index += Character.charCount(codePoint);
        }
        return bytes;
    }

    private static int utf8Size(int codePoint) {
        if (codePoint < 0x80) {
            return 1;
        }
        if (codePoint < 0x800) {
            return 2;
        }
        return codePoint < 0x10000 ? 3 : 4;
    }

    /**
     * 从 describe 响应里取 embedding 维度。
     *
     * <p>Milvus 不同版本的 describe 返回两种方言：{@code params:[{key:'dim',value:'1024'}]}
     * 与 {@code elementTypeParams:{dim:'1024'}}，两种都要认，否则维度校验会静默跳过
     * （返回 null 表示「拿不到，不校验」）。
     */
    public static Double fieldDim(JsonNode field) {
        if (field == null || !JsonValues.isObject(field)) {
            return null;
        }
        JsonNode params = JsonValues.truthy(field.get("params")) ? field.get("params") : field.get("elementTypeParams");
        if (JsonValues.isArray(params)) {
            for (JsonNode item : params) {
                if (JsonValues.isObject(item) && "dim".equals(JsonValues.jsString(item.get("key")))) {
                    return jsNumber(item.get("value"));
                }
            }
            return null;
        }
        if (JsonValues.isObject(params) && params.get("dim") != null) {
            return jsNumber(params.get("dim"));
        }
        return null;
    }

    /**
     * 从 describe 响应里取数值型字段参数（如 {@code max_length}），方言兼容同 {@link #fieldDim}。
     * 取不到返回 {@code null}，调用方据此跳过校验。
     */
    private static Double fieldParam(JsonNode field, String key) {
        if (field == null || !JsonValues.isObject(field)) {
            return null;
        }
        JsonNode params = JsonValues.truthy(field.get("params"))
                ? field.get("params") : field.get("elementTypeParams");
        JsonNode value = null;
        if (JsonValues.isArray(params)) {
            for (JsonNode item : params) {
                if (JsonValues.isObject(item) && key.equals(JsonValues.jsString(item.get("key")))) {
                    value = item.get("value");
                    break;
                }
            }
        } else if (JsonValues.isObject(params)) {
            value = params.get(key);
        }
        double parsed = jsNumber(value);
        return Double.isFinite(parsed) ? Double.valueOf(parsed) : null;
    }

    // ── 内部工具 ──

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

    private static Map<String, Integer> buildFieldLengths() {
        Map<String, Integer> lengths = new LinkedHashMap<>();
        lengths.put("pk", 160);
        lengths.put("graph_id", 128);
        lengths.put("scene_id", 200);
        lengths.put("leaf_id", 200);
        lengths.put("leaf_title", 512);
        lengths.put("func_id", 64);
        lengths.put("menu", 1024);
        lengths.put("scene_type", 64);
        lengths.put("text_kind", 32);
        lengths.put("text", 65535);
        return java.util.Collections.unmodifiableMap(lengths);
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

    /** {@code firstTruthy} 的文本版，全假时回落 {@code fallback}。 */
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
