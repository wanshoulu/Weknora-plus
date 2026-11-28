package com.graphbuilder.core.deploy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.backend.ContentHash;
import com.graphbuilder.core.backend.DeployManifest;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 部署差异计算（增量同步的预演与执行依据），移植自 {@code tools/graph-deploy-diff.js}。
 *
 * <p>只在「目标版本」和「基线版本已部署的文档」之间比对，产出可直接驱动增量写入的
 * 新增/变更/删除清单，以及给用户看的预演摘要。三个必须踩准的点（Node 侧实测踩出来的）：
 * <ol>
 *   <li>直接序列化比对会大量假阳性：同一份内容键顺序可能不同，必须走规范化序列化（键排序）；</li>
 *   <li>{@code provenance.generatedAt} 每次导出都变，属非语义噪声，不排除则任何两版都 100% 变更；</li>
 *   <li>向量 pk 不含 text，同 pk 换文案若不重写会留旧文本配旧向量，必须 pk + text 双重比对。</li>
 * </ol>
 *
 * <p><b>向量四态与内容哈希</b>（上游 commit {@code f07499e}）：只比 text 的历史口径有两个盲区——
 * ① 同 pk 只改 {@code leaf_title} / {@code menu} / {@code scene_type} 时，Milvus 标量永远不刷新；
 * ② 模型切换后 text 未变，旧向量不会被重写（由部署清单指纹在编排层兜底）。于是素材键带上
 * {@code metaHash}（只覆盖文档层面可见的标量）与 {@code contentHash}（text + 上述标量），
 * 向量差异分成 added / textChanged / metaChanged / unchanged 四态，{@code changed} 保留旧口径
 * （= textChanged + metaChanged）以免老调用方与前端字段同步改。
 *
 * <p>本类只做纯计算，不碰任何数据库，因此可以被预演接口安全调用。
 */
public final class GraphDeployDiff {

    /**
     * 比对时忽略的非语义字段。
     * ① 时间戳：generatedAt / exportedAt / builtAt；
     * ② 治理元数据：provenance / confidence / review_status / _inferred —— 只存在于编辑态，不落库。
     * 注意不忽略业务字段：节点/边身份由 nodeKey/edgeKey 决定，配对后 id 必然一致。
     */
    public static final List<String> NOISE_KEYS =
            List.of("generatedAt", "exportedAt", "builtAt", "provenance", "confidence", "review_status", "_inferred");

    private GraphDeployDiff() {
    }

    /** 规范化序列化：对象键排序，保证同行内容产出同串。 */
    public static String canonicalize(JsonNode value) {
        return Json.canonicalize(value);
    }

    /** 递归剥离噪声字段与空值，再规范化。extraIgnore 为调用方追加忽略的键（如服务器还原占位符）。 */
    public static String semanticKey(JsonNode node, List<String> extraIgnore) {
        Set<String> skip = new LinkedHashSet<>(NOISE_KEYS);
        if (extraIgnore != null) {
            skip.addAll(extraIgnore);
        }
        return canonicalize(strip(node, skip));
    }

    private static JsonNode strip(JsonNode value, Set<String> skip) {
        if (JsonValues.isArray(value)) {
            ArrayNode list = Json.arr();
            for (JsonNode item : value) {
                list.add(strip(item, skip));
            }
            return list;
        }
        if (!JsonValues.isObject(value)) {
            return value;
        }
        // 键排序后再剥离，保证「同内容不同键序」产出同串
        Map<String, JsonNode> sorted = new TreeMap<>();
        value.fields().forEachRemaining(entry -> sorted.put(entry.getKey(), entry.getValue()));
        ObjectNode out = Json.obj();
        for (Map.Entry<String, JsonNode> entry : sorted.entrySet()) {
            if (skip.contains(entry.getKey())) {
                continue;
            }
            JsonNode stripped = strip(entry.getValue(), skip);
            // 空值归一：未落库的字段（'' / [] / {}）一律视作「不存在」，
            // 避免「本地文档缺该键或存了空容器」与「服务器侧根本没有该属性」被当成内容变更。
            if (isEmptyValue(stripped)) {
                continue;
            }
            out.set(entry.getKey(), stripped == null ? com.fasterxml.jackson.databind.node.NullNode.getInstance() : stripped);
        }
        return out;
    }

    /**
     * 只有 {@code ''} / {@code []} / {@code {}} 算「不存在」。
     *
     * <p>{@code null} 不算：JS 侧的跳过条件是 {@code val === ''}、空数组、空对象三条，
     * {@code null} 会原样保留并参与比对。把 null 也当空会让「显式清空某属性」
     * 与「该属性从不存在」被判成一致，漏掉一次真实的删除。
     */
    private static boolean isEmptyValue(JsonNode value) {
        if (value == null || value.isNull()) {
            return false;
        }
        if (value.isTextual()) {
            return value.textValue().isEmpty();
        }
        if (value.isArray() || value.isObject()) {
            return value.isEmpty();
        }
        return false;
    }

