package com.graphbuilder.core.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.graphbuilder.core.json.JsonValues;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * 图节点的只读视图，包装底层 {@link ObjectNode}。
 *
 * <p>刻意不做全字段 POJO 化：节点上存在大量编辑态字段
 * （{@code position / review_status / provenance / _inferred}）与模板自定义属性，
 * POJO 化会造成写回时字段丢失。视图 + 原始节点的组合既给 Java 调用方类型安全的常用字段，
 * 又保证 JSON 往返无损。
 */
public final class GraphNode {

    private final ObjectNode raw;

    public GraphNode(ObjectNode raw) {
        this.raw = raw;
    }

    public static GraphNode of(JsonNode node) {
        return node instanceof ObjectNode object ? new GraphNode(object) : null;
    }

    public ObjectNode raw() {
        return raw;
    }

    public String id() {
        return JsonValues.trimmedField(raw, "id");
    }

    public String type() {
        return JsonValues.trimmedField(raw, "type");
    }

    public ObjectNode properties() {
        return JsonValues.asObject(raw.get("properties"));
    }

    public JsonNode property(String key) {
        ObjectNode props = properties();
        return props == null ? null : props.get(key);
    }
}
