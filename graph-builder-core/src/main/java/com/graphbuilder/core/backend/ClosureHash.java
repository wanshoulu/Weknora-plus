package com.graphbuilder.core.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 闭合哈希：把「期望的全量内容」与「库内回读的全量内容」分别压成逐 ID 摘要，
 * 供 {@link DeployClosure} 做「逐 ID 每个字段都对」的判定。
 *
 * <p>移植自 {@code tools/graph-backend/closure-hash.js}（上游 commit {@code f07499e}）。设计约束：
 * <ol>
 *   <li>期望侧直接取写入行（tree / vectorRows / sceneRows），不重新解析文档，保证与写入口径同源；</li>
 *   <li>字段清单来自 {@link PropertyRegistry#writtenKeys}，新增字段自动纳入哈希；</li>
 *   <li>两库字段差异（{@code node_type ↔ type}）由 {@link PropertyRegistry#FIELD_ALIAS} 吸收，
 *       哈希键统一用规范字段名；</li>
 *   <li>实际侧只读白名单字段，绝不带 {@code embedding}。</li>
 * </ol>
 *
 * <p>只做纯计算，不依赖任何数据库驱动。Node 侧的 {@code Map<id, record>} 一律用 {@link ObjectNode}
 * 承载（插入序即迭代序），JS 的 {@code undefined} 字段值落成 {@code NullNode}——
 * {@link ContentHash#normalize} 对两者都返回空串，键又必须保留，语义等价。
 */
public final class ClosureHash {

    /** 边哈希排除的结构键：{@code graph_id} 两库写法不同，类型/端点已编码在 key 里。 */
    public static final Set<String> EDGE_HASH_EXCLUDE = orderedSet(
            "graph_id", "id", "biz_id", "label", "type", "embedding");

    /**
     * 边元素上由后端/结构自带、不属于业务属性的键：Neo4j 的 {@code properties(r)} 不含这些，
     * HugeGraph 的 {@code elementMap} 会带 {@code id/label/IN/OUT}。
     *
     * <p>⚠ 必须是<b>有序</b>集合：{@code DeployClosure.buildExpectedClosure} 用它给
     * {@code propAllowed.edges} 打底，而那份数组会原样进部署摘要（键序即契约）。
     */
    public static final Set<String> EDGE_STRUCTURAL_KEYS = orderedSet(
            "graph_id", "id", "label", "type", "biz_id", "embedding",
            "OUT", "IN", "outV", "inV", "inE", "outE");

    /** 四类实体的固定键序（Node 侧到处是 {@code {nodes, scenes, texts, edges}} 字面量）。 */
    private static final List<String> CATEGORIES = List.of("nodes", "scenes", "texts", "edges");

    private ClosureHash() {
    }

    private static Set<String> orderedSet(String... values) {
        Set<String> set = new LinkedHashSet<>();
        Collections.addAll(set, values);
        return Collections.unmodifiableSet(set);
    }

    /**
     * {@link #buildExpectedHashes} / {@link #buildActualHashes} 的产物。
     *
     * <p>Node 侧是 {@code {fields, records, hashes, digests, idSets}}，其中 {@code fields} 会随
     * 闭合期望一起进部署摘要（{@code summary.closure.expected.hashFields}），其余四份都是逐 ID 的
     * 大对象，<b>只参与判定、不进摘要</b>（{@code evaluateClosure} 会把它们从 expected/actual 上删掉）。
     *
     * <p>⚠ {@code idSets} 在「期望侧全空」时为 null——Node 的 {@code emptyResult} 根本没有这个键，
     * 而 {@code expected.hashIdSets && actual.idSets} 正是 ID 集合校验的开关。
     *
     * @param fields   {@code {nodes, scenes, texts}} → 参与哈希的规范字段名数组
     * @param records  {@code {nodes, scenes, texts, edges}} → id → 归一后的记录
     * @param hashes   {@code {nodes, scenes, texts, edges}} → id → 16 位摘要
     * @param digests  {@code {nodes, scenes, texts, edges}} → 32 位聚合摘要
     * @param idSets   {@code {nodes, scenes, texts, edges}} → id 数组；期望侧全空时为 null
     */
    public record Bundle(ObjectNode fields, ObjectNode records, ObjectNode hashes,
                         ObjectNode digests, ObjectNode idSets) {
    }

    /** {@link #compareHashCategory} 的产物（键序即 Node 的 {@code Object.assign({checked, samples}, diff)}）。 */
    public record CategoryCheck(int checked, ArrayNode samples, ContentHash.Comparison diff) {

        public ObjectNode toJson() {
            ObjectNode node = Json.obj();
            node.put("checked", checked);
            node.set("samples", samples.deepCopy());
            ObjectNode diffNode = diff.toJson();
            diffNode.fields().forEachRemaining(entry -> node.set(entry.getKey(), entry.getValue()));
            return node;
        }
    }

    /** {@link #countExtraProps} 的产物（键序即 Node 的 {@code {checked, extra, samples, ok}}）。 */
    public record ExtraProps(int checked, ArrayNode extra, ArrayNode samples, boolean ok) {

        public ObjectNode toJson() {
            ObjectNode node = Json.obj();
            node.put("checked", checked);
            node.set("extra", extra.deepCopy());
            node.set("samples", samples.deepCopy());
            node.put("ok", ok);
            return node;
        }
    }

    /** 只保留可安全拼进 Cypher / Gremlin 的字段名（Node 的 {@code safeFieldList}）。 */
    public static List<String> safeFieldList(List<String> list) {
        List<String> out = new ArrayList<>();
        for (String key : list == null ? List.<String>of() : list) {
            if (key != null && PropertyRegistry.SAFE_KEY.matcher(key).matches()) {
                out.add(key);
            }
        }
        return out;
    }

    /** 实际回读用的字段名（后端真实字段名，含 {@code node_type}，且排除结构键/向量）。 */
    public static List<String> actualHashFields(String store, String label) {
        List<String> out = new ArrayList<>();
        for (String key : safeFieldList(PropertyRegistry.writtenKeys(store, label))) {
            if (!PropertyRegistry.HASH_EXCLUDE.contains(key)) {
                out.add(key);
            }
        }
        return out;
    }

    /** {@code pick(fields, record)}：按白名单取值，缺键落成 {@code NullNode}（= JS 的 undefined）。 */
    private static ObjectNode pick(List<String> fields, JsonNode record) {
        ObjectNode out = Json.obj();
        for (String field : fields) {
            out.set(field, orNull(record == null ? null : record.get(field)));
        }
        return out;
    }

    /** 实际字段名 → 规范字段名（{@code node_type → type}）。 */
    public static ObjectNode canonicalRecord(String store, String label, JsonNode row) {
        ObjectNode out = Json.obj();
        for (String field : PropertyRegistry.hashFields(store, label)) {
            String actual = aliasOf(store, label, field);
            out.set(field, orNull(row == null ? null : row.get(actual)));
        }
        return out;
    }

    /** 逐条算摘要：{@code Map<id, record> → Map<id, hash>}（迭代序即入参序）。 */
    public static ObjectNode hashRecords(JsonNode records, List<String> fields) {
        ObjectNode hashes = Json.obj();
        if (records == null || !records.isObject()) {
            return hashes;
        }
        for (String id : keys(records)) {
            hashes.put(id, ContentHash.recordHash(pick(fields, records.get(id))));
        }
        return hashes;
    }

    /**
     * 期望哈希（目标版本全量，与本次全量/增量模式无关）。
     *
     * @param backend    {@code neo4j} / {@code hugegraph}；null 按 {@code neo4j}
     * @param tree       {@link TreeRows.TreeResult#toJson()} 的产物，可为 null
     * @param vectorRows 向量行（含 sceneId / textId / leafRef 等）
     * @param sceneRows  场景元数据行（{@code TreeRows.buildSceneRows} 的产物）
     */
    public static Bundle buildExpectedHashes(String backend, JsonNode tree, JsonNode vectorRows, JsonNode sceneRows) {
        String store = backend == null || backend.isEmpty() ? "neo4j" : backend;
        JsonNode rows = JsonValues.isArray(vectorRows) ? vectorRows : Json.arr();
        JsonNode scenes = JsonValues.isArray(sceneRows) ? sceneRows : Json.arr();
        ObjectNode fields = hashFieldLists(store);
        boolean hasTree = JsonValues.truthy(tree);
        if (!hasTree && rows.isEmpty() && scenes.isEmpty()) {
            return emptyResult(fields);
        }

        ObjectNode nodeRecords = Json.obj();
        for (JsonNode row : iterable(hasTree ? tree.path("treeRows") : null)) {
            if (JsonValues.truthy(row.get("cypherId"))) {
                nodeRecords.set(JsonValues.jsString(row.get("cypherId")), nodeRecord(row));
            }
        }
        for (JsonNode row : iterable(hasTree ? tree.path("leafRows") : null)) {
            if (JsonValues.truthy(row.get("cypherId"))) {
                nodeRecords.set(JsonValues.jsString(row.get("cypherId")), nodeRecord(row));
            }
        }

        ObjectNode sceneRecords = Json.obj();
        Set<String> sceneFromVectors = new LinkedHashSet<>();
        for (JsonNode row : rows) {
            if (!JsonValues.truthy(row.get("sceneId"))) {
                continue;
            }
            String id = JsonValues.jsString(row.get("sceneId"));
            sceneFromVectors.add(id);
            ObjectNode record = Json.obj();
            record.set("scene_type", orNull(row.get("sceneType")));
            Json.putNumber(record, "scene_index", orZero(JsonValues.jsNumber(row.get("sceneIndex"))));
            record.set("leaf_ref", firstTruthy(row.get("leafRef"), row.get("leafId")));
            record.set("title", orNull(row.get("leafTitle")));
            record.set("leaf_key", orNull(row.get("leafKey")));
            sceneRecords.set(id, record);
        }
        JsonNode cypherIdByDocId = hasTree ? tree.path("cypherIdByDocId") : NullNode.getInstance();
        for (JsonNode row : scenes) {
            if (!JsonValues.truthy(row.get("sceneId"))) {
                continue;
            }
            String id = JsonValues.jsString(row.get("sceneId"));
            JsonNode prevNode = sceneRecords.get(id);
            ObjectNode prev = prevNode != null && prevNode.isObject() ? (ObjectNode) prevNode : Json.obj();
            // 锚点：上一轮（向量行）已算出的 leaf_ref 优先，否则按 docNodeId 查顶点 id
            JsonNode anchorId = JsonValues.truthy(prev.get("leaf_ref")) ? prev.get("leaf_ref")
                    : (row.get("docNodeId") != null && !row.get("docNodeId").isMissingNode()
                    ? orNull(cypherIdByDocId.get(JsonValues.jsString(row.get("docNodeId"))))
                    : NullNode.getInstance());
            ObjectNode merged = Json.obj();
            prev.fields().forEachRemaining(entry -> merged.set(entry.getKey(), entry.getValue()));
            for (Map.Entry<String, JsonNode> prop : entries(row.get("props"))) {
                // Object.assign 的口径：props 覆盖 prev
                merged.set(prop.getKey(), prop.getValue());
            }
            JsonNode sceneType = row.get("sceneType");
            merged.set("scene_type", sceneType != null && !sceneType.isMissingNode() && !isBlank(sceneType)
                    ? sceneType : orNull(prev.get("scene_type")));
            merged.set("scene_index", row.get("sceneIndex") != null && !row.get("sceneIndex").isMissingNode()
                    ? row.get("sceneIndex") : orNull(prev.get("scene_index")));
            // 场景标题的权威来源是承载节点标题（与 SCENE_UPSERT 同源）
            JsonNode title = row.get("title");
            merged.set("title", title != null && !title.isMissingNode() && !title.isNull()
                    ? title : orNull(prev.get("title")));
            merged.set("leaf_ref", anchorId);
            merged.set("leaf_key", row.get("leafKey") != null && !row.get("leafKey").isMissingNode()
                    ? row.get("leafKey") : orNull(prev.get("leaf_key")));
            sceneRecords.set(id, merged);
        }
        // HugeGraph 的 Scene 只随 SceneText 建立（没有无文本场景），期望集合需与之同口径
        if ("hugegraph".equals(store)) {
            List<String> drop = new ArrayList<>();
            for (String id : keys(sceneRecords)) {
                if (!sceneFromVectors.contains(id)) {
                    drop.add(id);
                }
            }
            drop.forEach(sceneRecords::remove);
        }

        ObjectNode textRecords = Json.obj();
        for (JsonNode row : rows) {
            if (!JsonValues.truthy(row.get("textId"))) {
                continue;
            }
            ObjectNode record = Json.obj();
            record.set("text", orNull(row.get("text")));
            record.set("text_kind", orNull(row.get("kind")));
            record.set("scene_ref", orNull(row.get("sceneRef")));
            record.set("leaf_ref", firstTruthy(row.get("leafRef"), row.get("leafId")));
            record.set("title", orNull(row.get("leafTitle")));
            textRecords.set(JsonValues.jsString(row.get("textId")), record);
        }

        ObjectNode edgeRecords = Json.obj();
        for (JsonNode row : iterable(hasTree ? tree.path("edgeRows") : null)) {
            if (!JsonValues.truthy(row.get("srcId")) || !JsonValues.truthy(row.get("dstId"))) {
                continue;
            }
            edgeRecords.set("HAS_CHILD::" + JsonValues.jsString(row.get("srcId"))
                    + "::" + JsonValues.jsString(row.get("dstId")), Json.obj());
        }
        for (JsonNode row : iterable(hasTree ? tree.path("relationRows") : null)) {
            if (!JsonValues.truthy(row.get("srcId")) || !JsonValues.truthy(row.get("dstId"))) {
                continue;
            }
            String type = JsonValues.jsString(row.get("type")).toUpperCase(Locale.ROOT);
            if (type.isEmpty()) {
                continue;
            }
            ObjectNode props = Json.obj();
            for (Map.Entry<String, JsonNode> prop : entries(row.get("props"))) {
                props.set(prop.getKey(), prop.getValue());
            }
            edgeRecords.set(type + "::" + JsonValues.jsString(row.get("srcId"))
                    + "::" + JsonValues.jsString(row.get("dstId")), props);
        }
        return bundle(fields, nodeRecords, sceneRecords, textRecords, edgeRecords, true);
    }

    /**
     * 实际哈希（库内全量回读；字段名可以是后端真实名）。
     *
     * @param backend {@code neo4j} / {@code hugegraph}；null 按 {@code neo4j}
     * @param nodes   {@code [{id, …字段}]}
     * @param scenes  {@code [{id, …字段}]}
     * @param texts   {@code [{id, …字段}]}
     * @param edges   {@code [{key, props}]}
     */
    public static Bundle buildActualHashes(String backend, JsonNode nodes, JsonNode scenes,
                                           JsonNode texts, JsonNode edges) {
        String store = backend == null || backend.isEmpty() ? "neo4j" : backend;
        ObjectNode fields = hashFieldLists(store);
        ObjectNode nodeRecords = toRecords(nodes, store, "FunctionNode");
        ObjectNode sceneRecords = toRecords(scenes, store, "Scene");
        ObjectNode textRecords = toRecords(texts, store, "SceneText");
        ObjectNode edgeRecords = Json.obj();
        for (JsonNode edge : iterable(edges)) {
            if (!JsonValues.truthy(edge.get("key"))) {
                continue;
            }
            edgeRecords.set(JsonValues.jsString(edge.get("key")), edgeCanonical(edge.get("props")));
        }
        return bundle(fields, nodeRecords, sceneRecords, textRecords, edgeRecords, true);
    }

    /** 诊断样例的取值截断（Node 的 {@code truncate}，默认 80 个 UTF-16 码元）。 */
    public static String truncate(JsonNode value, int max) {
        String text = ContentHash.normalize(value);
        return text.length() > max ? text.substring(0, max) + "…" : text;
    }

    /** 同一 ID 的字段级差异（诊断样例用；只在哈希不符时对最多 5 条调用）。 */
    public static ObjectNode diffRecord(JsonNode expected, JsonNode actual) {
        Set<String> keys = new java.util.TreeSet<>();
        if (expected != null && expected.isObject()) {
            expected.fieldNames().forEachRemaining(keys::add);
        }
        if (actual != null && actual.isObject()) {
            actual.fieldNames().forEachRemaining(keys::add);
        }
        for (String key : keys) {
            String want = ContentHash.normalize(expected == null ? null : expected.get(key));
            String got = ContentHash.normalize(actual == null ? null : actual.get(key));
            if (!want.equals(got)) {
                ObjectNode out = Json.obj();
                out.put("field", key);
                out.put("expected", truncate(TextNode.valueOf(want), 80));
                out.put("actual", truncate(TextNode.valueOf(got), 80));
                return out;
            }
        }
        ObjectNode out = Json.obj();
        out.put("field", "(unknown)");
        out.put("expected", "");
        out.put("actual", "");
        return out;
    }

    /**
     * 比对一类实体的逐 ID 哈希。
     *
     * @param expected {@code {hashes, records}}（本方法只读这两份）
     * @param actual   同上
     * @param sampleSize 字段级差异样例条数上限（Node 默认 5）
     */
    public static CategoryCheck compareHashCategory(JsonNode expected, JsonNode actual, int sampleSize) {
        JsonNode expHashes = expected == null ? null : expected.get("hashes");
        JsonNode actHashes = actual == null ? null : actual.get("hashes");
        JsonNode expRecords = expected == null ? null : expected.get("records");
        JsonNode actRecords = actual == null ? null : actual.get("records");
        ContentHash.Comparison diff = ContentHash.compareHashes(expHashes, actHashes);
        ArrayNode samples = Json.arr();
        int count = 0;
        for (JsonNode id : diff.mismatched()) {
            if (count >= sampleSize) {
                break;
            }
            count += 1;
            String key = JsonValues.jsString(id);
            ObjectNode sample = Json.obj();
            sample.put("id", key);
            ObjectNode detail = diffRecord(expRecords == null ? null : expRecords.get(key),
                    actRecords == null ? null : actRecords.get(key));
            detail.fields().forEachRemaining(entry -> sample.set(entry.getKey(), entry.getValue()));
            samples.add(sample);
        }
        int checked = expHashes == null || !expHashes.isObject() ? 0 : expHashes.size();
        return new CategoryCheck(checked, samples, diff);
    }

    /**
     * 多余属性计数。
     *
     * <p>{@code keySets} 为 {@code Map<id, string[]>}（顶点）或 {@code Map<edgeKey, string[]>}（边），
     * 返回按属性名聚合的条数，而不是逐 ID 刷屏——残留字段通常只出现在少数顶点上，
     * 按名字汇总才能一眼看出是「哪个字段没收干净」。
     */
    public static ExtraProps countExtraProps(JsonNode keySets, Set<String> allowed, int sampleSize) {
        ObjectNode counts = Json.obj();
        ArrayNode samples = Json.arr();
        int checked = 0;
        if (keySets != null && keySets.isObject()) {
            for (String id : keys(keySets)) {
                checked += 1;
                for (JsonNode key : iterable(keySets.get(id))) {
                    String name = JsonValues.jsString(key);
                    if (name.isEmpty() || allowed.contains(name)) {
                        continue;
                    }
                    Json.putNumber(counts, name, number(counts.get(name)) + 1);
                    if (samples.size() < sampleSize) {
                        ObjectNode sample = Json.obj();
                        sample.put("id", id);
                        sample.put("key", name);
                        samples.add(sample);
                    }
                }
            }
        }
        List<String> names = new ArrayList<>(keys(counts));
        Collections.sort(names);
        ArrayNode extra = Json.arr();
        for (String name : names) {
            ObjectNode item = Json.obj();
            item.put("key", name);
            Json.putNumber(item, "count", number(counts.get(name)));
            extra.add(item);
        }
        return new ExtraProps(checked, extra, samples, extra.isEmpty());
    }

    /** {@code {nodes, scenes, texts}} 的哈希字段清单（会随闭合期望一起进部署摘要）。 */
    private static ObjectNode hashFieldLists(String store) {
        ObjectNode fields = Json.obj();
        fields.set("nodes", stringArray(PropertyRegistry.hashFields(store, "FunctionNode")));
        fields.set("scenes", stringArray(PropertyRegistry.hashFields(store, "Scene")));
        fields.set("texts", stringArray(PropertyRegistry.hashFields(store, "SceneText")));
        return fields;
    }

    /** 期望侧「三类输入全空」时的空壳（⚠ 没有 idSets，与 Node 的 {@code emptyResult} 一致）。 */
    private static Bundle emptyResult(ObjectNode fields) {
        ObjectNode records = Json.obj();
        ObjectNode hashes = Json.obj();
        ObjectNode digests = Json.obj();
        for (String category : CATEGORIES) {
            records.set(category, Json.obj());
            hashes.set(category, Json.obj());
            digests.put(category, ContentHash.digestOf(Json.obj()));
        }
        return new Bundle(fields, records, hashes, digests, null);
    }

    /** 按四类实体装配 bundle；{@code withIdSets} 为 false 时对应 Node 的 {@code emptyResult}。 */
    private static Bundle bundle(ObjectNode fields, ObjectNode nodeRecords, ObjectNode sceneRecords,
                                 ObjectNode textRecords, ObjectNode edgeRecords, boolean withIdSets) {
        ObjectNode records = Json.obj();
        records.set("nodes", nodeRecords);
        records.set("scenes", sceneRecords);
        records.set("texts", textRecords);
        records.set("edges", edgeRecords);

        ObjectNode hashes = Json.obj();
        hashes.set("nodes", hashRecords(nodeRecords, fieldList(fields, "nodes")));
        hashes.set("scenes", hashRecords(sceneRecords, fieldList(fields, "scenes")));
        hashes.set("texts", hashRecords(textRecords, fieldList(fields, "texts")));
        // 边的字段清单不是固定的：由本批边实际出现过的业务属性求并集（排除结构键）
        hashes.set("edges", hashRecords(edgeRecords, edgeRecordFieldList(edgeRecords)));

        ObjectNode digests = Json.obj();
        for (String category : CATEGORIES) {
            digests.put(category, ContentHash.digestOf(hashes.get(category)));
        }
        ObjectNode idSets = null;
        if (withIdSets) {
            idSets = Json.obj();
            for (String category : CATEGORIES) {
                ArrayNode ids = Json.arr();
                keys(records.get(category)).forEach(ids::add);
                idSets.set(category, ids);
            }
        }
        return new Bundle(fields, records, hashes, digests, idSets);
    }

    /** 边记录里出现过的业务属性名并集（排除结构键，保持首次出现序）。 */
    private static List<String> edgeRecordFieldList(JsonNode records) {
        Set<String> fields = new LinkedHashSet<>();
        if (records != null && records.isObject()) {
            for (String id : keys(records)) {
                for (String key : keys(records.get(id))) {
                    if (!EDGE_HASH_EXCLUDE.contains(key)) {
                        fields.add(key);
                    }
                }
            }
        }
        return safeFieldList(new ArrayList<>(fields));
    }

    /** 剔除结构键后的边属性副本（{@code edgeCanonical}）。 */
    private static ObjectNode edgeCanonical(JsonNode record) {
        ObjectNode out = Json.obj();
        if (record != null && record.isObject()) {
            for (String key : keys(record)) {
                if (!EDGE_HASH_EXCLUDE.contains(key)) {
                    out.set(key, record.get(key));
                }
            }
        }
        return out;
    }

    private static ObjectNode toRecords(JsonNode rows, String store, String label) {
        ObjectNode records = Json.obj();
        for (JsonNode row : iterable(rows)) {
            JsonNode id = row == null ? null : row.get("id");
            if (id == null || id.isMissingNode() || id.isNull()) {
                continue;
            }
            String key = JsonValues.jsString(id);
            if (key.isEmpty()) {
                continue;
            }
            records.set(key, canonicalRecord(store, label, row));
        }
        return records;
    }

    /**
     * 写入端的节点记录（{@code nodeRecord}）。
     *
     * <p>{@code name} 缺失时退回 {@code title || ''}；{@code title} 缺失时退回 {@code name}
     * （非 LEAF 的 title 就是 name，LEAF 的 title 来自行本身）；{@code type} 缺失按 {@code LEAF}。
     */
    private static ObjectNode nodeRecord(JsonNode row) {
        JsonNode name = row.get("name") != null && !row.get("name").isMissingNode() && !row.get("name").isNull()
                ? row.get("name")
                : (JsonValues.truthy(row.get("title")) ? row.get("title") : TextNode.valueOf(""));
        ObjectNode out = Json.obj();
        out.set("name", name);
        out.set("title", row.get("title") != null && !row.get("title").isMissingNode() && !row.get("title").isNull()
                ? row.get("title") : name);
        out.set("type", JsonValues.truthy(row.get("type")) ? row.get("type") : TextNode.valueOf("LEAF"));
        for (String field : List.of("node_role", "func_id", "menu", "scope_in", "navigation_terms", "description")) {
            out.set(field, orNull(row.get(field)));
        }
        return out;
    }

    private static String aliasOf(String store, String label, String canonical) {
        for (Map.Entry<String, String> entry : aliases(store, label).entrySet()) {
            if (entry.getKey().equals(canonical)) {
                return entry.getValue();
            }
        }
        return canonical;
    }

    private static Map<String, String> aliases(String store, String label) {
        Map<String, Map<String, String>> byLabel = PropertyRegistry.FIELD_ALIAS.get(store);
        if (byLabel == null) {
            return Map.of();
        }
        Map<String, String> alias = byLabel.get(label);
        return alias == null ? Map.of() : alias;
    }

    private static List<String> fieldList(ObjectNode fields, String category) {
        List<String> out = new ArrayList<>();
        for (JsonNode field : iterable(fields == null ? null : fields.get(category))) {
            out.add(JsonValues.jsString(field));
        }
        return out;
    }

    private static ArrayNode stringArray(List<String> values) {
        ArrayNode array = Json.arr();
        values.forEach(array::add);
        return array;
    }

    private static Iterable<JsonNode> iterable(JsonNode value) {
        if (value == null || !value.isArray()) {
            return List.of();
        }
        List<JsonNode> items = new ArrayList<>();
        value.forEach(items::add);
        return items;
    }

    /** 对象节点的键值对迭代（非对象一律空）。 */
    private static Iterable<Map.Entry<String, JsonNode>> entries(JsonNode value) {
        List<Map.Entry<String, JsonNode>> items = new ArrayList<>();
        if (value != null && value.isObject()) {
            value.fields().forEachRemaining(items::add);
        }
        return items;
    }

    private static List<String> keys(JsonNode value) {
        List<String> insertion = new ArrayList<>();
        if (value == null || !value.isObject()) {
            return insertion;
        }
        value.fieldNames().forEachRemaining(insertion::add);
        return JsonValues.jsObjectKeys(insertion);
    }

    private static JsonNode orNull(JsonNode value) {
        return value == null || value.isMissingNode() ? NullNode.getInstance() : value;
    }

    /** {@code a || b}：a 为真值时取 a，否则取 b（b 缺失落成 NullNode）。 */
    private static JsonNode firstTruthy(JsonNode first, JsonNode second) {
        return JsonValues.truthy(first) ? first : orNull(second);
    }

    /** JS 的 {@code === ''} 严格比较：只有空字符串算「空」。 */
    private static boolean isBlank(JsonNode value) {
        return value != null && value.isTextual() && value.textValue().isEmpty();
    }

    private static double number(JsonNode value) {
        return value == null || !value.isNumber() ? 0d : value.doubleValue();
    }

    /** {@code Number(x) || 0}。 */
    private static double orZero(double value) {
        return Double.isNaN(value) || value == 0d ? 0d : value;
    }
}