    /** 节点稳定业务键：func_id 优先（跨版本稳定），缺省退回 docNodeId。 */
    public static String nodeKey(JsonNode node) {
        if (node == null) {
            return "";
        }
        String funcId = JsonValues.trimmedField(node.path("properties"), "func_id");
        return funcId.isEmpty() ? JsonValues.asText(node.get("id")) : funcId;
    }

    /**
     * 边稳定业务键：类型 + 源 + 目标。
     * 端点参数应传「节点业务键」（nodeKey 的结果），而不是原始 docNodeId：
     * docNodeId 里的哈希在部分后端（Neo4j 的 LEAF）并不落库、无法还原，
     * 若边用 docNodeId 定位会出现「节点全配对上了、边全错配」。
     */
    public static String edgeKey(JsonNode edge, java.util.function.Function<String, String> nodeKeyOf) {
        String type = edge == null ? "" : JsonValues.asText(edge.get("type"));
        String source = edge == null ? "" : JsonValues.asText(edge.get("source"));
        String target = edge == null ? "" : JsonValues.asText(edge.get("target"));
        return type + "|" + nodeKeyOf.apply(source) + "|" + nodeKeyOf.apply(target);
    }

    /**
     * 向量素材 key。与 rows.buildVectorRows 的 pk 口径一致：
     * 同一 (leafKey, sceneIndex, kind) 下按出现顺序编号，key 即 {@code leafKey:sceneIndex:kind#seq}。
     *
     * <p>返回的每条还带两份摘要：
     * <ul>
     *   <li>{@code metaHash} —— 只覆盖文档层面可见的标量（leaf_title / menu / scene_type）；</li>
     *   <li>{@code contentHash} —— 覆盖 text + 上述标量，用于区分「改文案」与「只改元数据」。</li>
     * </ul>
     * 边界：{@code leaf_id} / {@code scene_id} 是顶点 id 派生值，基线素材与目标素材不在同一空间，
     * 不能进入哈希；这类差异由 Milvus 标量对账兜底。
     */
    public static List<MaterialKey> materialKeys(JsonNode materials) {
        Map<String, Integer> counter = new LinkedHashMap<>();
        List<MaterialKey> result = new ArrayList<>();
        if (!JsonValues.isArray(materials)) {
            return result;
        }
        for (JsonNode material : materials) {
            String base = JsonValues.asText(material.get("leafKey")) + ":"
                    + JsonValues.asText(material.get("sceneIndex")) + ":"
                    + JsonValues.asText(material.get("kind"));
            int seq = counter.getOrDefault(base, 0);
            counter.put(base, seq + 1);
            String text = JsonValues.asText(material.get("text")).trim();
            ObjectNode meta = Json.obj();
            meta.put("leafTitle", str(material.get("leafTitle")));
            meta.put("menu", str(material.get("menu")));
            meta.put("sceneType", str(material.get("sceneType")));
            ObjectNode content = Json.obj();
            content.put("text", text);
            meta.fields().forEachRemaining(entry -> content.set(entry.getKey(), entry.getValue()));
            result.add(new MaterialKey(base + "#" + seq, text,
                    ContentHash.recordHash(meta), ContentHash.recordHash(content)));
        }
        return result;
    }

    /**
     * 一条向量素材的比对口径。
     *
     * @param key         {@code leafKey:sceneIndex:kind#seq}
     * @param text        素材文案（trim 后）
     * @param metaHash    文档可见标量的 16 位摘要
     * @param contentHash text + 文档可见标量的 16 位摘要
     */
    public record MaterialKey(String key, String text, String metaHash, String contentHash) {
    }

    /** Node 的 {@code str(v) = typeof v === 'string' ? v.trim() : ''}。 */
    private static String str(JsonNode value) {
        return value != null && value.isTextual() ? JsonValues.jsTrim(value.textValue()) : "";
    }

    /** 从向量 pk 反推素材 key：{@code graphId:st:leafKey:sceneIndex:kind:seq → leafKey:sceneIndex:kind#seq}。 */
    public static String materialKeyFromTextId(String textId) {
        String[] parts = String.valueOf(textId == null ? "" : textId).split(":");
        if (parts.length < 5) {
            return null;
        }
        int length = parts.length;
        return parts[length - 4] + ":" + parts[length - 3] + ":" + parts[length - 2] + "#" + parts[length - 1];
    }

