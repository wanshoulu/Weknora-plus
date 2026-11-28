package com.graphbuilder.core.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.template.EdgeProperties;
import com.graphbuilder.core.text.JsNumbers;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 行构建：发布版本 GraphDocument → 图后端 / 向量库可写入的行。
 *
 * <p>移植自 {@code tools/graph-backend/rows.js}。只做纯数据转换，不依赖任何数据库驱动，
 * Neo4j 与 HugeGraph 共用。ID 生成必须确定性，保证重跑幂等。
 *
 * <p>四处 JS 语义必须原样保留，否则 golden 会分叉：
 * <ul>
 *   <li>{@code String(x || '').trim()} 走 {@link #orEmpty}：先按 JS 的真值判定回落空串，
 *       再 {@code String()}（数字 / 布尔也要转），最后 trim；</li>
 *   <li>对象属性键与模板字符串插值走 {@link JsonValues#jsString}：{@code byType[undefined]} 的键
 *       是字面量 {@code "undefined"}，不是空串；</li>
 *   <li>{@code embedding} 的 {@code Number(Number(v).toFixed(6))} 走
 *       {@link JsNumbers#toFixedNumber}，整值（含 {@code -0}）按 {@code JSON.stringify} 的口径
 *       写成不带小数点的形式；</li>
 *   <li>值为 {@code undefined} 的键在 {@code JSON.stringify} 下会<b>整个消失</b>，
 *       因此所有「原样透传」的字段都走 {@link #putRaw}，缺失就不写键。</li>
 * </ul>
 */
public final class TreeRows {

    /**
     * 场景元数据的一个字段声明。
     *
     * @param prop 图库扁平属性名（如 {@code sd_user_goal}）
     * @param kind 取值口径：{@code string} / {@code string_list} / {@code boolean}
     */
    public record SceneField(String prop, String kind) {
    }

    /**
     * 场景元数据字段白名单：{@code scenes[]} JSON 块 → 图库扁平属性。块序与块内键序即输出序。
     *
     * <p>只读有效值：空字符串 / 空数组不写属性，布尔 {@code false} 照写（与两后端「属性存在即有效」
     * 口径一致）。新增字段必须在此登记，否则 {@link #buildSceneRows} 会把它计入 {@code unknown}
     * （部署时告警，防静默丢字段）。
     */
    public static final Map<String, Map<String, SceneField>> SCENE_META_SECTIONS = buildSections();

    /** 与 {@code scene-text-exporter} 的 {@code SCENE_NODE_TYPES} 一致：场景可挂在 LEAF/CATEGORY/DOMAIN。 */
    public static final Set<String> SCENE_META_SCENE_TYPES = Set.of("LEAF", "CATEGORY", "DOMAIN");

    /** {@link #buildTreeRows} 纳管的横切关系类型，也是 {@code relationSkipped} 的初始键序。 */
    private static final List<String> RELATION_TYPES = List.of("same_as", "confusable_with");

    private TreeRows() {
    }

    private static Map<String, Map<String, SceneField>> buildSections() {
        Map<String, Map<String, SceneField>> sections = new LinkedHashMap<>();

        Map<String, SceneField> semantic = new LinkedHashMap<>();
        semantic.put("intentType", new SceneField("sd_intent_type", "string"));
        semantic.put("userGoal", new SceneField("sd_user_goal", "string"));
        semantic.put("description", new SceneField("sd_description", "string"));
        semantic.put("boundaryDefinition", new SceneField("sd_boundary_definition", "string"));
        sections.put("semantic_definition", Collections.unmodifiableMap(semantic));

        Map<String, SceneField> retrieval = new LinkedHashMap<>();
        retrieval.put("aliases", new SceneField("rp_aliases", "string_list"));
        retrieval.put("recallTerms", new SceneField("rp_recall_terms", "string_list"));
        retrieval.put("recallTermSets", new SceneField("rp_recall_term_sets", "string_list"));
        retrieval.put("negativeExamples", new SceneField("rp_negative_examples", "string_list"));
        sections.put("retrieval_profile", Collections.unmodifiableMap(retrieval));

        Map<String, SceneField> execution = new LinkedHashMap<>();
        execution.put("executionMode", new SceneField("eb_execution_mode", "string"));
        execution.put("readiness", new SceneField("eb_readiness", "string"));
        execution.put("routeType", new SceneField("eb_route_type", "string"));
        execution.put("requiresConfirmation", new SceneField("eb_requires_confirmation", "boolean"));
        execution.put("navigationPath", new SceneField("eb_navigation_path", "string"));
        execution.put("apiOrWorkflowId", new SceneField("eb_api_or_workflow_id", "string"));
        execution.put("apiOrWorkflowParams", new SceneField("eb_api_or_workflow_params", "string"));
        sections.put("execution_binding", Collections.unmodifiableMap(execution));

        return Collections.unmodifiableMap(sections);
    }

    /** {@code SCENE_META_SECTIONS} 的 JSON 形态（对拍用；键序即声明序）。 */
    public static ObjectNode sectionsJson() {
        ObjectNode node = Json.obj();
        SCENE_META_SECTIONS.forEach((block, mapping) -> {
            ObjectNode blockNode = Json.obj();
            mapping.forEach((key, field) -> {
                ObjectNode fieldNode = Json.obj();
                fieldNode.put("prop", field.prop());
                fieldNode.put("kind", field.kind());
                blockNode.set(key, fieldNode);
            });
            node.set(block, blockNode);
        });
        return node;
    }

    // ── 树行 ──

    /**
     * {@link #buildTreeRows} 的产物。
     *
     * @param byType          节点类型计数（模板未声明的类型也原样计入）
     * @param leafRows        LEAF 行：{@code {cypherId, title, docId, ...props}}
     * @param treeRows        非 LEAF 行：{@code {cypherId, type, docId, ...props}}
     * @param edgeRows        层级边：{@code {srcId, dstId}}（不带属性）
     * @param edgeSkipped     端点缺失的 {@code has_child} 条数
     * @param relationRows    横切关系边：{@code {srcId, dstId, type, props}}
     * @param relationSkipped 端点缺失的关系边，按类型计数（{@code same_as} / {@code confusable_with}）
     * @param edgeProps       实际写出的边属性逐键计数（闭合校验的期望值）
     * @param edgeFieldKeys   模板声明的边属性全集（去重，按声明序）。闭合校验用它把「本版没写」的
     *                        字段也纳入期望（0 条），否则上一版写过、这一版清空的残留属性会被静默放过
     * @param cypherIdByDocId 文档节点 id → 顶点 id，供向量行解析锚点
     */
    public record TreeResult(ObjectNode byType, ArrayNode leafRows, ArrayNode treeRows, ArrayNode edgeRows,
                             int edgeSkipped, ArrayNode relationRows, ObjectNode relationSkipped,
                             ObjectNode edgeProps, ArrayNode edgeFieldKeys, Map<String, String> cypherIdByDocId) {

        /** Node 侧 {@code buildTreeRows} 返回值的 JSON 形态（键序与对象字面量一致）。 */
        public ObjectNode toJson() {
            ObjectNode node = Json.obj();
            node.set("byType", byType);
            node.set("leafRows", leafRows);
            node.set("treeRows", treeRows);
            node.set("edgeRows", edgeRows);
            node.put("edgeSkipped", edgeSkipped);
            node.set("relationRows", relationRows);
            node.set("relationSkipped", relationSkipped);
            node.set("edgeProps", edgeProps);
            node.set("edgeFieldKeys", edgeFieldKeys);
            ObjectNode ids = Json.obj();
            cypherIdByDocId.forEach(ids::put);
            node.set("cypherIdByDocId", ids);
            return node;
        }
    }

    /**
     * 树行构建。LEAF 与向量锚点同 id；非 LEAF 使用 {@code ${graphId}:node:${docNodeId}}。
     * 横切关系构建 {@code same_as} / {@code confusable_with}，端点缺失时按类型计入
     * {@code relationSkipped}；<b>未纳管的边类型静默跳过、不计数</b>（告警在闭合校验里出）。
     *
     * <p>边属性按模板 {@code edge_types[type].fields} 白名单提取（{@link EdgeProperties} 统一判定），
     * 两端后端共用同一份 props，保证 Neo4j 与 HugeGraph 的边属性范围一致。
     *
     * @param document GraphDocument
     * @param graphId  消费端 graphId
     * @param template 模板（缺省时不做属性裁剪，仅透传文档里已声明的字段）
     */
    public static TreeResult buildTreeRows(JsonNode document, String graphId, JsonNode template) {
        JsonNode nodes = document == null ? null : document.get("nodes");
        JsonNode edges = document == null ? null : document.get("edges");
        Map<String, Map<String, EdgeProperties.FieldDefinition>> fieldIndex = EdgeProperties.buildFieldIndex(template);
        // 模板声明的边属性全集（去重）：闭合校验用它把「本版没写」的字段也纳入期望（0 条），
        // 否则上一版写过、这一版清空的残留属性会被静默放过。
        List<String> edgeFieldKeyList = new ArrayList<>();
        for (Map<String, EdgeProperties.FieldDefinition> fields : fieldIndex.values()) {
            for (String key : fields.keySet()) {
                if (!edgeFieldKeyList.contains(key)) {
                    edgeFieldKeyList.add(key);
                }
            }
        }
        ArrayNode edgeFieldKeys = Json.arr();
        edgeFieldKeyList.forEach(edgeFieldKeys::add);

        Map<String, Integer> byType = new LinkedHashMap<>();
        ArrayNode leafRows = Json.arr();
        ArrayNode treeRows = Json.arr();
        Map<String, String> cypherIdByDocId = new LinkedHashMap<>();
        for (JsonNode node : array(nodes)) {
            JsonNode typeNode = node.get("type");
            byType.merge(JsonValues.jsString(typeNode), 1, Integer::sum);
            ObjectNode props = nodeProps(node.path("properties"));
            boolean leaf = typeNode != null && typeNode.isTextual() && "LEAF".equals(typeNode.textValue());
            String cypherId = leaf
                    ? GraphIds.leafNodeId(graphId, GraphIds.leafKeyOf(node))
                    : GraphIds.treeNodeId(graphId, JsonValues.jsString(node.get("id")));
            ObjectNode row = Json.obj();
            row.put("cypherId", cypherId);
            if (leaf) {
                row.put("title", props.path("name").asText(""));
            } else {
                putRaw(row, "type", typeNode);
            }
            putRaw(row, "docId", node.get("id"));
            row.setAll(props);
            (leaf ? leafRows : treeRows).add(row);
            cypherIdByDocId.put(JsonValues.jsString(node.get("id")), cypherId);
        }

        ArrayNode edgeRows = Json.arr();
        int edgeSkipped = 0;
        ArrayNode relationRows = Json.arr();
        Map<String, Integer> relationSkipped = new LinkedHashMap<>();
        for (String type : RELATION_TYPES) {
            relationSkipped.put(type, 0);
        }
        // 边属性计数：与 sceneMeta.fields 同口径，供闭合校验核对「写进去的 == 该写的」
        Map<String, Integer> edgeProps = new LinkedHashMap<>();
        for (JsonNode edge : array(edges)) {
            JsonNode typeNode = edge.get("type");
            String type = JsonValues.jsString(typeNode);
            String srcId = cypherIdByDocId.get(JsonValues.jsString(edge.get("source")));
            String dstId = cypherIdByDocId.get(JsonValues.jsString(edge.get("target")));
            boolean endpointsOk = notEmpty(srcId) && notEmpty(dstId);
            // 层级边不带业务属性（模板 has_child 只声明治理字段，当前无内容可写）
            if (typeNode != null && typeNode.isTextual() && "has_child".equals(typeNode.textValue())) {
                if (!endpointsOk) {
                    edgeSkipped += 1;
                    continue;
                }
                ObjectNode row = Json.obj();
                row.put("srcId", srcId);
                row.put("dstId", dstId);
                edgeRows.add(row);
                continue;
            }
            if (!relationSkipped.containsKey(type)) {
                continue;
            }
            if (!endpointsOk) {
                relationSkipped.merge(type, 1, Integer::sum);
                continue;
            }
            ObjectNode props = EdgeProperties.sanitizeEdgeProperties(typeNode, edge.path("properties"), fieldIndex);
            for (String key : JsonValues.jsObjectKeys(fieldNames(props))) {
                edgeProps.merge(key, 1, Integer::sum);
            }
            ObjectNode row = Json.obj();
            row.put("srcId", srcId);
            row.put("dstId", dstId);
            putRaw(row, "type", typeNode);
            row.set("props", props);
            relationRows.add(row);
        }

        return new TreeResult(numberObject(byType), leafRows, treeRows, edgeRows, edgeSkipped, relationRows,
                numberObject(relationSkipped), numberObject(edgeProps), edgeFieldKeys, cypherIdByDocId);
    }

    /** {@code buildTreeRows} 里每个节点都要带出的七个属性（键序即写入序）。 */
    private static ObjectNode nodeProps(JsonNode properties) {
        ObjectNode props = Json.obj();
        props.put("name", orEmpty(properties.get("title")));
        props.put("node_role", orEmpty(properties.get("node_role")));
        props.put("func_id", orEmpty(properties.get("func_id")));
        props.put("menu", orEmpty(properties.get("menu")));
        props.set("scope_in", rawArray(properties.get("scope_in")));
        props.set("navigation_terms", rawArray(properties.get("navigation_terms")));
        props.put("description", orEmpty(properties.get("description")));
        return props;
    }

    // ── 向量行 ──

    /**
     * 向量三层结构行（旧通道；仅在没有树产物时兜底使用）。
     *
     * <p>注意：非 LEAF 场景锚点在这里按 leafKey 重新拼 id，与 {@link #buildTreeRows} 的 node id
     * 不一致；任一图后端在有树产物时都必须使用 {@link #buildVectorRowsWithAnchors}。
     */
    public static ArrayNode buildVectorRows(JsonNode embedded, String graphId) {
        Map<String, Integer> counter = new LinkedHashMap<>();
        ArrayNode result = Json.arr();
        for (JsonNode material : array(embedded)) {
            String leafKey = JsonValues.jsString(material.get("leafKey"));
            String sceneIndex = JsonValues.jsString(material.get("sceneIndex"));
            String kind = JsonValues.jsString(material.get("kind"));
            int seq = nextSeq(counter, leafKey, sceneIndex, kind);
            String leafId = GraphIds.leafNodeId(graphId, leafKey);
            String sceneId = GraphIds.sceneNodeId(graphId, leafKey, sceneIndex);
            ObjectNode row = Json.obj();
            row.put("leafId", leafId);
            putRaw(row, "leafTitle", material.get("leafTitle"));
            putRaw(row, "funcId", material.get("funcId"));
            putRaw(row, "menu", material.get("menu"));
            row.put("sceneId", sceneId);
            putRaw(row, "sceneType", material.get("sceneType"));
            putRaw(row, "sceneIndex", material.get("sceneIndex"));
            row.put("leafRef", leafId);
            row.put("textId", GraphIds.sceneTextId(graphId, leafKey, sceneIndex, kind, seq));
            putRaw(row, "kind", material.get("kind"));
            putRaw(row, "text", material.get("text"));
            row.put("sceneRef", sceneId);
            ArrayNode embedding = roundedEmbedding(material.get("embedding"));
            if (embedding != null) {
                row.set("embedding", embedding);
            }
            result.add(row);
        }
        return result;
    }

    /**
     * 向量三层结构行（HugeGraph / Milvus 通道）：用树构建阶段的 {@code docNodeId → 顶点 id} 映射
     * 解析素材锚点，保证 Scene / SceneText 的 {@code leaf_ref} 一定指向真实存在的 FunctionNode。
     *
     * @param embedded        {@code vectorizeMaterials} 的产物（含 {@code leafId} = 文档节点 id）
     * @param graphId         消费端 graphId
     * @param anchorIdByDocId 文档节点 id → 顶点 id（{@link TreeResult#cypherIdByDocId}）
     */
    public static ArrayNode buildVectorRowsWithAnchors(JsonNode embedded, String graphId,
                                                       Map<String, String> anchorIdByDocId) {
        Map<String, String> anchors = anchorIdByDocId == null ? Map.of() : anchorIdByDocId;
        Map<String, Integer> counter = new LinkedHashMap<>();
        ArrayNode result = Json.arr();
        for (JsonNode material : array(embedded)) {
            String leafKey = JsonValues.jsString(material.get("leafKey"));
            String sceneIndex = JsonValues.jsString(material.get("sceneIndex"));
            String kind = JsonValues.jsString(material.get("kind"));
            String mapped = anchors.get(JsonValues.jsString(material.get("leafId")));
            String anchorId = notEmpty(mapped) ? mapped : GraphIds.leafNodeId(graphId, leafKey);
            int seq = nextSeq(counter, leafKey, sceneIndex, kind);
            String sceneId = GraphIds.sceneNodeId(graphId, leafKey, sceneIndex);
            ObjectNode row = Json.obj();
            row.put("anchorId", anchorId);
            row.put("leafId", anchorId);
            row.put("leafKey", leafKey);
            putRaw(row, "leafTitle", material.get("leafTitle"));
            putRaw(row, "funcId", material.get("funcId"));
            putRaw(row, "menu", material.get("menu"));
            row.put("sceneId", sceneId);
            putRaw(row, "sceneType", material.get("sceneType"));
            putRaw(row, "sceneIndex", material.get("sceneIndex"));
            row.put("leafRef", anchorId);
            row.put("textId", GraphIds.sceneTextId(graphId, leafKey, sceneIndex, kind, seq));
            putRaw(row, "kind", material.get("kind"));
            putRaw(row, "text", material.get("text"));
            row.put("sceneRef", sceneId);
            ArrayNode embedding = roundedEmbedding(material.get("embedding"));
            if (embedding != null) {
                row.set("embedding", embedding);
            }
            result.add(row);
        }
        return result;
    }

    /** {@code buildVectorRowsWithAnchors} 的对象形态入参（Node 侧同时接受 Map 与普通对象）。 */
    public static ArrayNode buildVectorRowsWithAnchors(JsonNode embedded, String graphId, JsonNode anchorIdByDocId) {
        Map<String, String> anchors = new LinkedHashMap<>();
        if (JsonValues.isObject(anchorIdByDocId)) {
            anchorIdByDocId.fields().forEachRemaining(entry ->
                    anchors.put(entry.getKey(), JsonValues.jsString(entry.getValue())));
        }
        return buildVectorRowsWithAnchors(embedded, graphId, anchors);
    }

    /**
     * 素材序号：计数键是 {@code leafKey:sceneIndex:kind}，与锚点无关——
     * 同一组内跨文档节点也连续编号（pk 的唯一性由这三段 + seq 共同保证）。
     */
    private static int nextSeq(Map<String, Integer> counter, String leafKey, String sceneIndex, String kind) {
        return counter.merge(leafKey + ":" + sceneIndex + ":" + kind, 1, Integer::sum) - 1;
    }

    /**
     * {@code m.embedding.map((v) => Number(Number(v).toFixed(6)))}。
     *
     * <p>增量部署只重算 added ∪ textChanged 的向量，其余行没有 embedding；
     * 返回 null 表示该行不写 embedding（保留库内旧向量），而不是把整行判为非法。
     */
    private static ArrayNode roundedEmbedding(JsonNode embedding) {
        if (!JsonValues.isArray(embedding)) {
            return null;
        }
        ArrayNode result = Json.arr();
        for (JsonNode value : embedding) {
            addNumber(result, JsNumbers.toFixedNumber(JsonValues.jsNumber(value), 6));
        }
        return result;
    }

    // ── 场景元数据行 ──

    /**
     * {@link #buildSceneRows} 的产物。
     *
     * @param rows    {@code [{sceneId, leafKey, sceneIndex, props, docNodeId, sceneType, title}]}
     * @param fields  每个属性在文档中的有效值计数（闭合校验期望值；未出现的属性也保留为 0）
     * @param unknown 未纳管字段 {@code [{sceneId, block, key}]}
     * @param scenes  {@code rows.length}
     */
    public record SceneResult(ArrayNode rows, ObjectNode fields, ArrayNode unknown, int scenes) {

        public ObjectNode toJson() {
            ObjectNode node = Json.obj();
            node.set("rows", rows);
            node.set("fields", fields);
            node.set("unknown", unknown);
            node.put("scenes", scenes);
            return node;
        }
    }

    /**
     * 场景元数据行构建，{@code sceneId} 与向量行同源（{@link GraphIds#sceneNodeId}）。
     *
     * <p>{@code docNodeId} / {@code sceneType} 一并带出：前者供后端查「该场景挂在哪个 FunctionNode
     * 顶点」，没有它就只能用裸 leafKey 拼 id，会写出空的 / 错误的 {@code leaf_ref}（闭合校验直接报错）；
     * 后者是 Scene 顶点的必要属性，只在 {@code scenes[]} 里，不在 {@code props} 里。
     *
     * <p>{@code title} 也在这里定死：场景标题的权威来源是<b>承载节点标题</b>（与 scene-text-exporter
     * 的 {@code leafTitle} 同源），后端不能再用「锚点顶点的 title 属性」反推——非 LEAF 锚点
     * （CATEGORY/DOMAIN）在 Neo4j 里没有 title，增量时锚点的 {@code ON CREATE} 也不会补写，
     * 会把旧标题/null 复制到 {@code Scene.title}（上游实测 19 条：12 条空、7 条旧值）。
     */
    public static SceneResult buildSceneRows(JsonNode document, String graphId) {
        ArrayNode rows = Json.arr();
        Map<String, Integer> fields = new LinkedHashMap<>();
        for (Map<String, SceneField> mapping : SCENE_META_SECTIONS.values()) {
            for (SceneField field : mapping.values()) {
                fields.put(field.prop(), 0);
            }
        }
        ArrayNode unknown = Json.arr();
        for (JsonNode node : array(document == null ? null : document.get("nodes"))) {
            JsonNode typeNode = node.get("type");
            if (typeNode == null || !typeNode.isTextual() || !SCENE_META_SCENE_TYPES.contains(typeNode.textValue())) {
                continue;
            }
            JsonNode properties = node.path("properties");
            JsonNode scenesValue = properties.get("scenes");
            String raw = scenesValue != null && scenesValue.isTextual() ? scenesValue.textValue().trim() : "";
            if (!raw.startsWith("[")) {
                continue;
            }
            JsonNode scenes;
            try {
                scenes = Json.read(raw);
            } catch (RuntimeException error) {
                continue;
            }
            if (!JsonValues.isArray(scenes)) {
                continue;
            }
            String funcId = orEmpty(properties.get("func_id"));
            JsonNode leafKeyValue = funcId.isEmpty() ? node.get("id") : text(funcId);
            String leafKey = JsonValues.jsString(leafKeyValue);
            int sceneIndex = 0;
            for (JsonNode scene : scenes) {
                int index = sceneIndex;
                sceneIndex += 1;
                String sceneType = orEmpty(scene == null ? null : scene.get("scene_type"));
                if (!JsonValues.truthy(scene) || sceneType.isEmpty()) {
                    continue;
                }
                String sceneId = GraphIds.sceneNodeId(graphId, leafKey, index);
                ObjectNode props = Json.obj();
                for (Map.Entry<String, Map<String, SceneField>> block : SCENE_META_SECTIONS.entrySet()) {
                    JsonNode source = scene.get(block.getKey());
                    // JS: !source || typeof source !== 'object'（数组也是 object，与 Node 同口径）
                    if (!JsonValues.truthy(source) || !(source.isObject() || source.isArray())) {
                        continue;
                    }
                    Map<String, SceneField> mapping = block.getValue();
                    for (String key : JsonValues.jsObjectKeys(fieldNames(source))) {
                        if (!mapping.containsKey(key)) {
                            ObjectNode item = Json.obj();
                            item.put("sceneId", sceneId);
                            item.put("block", block.getKey());
                            item.put("key", key);
                            unknown.add(item);
                        }
                    }
                    for (Map.Entry<String, SceneField> entry : mapping.entrySet()) {
                        JsonNode value = normalizeSceneMetaValue(entry.getValue().kind(), source.get(entry.getKey()));
                        if (value == null) {
                            continue;
                        }
                        props.set(entry.getValue().prop(), value);
                        fields.merge(entry.getValue().prop(), 1, Integer::sum);
                    }
                }
                ObjectNode row = Json.obj();
                row.put("sceneId", sceneId);
                putRaw(row, "leafKey", leafKeyValue);
                row.put("sceneIndex", index);
                row.set("props", props);
                putRaw(row, "docNodeId", node.get("id"));
                row.put("sceneType", sceneType);
                // JS: String(p.title || node.id).trim()
                JsonNode titleSource = JsonValues.truthy(properties.get("title"))
                        ? properties.get("title") : node.get("id");
                row.put("title", JsonValues.jsTrim(JsonValues.jsString(titleSource)));
                rows.add(row);
            }
        }
        return new SceneResult(rows, numberObject(fields), unknown, rows.size());
    }

    /**
     * 按口径归一一个场景元数据值。
     *
     * @return 归一后的 JSON 值；{@code null} 表示 JS 的 {@code undefined}（该属性不写）
     */
    public static JsonNode normalizeSceneMetaValue(String kind, JsonNode value) {
        if ("string".equals(kind)) {
            String text = value != null && value.isTextual() ? value.textValue().trim() : "";
            return text.isEmpty() ? null : text(text);
        }
        if ("string_list".equals(kind)) {
            if (!JsonValues.isArray(value)) {
                return null;
            }
            ArrayNode list = Json.arr();
            for (JsonNode item : value) {
                String text = item != null && item.isTextual() ? item.textValue().trim() : "";
                if (!text.isEmpty()) {
                    list.add(text);
                }
            }
            return list.isEmpty() ? null : list;
        }
        if ("boolean".equals(kind)) {
            // 只认真布尔：字符串 "false" 一律当无效值丢掉，避免把「没填」写成「不确认」
            return value != null && value.isBoolean()
                    ? Json.mapper().getNodeFactory().booleanNode(value.booleanValue()) : null;
        }
        return null;
    }

    // ── JS 语义小工具 ──

    /** {@code String(x || '').trim()}。 */
    private static String orEmpty(JsonNode value) {
        return JsonValues.truthy(value) ? JsonValues.jsString(value).trim() : "";
    }

    /** 值为 {@code null}（JS 的 undefined）时整个键都不写，与 {@code JSON.stringify} 一致。 */
    private static void putRaw(ObjectNode target, String field, JsonNode value) {
        if (value == null || value.isMissingNode()) {
            return;
        }
        target.set(field, value.deepCopy());
    }

    /** {@code Array.isArray(x) ? x : []}。 */
    private static JsonNode rawArray(JsonNode value) {
        return JsonValues.isArray(value) ? value.deepCopy() : Json.arr();
    }

    private static JsonNode text(String value) {
        return Json.mapper().getNodeFactory().textNode(value);
    }

    private static boolean notEmpty(String value) {
        return value != null && !value.isEmpty();
    }

    private static Iterable<JsonNode> array(JsonNode value) {
        return JsonValues.isArray(value) ? value : List.of();
    }

    private static List<String> fieldNames(JsonNode object) {
        List<String> names = new ArrayList<>();
        if (object != null) {
            object.fieldNames().forEachRemaining(names::add);
        }
        return names;
    }

    /** JS 的计数对象：键序走 {@link JsonValues#jsObjectKeys}（数组索引样式的键按数值升序排最前）。 */
    private static ObjectNode numberObject(Map<String, Integer> counts) {
        ObjectNode node = Json.obj();
        for (String key : JsonValues.jsObjectKeys(counts.keySet())) {
            node.put(key, counts.get(key));
        }
        return node;
    }

    /** {@code Json.putNumber} 的数组版：整值写成不带小数点的形式（含 {@code -0 → 0}）。 */
    private static void addNumber(ArrayNode target, double value) {
        if (Double.isFinite(value) && value == Math.rint(value) && Math.abs(value) < 9.0e15) {
            target.add((long) value);
        } else {
            target.add(value);
        }
    }
}
