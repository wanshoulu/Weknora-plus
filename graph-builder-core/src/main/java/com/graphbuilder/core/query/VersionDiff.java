package com.graphbuilder.core.query;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * 版本对比：两个已发布版本按节点 / 边 id 集合比对（发布评审用）。
 *
 * <p>移植自 {@code routes/org-graph.js} 里 {@code GET /assets/:id/diff} 的内联实现
 * （{@code normalizeNode / stableStringify / diffById / indexBy / nodeSummary / edgeSummary}）。
 *
 * <p>三处口径不能改：
 * <ul>
 *   <li>节点先剥掉布局态字段（{@code x / y / px / py / fixed / physics}）再比对——画布拖拽会把
 *       它们写进版本文件，不剥就会把「纯拖动」虚报成内容变更；**边不剥**，与 Node 一致；</li>
 *   <li>同 id 重复时后者覆盖前者的值、但保留首次出现的键位（{@code map[item.id] = item}），
 *       因此 added / removed / changed 的遍历顺序等于 to / from 文档里的首次出现顺序；</li>
 *   <li>变更判定用键排序后的规范化序列化。这里走 {@link Json#canonicalize} 而不是
 *       {@code SourceModel.stableStringify}：后者的数字经 Jackson 输出，{@code 1.0} 与 {@code 1}
 *       会得到不同串，而 JS 的 {@code JSON.stringify} 对两者都输出 {@code 1}。</li>
 * </ul>
 *
 * <p>损坏文档（{@code nodes} / {@code edges} 不是数组）按空集合处理，与 {@link ContentQuery} 同口径。
 */
public final class VersionDiff {

    /** 画布布局态：不参与内容比对。 */
    private static final Set<String> NODE_VOLATILE_KEYS = Set.of("x", "y", "px", "py", "fixed", "physics");

    private VersionDiff() {
    }

    /**
     * @param from  基准版本号（原样回显）
     * @param to    目标版本号（原样回显）
     * @param fromDocument 基准版本文档
     * @param toDocument   目标版本文档
     */
    public static ObjectNode diff(String assetId, String from, String to,
                                  JsonNode fromDocument, JsonNode toDocument) {
        List<JsonNode> fromNodes = items(fromDocument == null ? null : fromDocument.get("nodes"));
        List<JsonNode> toNodes = items(toDocument == null ? null : toDocument.get("nodes"));
        List<JsonNode> fromEdges = items(fromDocument == null ? null : fromDocument.get("edges"));
        List<JsonNode> toEdges = items(toDocument == null ? null : toDocument.get("edges"));

        ObjectNode nodeDiff = diffById(indexBy(fromNodes, true), indexBy(toNodes, true), VersionDiff::nodeSummary);
        ObjectNode edgeDiff = diffById(indexBy(fromEdges, false), indexBy(toEdges, false), VersionDiff::edgeSummary);

        ObjectNode summary = Json.obj();
        summary.set("nodes", counts(fromNodes.size(), toNodes.size(), nodeDiff));
        summary.set("edges", counts(fromEdges.size(), toEdges.size(), edgeDiff));

        ObjectNode result = Json.obj();
        result.put("assetId", assetId);
        result.put("from", from);
        result.put("to", to);
        result.set("summary", summary);
        result.set("nodes", nodeDiff);
        result.set("edges", edgeDiff);
        return result;
    }

    /** JS: {@code {from, to, added, removed, changed}}；from/to 是**去重前**的原始条数。 */
    private static ObjectNode counts(int from, int to, ObjectNode diff) {
        ObjectNode result = Json.obj();
        result.put("from", from);
        result.put("to", to);
        result.put("added", diff.path("added").size());
        result.put("removed", diff.path("removed").size());
        result.put("changed", diff.path("changed").size());
        return result;
    }

    private static ObjectNode diffById(Map<String, JsonNode> from, Map<String, JsonNode> to,
                                       Function<JsonNode, ObjectNode> summarize) {
        ArrayNode added = Json.arr();
        ArrayNode removed = Json.arr();
        ArrayNode changed = Json.arr();
        for (Map.Entry<String, JsonNode> entry : to.entrySet()) {
            JsonNode before = from.get(entry.getKey());
            if (before == null) {
                added.add(summarize.apply(entry.getValue()));
            } else if (!Json.canonicalize(before).equals(Json.canonicalize(entry.getValue()))) {
                changed.add(summarize.apply(entry.getValue()));
            }
        }
        for (Map.Entry<String, JsonNode> entry : from.entrySet()) {
            if (!to.containsKey(entry.getKey())) {
                removed.add(summarize.apply(entry.getValue()));
            }
        }
        ObjectNode result = Json.obj();
        result.set("added", added);
        result.set("removed", removed);
        result.set("changed", changed);
        return result;
    }

    /** JS: {@code arr.forEach(item => { map[item.id] = item })}——键序为首次出现序，值为最后一次。 */
    private static Map<String, JsonNode> indexBy(List<JsonNode> items, boolean stripVolatileKeys) {
        Map<String, JsonNode> index = new LinkedHashMap<>();
        for (JsonNode item : items) {
            index.put(JsonValues.jsString(item.get("id")),
                    stripVolatileKeys ? normalizeNode(item) : item);
        }
        return index;
    }

    /** JS: {@code normalizeNode}——剔除布局态字段，其余键原样保留。 */
    private static ObjectNode normalizeNode(JsonNode node) {
        ObjectNode copy = Json.obj();
        node.fields().forEachRemaining(field -> {
            if (!NODE_VOLATILE_KEYS.contains(field.getKey())) {
                copy.set(field.getKey(), field.getValue());
            }
        });
        return copy;
    }

    /** JS: {@code {id, type, name: properties.name || properties.title || ''}}。 */
    private static ObjectNode nodeSummary(JsonNode node) {
        ObjectNode summary = Json.obj();
        setIfPresent(summary, "id", node.get("id"));
        setIfPresent(summary, "type", node.get("type"));
        JsonNode properties = node.get("properties");
        JsonNode name = JsonValues.isObject(properties) ? properties.get("name") : null;
        JsonNode title = JsonValues.isObject(properties) ? properties.get("title") : null;
        if (JsonValues.truthy(name)) {
            summary.set("name", name);
        } else if (JsonValues.truthy(title)) {
            summary.set("name", title);
        } else {
            summary.put("name", "");
        }
        return summary;
    }

    /** JS: {@code {id, type, source, target}}。 */
    private static ObjectNode edgeSummary(JsonNode edge) {
        ObjectNode summary = Json.obj();
        setIfPresent(summary, "id", edge.get("id"));
        setIfPresent(summary, "type", edge.get("type"));
        setIfPresent(summary, "source", edge.get("source"));
        setIfPresent(summary, "target", edge.get("target"));
        return summary;
    }

    /** {@code JSON.stringify} 丢 undefined：键缺失时整个省略，null 则保留。 */
    private static void setIfPresent(ObjectNode target, String key, JsonNode value) {
        if (value != null && !value.isMissingNode()) {
            target.set(key, value);
        }
    }

    private static List<JsonNode> items(JsonNode array) {
        List<JsonNode> list = new ArrayList<>();
        if (JsonValues.isArray(array)) {
            array.forEach(list::add);
        }
        return list;
    }
}