    /** diffDocuments 的可选入参。 */
    public record Options(JsonNode baseMaterials, JsonNode targetMaterials,
                          Map<String, String> cypherIdByDocId, Map<String, String> cypherIdByBaseDocId,
                          List<String> ignoreKeys) {

        public static Options none() {
            return new Options(null, null, null, null, List.of());
        }
    }

    /** 计算两个文档之间的差异（基线为空表示库中无数据）。 */
    public static ObjectNode diffDocuments(JsonNode baseDocument, JsonNode targetDocument, Options options) {
        Options opts = options == null ? Options.none() : options;
        List<String> ignoreKeys = opts.ignoreKeys() == null ? List.of() : opts.ignoreKeys();
        // 节点身份由 nodeKey（func_id 优先）决定，配对成功后 id 不再承载语义；
        // docNodeId 里的哈希在部分后端不落库，因此比对时忽略 id。
        List<String> nodeIgnore = new ArrayList<>(ignoreKeys);
        nodeIgnore.add("id");

        List<JsonNode> baseNodes = items(baseDocument, "nodes");
        List<JsonNode> targetNodes = items(targetDocument, "nodes");
        List<JsonNode> baseEdges = items(baseDocument, "edges");
        List<JsonNode> targetEdges = items(targetDocument, "edges");

        Map<String, JsonNode> baseNodeMap = new LinkedHashMap<>();
        for (JsonNode node : baseNodes) {
            String key = nodeKey(node);
            if (!key.isEmpty()) {
                baseNodeMap.put(key, node);
            }
        }
        List<String> nodesAdded = new ArrayList<>();
        List<String> nodesChanged = new ArrayList<>();
        List<String> nodesUnchanged = new ArrayList<>();
        Set<String> targetNodeKeys = new LinkedHashSet<>();
        Map<String, JsonNode> targetNodeMap = new LinkedHashMap<>();
        for (JsonNode node : targetNodes) {
            String key = nodeKey(node);
            if (key.isEmpty()) {
                continue;
            }
            targetNodeKeys.add(key);
            targetNodeMap.put(key, node);
            JsonNode before = baseNodeMap.get(key);
            if (before == null) {
                nodesAdded.add(key);
            } else if (!semanticKey(before, nodeIgnore).equals(semanticKey(node, nodeIgnore))) {
                nodesChanged.add(key);
            } else {
                nodesUnchanged.add(key);
            }
        }
        List<String> nodesRemoved = new ArrayList<>();
        for (String key : baseNodeMap.keySet()) {
            if (!targetNodeKeys.contains(key)) {
                nodesRemoved.add(key);
            }
        }

        // 节点 id 漂移：业务键不变但顶点 id 变了。此时 MERGE 匹配不到旧顶点会新建一份，
        // 旧顶点又不在 nodesRemoved 里（业务键还在）永远不会被删 —— 必须显式收集旧 id 交由后端精确删除。
        // oldId 必须来自基线自己的 id 映射，用目标映射查基线节点结果恒为 0（Node 侧实测踩过）。
        ArrayNode nodeIdDrift = Json.arr();
        Map<String, String> baseCypher = opts.cypherIdByBaseDocId() == null ? Map.of() : opts.cypherIdByBaseDocId();
        Map<String, String> targetCypher = opts.cypherIdByDocId() == null ? Map.of() : opts.cypherIdByDocId();
        if (!baseCypher.isEmpty()) {
            for (String key : targetNodeKeys) {
                JsonNode before = baseNodeMap.get(key);
                if (before == null || !JsonValues.text(before.get("id"))) {
                    continue;
                }
                String oldId = baseCypher.get(JsonValues.asText(before.get("id")));
                JsonNode after = targetNodeMap.get(key);
                String newId = after != null && JsonValues.text(after.get("id"))
                        ? targetCypher.get(JsonValues.asText(after.get("id"))) : null;
                // 只知道旧 id 也算漂移候选：删除旧 id 是幂等的，多删一次无害，漏删才会残留
                if (oldId != null && !oldId.isEmpty() && (newId == null || !oldId.equals(newId))) {
                    ObjectNode drift = Json.obj();
                    drift.put("key", key);
                    drift.put("oldId", oldId);
                    if (newId == null) {
                        drift.putNull("newId");
                    } else {
                        drift.put("newId", newId);
                    }
                    nodeIdDrift.add(drift);
                }
            }
        }

        // 边：端点统一映射成「节点业务键」，与节点配对口径一致
        Map<String, String> docIdToNodeKey = new LinkedHashMap<>();
        rememberKeys(docIdToNodeKey, baseNodes);
        rememberKeys(docIdToNodeKey, targetNodes);
        // 删除边的翻译需要反向映射：基线边的端点在「服务器还原」形态下已经是业务键，
        // 必须先用 nodeKey → 基线 docId 找到顶点身份，才能再用基线的 cypherId 映射翻译。
        Map<String, String> baseKeyToDocId = new LinkedHashMap<>();
        for (JsonNode node : baseNodes) {
            String key = nodeKey(node);
            if (!key.isEmpty() && JsonValues.text(node.get("id"))) {
                baseKeyToDocId.put(key, JsonValues.asText(node.get("id")));
            }
        }
        java.util.function.Function<String, String> endKey =
                id -> docIdToNodeKey.getOrDefault(id == null ? "" : id, id == null ? "" : id);

        Map<String, JsonNode> baseEdgeMap = new LinkedHashMap<>();
        for (JsonNode edge : baseEdges) {
            baseEdgeMap.put(edgeKey(edge, endKey), edge);
        }
        List<String> edgesAdded = new ArrayList<>();
        List<String> edgesChanged = new ArrayList<>();
        List<String> edgesUnchanged = new ArrayList<>();
        Set<String> targetEdgeKeys = new LinkedHashSet<>();
        // 边的 id 是文档内本地标识，不落库也不参与语义；端点在服务器还原数据里已换成业务键
        List<String> edgeIgnore = new ArrayList<>(ignoreKeys);
        Collections.addAll(edgeIgnore, "id", "source", "target");
        for (JsonNode edge : targetEdges) {
            String key = edgeKey(edge, endKey);
            targetEdgeKeys.add(key);
            JsonNode before = baseEdgeMap.get(key);
            if (before == null) {
                edgesAdded.add(key);
            } else if (!semanticKey(before, edgeIgnore).equals(semanticKey(edge, edgeIgnore))) {
                edgesChanged.add(key);
            } else {
                edgesUnchanged.add(key);
            }
        }
        List<String> edgesRemoved = new ArrayList<>();
        for (String key : baseEdgeMap.keySet()) {
            if (!targetEdgeKeys.contains(key)) {
                edgesRemoved.add(key);
            }
        }

        // ── 向量素材：内容哈希比对（text + 文档可见标量）──
        List<MaterialKey> baseMat = materialKeys(opts.baseMaterials());
        List<MaterialKey> targetMat = materialKeys(opts.targetMaterials());
        Map<String, MaterialKey> baseMatMap = new LinkedHashMap<>();
        baseMat.forEach(material -> baseMatMap.put(material.key(), material));
        List<String> vectorsAdded = new ArrayList<>();
        List<String> vectorsTextChanged = new ArrayList<>();
        List<String> vectorsMetaChanged = new ArrayList<>();
        List<String> vectorsUnchanged = new ArrayList<>();
        for (MaterialKey material : targetMat) {
            MaterialKey before = baseMatMap.get(material.key());
            if (before == null) {
                vectorsAdded.add(material.key());
            } else if (before.contentHash().equals(material.contentHash())) {
                vectorsUnchanged.add(material.key());
            } else if (!before.text().equals(material.text())) {
                vectorsTextChanged.add(material.key());
            } else {
                vectorsMetaChanged.add(material.key());
            }
        }
        // changed 保留旧口径（文案 + 元数据），老调用方/前端字段不需要同步改
        List<String> vectorsChanged = new ArrayList<>(vectorsTextChanged);
        vectorsChanged.addAll(vectorsMetaChanged);
        Set<String> targetMatKeys = new LinkedHashSet<>();
        targetMat.forEach(material -> targetMatKeys.add(material.key()));
        List<String> vectorsRemoved = new ArrayList<>();
        baseMat.stream().filter(material -> !targetMatKeys.contains(material.key()))
                .forEach(material -> vectorsRemoved.add(material.key()));
        // pendingKeys：编排层默认的写入集合（added ∪ textChanged ∪ metaChanged）。
        // 编排层按部署清单指纹可能把它整批作废（rewriteAll），改成全量重写。
        List<String> vectorsPending = new ArrayList<>(vectorsAdded);
        vectorsPending.addAll(vectorsChanged);

        int driftCount = nodeIdDrift.size();
        ObjectNode nodesSummary = Json.obj();
        nodesSummary.put("total", targetNodes.size());
        nodesSummary.put("added", nodesAdded.size());
        nodesSummary.put("changed", nodesChanged.size());
        nodesSummary.put("removed", nodesRemoved.size());
        nodesSummary.put("unchanged", nodesUnchanged.size());
        nodesSummary.put("idDrifted", driftCount);
        // 变更率只作展示，不参与任何自动决策（用户显式选择模式，系统不擅自切换）
        Json.putNumber(nodesSummary, "changeRate", targetNodes.isEmpty() ? 0d
                : (double) (nodesAdded.size() + nodesChanged.size() + nodesRemoved.size()) / targetNodes.size());
        // 漂移率比 changeRate 更能说明「这次增量安不安全」
        Json.putNumber(nodesSummary, "idDriftRate", targetNodeKeys.isEmpty() ? 0d
                : (double) driftCount / targetNodeKeys.size());

        ObjectNode edgesSummary = Json.obj();
        edgesSummary.put("total", targetEdges.size());
        edgesSummary.put("added", edgesAdded.size());
        edgesSummary.put("changed", edgesChanged.size());
        edgesSummary.put("removed", edgesRemoved.size());
        edgesSummary.put("unchanged", edgesUnchanged.size());

        // needEmbedding 只统计「必须调用 embedding」的部分：新增 + 改文案；
        // metaChanged 复用已有向量，只补写标量（Milvus 对账阶段处理）
        int needEmbedding = vectorsAdded.size() + vectorsTextChanged.size();
        ObjectNode vectorsSummary = Json.obj();
        vectorsSummary.put("total", targetMat.size());
        vectorsSummary.put("added", vectorsAdded.size());
        vectorsSummary.put("changed", vectorsChanged.size());
        vectorsSummary.put("textChanged", vectorsTextChanged.size());
        vectorsSummary.put("metaChanged", vectorsMetaChanged.size());
        vectorsSummary.put("removed", vectorsRemoved.size());
        vectorsSummary.put("unchanged", vectorsUnchanged.size());
        vectorsSummary.put("pending", vectorsPending.size());
        // rewriteAll / rewriteReason 由编排层按部署清单指纹覆写：
        //   manifest_missing / manifest_invalid / embedding_changed / baseline_untrusted
        vectorsSummary.put("rewriteAll", false);
        vectorsSummary.putNull("rewriteReason");
        vectorsSummary.put("needEmbedding", needEmbedding);
        Json.putNumber(vectorsSummary, "changeRate",
                targetMat.isEmpty() ? 0d : (double) needEmbedding / targetMat.size());

        ObjectNode summary = Json.obj();
        summary.set("nodes", nodesSummary);
        summary.set("edges", edgesSummary);
        summary.set("vectors", vectorsSummary);

        ObjectNode result = Json.obj();
        result.set("nodes", group(nodesAdded, nodesChanged, nodesRemoved, nodesUnchanged));
        ObjectNode edges = group(edgesAdded, edgesChanged, edgesRemoved, edgesUnchanged);
        edges.set("keyByCypher", buildEdgeKeysByCypher(edgesAdded, edgesChanged, edgesUnchanged, edgesRemoved,
                targetEdges, baseEdges, opts.cypherIdByDocId(), docIdToNodeKey,
                opts.cypherIdByBaseDocId(), baseKeyToDocId));
        result.set("edges", edges);
        ObjectNode vectors = group(vectorsAdded, vectorsChanged, vectorsRemoved, vectorsUnchanged);
        ArrayNode textChanged = Json.arr();
        vectorsTextChanged.forEach(textChanged::add);
        ArrayNode metaChanged = Json.arr();
        vectorsMetaChanged.forEach(metaChanged::add);
        // 键序即 Node 的对象字面量序：added, changed, textChanged, metaChanged, removed, unchanged,
        // pendingKeys, rewriteAll, rewriteReason（group 产出的是 added/changed/removed/unchanged，需重排）
        ObjectNode vectorsOut = Json.obj();
        vectorsOut.set("added", vectors.get("added"));
        vectorsOut.set("changed", vectors.get("changed"));
        vectorsOut.set("textChanged", textChanged);
        vectorsOut.set("metaChanged", metaChanged);
        vectorsOut.set("removed", vectors.get("removed"));
        vectorsOut.set("unchanged", vectors.get("unchanged"));
        // 后端统一写入口径：数组（JSON 安全），后端自行转 Set；rewriteAll=true 时后端忽略本字段
        ArrayNode pendingKeys = Json.arr();
        vectorsPending.forEach(pendingKeys::add);
        vectorsOut.set("pendingKeys", pendingKeys);
        vectorsOut.put("rewriteAll", false);
        vectorsOut.putNull("rewriteReason");
        result.set("vectors", vectorsOut);
        result.set("nodeIdDrift", nodeIdDrift);
        result.set("summary", summary);
        return result;
    }

