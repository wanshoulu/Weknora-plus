package com.graphbuilder.core.query;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.ErrorCodes;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 已发布版本的内容级查询：实体检索 + 类型分布 + 单实体详情。
 *
 * <p>移植自 {@code routes/org-graph.js} 里 {@code GET /assets/:id/content} 与
 * {@code GET /assets/:id/entities/:nodeId} 两段内联逻辑。纯函数：只吃已加载的版本文档，
 * 不触碰存储，因此放在零 Spring 依赖的 core 里。
 *
 * <p>下列 JS 口径必须逐条对齐，否则前端「图谱管理页」的检索与翻页会错位：
 * <ul>
 *   <li>{@code limit} 走 {@code parseInt(x, 10) || 50}，故 {@code limit=0} 与 {@code limit=abc}
 *       都回到 50，上限 200；{@code offset} 同理但下限 0；</li>
 *   <li>分页切片是 JS 的 {@code Array#slice}，负数 {@code end} 从尾部计数；</li>
 *   <li>关键字命中面是 {@code [id, name, title, label, description].filter(Boolean).join(' ')}
 *       的小写形式——字段缺失或为空串时**不参与拼接**，不会多出空格；</li>
 *   <li>{@code type} 过滤是 {@code n.type === type} 的严格比较，数字型 type 不等于同形字符串；</li>
 *   <li>输出节点的 {@code id / type / properties} 若在原节点上不存在，键**整个省略**
 *       （对应 {@code JSON.stringify} 丢 undefined），不是写成 null。</li>
 * </ul>
 *
 * <p>损坏文档（{@code nodes} 不是数组）按空集合处理，与既有读路径
 * （{@code status} / {@code load} / {@code listDraftHistory}）一致；Node 侧此路径抛 TypeError → 500。
 */
public final class ContentQuery {

    /** 关键字命中面：与 Node 侧硬编码的四个属性字段一致（外加节点 id）。 */
    private static final String[] SEARCH_FIELDS = {"name", "title", "label", "description"};

    private static final int DEFAULT_LIMIT = 50;
    private static final int MAX_LIMIT = 200;

    private ContentQuery() {
    }

    /** 查询参数原样透传（{@code null} 表示参数缺失），JS 的解析口径在方法内落地。 */
    public record Options(String q, String type, String limit, String offset) {

        public static Options none() {
            return new Options(null, null, null, null);
        }
    }

    /** {@code GET /assets/:id/content}：类型分布（全量统计）+ 过滤 + 服务端分页。 */
    public static ObjectNode content(String assetId, String version, JsonNode document, Options options) {
        Options query = options == null ? Options.none() : options;
        String keyword = orEmpty(query.q()).trim().toLowerCase(Locale.ROOT);
        String type = orEmpty(query.type()).trim();
        int limit = Math.min(JsonValues.parseIntOr(orDefault(query.limit(), "50"), DEFAULT_LIMIT), MAX_LIMIT);
        int offset = Math.max(JsonValues.parseIntOr(orDefault(query.offset(), "0"), 0), 0);

        List<JsonNode> nodes = items(document == null ? null : document.get("nodes"));
        ObjectNode typeCounts = Json.obj();
        for (JsonNode node : nodes) {
            String key = JsonValues.jsString(node.get("type"));
            typeCounts.put(key, typeCounts.path(key).asInt(0) + 1);
        }

        List<JsonNode> matched = new ArrayList<>();
        for (JsonNode node : nodes) {
            if (!type.isEmpty() && !typeMatches(node.get("type"), type)) {
                continue;
            }
            if (!keyword.isEmpty() && !haystack(node).contains(keyword)) {
                continue;
            }
            matched.add(node);
        }

        ArrayNode page = Json.arr();
        for (JsonNode node : slice(matched, offset, (long) offset + limit)) {
            ObjectNode item = Json.obj();
            setIfPresent(item, "id", node.get("id"));
            setIfPresent(item, "type", node.get("type"));
            setIfPresent(item, "properties", node.get("properties"));
            page.add(item);
        }

        ObjectNode result = Json.obj();
        result.put("assetId", assetId);
        result.put("version", version);
        result.put("total", nodes.size());
        result.put("matched", matched.size());
        result.set("typeCounts", typeCounts);
        result.set("nodes", page);
        result.put("offset", offset);
        result.put("limit", limit);
        return result;
    }

    /**
     * {@code GET /assets/:id/entities/:nodeId}：全量属性 + 关联边 + 邻居摘要。
     *
     * @param nodeId 已 URL 解码的实体 id（Node 侧 {@code decodeURIComponent(entityOp[2])}）
     */
    public static ObjectNode entity(String assetId, String version, JsonNode document, String nodeId) {
        List<JsonNode> nodes = items(document == null ? null : document.get("nodes"));
        JsonNode node = null;
        for (JsonNode candidate : nodes) {
            if (sameText(candidate.get("id"), nodeId)) {
                node = candidate;
                break;
            }
        }
        if (node == null) {
            throw new GraphBuilderException(ErrorCodes.ENTITY_NOT_FOUND, "实体不存在：" + nodeId, 404);
        }

        List<JsonNode> edges = new ArrayList<>();
        for (JsonNode edge : items(document.get("edges"))) {
            if (sameText(edge.get("source"), nodeId) || sameText(edge.get("target"), nodeId)) {
                edges.add(edge);
            }
        }

        Set<String> neighborIds = new LinkedHashSet<>();
        for (JsonNode edge : edges) {
            neighborIds.add(JsonValues.jsString(edge.get("source")));
            neighborIds.add(JsonValues.jsString(edge.get("target")));
        }
        neighborIds.remove(nodeId);

        ArrayNode neighbors = Json.arr();
        for (JsonNode candidate : nodes) {
            JsonNode id = candidate.get("id");
            if (id == null || !neighborIds.contains(JsonValues.jsString(id))) {
                continue;
            }
            ObjectNode item = Json.obj();
            setIfPresent(item, "id", id);
            setIfPresent(item, "type", candidate.get("type"));
            setIfPresent(item, "properties", candidate.get("properties"));
            neighbors.add(item);
        }

        ArrayNode edgeArray = Json.arr();
        edges.forEach(edgeArray::add);
        ObjectNode result = Json.obj();
        result.put("assetId", assetId);
        result.put("version", version);
        result.set("node", node);
        result.put("degree", edges.size());
        result.set("edges", edgeArray);
        result.set("neighbors", neighbors);
        return result;
    }

    /** {@code [n.id, props.name, props.title, props.label, props.description].filter(Boolean).join(' ')} 的小写形式。 */
    private static String haystack(JsonNode node) {
        JsonNode properties = node.get("properties");
        List<String> parts = new ArrayList<>();
        appendIfTruthy(parts, node.get("id"));
        for (String field : SEARCH_FIELDS) {
            appendIfTruthy(parts, JsonValues.isObject(properties) ? properties.get(field) : null);
        }
        return String.join(" ", parts).toLowerCase(Locale.ROOT);
    }

    private static void appendIfTruthy(List<String> parts, JsonNode value) {
        if (JsonValues.truthy(value)) {
            parts.add(JsonValues.jsString(value));
        }
    }

    /** JS: {@code n.type === expected}（{@code expected} 恒为字符串，故只有字符串型 type 可能相等）。 */
    private static boolean typeMatches(JsonNode nodeType, String expected) {
        return sameText(nodeType, expected);
    }

    /** JS: {@code value === text}，仅在 value 为字符串时可能成立。 */
    private static boolean sameText(JsonNode value, String text) {
        return value != null && value.isTextual() && value.textValue().equals(text);
    }

    /** JS: {@code array.slice(start, end)}——负数从尾部计数，两端收敛到 {@code [0, length]}。 */
    private static List<JsonNode> slice(List<JsonNode> items, long start, long end) {
        int length = items.size();
        int from = clamp(start, length);
        int to = clamp(end, length);
        return to <= from ? List.of() : items.subList(from, to);
    }

    private static int clamp(long index, int length) {
        long resolved = index < 0 ? Math.max(length + index, 0) : index;
        return (int) Math.min(Math.max(resolved, 0), length);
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

    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }

    /** JS: {@code searchParams.get(key) || fallback}（缺失与空串都落到 fallback）。 */
    private static String orDefault(String value, String fallback) {
        return value == null || value.isEmpty() ? fallback : value;
    }
}
