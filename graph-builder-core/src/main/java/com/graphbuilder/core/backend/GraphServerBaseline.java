package com.graphbuilder.core.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 把「服务器上实际存在的图数据」还原成与发布文档同构的形态，用于真实基线比对。
 *
 * <p>移植自 {@code tools/graph-server-baseline.js}。为什么需要它：增量比对如果只拿「本地两个发布
 * 文件」相比，得到的是「v4 → v5 应该改什么」，而不是「服务器当前实际是什么 → 目标版本该改什么」。
 * 两者在以下情况会分叉：
 * <ul>
 *   <li>库里残留了别的版本的数据（如误部署过 full-2 到 full-1 的 collection）；</li>
 *   <li>某次部署只部分成功（部分标失败、部分已写入）；</li>
 *   <li>有人手工改过库，或历史版本文件已丢失。</li>
 * </ul>
 * 此时按本地文件算出的差集写进库，会让库长期偏离目标版本，而 based-on-file 的闭合校验又只比数量、
 * 看不出来。所以必须支持「以库为准」的基线。
 *
 * <p>还原方向：服务器行 → 文档节点 / 边 / 素材，字段口径与 {@link TreeRows} 对齐。
 * 只还原影响写入决策的字段，不做无损往返（provenance 等展示字段本就不参与比对）。
 *
 * <p>HugeGraph 与 Neo4j 读回的数据都归一成同一套扁平属性名后传进
 * {@link #documentFromHugeGraph}：两个库的 Scene 元数据字段名一致
 * （{@code rp_aliases} / {@code sd_user_goal} …），因此还原逻辑共用。
 */
public final class GraphServerBaseline {

    /**
     * 服务器还原时给「有场景的节点」补的占位符。比对时必须忽略，因为真正的场景语义在素材层
     * （SceneText）比对，这个字段只为对齐本地文档的结构。
     */
    public static final String SCENE_PLACEHOLDER = "__server_scene__";

    /** 边上的业务属性白名单（与 edge-properties 的落库口径一致，只还原这几项）。 */
    public static final List<String> EDGE_PROPERTY_KEYS = List.of("confusable_note", "similarity", "difference");

    /** {@code leafKeyOf} 的回退规则：顶点 id 尾段是纯数字才算功能号。 */
    private static final Pattern NUMERIC_TAIL = Pattern.compile("^\\d+$");

    private static final String NODE_ID_SEGMENT = ":node:";
    private static final String LEAF_ID_SEGMENT = ":leaf:";

    private GraphServerBaseline() {
    }

    // ── 标量归一 ──

    /** {@code str(v)}：字符串 trim，数组取首元素递归，其余一律空串。 */
    public static String str(JsonNode value) {
        if (value != null && value.isTextual()) {
            return value.textValue().trim();
        }
        if (JsonValues.isArray(value)) {
            return str(value.get(0));
        }
        return "";
    }

    /**
     * {@code arr(v)}：数组逐元素 {@code String()}，非数组给空数组。
     *
     * <p>{@code length === 1 && Array.isArray(v[0])} 的拆包不是多余的：HugeGraph 的 valueMap
     * 会把数组属性包成 {@code [[...]]}，elementMap 则是 {@code [...]}，两种形态都要吃下。
     */
    public static ArrayNode arr(JsonNode value) {
        ArrayNode result = Json.arr();
        if (!JsonValues.isArray(value)) {
            return result;
        }
        JsonNode source = value.size() == 1 && JsonValues.isArray(value.get(0)) ? value.get(0) : value;
        for (JsonNode item : source) {
            result.add(JsonValues.jsString(item));
        }
        return result;
    }

    /** {@code num(v)}：数组取首元素后 {@code Number()}，非有限值归零。 */
    public static double num(JsonNode value) {
        JsonNode target = JsonValues.isArray(value) ? value.get(0) : value;
        double number = JsonValues.jsNumber(target);
        return Double.isFinite(number) ? number : 0d;
    }

    /**
     * 从 elementMap 的端点字段取顶点 id。
     *
     * <p>HugeGraph 的边 elementMap 里 {@code IN} / {@code OUT} 是对象 {@code {id, label}}，
     * 不是字符串，必须取 {@code .id}；valueMap 形态还会再包一层数组。
     * 兼容字符串形态（不同版本 / 序列化方式可能有差异）。
     */
    public static String endpointId(JsonNode value) {
        if (!JsonValues.truthy(value)) {
            return "";
        }
        if (value.isTextual()) {
            return value.textValue();
        }
        if (value.isObject() || value.isArray()) {
            JsonNode id = value.get("id");
            if (id != null && !id.isMissingNode() && !id.isNull()) {
                return JsonValues.jsString(id);
            }
            if (value.isArray() && value.size() > 0) {
                return endpointId(value.get(0));
            }
        }
        return "";
    }

    // ── 顶点 / 边还原 ──

    /**
     * 服务器顶点 → 文档节点。
     *
     * <p>文档 id 的还原规则（两个库的口径不同，必须分别处理）：
     * <ul>
     *   <li>HugeGraph 存了 {@code biz_id}（原本就是 docNodeId），直接用；</li>
     *   <li>Neo4j <b>不存 biz_id</b>（实测 LEAF 的 biz_id 全为 null），只能从顶点 id 反推：
     *       LEAF 的 docNodeId 是 {@code LEAF:<hash>}，哈希无法反推，因此退回 {@code func_id}
     *       作为文档 id 的替代标识（与 {@code nodeKey()} 的「func_id 优先」策略一致，跨版本稳定、
     *       可用于配对）；非 LEAF 是 {@code ${graphId}:node:${docNodeId}}，尾段即完整 docNodeId。</li>
     * </ul>
     * 判据是「biz_id 是否存在」而不是目标类型，这样同一个函数对两个库都能用。
     *
     * @param sceneSummary 非空时补 {@code properties.scenes} 占位符（见 {@link #SCENE_PLACEHOLDER}）
     */
    public static ObjectNode nodeFromHugeGraphVertex(JsonNode raw, String sceneSummary) {
        JsonNode vertex = raw == null ? Json.obj() : raw;
        String nodeType = firstNonEmpty(str(vertex.get("node_type")), str(vertex.get("type")), "LEAF");
        String bizId = str(vertex.get("biz_id"));
        String funcId = str(vertex.get("func_id"));
        String vid = JsonValues.truthy(vertex.get("id")) ? JsonValues.jsString(vertex.get("id")) : "";

        String docId;
        if (!bizId.isEmpty()) {
            // HugeGraph：biz_id 就是 docNodeId
            docId = bizId;
        } else if (vid.contains(NODE_ID_SEGMENT)) {
            // 非 LEAF：尾段是完整 docNodeId
            docId = tailAfter(vid, NODE_ID_SEGMENT);
        } else if (vid.contains(LEAF_ID_SEGMENT)) {
            // Neo4j 的 LEAF：docNodeId 的哈希不可反推，退回 func_id 作为稳定标识
            docId = !funcId.isEmpty() ? funcId : "LEAF:" + tailAfter(vid, LEAF_ID_SEGMENT);
        } else {
            docId = !funcId.isEmpty() ? funcId : vid;
        }

        ObjectNode properties = Json.obj();
        properties.put("title", firstNonEmpty(str(vertex.get("title")), str(vertex.get("name"))));
        properties.put("node_role", str(vertex.get("node_role")));
        properties.put("func_id", funcId);
        properties.put("menu", str(vertex.get("menu")));
        properties.set("scope_in", arr(vertex.get("scope_in")));
        properties.set("navigation_terms", arr(vertex.get("navigation_terms")));
        properties.put("description", str(vertex.get("description")));
        if (sceneSummary != null && !sceneSummary.isEmpty()) {
            properties.put("scenes", sceneSummary);
        }

        ObjectNode node = Json.obj();
        node.put("id", docId);
        node.put("type", nodeType);
        node.set("properties", properties);
        return node;
    }

    /**
     * HugeGraph 边 → 文档边；端点缺失时返回 {@code null}。
     *
     * <p>端点换成「节点业务键」而不是 docNodeId：docNodeId 里的哈希在 Neo4j 侧不落库、无法还原，
     * 若边用 docNodeId 定位，会出现「节点全配上、边全错配」。
     *
     * @param idToDocId   顶点 id → 文档 id
     * @param idToNodeKey 顶点 id → 业务键（{@code func_id} 优先）
     */
    public static ObjectNode edgeFromHugeGraph(JsonNode raw, Map<String, String> idToDocId,
                                               Map<String, String> idToNodeKey) {
        JsonNode edge = raw == null ? Json.obj() : raw;
        String outV = firstNonEmpty(endpointId(edge.get("OUT")), endpointId(edge.get("outV")),
                endpointId(edge.get("out")));
        String inV = firstNonEmpty(endpointId(edge.get("IN")), endpointId(edge.get("inV")),
                endpointId(edge.get("in")));
        if (outV.isEmpty() || inV.isEmpty()) {
            return null;
        }
        String type = JsonValues.jsString(firstTruthy(edge.get("label"), edge.get("type")))
                .toLowerCase(Locale.ROOT);

        ObjectNode result = Json.obj();
        result.put("type", type);
        result.put("source", nodeKey(outV, idToDocId, idToNodeKey));
        result.put("target", nodeKey(inV, idToDocId, idToNodeKey));
        // 边业务属性必须读回，否则「库里其实有 confusable_note、本地也有」会被误判为差异
        ObjectNode props = Json.obj();
        for (String key : EDGE_PROPERTY_KEYS) {
            String value = str(edge.get(key));
            if (!value.isEmpty()) {
                props.put(key, value);
            }
        }
        if (!props.isEmpty()) {
            result.set("properties", props);
        }
        return result;
    }

    private static String nodeKey(String vertexId, Map<String, String> idToDocId, Map<String, String> idToNodeKey) {
        String key = idToNodeKey == null ? null : idToNodeKey.get(vertexId);
        if (key != null && !key.isEmpty()) {
            return key;
        }
        String docId = idToDocId == null ? null : idToDocId.get(vertexId);
        return docId != null && !docId.isEmpty() ? docId : vertexId;
    }

    // ── 整图还原 ──

    /**
     * 把服务器读回的数据组装成「文档 + 素材」。
     *
     * @param input {@code {vertices, edges, scenes, sceneTexts}}，任一字段缺省按空数组处理
     * @return {@code {document: {nodes, edges}, materials}}
     */
    public static ObjectNode documentFromHugeGraph(JsonNode input) {
        JsonNode source = JsonValues.isObject(input) ? input : Json.obj();
        JsonNode vertices = orEmptyArray(source.get("vertices"));
        JsonNode edges = orEmptyArray(source.get("edges"));
        JsonNode sceneTexts = orEmptyArray(source.get("sceneTexts"));
        JsonNode scenes = orEmptyArray(source.get("scenes"));

        // 场景：sceneId → { sceneType, sceneIndex, leafRef }
        Map<String, ObjectNode> sceneById = new LinkedHashMap<>();
        for (JsonNode scene : scenes) {
            String sid = JsonValues.jsString(firstTruthy(scene.get("id"), scene.get("biz_id")));
            if (sid.isEmpty()) {
                continue;
            }
            ObjectNode value = Json.obj();
            value.put("sceneType", str(scene.get("scene_type")));
            Json.putNumber(value, "sceneIndex", num(scene.get("scene_index")));
            value.put("leafRef", str(scene.get("leaf_ref")));
            sceneById.put(sid, value);
        }

        // 哪些 FunctionNode 挂着场景：由 HAS_SCENE 边的 OUT 端点判定。
        // 本地文档里这类节点带 `scenes` 属性，服务器侧则拆到 Scene 顶点上；
        // 不补这个占位符，比对时会把「有场景的节点」全部误判为变更。
        Set<String> nodesWithScene = new LinkedHashSet<>();
        for (JsonNode edge : edges) {
            String label = JsonValues.jsString(firstTruthy(edge.get("label"))).toUpperCase(Locale.ROOT);
            if (!"HAS_SCENE".equals(label)) {
                continue;
            }
            String outV = firstNonEmpty(endpointId(edge.get("OUT")), endpointId(edge.get("outV")),
                    endpointId(edge.get("out")));
            if (!outV.isEmpty()) {
                nodesWithScene.add(outV);
            }
        }

        ArrayNode nodes = Json.arr();
        Map<String, String> idToDocId = new LinkedHashMap<>();
        Map<String, String> idToNodeKey = new LinkedHashMap<>();
        for (JsonNode vertex : vertices) {
            String vid = JsonValues.truthy(vertex.get("id")) ? JsonValues.jsString(vertex.get("id")) : "";
            // 场景占位：与本地口径一致——只要有场景，就带一个 scenes 字段
            String sceneSummary = nodesWithScene.contains(vid) ? SCENE_PLACEHOLDER : null;
            ObjectNode node = nodeFromHugeGraphVertex(vertex, sceneSummary);
            nodes.add(node);
            idToDocId.put(vid, node.path("id").asText(""));
            // 业务键与 diff 的 nodeKey 同口径：func_id 优先
            idToNodeKey.put(vid, firstNonEmpty(str(node.path("properties").get("func_id")),
                    node.path("id").asText("")));
        }

        ArrayNode docEdges = Json.arr();
        for (JsonNode edge : edges) {
            ObjectNode restored = edgeFromHugeGraph(edge, idToDocId, idToNodeKey);
            if (restored == null) {
                continue;
            }
            // 结构与挂载边由素材层和节点层分别表达，不进文档边集合（与本地文档口径一致）
            String type = restored.path("type").asText("");
            if ("has_scene".equals(type) || "has_text".equals(type)) {
                continue;
            }
            docEdges.add(restored);
        }

        // 素材：每条 SceneText 就是一条可向量化文本，直接从库里还原（不依赖发布文件）。
        //
        // leafKey 必须与 collectSceneMaterials 同口径 = func_id（功能号），不是顶点 id 的哈希段。
        // 顶点 id 有两种形态：
        //   LEAF   → `${graphId}:leaf:${funcId}`     → 尾段就是 func_id ✓
        //   非 LEAF → `${graphId}:node:${docNodeId}` → 尾段是 `CATEGORY:2b6fbe3326`，需取 func_id
        // 因此优先用 SceneText → Scene → 所属 FunctionNode 的 func_id；取不到才回退尾段。
        Map<String, String> funcIdByVertexId = new LinkedHashMap<>();
        Map<String, String> menuByVertexId = new LinkedHashMap<>();
        for (JsonNode vertex : vertices) {
            String vid = JsonValues.truthy(vertex.get("id")) ? JsonValues.jsString(vertex.get("id")) : "";
            String funcId = str(vertex.get("func_id"));
            if (!vid.isEmpty() && !funcId.isEmpty()) {
                funcIdByVertexId.put(vid, funcId);
            }
            // menu 必须回填：基线素材缺失 menu 会让 metaHash 与目标素材恒不相等，
            // 每次增量都把全部向量判成「改元数据」，对账白跑一轮。
            String menu = str(vertex.get("menu"));
            if (!vid.isEmpty() && !menu.isEmpty()) {
                menuByVertexId.put(vid, menu);
            }
        }

        ArrayNode materials = Json.arr();
        for (JsonNode text : orderedTexts(sceneTexts)) {
            String sceneRef = str(text.get("scene_ref"));
            ObjectNode scene = sceneById.get(sceneRef);
            String textLeafRef = str(text.get("leaf_ref"));
            // JS: str(t.leaf_ref) || scene.leafRef —— 场景查不到且 leaf_ref 为空时是 undefined，
            // 于是 leafId 这个键在 JSON.stringify 下整个消失（不是空串）。
            String leafRef = !textLeafRef.isEmpty() ? textLeafRef
                    : (scene == null ? null : scene.path("leafRef").asText(""));
            String leafKey = leafKeyOf(leafRef == null ? "" : leafRef, funcIdByVertexId);
            ObjectNode material = Json.obj();
            if (leafRef != null) {
                material.put("leafId", leafRef);
            }
            material.put("leafKey", leafKey);
            material.put("leafTitle", str(text.get("title")));
            material.put("funcId", leafKey);
            material.put("menu", menuByVertexId.getOrDefault(leafRef == null ? "" : leafRef, ""));
            // scene 查不到时这两个键在 JS 里是 undefined，JSON.stringify 会整个丢掉
            if (scene != null) {
                Json.putNumber(material, "sceneIndex", scene.path("sceneIndex").doubleValue());
                material.put("sceneType", scene.path("sceneType").asText(""));
            }
            material.put("kind", firstNonEmpty(str(text.get("text_kind")), "alias"));
            material.put("text", str(text.get("text")));
            materials.add(material);
        }

        ObjectNode document = Json.obj();
        document.set("nodes", nodes);
        document.set("edges", docEdges);
        ObjectNode result = Json.obj();
        result.set("document", document);
        result.set("materials", materials);
        return result;
    }

    /**
     * 素材顺序必须还原成「写库时的顺序」：diff 的 materialKey 是 {@code leafKey:sceneIndex:kind#序号}，
     * 序号取同一组内按文档数组出现的先后。库里没有独立序号字段，唯一的顺序线索是 id 尾段的 seq
     * （textId 形如 {@code graphId:st:leafKey:sceneIndex:kind:seq}）。
     *
     * <p>因此按 seq <b>数值</b>排序，不能依赖 DB 返回顺序，也不能按字符串 id 排
     * （{@code :10:} 会排在 {@code :2:} 前，整组错位 → 实测会在 Neo4j 上误判 11030 条
     * 「同 pk 改文案」）。分组键是 {@code leaf_ref|scene_ref|text_kind}。
     */
    private static List<JsonNode> orderedTexts(JsonNode sceneTexts) {
        List<JsonNode> texts = new ArrayList<>();
        sceneTexts.forEach(texts::add);
        texts.sort((left, right) -> {
            String leftKey = sortKey(left);
            String rightKey = sortKey(right);
            int byKey = leftKey.compareTo(rightKey);
            if (byKey != 0) {
                return byKey;
            }
            return Double.compare(seqOf(left), seqOf(right));
        });
        return texts;
    }

    private static String sortKey(JsonNode text) {
        return str(text.get("leaf_ref")) + "|" + str(text.get("scene_ref")) + "|" + str(text.get("text_kind"));
    }

    /** id 尾段的 seq；非数字归零（与 JS 的 {@code Number.isFinite} 判定同效）。 */
    private static double seqOf(JsonNode text) {
        String id = JsonValues.truthy(text.get("id")) ? JsonValues.jsString(text.get("id")) : "";
        double number = JsonValues.jsNumber(text(tailAfter(id, ":")));
        return Double.isFinite(number) ? number : 0d;
    }

    /**
     * {@code leafKeyOf(leafRef, bizId)}：功能号优先，回退到「顶点 id 尾段是纯数字」。
     *
     * <p>第二个参数在 Node 源码里就是<b>未使用</b>的（{@code biz_id} 形如 {@code LEAF:<hash>}，
     * 拿它当 leafKey 会污染 pk），保留形参只为与 Node 签名对齐。
     */
    public static String leafKeyOf(String leafRef, Map<String, String> funcIdByVertexId) {
        String ref = leafRef == null ? "" : leafRef;
        String funcId = funcIdByVertexId == null ? null : funcIdByVertexId.get(ref);
        if (funcId != null && !funcId.isEmpty()) {
            return funcId;
        }
        String tail = tailAfter(ref, ":");
        return NUMERIC_TAIL.matcher(tail).matches() ? tail : "";
    }

    // ── 小工具 ──

    /** {@code s.split(sep).pop()}：取最后一段（分隔符不存在时就是整串）。 */
    private static String tailAfter(String value, String separator) {
        int index = value.lastIndexOf(separator);
        return index < 0 ? value : value.substring(index + separator.length());
    }

    /** JS 的 {@code a || b || fallback}（字符串版）。 */
    private static String firstNonEmpty(String... values) {
        for (String value : values) {
            if (value != null && !value.isEmpty()) {
                return value;
            }
        }
        return "";
    }

    /** JS 的 {@code a || b}：返回第一个真值节点，全为假值时给空串节点。 */
    private static JsonNode firstTruthy(JsonNode... values) {
        for (JsonNode value : values) {
            if (JsonValues.truthy(value)) {
                return value;
            }
        }
        return Json.mapper().getNodeFactory().textNode("");
    }

    private static JsonNode text(String value) {
        return Json.mapper().getNodeFactory().textNode(value);
    }

    private static JsonNode orEmptyArray(JsonNode value) {
        return JsonValues.isArray(value) ? value : Json.arr();
    }
}