    /**
     * 把「节点业务键口径」的边键翻译成顶点 id（cypherId）口径，供后端过滤写入 / 删除。
     *
     * <p>diff 里的键是文档 id 口径，而写入行里的 outV/inV 是顶点 id 口径，两者对不上；
     * 后端（Neo4j / HugeGraph）在增量模式下直接消费本结果。未传映射时
     * {@code available=false}，调用方据此走「保守全写」，不会因口径缺失丢边。
     * 任一端点映射不到时跳过该边（宁可多写，不可漏写）。
     *
     * <p>目标边与基线边的端点形态不同，必须分开翻译：
     * <ul>
     *   <li>目标边：端点是文档 docNodeId → 走目标 {@code cypherIdByDocId}；</li>
     *   <li>基线边（服务器还原）：端点已是业务键（func_id / docNodeId）→ 先用
     *       {@code baseKeyToDocId} 反向找回基线 docNodeId，再走 {@code cypherIdByBaseDocId}。
     *       少了这层反向映射，removed 边几乎全部翻译失败，旧边永远删不掉
     *       （Node 侧实测 v3→v4 应删 1307 条，实际只能翻译 523 条）。</li>
     * </ul>
     *
     * @param cypherIdByBaseDocId 基线 docNodeId → 顶点 id（服务器基线必备）；空则 removed 退回目标映射
     * @param baseKeyToDocId      基线业务键 → 基线 docNodeId
     */
    private static ObjectNode buildEdgeKeysByCypher(List<String> added, List<String> changed,
                                                    List<String> unchanged, List<String> removed,
                                                    List<JsonNode> targetEdges, List<JsonNode> baseEdges,
                                                    Map<String, String> cypherIdByDocId,
                                                    Map<String, String> docIdToNodeKey,
                                                    Map<String, String> cypherIdByBaseDocId,
                                                    Map<String, String> baseKeyToDocId) {
        Map<String, String> map = cypherIdByDocId == null ? Map.of() : cypherIdByDocId;
        ObjectNode out = Json.obj();
        if (map.isEmpty()) {
            // 键序与 JS 的不可用分支保持一致：available, added, changed, removed, unchanged
            out.put("available", false);
            out.set("added", toArray(List.of()));
            out.set("changed", toArray(List.of()));
            out.set("removed", toArray(List.of()));
            out.set("unchanged", toArray(List.of()));
            return out;
        }
        java.util.function.Function<String, String> endKey =
                id -> docIdToNodeKey.getOrDefault(id == null ? "" : id, id == null ? "" : id);
        Map<String, String> baseMap = cypherIdByBaseDocId == null ? Map.of() : cypherIdByBaseDocId;
        Map<String, String> baseKeys = baseKeyToDocId == null ? Map.of() : baseKeyToDocId;
        // 未传基线映射时退回目标映射（兼容只给 cypherIdByDocId 的老调用方/测试）
        Map<String, String> removedMap = baseMap.isEmpty() ? map : baseMap;
        Map<String, String> removedKeyToDocId = baseMap.isEmpty() ? Map.of() : baseKeys;
        out.put("available", true);
        out.set("added", toCypherKeys(targetEdges, added, map, Map.of(), endKey));
        out.set("changed", toCypherKeys(targetEdges, changed, map, Map.of(), endKey));
        out.set("unchanged", toCypherKeys(targetEdges, unchanged, map, Map.of(), endKey));
        out.set("removed", toCypherKeys(baseEdges, removed, removedMap, removedKeyToDocId, endKey));
        return out;
    }

