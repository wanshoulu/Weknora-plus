package com.graphbuilder.core.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.http.RemoteServiceException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.vector.MilvusClient;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Milvus 关键词词表 collection 的行构建与实体映射（docs/07-milvus-keyword-recall.md §4）。
 *
 * <p>词表 collection 与主 collection {@code graph_scene_text} 是两个独立的东西：主 collection 存
 * SceneText 粒度的稠密向量供 ANN 召回，词表 collection 存 Scene 粒度的<b>关键词 / 关键词组原文</b>，
 * 供检索侧一次性全量拉回内存做词法判档。Milvus 在这里只当「可增量同步的原文存储」，
 * 不承担任何匹配（§2.2）。
 *
 * <p><b>硬约束 R1（§2.4）</b>：本类的输入只有建图进程的内存产物 ——
 * 原始 {@code document}、{@link TreeRows#buildSceneRows} 的 {@code rows[]}、
 * {@link TreeRows.TreeResult#cypherIdByDocId()}。<b>不向 HugeGraph / Neo4j 发任何请求</b>，
 * 因此图后端是谁都不影响词表内容。
 *
 * <p><b>原文直通</b>：不分词、不归一化、不去重、不排序、不合并字段，值与图库属性逐字相同
 * （唯一的字符级处理是 {@code buildSceneRows} 已做过的 trim + 丢空串）。
 *
 * <p><b>超限一律报错（U-6）</b>：任何字段超过 {@code max_length} 或数组超过 {@code max_capacity}
 * 都在 {@link #build} 阶段抛错，<b>发任何写请求之前</b> ⇒ 失败时 Milvus 里保持上一版词表不变，
 * 不会留下写了一半的中间态。⚠ 长度单位是 <b>UTF-8 字节</b>（Milvus 2.6.0 实测，§10.5）。
 */
public final class LexiconRows {

    /**
     * 标量字段的 {@code max_length}（单位 = <b>UTF-8 字节</b>），与建表载荷一一对应。
     *
     * <p>与 {@link MilvusStore#MAX_FIELD_LENGTH} 的差别是有意的：那边超长走 {@code clip} 截断
     * （展示字段）或 {@code required} 报错（身份字段），这边<b>全字段报错</b>——
     * 静默截断关键词会造成漏召回且无人察觉，比一次部署失败更贵（§3.5）。
     */
    public static final Map<String, Integer> LEXICON_MAX_LENGTH = buildMaxLengths();

    /** 四个 {@code rp_*} 数组字段，顺序即实体键序与 {@code outputFields} 的顺序。 */
    public static final List<String> LEXICON_ARRAY_FIELDS = List.of(
            "rp_aliases", "rp_recall_terms", "rp_recall_term_sets", "rp_negative_examples");

    /** 数组元素的 {@code max_length}（字节）；四个 {@code rp_*} 同值。 */
    public static final int ARRAY_ELEMENT_MAX_LENGTH = 512;

    /**
     * 数组的 {@code max_capacity}（<b>元素个数</b>，与字节无关）。
     *
     * <p>🔴 128 会拒部署：v1 图有单个场景 140 条别名（LLM 生成的别名未收敛），Milvus 在 upsert 时
     * 按建表时的 {@code max_capacity} 硬校验，超出即整行被拒（2026-11-25 实测：
     * {@code pk=…:scene:02000004:0 field=rp_aliases 个数=140 上限=128}）。
     * 取 512：实测最大 140 的约 3.6 倍余量，仍远低于 Milvus 的 {@code max_capacity ≤ 4096} 上限。
     *
     * <p>⚠ 改这个值会让既有 collection 不兼容：{@code MilvusLexiconStore.ensure} 会以
     * {@code MILVUS_SCHEMA_MISMATCH} 报「max_capacity 不足」，需 drop 词表 collection 后重新部署
     * （建表载荷见 {@link com.graphbuilder.core.vector.MilvusClient#buildLexiconCollectionSchema}）。
     */
    public static final int ARRAY_MAX_CAPACITY = 512;

    /** 占位向量字段名：Milvus 没有纯标量 collection，必须带一个向量字段（§3.4）。 */
    public static final String PLACEHOLDER_VECTOR_FIELD = "placeholder_vector";

    /** 占位向量的索引名 / 度量 / 索引类型：永不参与 ANN，用最省的 FLAT + L2。 */
    public static final String PLACEHOLDER_INDEX_NAME = "placeholder_idx";
    public static final String PLACEHOLDER_METRIC = "L2";
    public static final String PLACEHOLDER_INDEX_TYPE = "FLAT";

    /**
     * 占位向量维度的缺省值。
     *
     * <p>🔴 设计稿原打算用 {@code dim=1}，Milvus 2.6.0 实测拒绝：
     * {@code invalid dimension: 1. should be in range 2 ~ 32768}（官方 limitations 只写上限、未给下限）
     * ⇒ 按 RK-1 的既定回退取 {@code 4}。{@code MILVUS_LEXICON_DIM} 仍是免改代码的覆盖口。
     */
    public static final int DEFAULT_PLACEHOLDER_DIM = 4;

    /** 建表时的标量 / 数组字段顺序（13 个，不含占位向量；向量字段由建表载荷追加在末尾）。 */
    public static final List<String> LEXICON_SCHEMA_FIELDS = List.of(
            "pk", "graph_id", "leaf_ref", "scene_index", "title", "func_id", "menu", "scene_type", "desc",
            "rp_aliases", "rp_recall_terms", "rp_recall_term_sets", "rp_negative_examples");

    /** 实体键序（14 个）—— <b>键序即契约</b>，单测 L1 逐字比对。 */
    public static final List<String> LEXICON_ENTITY_FIELDS = List.of(
            "pk", "graph_id", "leaf_ref", "scene_index", "title", "func_id", "menu", "scene_type", "desc",
            "rp_aliases", "rp_recall_terms", "rp_recall_term_sets", "rp_negative_examples",
            PLACEHOLDER_VECTOR_FIELD);

    /** 读取投影字段（12 个）：不含 {@code graph_id}（它是 filter）与占位向量（不投影）。 */
    public static final List<String> LEXICON_FIELDS = List.of(
            "pk", "leaf_ref", "scene_index", "title", "func_id", "menu", "scene_type", "desc",
            "rp_aliases", "rp_recall_terms", "rp_recall_term_sets", "rp_negative_examples");

    /** 词表 collection 名后缀（U-5：派生命名，零新增必填配置）。 */
    public static final String COLLECTION_SUFFIX = "_lexicon";

    private LexiconRows() {
    }

    // ── 行构建 ──

    /**
     * 构建整份词表实体（全量，每轮都从文档重建 ⇒ 全量 upsert 天然收敛，§6.1）。
     *
     * <p>⚠ 本方法在返回之前完成 §3.5 的<b>全部</b>长度 / 容量校验：一旦抛错，
     * 调用方一个写请求都还没发。
     *
     * @param document        原始 GraphDocument（只用来取 {@code nodes[].properties} 的 {@code func_id} / {@code menu}）
     * @param graphId         部署入参的 graphId 原值（<b>不做</b> {@link GraphIds#safeGraphId}）
     * @param sceneMetaRows   {@link TreeRows#buildSceneRows} 的 {@code rows[]}
     * @param cypherIdByDocId {@code docNodeId → 顶点 id}；null / 缺席时 {@code leaf_ref} 回落拼 id
     * @param dim             占位向量维度（须与 collection 的 schema 一致）
     * @return 实体数组，顺序与 {@code sceneMetaRows} 一致
     */
    public static ArrayNode build(JsonNode document, String graphId, JsonNode sceneMetaRows,
                                  Map<String, String> cypherIdByDocId, int dim) {
        Map<String, String> anchors = cypherIdByDocId == null ? Map.of() : cypherIdByDocId;
        Map<String, JsonNode> propertiesByDocId = nodeProperties(document);
        ArrayNode entities = Json.arr();
        for (JsonNode row : array(sceneMetaRows)) {
            if (!JsonValues.isObject(row)) {
                throw error("MILVUS_ENTITY_INVALID", "词表行不是对象", null);
            }
            JsonNode properties = propertiesByDocId.get(JsonValues.asText(row.get("docNodeId")));
            entities.add(toEntity(graphId, row, properties, anchors, dim));
        }
        return entities;
    }

    /**
     * 单行 → Milvus 实体（键序固定为 {@link #LEXICON_ENTITY_FIELDS}，<b>恒产出全部 14 个键</b>）。
     *
     * <p>⚠ 必须带全部字段：Milvus 的 upsert 是整行替换，漏字段会被静默写成默认值
     * （2.6.0 实测：漏 {@code menu} 返回 {@code code=0}、读回 {@code ""}，§6.2）。
     *
     * @param nodeProperties {@code document.nodes} 中 {@code id == row.docNodeId} 的 {@code properties}；可为 null
     */
    public static ObjectNode toEntity(String graphId, JsonNode row, JsonNode nodeProperties,
                                      Map<String, String> cypherIdByDocId, int dim) {
        JsonNode source = row == null ? Json.obj() : row;
        JsonNode properties = JsonValues.orObject(nodeProperties);
        JsonNode props = JsonValues.orObject(source.get("props"));
        String pk = requireFit(text(source.get("sceneId")), "pk", "", LEXICON_MAX_LENGTH.get("pk"));
        if (pk.isEmpty()) {
            throw error("MILVUS_ENTITY_INVALID", "词表行缺少 sceneId", null);
        }
        Map<String, String> anchors = cypherIdByDocId == null ? Map.of() : cypherIdByDocId;

        ObjectNode entity = Json.obj();
        entity.put("pk", pk);
        entity.put("graph_id", requireFit(graphId == null ? "" : graphId, "graph_id", pk,
                LEXICON_MAX_LENGTH.get("graph_id")));
        entity.put("leaf_ref", requireFit(leafRef(graphId, source, anchors), "leaf_ref", pk,
                LEXICON_MAX_LENGTH.get("leaf_ref")));
        Json.putNumber(entity, "scene_index", sceneIndex(source.get("sceneIndex")));
        entity.put("title", requireFit(text(source.get("title")), "title", pk, LEXICON_MAX_LENGTH.get("title")));
        entity.put("func_id", requireFit(text(properties.get("func_id")), "func_id", pk,
                LEXICON_MAX_LENGTH.get("func_id")));
        entity.put("menu", requireFit(text(properties.get("menu")), "menu", pk, LEXICON_MAX_LENGTH.get("menu")));
        entity.put("scene_type", requireFit(text(source.get("sceneType")), "scene_type", pk,
                LEXICON_MAX_LENGTH.get("scene_type")));
        entity.put("desc", requireFit(text(props.get("sd_description")), "desc", pk,
                LEXICON_MAX_LENGTH.get("desc")));
        for (String field : LEXICON_ARRAY_FIELDS) {
            entity.set(field, stringArray(props.get(field), field, pk));
        }
        entity.set(PLACEHOLDER_VECTOR_FIELD, placeholderVector(dim));
        return entity;
    }

    /**
     * {@code leaf_ref} 解析（§4.3）：与向量行的锚点规则同一条 ——
     * {@code cypherIdByDocId[row.docNodeId]} 非空则用它，否则回落 {@link GraphIds#leafNodeId}。
     * 必须与图库 Scene 顶点的 {@code leaf_ref} 完全一致，否则检索侧无法跨库关联。
     */
    public static String leafRef(String graphId, JsonNode row, Map<String, String> cypherIdByDocId) {
        Map<String, String> anchors = cypherIdByDocId == null ? Map.of() : cypherIdByDocId;
        String mapped = anchors.get(JsonValues.asText(row == null ? null : row.get("docNodeId")));
        if (mapped != null && !mapped.isEmpty()) {
            return mapped;
        }
        return GraphIds.leafNodeId(graphId == null ? "" : graphId, JsonValues.asText(row == null ? null : row.get("leafKey")));
    }

    // ── 校验 ──

    /**
     * {@code utf8Length(value) <= max} 则原样返回，否则抛 {@code MILVUS_LEXICON_VALUE_TOO_LONG}。
     *
     * <p>🔴 上限单位是 <b>UTF-8 字节</b>，不是字符：Milvus 2.6.0 实测 300 个汉字（900 字节）写
     * {@code title}（上限 512）被拒，原文 {@code length of varchar field title exceeds max length,
     * row number: 0, length: 900, max length: 512}（§10.5）。因此这里必须用
     * {@code getBytes(UTF_8).length}，错误文案同时给出字符数与字节数（排查时两者都要看）。
     */
    public static String requireFit(String value, String field, String pk, int max) {
        String raw = value == null ? "" : value;
        int bytes = utf8Length(raw);
        if (bytes <= max) {
            return raw;
        }
        ObjectNode body = Json.obj();
        body.put("pk", pk);
        body.put("field", field);
        body.put("chars", raw.length());
        body.put("bytes", bytes);
        body.put("max", max);
        throw error("MILVUS_LEXICON_VALUE_TOO_LONG",
                "词表字段超长: pk=" + pk + " field=" + field
                        + " 字符=" + raw.length() + " 字节=" + bytes + " 上限=" + max,
                body);
    }

    /**
     * {@code rp_*} → 字符串数组：缺席 / 非数组 → {@code []}（U-2：恒写空数组，不设 nullable）。
     *
     * <p>⚠ 先判元素个数（{@code max_capacity}，与字节无关），再逐元素判长度：个数超限是
     * 「内容组织方式错了」，元素超长是「某一条写得太长」，两类错误的处置人不同。
     * <p>⚠ 不去重、不排序、不合并（U-12）：保证「与图库逐字相同」，跨库对账脚本才成立；
     * 词组元素（{@code rp_recall_term_sets}）<b>不拆分</b>，拆分是检索侧的事。
     */
    public static ArrayNode stringArray(JsonNode value, String field, String pk) {
        ArrayNode out = Json.arr();
        if (!JsonValues.isArray(value)) {
            return out;
        }
        if (value.size() > ARRAY_MAX_CAPACITY) {
            ObjectNode body = Json.obj();
            body.put("pk", pk);
            body.put("field", field);
            body.put("size", value.size());
            body.put("max", ARRAY_MAX_CAPACITY);
            throw error("MILVUS_LEXICON_ARRAY_TOO_LARGE",
                    "词表数组元素个数超限: pk=" + pk + " field=" + field
                            + " 个数=" + value.size() + " 上限=" + ARRAY_MAX_CAPACITY,
                    body);
        }
        for (JsonNode item : value) {
            out.add(requireFit(elementText(item), field, pk, ARRAY_ELEMENT_MAX_LENGTH));
        }
        return out;
    }

    /** UTF-8 字节数（Milvus {@code max_length} 的口径）。 */
    public static int utf8Length(String value) {
        return value == null ? 0 : value.getBytes(StandardCharsets.UTF_8).length;
    }

    /** 占位向量：恒为全 0 常量 ⇒ 不需要 embedding 调用、不需要增量回填（§6.3）。 */
    public static ArrayNode placeholderVector(int dim) {
        ArrayNode vector = Json.arr();
        int size = (int) Math.max(1, dim);
        for (int index = 0; index < size; index++) {
            Json.putNumber(vector, 0d);
        }
        return vector;
    }

    // ── 内部工具 ──

    /** {@code document.nodes[]} → {@code docNodeId → properties}（O(N) 建一次，避免逐行扫描）。 */
    private static Map<String, JsonNode> nodeProperties(JsonNode document) {
        Map<String, JsonNode> properties = new LinkedHashMap<>();
        for (JsonNode node : array(document == null ? null : document.get("nodes"))) {
            String id = JsonValues.asText(node.get("id"));
            if (!id.isEmpty() && !properties.containsKey(id)) {
                properties.put(id, JsonValues.orObject(node.get("properties")));
            }
        }
        return properties;
    }

    /** {@code Number(row.sceneIndex) || 0}：{@code buildSceneRows} 恒写整数，这里只兜底缺席。 */
    private static double sceneIndex(JsonNode value) {
        double number = JsonValues.jsNumber(value);
        return Double.isFinite(number) ? number : 0d;
    }

    /** 数组元素取值：{@code buildSceneRows} 已保证是 trim 过的非空字符串，这里只兜底其它形态。 */
    private static String elementText(JsonNode value) {
        return value == null || value.isNull() || value.isMissingNode() ? "" : JsonValues.jsString(value);
    }

    /** {@code String(x || '').trim()}（与 {@code TreeRows} 同口径）。 */
    private static String text(JsonNode value) {
        return JsonValues.truthy(value) ? JsonValues.jsTrim(JsonValues.jsString(value)) : "";
    }

    private static Iterable<JsonNode> array(JsonNode value) {
        return JsonValues.isArray(value) ? value : List.of();
    }

    private static Map<String, Integer> buildMaxLengths() {
        Map<String, Integer> lengths = new LinkedHashMap<>();
        lengths.put("pk", 200);
        lengths.put("graph_id", 128);
        lengths.put("leaf_ref", 200);
        lengths.put("title", 512);
        lengths.put("func_id", 64);
        lengths.put("menu", 1024);
        lengths.put("scene_type", 64);
        lengths.put("desc", 65535);
        return Collections.unmodifiableMap(lengths);
    }

    private static RemoteServiceException error(String code, String message, JsonNode body) {
        return new RemoteServiceException(MilvusClient.ERROR_NAME, code, message, null, null, body);
    }
}
