package com.graphbuilder.core.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.DoubleNode;
import com.fasterxml.jackson.databind.node.LongNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 图文档摘要算法，移植自 routes/org-graph.js 的
 * {@code canonicalGraphValue / graphDocumentDigest / draftContentDigest}。
 *
 * <p>摘要用于三处关键判定，算法一旦漂移就会误伤业务：
 * <ul>
 *   <li>草稿是否需要归档（内容相同则不归档）；</li>
 *   <li>「草稿内容是否已随 active 版本发布」（资产列表的 draftPublished）；</li>
 *   <li>暂存源模型与待保存文档是否匹配（决定源模型转正还是反推）。</li>
 * </ul>
 *
 * <p>与 JS 的对齐细节：{@code published_at / publish_note / updated_at / sourceDigest}
 * 在规范化时被剔除；键按字典序排序；整数值的浮点数（如 {@code 1.0}）按 JS {@code JSON.stringify}
 * 的行为输出为 {@code 1}，避免摘要与 Node 侧不一致。
 */
public final class GraphDigests {

    private static final Set<String> IGNORED_KEYS =
            Set.of("published_at", "publish_note", "updated_at", "sourceDigest");

    private static final Set<String> DRAFT_NODE_IGNORED = Set.of("position", "review_status", "provenance");
    private static final Set<String> DRAFT_EDGE_IGNORED = Set.of("review_status", "provenance");

    private GraphDigests() {
    }

    /** 规范化（键排序 + 剔除时间戳类字段），对应 canonicalGraphValue。 */
    public static JsonNode canonicalValue(JsonNode value) {
        if (value == null || value.isNull() || value.isMissingNode() || value.isValueNode()) {
            return normalizeScalar(value);
        }
        if (value.isArray()) {
            ArrayNode copy = Json.arr();
            for (JsonNode item : value) {
                copy.add(canonicalValue(item));
            }
            return copy;
        }
        Map<String, JsonNode> sorted = new TreeMap<>();
        for (Map.Entry<String, JsonNode> entry : iterable(value)) {
            if (IGNORED_KEYS.contains(entry.getKey())) {
                continue;
            }
            sorted.put(entry.getKey(), canonicalValue(entry.getValue()));
        }
        ObjectNode copy = Json.obj();
        sorted.forEach(copy::set);
        return copy;
    }

    private static Iterable<Map.Entry<String, JsonNode>> iterable(JsonNode value) {
        List<Map.Entry<String, JsonNode>> entries = new ArrayList<>();
        value.fields().forEachRemaining(entries::add);
        return entries;
    }

    /** JS 的 number 无整型/浮点之分，JSON.stringify(1.0) === "1"；此处对齐该行为。 */
    private static JsonNode normalizeScalar(JsonNode value) {
        if (value instanceof DoubleNode doubleNode) {
            double number = doubleNode.doubleValue();
            if (!Double.isNaN(number) && !Double.isInfinite(number)
                    && number == Math.rint(number) && Math.abs(number) < 9.0e15) {
                return LongNode.valueOf((long) number);
            }
        }
        return value == null ? null : value.deepCopy();
    }

    /** {@code 'sha256:' + sha256(JSON.stringify(canonicalGraphValue(document)))} */
    public static String documentDigest(JsonNode document) {
        String canonical = Json.write(canonicalValue(document));
        return "sha256:" + Json.sha256Hex(canonical);
    }

    public static String documentDigest(GraphDocument document) {
        return documentDigest(document.raw());
    }

    /**
     * 草稿内容摘要：剔除 metadata、节点 position/review_status/provenance、边 review_status/provenance。
     * 画布拖动、审核标记、时间戳都不改变源模型语义，不应让暂存源模型失效。
     */
    public static String draftContentDigest(JsonNode document) {
        ObjectNode copy = JsonValues.asObject(document);
        if (copy == null) {
            return documentDigest(Json.obj());
        }
        copy = copy.deepCopy();
        copy.remove("metadata");
        copy.set("nodes", stripElements(copy.get("nodes"), DRAFT_NODE_IGNORED));
        copy.set("edges", stripElements(copy.get("edges"), DRAFT_EDGE_IGNORED));
        return documentDigest(copy);
    }

    private static ArrayNode stripElements(JsonNode elements, Set<String> ignored) {
        ArrayNode result = Json.arr();
        if (!JsonValues.isArray(elements)) {
            return result;
        }
        for (JsonNode item : elements) {
            ObjectNode object = JsonValues.asObject(item);
            if (object == null) {
                result.add(item.deepCopy());
                continue;
            }
            ObjectNode stripped = object.deepCopy();
            List<String> keys = new ArrayList<>();
            stripped.fieldNames().forEachRemaining(keys::add);
            Collections.sort(keys);
            ObjectNode rebuilt = Json.obj();
            for (String key : keys) {
                if (ignored.contains(key)) {
                    continue;
                }
                rebuilt.set(key, stripped.get(key));
            }
            result.add(rebuilt);
        }
        return result;
    }

    /** 只比对 nodes/edges 的摘要（资产列表 draftPublished 判定用）。 */
    public static String contentOnlyDigest(JsonNode document) {
        ObjectNode wrapper = Json.obj();
        wrapper.set("nodes", document == null ? Json.arr() : document.path("nodes"));
        wrapper.set("edges", document == null ? Json.arr() : document.path("edges"));
        return documentDigest(wrapper);
    }
}