    /**
     * 用文档里的原始边对象重建键，避免再去解析 {@code "type|src|dst"}（节点 id 本身可能含 '|'）。
     *
     * @param keyToDocId 非空时端点先按「业务键 → docId」反查（基线边专用），查不到就用端点原值
     */
    private static ArrayNode toCypherKeys(List<JsonNode> edges, List<String> wantedKeys,
                                          Map<String, String> idMap, Map<String, String> keyToDocId,
                                          java.util.function.Function<String, String> endKey) {
        Set<String> want = new LinkedHashSet<>(wantedKeys);
        List<String> keys = new ArrayList<>();
        for (JsonNode edge : edges) {
            if (!want.contains(edgeKey(edge, endKey))) {
                continue;
            }
            String source = idMap.get(JsonValues.jsString(endpointDocId(edge.get("source"), keyToDocId)));
            String target = idMap.get(JsonValues.jsString(endpointDocId(edge.get("target"), keyToDocId)));
            // JS: if (!src || !dst) continue —— 空串同样算映射不到
            if (source == null || source.isEmpty() || target == null || target.isEmpty()) {
                continue;
            }
            keys.add(JsonValues.jsString(edge.get("type")) + "|" + source + "|" + target);
        }
        return toArray(keys);
    }

    /** {@code keyToDocId.size ? (keyToDocId.get(String(x)) || x) : x}：反查失败保留端点原值。 */
    private static JsonNode endpointDocId(JsonNode endpoint, Map<String, String> keyToDocId) {
        if (keyToDocId.isEmpty()) {
            return endpoint;
        }
        String mapped = keyToDocId.get(JsonValues.jsString(endpoint));
        return mapped == null || mapped.isEmpty() ? endpoint : com.fasterxml.jackson.databind.node.TextNode.valueOf(mapped);
    }

