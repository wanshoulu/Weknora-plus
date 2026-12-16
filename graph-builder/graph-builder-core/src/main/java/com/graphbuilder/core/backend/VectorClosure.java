package com.graphbuilder.core.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.text.JsNumbers;
import com.graphbuilder.core.vector.MilvusStore;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 向量库闭合校验：Milvus 标量逐 pk 比对 + 向量新鲜度抽样。
 *
 * <p>移植自 {@code tools/graph-backend/vector-closure.js}（上游 commit {@code f07499e}）。
 *
 * <p>与内容哈希的分工：
 * <ul>
 *   <li>内容哈希（{@link ContentHash} / {@link ClosureHash}）证明「图库里的字段 == 目标值」；</li>
 *   <li>本模块证明「向量库里的标量/文本 == 目标值」，并用抽样证明「向量不是旧模型产物」。</li>
 * </ul>
 *
 * <p>抽样只用于验证，不触发修复；修复由确定性全量重写（{@link DeployManifest#decideVectorRewrite}）
 * 与标量对账（{@link VectorStore#reconcileScalars}）负责。不额外调用 embedding API：
 * 比较的是本轮已算出的目标向量。
 */
public final class VectorClosure {

    /** 余弦相似度 ≥ 此值判为「同一条向量」（浮点序列化往返的误差量级）。 */
    public static final double PASS_COSINE = 0.9999d;

    /** 落在 [WARN_COSINE, PASS_COSINE) 的样本计入 warn：可能只是量化误差，也可能是旧模型。 */
    public static final double WARN_COSINE = 0.99d;

    /** 默认抽样条数（Node 的 {@code size = 24}）。 */
    public static final double DEFAULT_SAMPLE_SIZE = 24d;

    /** 每类差异最多留 5 条样例，够定位又不至于把摘要撑爆。 */
    private static final int SAMPLE_LIMIT = 5;

    private VectorClosure() {
    }

    /** sha256 全长十六进制（抽样排序键）。 */
    public static String sha(String text) {
        return Json.sha256Hex(text);
    }

    /**
     * 固定、可复现的抽样：
     * <ol>
     *   <li>每个 {@code (sceneType, kind)} 分组取 pk 哈希最小的一条，保证类型覆盖；</li>
     *   <li>其余按全局 {@code sha256(pk)} 顺序补足；</li>
     *   <li>去重后截断。</li>
     * </ol>
     *
     * <p>排序必须稳定（JS 的 {@code Array.prototype.sort} 自 ES2019 起稳定），
     * 因此这里用 {@link List#sort}（TimSort）而不是任何快排实现。
     */
    public static ArrayNode pickVectorSamples(JsonNode rows, double size) {
        List<JsonNode> ranked = new ArrayList<>();
        Map<JsonNode, String> hashes = new LinkedHashMap<>();
        for (JsonNode row : iterable(rows)) {
            if (!JsonValues.truthy(row) || !JsonValues.truthy(row.get("textId"))) {
                continue;
            }
            // 增量部署只重算 added ∪ textChanged 的向量，未重算行没有 embedding；
            // 抽样必须跳过它们，否则 compareFreshness 会误判「向量不可比」。
            JsonNode embedding = row.get("embedding");
            if (!JsonValues.isArray(embedding) || embedding.isEmpty()) {
                continue;
            }
            ranked.add(row);
            hashes.put(row, sha(JsonValues.jsString(row.get("textId"))));
        }
        ranked.sort(Comparator.comparing(hashes::get));
        int limit = (int) size;
        Map<String, JsonNode> picked = new LinkedHashMap<>();
        Map<String, JsonNode> groups = new LinkedHashMap<>();
        for (JsonNode row : ranked) {
            String group = groupOf(row);
            groups.putIfAbsent(group, row);
        }
        for (JsonNode row : groups.values()) {
            addSample(picked, row, limit);
        }
        for (JsonNode row : ranked) {
            addSample(picked, row, limit);
        }
        ArrayNode samples = Json.arr();
        picked.values().forEach(samples::add);
        return samples;
    }

    private static void addSample(Map<String, JsonNode> picked, JsonNode row, int limit) {
        String id = JsonValues.jsString(row.get("textId"));
        if (!picked.containsKey(id) && picked.size() < limit) {
            picked.put(id, row);
        }
    }

    /** {@code `${row.sceneType || ''}\u0000${row.kind || ''}`}。 */
    private static String groupOf(JsonNode row) {
        return falsyToEmpty(row.get("sceneType")) + "\u0000" + falsyToEmpty(row.get("kind"));
    }

    private static String falsyToEmpty(JsonNode value) {
        return JsonValues.truthy(value) ? JsonValues.jsString(value) : "";
    }

    /** 余弦相似度；维度不一致 / 含非有限数值 / 零向量一律返回 {@code null}（不可比）。 */
    public static Double cosine(JsonNode left, JsonNode right) {
        if (!JsonValues.isArray(left) || !JsonValues.isArray(right)
                || left.isEmpty() || left.size() != right.size()) {
            return null;
        }
        double dot = 0d;
        double normLeft = 0d;
        double normRight = 0d;
        for (int index = 0; index < left.size(); index++) {
            double x = JsonValues.jsNumber(left.get(index));
            double y = JsonValues.jsNumber(right.get(index));
            if (!Double.isFinite(x) || !Double.isFinite(y)) {
                return null;
            }
            dot += x * y;
            normLeft += x * x;
            normRight += y * y;
        }
        if (normLeft == 0d || normRight == 0d) {
            return null;
        }
        return dot / (Math.sqrt(normLeft) * Math.sqrt(normRight));
    }

    /**
     * 新鲜度比较：库内向量 vs 本轮目标向量。
     *
     * @param rows        抽样行（每行含 {@code textId} 与 {@code embedding}）
     * @param stored      {@code pk → 库内向量} 的映射（{@link VectorStore#readEmbeddings} 的产物）
     * @param expectedDim 期望维度；0 表示不校验维度
     */
    public static ObjectNode compareFreshness(JsonNode rows, JsonNode stored, double expectedDim) {
        JsonNode store = stored == null ? Json.obj() : stored;
        double pass = 0d;
        double warn = 0d;
        double fail = 0d;
        Double minCosine = null;
        ArrayNode samples = Json.arr();
        int sampled = 0;
        for (JsonNode row : iterable(rows)) {
            sampled++;
            String id = JsonValues.jsString(row.get("textId"));
            JsonNode got = store.get(id);
            JsonNode expected = row.get("embedding");
            if (!JsonValues.isArray(got) || got.isEmpty()) {
                fail += 1d;
                pushReason(samples, id, "库内无向量");
                continue;
            }
            if (expectedDim != 0d && got.size() != expectedDim) {
                fail += 1d;
                pushReason(samples, id,
                        "维度不一致 " + JsNumbers.toString(got.size()) + "/" + JsNumbers.toString(expectedDim));
                continue;
            }
            Double value = cosine(got, expected);
            if (value == null) {
                fail += 1d;
                pushReason(samples, id, "向量不可比");
                continue;
            }
            minCosine = minCosine == null ? value : Math.min(minCosine, value);
            if (value >= PASS_COSINE) {
                pass += 1d;
            } else if (value >= WARN_COSINE) {
                warn += 1d;
                pushCosine(samples, id, value);
            } else {
                fail += 1d;
                pushCosine(samples, id, value);
            }
        }
        ObjectNode result = Json.obj();
        Json.putNumber(result, "sampled", sampled);
        Json.putNumber(result, "pass", pass);
        Json.putNumber(result, "warn", warn);
        Json.putNumber(result, "fail", fail);
        if (minCosine == null) {
            result.putNull("minCosine");
        } else {
            Json.putNumber(result, "minCosine", JsNumbers.toFixedNumber(minCosine, 6));
        }
        result.set("samples", samples);
        return result;
    }

    private static void pushReason(ArrayNode samples, String id, String reason) {
        if (samples.size() >= SAMPLE_LIMIT) {
            return;
        }
        ObjectNode sample = Json.obj();
        sample.put("id", id);
        sample.put("reason", reason);
        samples.add(sample);
    }

    private static void pushCosine(ArrayNode samples, String id, double value) {
        if (samples.size() >= SAMPLE_LIMIT) {
            return;
        }
        ObjectNode sample = Json.obj();
        sample.put("id", id);
        Json.putNumber(sample, "cosine", JsNumbers.toFixedNumber(value, 6));
        samples.add(sample);
    }

    /**
     * 定位第一个不一致的标量字段（期望值/实际值都截断到 80 字，摘要里够看就行）。
     * 全部字段都一致时返回占位记录 {@code (unknown)}——正常情况下走不到，只是兜底。
     */
    public static ObjectNode scalarFieldDiff(JsonNode want, JsonNode got) {
        for (String field : MilvusStore.SCALAR_FIELDS) {
            String expected = scalarText(want == null ? null : want.get(field));
            String actual = scalarText(got == null ? null : got.get(field));
            if (!expected.equals(actual)) {
                ObjectNode diff = Json.obj();
                diff.put("field", field);
                diff.put("expected", expected.substring(0, Math.min(80, expected.length())));
                diff.put("actual", actual.substring(0, Math.min(80, actual.length())));
                return diff;
            }
        }
        ObjectNode diff = Json.obj();
        diff.put("field", "(unknown)");
        diff.put("expected", "");
        diff.put("actual", "");
        return diff;
    }

    /** {@code String(x === undefined ? '' : x)}：只有 undefined 落空串，JSON null 是字面量 {@code "null"}。 */
    private static String scalarText(JsonNode value) {
        return value == null || value.isMissingNode() ? "" : JsonValues.jsString(value);
    }

    /** {@code String(x || '')}：任何 JS 假值都落空串。 */
    private static String textOrEmpty(JsonNode value) {
        return JsonValues.truthy(value) ? JsonValues.jsString(value) : "";
    }

    /** {@code verifyVectorStore} 的入参（Node 的解构对象）。 */
    public record Args(VectorStore store, String graphId, JsonNode vectorRows,
                       double expectedDim, String freshness, double sampleSize) {

        public static Args of(VectorStore store, String graphId, JsonNode vectorRows, double expectedDim,
                              String freshness) {
            return new Args(store, graphId, vectorRows, expectedDim, freshness, DEFAULT_SAMPLE_SIZE);
        }
    }

    /**
     * 读向量库最终状态并校验（必须在 upsert / prune / reconcile 之后调用）。
     *
     * @return store 不支持 {@code readScalars} 时返回 {@code null}
     */
    public static ObjectNode verifyVectorStore(Args args) {
        VectorStore store = args.store();
        if (store == null || !store.supports(VectorStore.CAP_READ_SCALARS)) {
            return null;
        }
        String graphId = args.graphId();
        List<JsonNode> vectorRows = new ArrayList<>();
        for (JsonNode row : iterable(args.vectorRows())) {
            vectorRows.add(row);
        }

        ObjectNode readArgs = Json.obj();
        readArgs.put("graphId", graphId);
        ArrayNode actualRows = store.readScalars(readArgs);

        Map<String, ObjectNode> expected = new LinkedHashMap<>();
        for (JsonNode row : vectorRows) {
            ObjectNode scalars = MilvusStore.expectedScalars(row);
            String pk = JsonValues.jsString(scalars.get("pk"));
            if (!pk.isEmpty()) {
                expected.put(pk, scalars);
            }
        }
        Map<String, JsonNode> actualByPk = new LinkedHashMap<>();
        for (JsonNode row : actualRows) {
            actualByPk.put(JsonValues.jsString(row.get("pk")), row);
        }

        ArrayNode missingPks = Json.arr();
        for (String pk : expected.keySet()) {
            if (!actualByPk.containsKey(pk)) {
                missingPks.add(pk);
            }
        }
        ArrayNode extraPks = Json.arr();
        for (String pk : actualByPk.keySet()) {
            if (!expected.containsKey(pk)) {
                extraPks.add(pk);
            }
        }

        double mismatch = 0d;
        double textMismatch = 0d;
        ArrayNode samples = Json.arr();
        for (Map.Entry<String, ObjectNode> entry : expected.entrySet()) {
            JsonNode got = actualByPk.get(entry.getKey());
            if (got == null) {
                continue;
            }
            ObjectNode want = entry.getValue();
            if (!ContentHash.recordHash(got).equals(ContentHash.recordHash(want))) {
                mismatch += 1d;
                if (samples.size() < SAMPLE_LIMIT) {
                    ObjectNode sample = Json.obj();
                    sample.put("pk", entry.getKey());
                    sample.setAll(scalarFieldDiff(want, got));
                    samples.add(sample);
                }
            }
            if (!textOrEmpty(got.get("text")).equals(textOrEmpty(want.get("text")))) {
                textMismatch += 1d;
            }
        }

        ObjectNode result = Json.obj();
        Json.putNumber(result, "count", actualRows.size());
        Json.putNumber(result, "expected", expected.size());
        result.set("missingPks", missingPks);
        result.set("extraPks", extraPks);
        Json.putNumber(result, "textMismatch", textMismatch);
        ObjectNode scalars = Json.obj();
        Json.putNumber(scalars, "checked", expected.size());
        Json.putNumber(scalars, "mismatch", mismatch);
        scalars.set("samples", samples);
        result.set("scalars", scalars);

        // schema 字段漂移：只报告登记表之外的字段；读不到 schema 时降级为 schemaError，
        // 不影响向量/标量结论（多数 mock/旧版 store 没有该方法）。
        if (store.supports(VectorStore.CAP_READ_SCHEMA_FIELDS)) {
            try {
                ArrayNode names = store.readSchemaFields();
                Set<String> allowed = new LinkedHashSet<>();
                allowed.add("pk");
                allowed.add("graph_id");
                allowed.add("embedding");
                allowed.addAll(MilvusStore.SCALAR_FIELDS);
                ArrayNode extra = Json.arr();
                for (JsonNode name : names) {
                    if (!allowed.contains(JsonValues.jsString(name))) {
                        extra.add(name);
                    }
                }
                result.set("schemaExtra", extra);
            } catch (RuntimeException failure) {
                result.put("schemaError", failure.getMessage() == null ? String.valueOf(failure) : failure.getMessage());
            }
        }

        if (!"off".equals(args.freshness()) && store.supports(VectorStore.CAP_READ_EMBEDDINGS)
                && !vectorRows.isEmpty()) {
            ArrayNode rows = pickVectorSamples(args.vectorRows(),
                    args.sampleSize() == 0d ? DEFAULT_SAMPLE_SIZE : args.sampleSize());
            if (rows.isEmpty()) {
                result.set("freshness", emptyFreshness());
            } else {
                ArrayNode pks = Json.arr();
                for (JsonNode row : rows) {
                    pks.add(row.get("textId"));
                }
                ObjectNode embeddingArgs = Json.obj();
                embeddingArgs.put("graphId", graphId);
                embeddingArgs.set("pks", pks);
                ObjectNode stored = store.readEmbeddings(embeddingArgs);
                result.set("freshness", compareFreshness(rows, stored, args.expectedDim()));
            }
        }
        return result;
    }

    private static ObjectNode emptyFreshness() {
        ObjectNode freshness = Json.obj();
        Json.putNumber(freshness, "sampled", 0);
        Json.putNumber(freshness, "pass", 0);
        Json.putNumber(freshness, "warn", 0);
        Json.putNumber(freshness, "fail", 0);
        freshness.putNull("minCosine");
        freshness.set("samples", Json.arr());
        return freshness;
    }

    private static Iterable<JsonNode> iterable(JsonNode value) {
        if (!JsonValues.isArray(value)) {
            return List.of();
        }
        List<JsonNode> items = new ArrayList<>();
        value.forEach(items::add);
        return items;
    }
}
