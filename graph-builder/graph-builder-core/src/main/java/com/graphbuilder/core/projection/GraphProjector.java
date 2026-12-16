package com.graphbuilder.core.projection;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.json.Timestamps;
import com.graphbuilder.core.source.SourceModel;
import com.graphbuilder.core.template.EdgeProperties;
import com.graphbuilder.core.text.JsCollations;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 确定性投影：SourceModel → GraphDocument。
 *
 * <p>GraphDocument 只承载语义投影 + 画布布局：全部语义字段来自 SourceModel（含
 * {@code derived.sceneType / relationMeta / capabilityMeta}）；布局（{@code node.position}）与
 * {@code review_status} 按 func_id / edge id 从上一版文档继承；投影是纯函数——同一模型 +
 * 同一模板 + 同一布局 → 同一语义结果。
 *
 * <p>{@link #semanticDigest} 同时供质量扫描报告标注「图谱语义指纹」。
 * ID 树建模本身在 {@link IdTreeMapper}；路径前缀建树（{@code buildDocumentFromPathTree}）
 * 属文档解析批次，尚未移植，见 docs/01-module-mapping.md。
 *
 * <p>排序口径说明：Node 侧用 {@code String#localeCompare}，此处必须用
 * {@link JsCollations#byRoot()} 而不是 {@code String#compareTo}。真实数据的节点 id 形如
 * {@code ROOT:6934105ad5} / {@code LEAF:b1b16491e4}（大写类型前缀 + 小写十六进制），
 * 码位序把所有大写排在小写之前，与 ICU 的字母序**顺序不同**；
 * {@link #semanticDigest} 先排序再 sha256，顺序一错摘要就与 Node 版不一致。
 * 详见 docs/03-parity-testing.md §3。
 */
public final class GraphProjector {

    private GraphProjector() {
    }

    /** 语义载荷：只保留 id/type/source/target/properties，并按 id 排序。 */
    public static ObjectNode semanticPayload(JsonNode document) {
        ObjectNode payload = Json.obj();
        payload.set("nodes", semanticNodes(document));
        payload.set("edges", semanticEdges(document));
        return payload;
    }

    private static ArrayNode semanticNodes(JsonNode document) {
        List<ObjectNode> nodes = new ArrayList<>();
        for (JsonNode node : items(document == null ? null : document.get("nodes"))) {
            ObjectNode item = Json.obj();
            item.set("id", node.get("id"));
            item.set("type", node.get("type"));
            item.set("properties", JsonValues.isObject(node.get("properties")) ? node.get("properties") : Json.obj());
            nodes.add(item);
        }
        nodes.sort(Comparator.comparing((ObjectNode item) -> JsonValues.asText(item.get("id")), JsCollations.byRoot()));
        ArrayNode result = Json.arr();
        nodes.forEach(result::add);
        return result;
    }

    private static ArrayNode semanticEdges(JsonNode document) {
        List<ObjectNode> edges = new ArrayList<>();
        for (JsonNode edge : items(document == null ? null : document.get("edges"))) {
            ObjectNode item = Json.obj();
            item.set("id", edge.get("id"));
            item.set("type", edge.get("type"));
            item.set("source", edge.get("source"));
            item.set("target", edge.get("target"));
            item.set("properties", JsonValues.isObject(edge.get("properties")) ? edge.get("properties") : Json.obj());
            edges.add(item);
        }
        edges.sort(Comparator.comparing((ObjectNode item) -> JsonValues.asText(item.get("id")), JsCollations.byRoot()));
        ArrayNode result = Json.arr();
        edges.forEach(result::add);
        return result;
    }

    /** {@code sha256(stableStringify(semanticPayload(document)))} */
    public static String semanticDigest(JsonNode document) {
        return "sha256:" + Json.sha256Hex(stableStringify(semanticPayload(document)));
    }

    public static String stableStringify(JsonNode value) {
        return Json.write(SourceModel.stableValue(value));
    }


    /**
     * SourceModel → GraphDocument 的确定性投影（对应 {@code graph-projector.project}）。
     *
     * @param options {@code {template, previousDocument, fileName, sheetName, generatedAt}}，可为 null
     * @return {@code {document, stats, warnings, sourceDigest, semanticDigest}}；
     *         源模型没有可渲染行或投影未产出节点时 {@code document} 为 {@code null}，
     *         {@code stats} 退化成 {@code {error: 'SOURCE_MODEL_EMPTY'}} 或映射器给的 stats
     */
    public static ObjectNode project(JsonNode model, JsonNode options) {
        JsonNode opts = JsonValues.orObject(options);
        ObjectNode normalized = SourceModel.normalize(model);
        ObjectNode prepared = SourceModel.toRows(normalized);
        if (prepared.get("rows").size() == 0) {
            return failure("SOURCE_MODEL_EMPTY", null, "源模型没有可建图的有效行");
        }
        JsonNode sourceFile = normalized.get("sourceFile");
        ObjectNode mapperOptions = Json.obj();
        mapperOptions.set("rows", prepared.get("rows"));
        mapperOptions.set("columns", prepared.get("columns"));
        mapperOptions.set("template", JsonValues.truthy(opts.get("template")) ? opts.get("template") : NullNode.getInstance());
        mapperOptions.put("fileName", firstTruthyText("source-model", opts.get("fileName"),
                sourceFile == null ? null : sourceFile.get("name")));
        mapperOptions.put("sheetName", firstTruthyText("", opts.get("sheetName"),
                sourceFile == null ? null : sourceFile.get("sheet")));
        ObjectNode built = IdTreeMapper.buildDocumentFromIdTree(mapperOptions);
        JsonNode builtDocument = built.get("document");
        if (builtDocument == null || builtDocument.isNull()
                || !JsonValues.isArray(builtDocument.get("nodes"))
                || builtDocument.get("nodes").size() == 0) {
            JsonNode stats = JsonValues.truthy(built.get("stats")) ? built.get("stats") : null;
            return failure("PROJECTION_FAILED", stats, "投影未产出节点");
        }

        ObjectNode document = (ObjectNode) builtDocument;
        Map<String, Map<String, EdgeProperties.FieldDefinition>> fieldIndex =
                EdgeProperties.buildFieldIndex(opts.get("template"));
        applyDerivedScenes(document, normalized);
        applyDerivedRelations(document, normalized, fieldIndex);
        applyCapabilityMeta(document, normalized);
        JsonNode previousDocument = JsonValues.truthy(opts.get("previousDocument"))
                ? opts.get("previousDocument") : null;
        preserveLayoutAndReview(document, previousDocument);

        String generatedAt = firstTruthyText(Timestamps.now(), opts.get("generatedAt"),
                sourceFile == null ? null : sourceFile.get("importedAt"));
        for (JsonNode node : array(document.get("nodes"))) {
            stampProvenance(node, generatedAt);
        }
        for (JsonNode edge : array(document.get("edges"))) {
            stampProvenance(edge, generatedAt);
        }

        JsonNode previousMeta = previousDocument == null ? null : previousDocument.get("metadata");
        ObjectNode metadata = Json.obj();
        if (JsonValues.isObject(previousMeta)) {
            previousMeta.fields().forEachRemaining(entry -> metadata.set(entry.getKey(), entry.getValue().deepCopy()));
        }
        JsonNode builtMeta = document.get("metadata");
        if (JsonValues.isObject(builtMeta)) {
            builtMeta.fields().forEachRemaining(entry -> metadata.set(entry.getKey(), entry.getValue().deepCopy()));
        }
        metadata.put("source", "tabular:source-model");
        metadata.put("sourceFileName", firstTruthyText("", sourceFile == null ? null : sourceFile.get("name"),
                previousMeta == null ? null : previousMeta.get("sourceFileName")));
        metadata.put("sheetName", firstTruthyText("", sourceFile == null ? null : sourceFile.get("sheet"),
                previousMeta == null ? null : previousMeta.get("sheetName")));
        metadata.put("sourceDigest", JsonValues.asText(normalized.get("canonicalDigest")));
        metadata.set("sourceOrigin", normalized.get("origin"));
        metadata.put("sourceRows", normalized.get("rows").size());
        metadata.put("generated_at", generatedAt);
        metadata.put("status", firstTruthyText("draft", previousMeta == null ? null : previousMeta.get("status")));
        document.set("metadata", metadata);
        if (previousDocument != null && JsonValues.truthy(previousDocument.get("document_id"))) {
            document.set("document_id", previousDocument.get("document_id").deepCopy());
        }

        ArrayNode warnings = Json.arr();
        List<String> excludedStatuses = new ArrayList<>();
        int excluded = 0;
        for (JsonNode row : array(normalized.get("rows"))) {
            if (SourceModel.isRenderable(row)) {
                continue;
            }
            excluded += 1;
            String status = JsonValues.asText(row.get("rowStatus"));
            if (!excludedStatuses.contains(status)) {
                excludedStatuses.add(status);
            }
        }
        if (excluded > 0) {
            warnings.add("有 " + excluded + " 行未参与投影（" + String.join("/", excludedStatuses) + "）");
        }

        ObjectNode stats = Json.obj();
        if (JsonValues.isObject(built.get("stats"))) {
            built.get("stats").fields().forEachRemaining(entry -> stats.set(entry.getKey(), entry.getValue().deepCopy()));
        }
        stats.put("sourceRows", normalized.get("rows").size());
        stats.put("renderableRows", prepared.get("rows").size());
        stats.put("excludedRows", excluded);

        ObjectNode result = Json.obj();
        result.set("document", document);
        result.set("stats", stats);
        result.set("warnings", warnings);
        result.put("sourceDigest", JsonValues.asText(normalized.get("canonicalDigest")));
        result.put("semanticDigest", semanticDigest(document));
        return result;
    }

    private static ObjectNode failure(String error, JsonNode stats, String warning) {
        ObjectNode result = Json.obj();
        result.putNull("document");
        if (stats != null) {
            result.set("stats", stats.deepCopy());
        } else {
            ObjectNode failure = Json.obj();
            failure.put("error", error);
            result.set("stats", failure);
        }
        ArrayNode warnings = Json.arr();
        warnings.add(warning);
        result.set("warnings", warnings);
        return result;
    }

    private static void stampProvenance(JsonNode item, String generatedAt) {
        if (!JsonValues.isObject(item)) {
            return;
        }
        ObjectNode provenance = JsonValues.objectField((ObjectNode) item, "provenance", true);
        provenance.put("generatedAt", generatedAt);
    }

    /**
     * 把 {@code derived.sceneType} 覆盖回场景块：{@code scene_type} 与
     * {@code semantic_definition.intentType} 一起改，并摘掉 {@code _inferred} 里的
     * {@code scene_type} 标记（人工/LLM 覆盖后它不再是规则推断值；标记清空则整个键删除）。
     */
    private static void applyDerivedScenes(ObjectNode document, JsonNode model) {
        JsonNode sceneTypes = model.path("derived").get("sceneType");
        if (!JsonValues.isObject(sceneTypes)) {
            sceneTypes = Json.obj();
        }
        for (JsonNode raw : array(document.get("nodes"))) {
            if (!JsonValues.isObject(raw)) {
                continue;
            }
            ObjectNode node = (ObjectNode) raw;
            String funcId = funcIdOf(node);
            JsonNode meta = funcId.isEmpty() ? null : sceneTypes.get(funcId);
            if (meta == null || !JsonValues.truthy(meta.get("value"))) {
                continue;
            }
            List<JsonNode> scenes = parseScenes(node);
            if (scenes.isEmpty()) {
                continue;
            }
            String value = JsonValues.asText(meta.get("value"));
            for (JsonNode entry : scenes) {
                if (!JsonValues.isObject(entry)) {
                    continue;
                }
                ObjectNode scene = (ObjectNode) entry;
                scene.put("scene_type", value);
                ObjectNode semantic = JsonValues.objectField(scene, "semantic_definition", true);
                semantic.put("intentType", value);
                JsonNode inferred = scene.get("_inferred");
                if (JsonValues.isArray(inferred)) {
                    ArrayNode kept = Json.arr();
                    for (JsonNode key : inferred) {
                        if (!"scene_type".equals(JsonValues.asText(key))) {
                            kept.add(key);
                        }
                    }
                    if (kept.size() == 0) {
                        scene.remove("_inferred");
                    } else {
                        scene.set("_inferred", kept);
                    }
                }
            }
            ObjectNode properties = JsonValues.objectField(node, "properties", true);
            ArrayNode rewritten = Json.arr();
            scenes.forEach(rewritten::add);
            properties.put("scenes", Json.write(rewritten));
        }
    }

    /**
     * 把 {@code derived.relationMeta} 的易混淆说明落到关系边上。
     *
     * <p>裁剪口径由 edge-properties 统一决定：same_as 语义是「同一功能」，不携带任何属性
     * （清空而非合并，防止上游脏数据残留）；confusable_with 只保留模板声明的字段。
     * 说明来源有两个，同一端点对并存时以「边自身的 confusable_note」为优先（建图阶段已按
     * 源表说明列写入），其次才是 relationMeta（增强阶段或人工编辑写入）。
     */
    private static void applyDerivedRelations(ObjectNode document, JsonNode model,
                                              Map<String, Map<String, EdgeProperties.FieldDefinition>> fieldIndex) {
        JsonNode metaMap = model.path("derived").get("relationMeta");
        Map<String, String> funcIdByNodeId = new LinkedHashMap<>();
        for (JsonNode node : array(document.get("nodes"))) {
            funcIdByNodeId.put(JsonValues.jsString(node.get("id")), funcIdOf(node));
        }
        for (JsonNode raw : array(document.get("edges"))) {
            if (!JsonValues.isObject(raw)) {
                continue;
            }
            ObjectNode edge = (ObjectNode) raw;
            if (!EdgeProperties.acceptsProperties(edge.get("type"))) {
                if (JsonValues.isObject(edge.get("properties")) && edge.get("properties").size() > 0) {
                    edge.set("properties", Json.obj());
                }
                continue;
            }
            String from = funcIdByNodeId.get(JsonValues.jsString(edge.get("source")));
            String to = funcIdByNodeId.get(JsonValues.jsString(edge.get("target")));
            JsonNode meta = null;
            if (JsonValues.isObject(metaMap) && from != null && !from.isEmpty() && to != null && !to.isEmpty()) {
                meta = JsonValues.truthy(metaMap.get(from + ">" + to))
                        ? metaMap.get(from + ">" + to) : metaMap.get(to + ">" + from);
            }
            ObjectNode candidate = Json.obj();
            if (JsonValues.isObject(edge.get("properties"))) {
                edge.get("properties").fields()
                        .forEachRemaining(entry -> candidate.set(entry.getKey(), entry.getValue().deepCopy()));
            }
            // 边自身已带说明（建图阶段从源表说明列解析）→ 不覆盖；否则取 relationMeta 的 note
            if (JsonValues.jsText(candidate.get("confusable_note")).isEmpty() && meta != null) {
                String note = firstTruthyText("", meta.get("note"), meta.get("confusable_note"));
                if (!note.isEmpty()) {
                    candidate.put("confusable_note", note);
                }
            }
            edge.set("properties", EdgeProperties.sanitizeEdgeProperties(edge.get("type"), candidate, fieldIndex));
        }
    }

    /** 把 {@code derived.capabilityMeta} 补进文档的能力注册表（kind / riskLevel / exposure / title）。 */
    private static void applyCapabilityMeta(ObjectNode document, JsonNode model) {
        JsonNode metaMap = model.path("derived").get("capabilityMeta");
        if (!JsonValues.isObject(metaMap)) {
            metaMap = Json.obj();
        }
        JsonNode registries = document.path("metadata").get("v4ResourceRegistries");
        if (!JsonValues.isObject(registries) || !JsonValues.isArray(registries.get("capabilities"))) {
            return;
        }
        for (JsonNode raw : registries.get("capabilities")) {
            if (!JsonValues.isObject(raw)) {
                continue;
            }
            ObjectNode capability = (ObjectNode) raw;
            JsonNode meta = metaMap.get(JsonValues.jsString(capability.get("id")));
            if (!JsonValues.isObject(meta)) {
                continue;
            }
            for (String field : List.of("kind", "riskLevel", "exposure", "title")) {
                if (JsonValues.truthy(meta.get(field))) {
                    capability.set(field, meta.get(field).deepCopy());
                }
            }
        }
    }

    /** 布局与审核态继承：节点按 func_id、边按 edge id 从上一版文档取 position / review_status。 */
    private static void preserveLayoutAndReview(ObjectNode document, JsonNode previousDocument) {
        Map<String, JsonNode> previousNodes = new LinkedHashMap<>();
        Map<String, JsonNode> previousEdges = new LinkedHashMap<>();
        for (JsonNode node : array(previousDocument == null ? null : previousDocument.get("nodes"))) {
            String funcId = funcIdOf(node);
            if (!funcId.isEmpty()) {
                previousNodes.put(funcId, node);
            }
        }
        for (JsonNode edge : array(previousDocument == null ? null : previousDocument.get("edges"))) {
            if (edge != null && JsonValues.truthy(edge.get("id"))) {
                previousEdges.put(JsonValues.jsString(edge.get("id")), edge);
            }
        }
        for (JsonNode raw : array(document.get("nodes"))) {
            if (!JsonValues.isObject(raw)) {
                continue;
            }
            ObjectNode node = (ObjectNode) raw;
            JsonNode previous = previousNodes.get(funcIdOf(node));
            if (previous == null) {
                continue;
            }
            if (JsonValues.isObject(previous.get("position"))) {
                node.set("position", previous.get("position").deepCopy());
            }
            if (JsonValues.truthy(previous.get("review_status"))) {
                node.set("review_status", previous.get("review_status").deepCopy());
            }
        }
        for (JsonNode raw : array(document.get("edges"))) {
            if (!JsonValues.isObject(raw)) {
                continue;
            }
            ObjectNode edge = (ObjectNode) raw;
            JsonNode previous = previousEdges.get(JsonValues.jsString(edge.get("id")));
            if (previous != null && JsonValues.truthy(previous.get("review_status"))) {
                edge.set("review_status", previous.get("review_status").deepCopy());
            }
        }
    }

    private static String funcIdOf(JsonNode node) {
        if (!JsonValues.isObject(node)) {
            return "";
        }
        JsonNode properties = node.get("properties");
        JsonNode provenance = node.get("provenance");
        JsonNode chosen = JsonValues.truthy(properties == null ? null : properties.get("func_id"))
                ? properties.get("func_id")
                : (provenance == null ? null : provenance.get("funcId"));
        return JsonValues.jsText(chosen);
    }

    /** {@code properties.scenes}：数组原样，字符串按 JSON 解析，解析失败或不是数组都算没有场景。 */
    private static List<JsonNode> parseScenes(JsonNode node) {
        JsonNode raw = node == null ? null : node.path("properties").get("scenes");
        if (JsonValues.isArray(raw)) {
            return array(raw);
        }
        if (!JsonValues.truthy(raw)) {
            return List.of();
        }
        try {
            JsonNode parsed = Json.read(JsonValues.jsString(raw));
            return JsonValues.isArray(parsed) ? array(parsed) : List.of();
        } catch (RuntimeException error) {
            return List.of();
        }
    }

    /** JS 的 {@code a || b || fallback} 取值链：真值优先，都不真时落到默认串。 */
    private static String firstTruthyText(String fallback, JsonNode... values) {
        for (JsonNode value : values) {
            if (JsonValues.truthy(value)) {
                return JsonValues.jsText(value);
            }
        }
        return fallback;
    }

    private static List<JsonNode> array(JsonNode value) {
        List<JsonNode> result = new ArrayList<>();
        if (JsonValues.isArray(value)) {
            value.forEach(result::add);
        }
        return result;
    }

    private static List<JsonNode> items(JsonNode array) {
        List<JsonNode> list = new ArrayList<>();
        if (JsonValues.isArray(array)) {
            array.forEach(list::add);
        }
        return list;
    }
}