    private static void rememberKeys(Map<String, String> docIdToNodeKey, List<JsonNode> nodes) {
        for (JsonNode node : nodes) {
            String nodeKeyValue = nodeKey(node);
            if (!nodeKeyValue.isEmpty() && JsonValues.text(node.get("id"))) {
                docIdToNodeKey.put(JsonValues.asText(node.get("id")), nodeKeyValue);
            }
        }
    }

    private static ObjectNode group(List<String> added, List<String> changed, List<String> removed,
                                    List<String> unchanged) {
        ObjectNode node = Json.obj();
        node.set("added", toArray(added));
        node.set("changed", toArray(changed));
        node.set("removed", toArray(removed));
        node.set("unchanged", toArray(unchanged));
        return node;
    }

    private static ArrayNode toArray(List<String> values) {
        ArrayNode array = Json.arr();
        values.forEach(array::add);
        return array;
    }

    /** 预测增量相对全量能省下什么，供前端展示（纯文本，不含可靠性承诺）。 */
    public static List<String> describeImpact(JsonNode summary) {
        JsonNode vectors = summary.path("vectors");
        JsonNode nodes = summary.path("nodes");
        List<String> lines = new ArrayList<>();
        // 漂移提示要独立于「有没有内容变更」：两者可以同时为真。
        // 内容一模一样但节点在层级间移动过时，early-return 会说「无需同步」，
        // 而实际上库里的旧顶点还等着被清，是最危险的一种静默。
        int drifted = nodes.path("idDrifted").asInt(0);
        String driftLine = drifted > 0
                ? "⚠ 有 " + drifted + " 个节点顶点 id 漂移（占 "
                        + percent(nodes.path("idDriftRate").asDouble(0)) + "%）"
                        + "——通常是节点在层级间移动（如分类改叶子）。增量会删除旧顶点再重建；"
                        + "若比例很高，建议改用全量同步以彻底对齐。"
                : null;
        if (JsonValues.truthy(vectors.get("rewriteAll"))) {
            lines.add("向量全量重写 " + vectors.path("total").asInt(0) + " 条："
                    + rewriteReasonText(vectors.get("rewriteReason")));
            lines.add("节点：新增 " + nodes.path("added").asInt(0) + " · 变更 " + nodes.path("changed").asInt(0)
                    + " · 删除 " + nodes.path("removed").asInt(0) + "（共 " + nodes.path("total").asInt(0) + "）");
            if (driftLine != null) {
                lines.add(driftLine);
            }
            return lines;
        }
        boolean noChange = nodes.path("added").asInt(0) == 0 && nodes.path("changed").asInt(0) == 0
                && nodes.path("removed").asInt(0) == 0 && vectors.path("added").asInt(0) == 0
                && vectors.path("changed").asInt(0) == 0 && vectors.path("removed").asInt(0) == 0;
        if (noChange) {
            lines.add(driftLine == null ? "与已部署版本完全一致，无需同步" : driftLine);
            return lines;
        }
        lines.add("节点：新增 " + nodes.path("added").asInt(0) + " · 变更 " + nodes.path("changed").asInt(0)
                + " · 删除 " + nodes.path("removed").asInt(0) + "（共 " + nodes.path("total").asInt(0) + "）");
        lines.add("向量：新增 " + vectors.path("added").asInt(0)
                + " · 改文案 " + vectors.path("textChanged").asInt(0)
                + " · 改元数据 " + vectors.path("metaChanged").asInt(0)
                + " · 删除 " + vectors.path("removed").asInt(0)
                + "（共 " + vectors.path("total").asInt(0) + "）");
        int needEmbedding = vectors.path("needEmbedding").asInt(0);
        if (needEmbedding == 0) {
            lines.add("向量全部可复用，无需调用 embedding");
        } else {
            lines.add("需重新向量化 " + needEmbedding + " 条（占 "
                    + percent(vectors.path("changeRate").asDouble(0)) + "%）");
        }
        if (driftLine != null) {
            lines.add(driftLine);
        }
        return lines;
    }

