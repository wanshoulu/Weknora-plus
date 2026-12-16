package com.graphbuilder.core.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.JsonValues;

/** 图边的只读视图，语义与 {@link GraphNode} 一致。 */
public final class GraphEdge {

    private final ObjectNode raw;

    public GraphEdge(ObjectNode raw) {
        this.raw = raw;
    }

    public static GraphEdge of(JsonNode node) {
        return node instanceof ObjectNode object ? new GraphEdge(object) : null;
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

    public String source() {
        return JsonValues.trimmedField(raw, "source");
    }

    public String target() {
        return JsonValues.trimmedField(raw, "target");
    }

    public ObjectNode properties() {
        return JsonValues.asObject(raw.get("properties"));
    }
}
