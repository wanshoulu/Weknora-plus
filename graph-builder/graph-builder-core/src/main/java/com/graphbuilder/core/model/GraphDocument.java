package com.graphbuilder.core.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;

import java.util.ArrayList;
import java.util.List;

/**
 * 图谱文档（草稿 / 已发布版本 / starter_graph）的视图对象。
 *
 * <p>文档结构（与 Node 侧逐字段一致）：
 * <pre>
 * {
 *   "document_id": "...", "document_version": "1.0.0",
 *   "template_ref": { "template_id": "...", "template_version": "..." },
 *   "metadata": { "name", "status", "updated_at", "published_at", "publish_note",
 *                 "sourceDigest", "review_log": [...] },
 *   "nodes": [ { "id", "type", "properties", "position", "review_status" } ],
 *   "edges": [ { "id", "type", "source", "target", "properties" } ]
 * }
 * </pre>
 */
public final class GraphDocument {

    private final ObjectNode raw;

    private GraphDocument(ObjectNode raw) {
        this.raw = raw;
    }

    public static GraphDocument wrap(ObjectNode raw) {
        return new GraphDocument(raw == null ? Json.obj() : raw);
    }

    public static GraphDocument wrap(JsonNode node) {
        ObjectNode object = JsonValues.asObject(node);
        if (object == null) {
            throw new IllegalArgumentException("图谱文档必须是 JSON 对象");
        }
        return new GraphDocument(object);
    }

    public static GraphDocument parse(String text) {
        return wrap(Json.read(text));
    }

    public static GraphDocument empty() {
        ObjectNode node = Json.obj();
        node.set("nodes", Json.arr());
        node.set("edges", Json.arr());
        return new GraphDocument(node);
    }

    public ObjectNode raw() {
        return raw;
    }

    public List<GraphNode> nodes() {
        List<GraphNode> result = new ArrayList<>();
        for (JsonNode item : raw.path("nodes")) {
            GraphNode node = GraphNode.of(item);
            if (node != null) {
                result.add(node);
            }
        }
        return result;
    }

    public List<GraphEdge> edges() {
        List<GraphEdge> result = new ArrayList<>();
        for (JsonNode item : raw.path("edges")) {
            GraphEdge edge = GraphEdge.of(item);
            if (edge != null) {
                result.add(edge);
            }
        }
        return result;
    }

    public int nodeCount() {
        return raw.path("nodes").isArray() ? raw.path("nodes").size() : 0;
    }

    public int edgeCount() {
        return raw.path("edges").isArray() ? raw.path("edges").size() : 0;
    }

    public ObjectNode metadata() {
        return JsonValues.objectField(raw, "metadata", true);
    }

    public ObjectNode templateRef() {
        return JsonValues.asObject(raw.get("template_ref"));
    }

    public String documentId() {
        return JsonValues.trimmedField(raw, "document_id");
    }

    public GraphDocument deepCopy() {
        return new GraphDocument(raw.deepCopy());
    }

    public String toJson() {
        return Json.writePretty(raw);
    }
}