    /**
     * 后端统一写入口径：返回待写 materialKey 集合；null 表示全量写。
     *
     * <p>{@code rewriteAll} 优先；旧 diff 对象缺 {@code pendingKeys} 时回退 {@code added ∪ changed}。
     */
    public static Set<String> pendingVectorKeys(JsonNode diff) {
        if (!JsonValues.truthy(diff) || !JsonValues.truthy(diff.get("vectors"))) {
            return null;
        }
        JsonNode vectors = diff.get("vectors");
        if (JsonValues.truthy(vectors.get("rewriteAll"))) {
            return null;
        }
        Set<String> keys = new LinkedHashSet<>();
        if (JsonValues.isArray(vectors.get("pendingKeys"))) {
            vectors.get("pendingKeys").forEach(key -> keys.add(JsonValues.jsString(key)));
            return keys;
        }
        if (JsonValues.isArray(vectors.get("added"))) {
            vectors.get("added").forEach(key -> keys.add(JsonValues.jsString(key)));
        }
        if (JsonValues.isArray(vectors.get("changed"))) {
            vectors.get("changed").forEach(key -> keys.add(JsonValues.jsString(key)));
        }
        return keys;
    }

    /**
     * 需要重新调用 embedding 的 materialKey 集合；null 表示全量。
     *
     * <p>与 {@link #pendingVectorKeys} 的区别：{@code metaChanged} 只改标量、复用已有向量，
     * 不进入本集合（由对账阶段补写标量）。{@code rewriteAll} 优先；旧 diff 缺
     * {@code added}/{@code textChanged} 时回退 {@code pendingVectorKeys}。
     */
    public static Set<String> needEmbeddingKeys(JsonNode diff) {
        if (!JsonValues.truthy(diff) || !JsonValues.truthy(diff.get("vectors"))) {
            return null;
        }
        JsonNode vectors = diff.get("vectors");
        if (JsonValues.truthy(vectors.get("rewriteAll"))) {
            return null;
        }
        if (!JsonValues.isArray(vectors.get("added")) && !JsonValues.isArray(vectors.get("textChanged"))) {
            return pendingVectorKeys(diff);
        }
        Set<String> keys = new LinkedHashSet<>();
        if (JsonValues.isArray(vectors.get("added"))) {
            vectors.get("added").forEach(key -> keys.add(JsonValues.jsString(key)));
        }
        if (JsonValues.isArray(vectors.get("textChanged"))) {
            vectors.get("textChanged").forEach(key -> keys.add(JsonValues.jsString(key)));
        }
        return keys;
    }

    /**
     * 把编排层的向量写入决策写回 diff（{@code diff.vectors} 与 {@code diff.summary.vectors}
     * 两份视图必须同步）。决策来源见 {@code DeployManifest.decideVectorRewrite} 与基线门禁。
     */
    public static JsonNode applyVectorRewrite(JsonNode diff, DeployManifest.Decision decision) {
        if (!JsonValues.truthy(diff) || !JsonValues.truthy(diff.get("vectors"))) {
            return diff;
        }
        boolean rewriteAll = decision != null && decision.rewriteAll();
        String reason = decision == null || decision.reason() == null || decision.reason().isEmpty()
                ? null : decision.reason();
        applyRewrite((ObjectNode) diff.get("vectors"), rewriteAll, reason);
        if (JsonValues.truthy(diff.path("summary").get("vectors"))) {
            applyRewrite((ObjectNode) diff.path("summary").get("vectors"), rewriteAll, reason);
        }
        return diff;
    }

    private static void applyRewrite(ObjectNode target, boolean rewriteAll, String reason) {
        target.put("rewriteAll", rewriteAll);
        if (reason == null) {
            target.putNull("rewriteReason");
        } else {
            target.put("rewriteReason", reason);
        }
    }

    /**
     * 整表重写原因的用户可读文案。
     *
     * <p>Node 的 {@code REWRITE_REASON_TEXT[reason] || reason || '确定性重建'}：查不到就用原因码本身，
     * 连原因码都没有才回落「确定性重建」。
     */
    public static final Map<String, String> REWRITE_REASON_TEXT = Map.of(
            "manifest_missing", "缺少部署清单，无法证明库内向量由当前模型生成",
            "manifest_invalid", "部署清单不可用，无法证明库内向量由当前模型生成",
            "embedding_changed", "向量化模型/维度/端点已变化，旧向量不可比",
            "baseline_untrusted", "基线数量与上次成功部署不符，增量结论不可信");

    private static String rewriteReasonText(JsonNode reason) {
        if (reason == null || reason.isMissingNode() || reason.isNull()) {
            return "确定性重建";
        }
        String code = JsonValues.jsString(reason);
        String text = REWRITE_REASON_TEXT.get(code);
        if (text != null && !text.isEmpty()) {
            return text;
        }
        return code.isEmpty() ? "确定性重建" : code;
    }

    /** 对应 JS 的 {@code (x * 100).toFixed(1)}。 */
    private static String percent(double ratio) {
        return String.format(java.util.Locale.ROOT, "%.1f", ratio * 100);
    }

    private static List<JsonNode> items(JsonNode document, String field) {
        List<JsonNode> list = new ArrayList<>();
        JsonNode array = document == null ? null : document.get(field);
        if (JsonValues.isArray(array)) {
            array.forEach(list::add);
        }
        return list;
    }
}
