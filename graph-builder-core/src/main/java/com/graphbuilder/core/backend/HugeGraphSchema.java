package com.graphbuilder.core.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.http.RemoteServiceException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.text.JsNumbers;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.function.Consumer;

/**
 * HugeGraph schema 定义、初始化与重置。移植自 {@code tools/graph-backend/hugegraph-schema.js}（414 行）。
 *
 * <p>Node 侧的设计约束（PoC 实测）：
 * <ul>
 *   <li>索引必须<b>先于</b>数据清理/计数创建；索引创建是异步 Task，需轮询到 success；</li>
 *   <li>已有 schema 若类型不兼容，直接报 {@code SCHEMA_MISMATCH}，<b>不做隐式变更</b>；</li>
 *   <li>重置顺序：数据 → index labels → edge labels → vertex labels → property keys；</li>
 *   <li>重置属于破坏性操作，必须显式 {@code confirm=true}。</li>
 * </ul>
 *
 * <p><b>「只增不减」的演进策略</b>：已有 label 只缺新增属性时走 {@code action=append}
 * 而不是重建，避免整库 schema 重建（会连带清数据）；一旦实际存在期望里没有的属性，
 * append 无法删除它，就落回严格校验并报 {@code SCHEMA_MISMATCH}。
 */
public final class HugeGraphSchema {

    /** 四种 schema 的处理顺序，即 {@code LABEL_KINDS}。创建按此序、{@link #summarizePlan} 也按此序。 */
    public static final List<String> LABEL_KINDS =
            List.of("propertykeys", "vertexlabels", "edgelabels", "indexlabels");

    /** 删除 schema 的顺序：<b>与创建相反</b>（先索引，最后 property key）。 */
    private static final List<String> DELETE_KINDS =
            List.of("indexlabels", "edgelabels", "vertexlabels", "propertykeys");

    // 这四张属性表必须声明在下面几个 ArrayNode 常量**之前**：Java 的静态初始化按声明顺序执行，
    // 而 propertyKeys()/sceneProperties()/vertexLabels() 都在方法体里引用它们
    // （方法体内的前向引用编译期不报错，只会在类初始化时 NPE）。
    private static final List<String> FUNCTION_NODE_PROPERTIES = List.of(
            "graph_id", "biz_id", "node_type", "name", "title", "node_role", "func_id", "menu",
            "scope_in", "navigation_terms", "description");

    private static final List<String> SCENE_BASE_PROPERTIES = List.of(
            "graph_id", "biz_id", "scene_type", "scene_index", "leaf_ref", "title");

    private static final List<String> SCENE_TEXT_PROPERTIES = List.of(
            "graph_id", "biz_id", "text", "text_kind", "scene_ref", "leaf_ref", "title", "embedding");

    private static final List<String> SCENE_META_LIST = List.of(
            "sd_intent_type", "sd_user_goal", "sd_description", "sd_boundary_definition",
            "rp_aliases", "rp_recall_terms", "rp_recall_term_sets", "rp_negative_examples",
            "eb_execution_mode", "eb_readiness", "eb_route_type", "eb_requires_confirmation",
            "eb_navigation_path", "eb_api_or_workflow_id", "eb_api_or_workflow_params");

    /**
     * 部署清单（{@code DeployMeta}）顶点的属性。
     * {@code meta_key} 刻意不含 {@code graph_id}，避免被「按 graph_id 清库」误删。
     */
    private static final List<String> DEPLOY_META_PROPERTIES = List.of("meta_key", "payload", "updated_at");

    public static final ArrayNode PROPERTY_KEYS = propertyKeys();
    public static final ArrayNode SCENE_META_PROPERTIES = sceneMetaProperties();
    public static final ArrayNode SCENE_PROPERTIES = sceneProperties();
    public static final ArrayNode VERTEX_LABELS = vertexLabels();
    public static final ArrayNode EDGE_LABELS = edgeLabels();
    public static final ArrayNode INDEX_LABELS = indexLabels();

    /** {@code {propertykeys, vertexlabels, edgelabels, indexlabels}}，键序即 {@link #LABEL_KINDS}。 */
    public static final ObjectNode SCHEMA = schema();

    private HugeGraphSchema() {
    }

    // ── 只读规划 ──

    /**
     * {@code planSchema(existing)}：读取现有 schema 并比对，<b>不写任何东西</b>。
     *
     * <p>每个 kind 产出三桶：{@code create}（缺，放完整定义）/ {@code reuse}（一致，放名字）/
     * {@code append}（只缺新增属性，放 {@code {def, actual, extraProperties, extraNullableKeys}}）。
     * 结构不兼容时直接抛 {@code SCHEMA_MISMATCH}。
     */
    public static ObjectNode planSchema(JsonNode existing) {
        ObjectNode plan = Json.obj();
        for (String kind : LABEL_KINDS) {
            ObjectNode bucket = Json.obj();
            ArrayNode create = Json.arr();
            ArrayNode reuse = Json.arr();
            ArrayNode append = Json.arr();
            bucket.set("create", create);
            bucket.set("reuse", reuse);
            bucket.set("append", append);
            plan.set(kind, bucket);
            JsonNode source = existing == null ? null : existing.get(kind);
            ArrayNode list = JsonValues.isArray(source) ? JsonValues.asArray(source) : Json.arr();
            for (JsonNode def : definitions(kind)) {
                JsonNode actual = findByName(list, def.get("name").asText());
                if (actual == null) {
                    create.add(def);
                    continue;
                }
                ObjectNode appendable = "vertexlabels".equals(kind) ? appendableVertexLabel(def, actual)
                        : "edgelabels".equals(kind) ? appendableEdgeLabel(def, actual)
                        : null;
                if (appendable != null) {
                    ObjectNode entry = Json.obj();
                    entry.set("def", def);
                    entry.set("actual", actual);
                    entry.setAll(appendable);
                    append.add(entry);
                } else {
                    validateExisting(kind, def, actual);
                    reuse.add(def.get("name").asText());
                }
            }
        }
        return plan;
    }

    /** {@code summarizePlan(plan)}：把完整定义压成名字列表，供 {@code ensureSchema({dryRun:true})} 输出。 */
    public static ObjectNode summarizePlan(JsonNode plan) {
        ObjectNode summary = Json.obj();
        for (String kind : LABEL_KINDS) {
            JsonNode bucket = plan == null ? null : plan.get(kind);
            ObjectNode entry = Json.obj();
            ArrayNode create = Json.arr();
            for (JsonNode def : array(bucket, "create")) {
                create.add(def.get("name").asText());
            }
            ArrayNode reuse = Json.arr();
            for (JsonNode name : array(bucket, "reuse")) {
                reuse.add(name.deepCopy());
            }
            ArrayNode append = Json.arr();
            for (JsonNode item : array(bucket, "append")) {
                append.add(item.get("def").get("name").asText());
            }
            entry.set("create", create);
            entry.set("reuse", reuse);
            entry.set("append", append);
            summary.set(kind, entry);
        }
        return summary;
    }

    /**
     * {@code validateExisting(kind, def, actual)}：逐字段严格比对，不兼容抛 {@code SCHEMA_MISMATCH}。
     *
     * <p>每种 kind 比对的字段集不同（propertykeys 比 data_type/cardinality；vertexlabels 比
     * id_strategy/primary_keys/properties；edgelabels 比 source_label/target_label/frequency/properties；
     * indexlabels 比 base_type/base_value/index_type/fields），且<b>顺序就是报错顺序</b>。
     */
    public static void validateExisting(String kind, JsonNode def, JsonNode actual) {
        String name = def.get("name").asText();
        switch (kind) {
            case "propertykeys" -> {
                requireText(kind, name, "data_type", def, actual);
                requireText(kind, name, "cardinality", def, actual);
            }
            case "vertexlabels" -> {
                requireText(kind, name, "id_strategy", def, actual);
                requireArray(kind, name, "primary_keys", def, actual);
                requireArray(kind, name, "properties", def, actual);
            }
            case "edgelabels" -> {
                requireText(kind, name, "source_label", def, actual);
                requireText(kind, name, "target_label", def, actual);
                requireText(kind, name, "frequency", def, actual);
                requireArray(kind, name, "properties", def, actual);
            }
            case "indexlabels" -> {
                requireText(kind, name, "base_type", def, actual);
                requireText(kind, name, "base_value", def, actual);
                requireText(kind, name, "index_type", def, actual);
                requireArray(kind, name, "fields", def, actual);
            }
            default -> {
                // 未知 kind：Node 侧四个 if 全不命中，静默通过
            }
        }
    }

    /**
     * 顶点 label 仅新增属性（期望是实际属性的超集）时可用 {@code action=append} 演进；否则返回 null 走严格校验。
     *
     * @return {@code {extraProperties, extraNullableKeys}}；不可 append 时 null
     */
    public static ObjectNode appendableVertexLabel(JsonNode def, JsonNode actual) {
        if (!sameText(actual.get("id_strategy"), def.get("id_strategy"))) {
            return null;
        }
        if (!sameArray(actual.get("primary_keys"), def.get("primary_keys"))) {
            return null;
        }
        return appendable(def, actual);
    }

    /**
     * 边 label 的属性追加判定。
     *
     * <p>与顶点 label 的差异：HugeGraph 的 edge label 不支持主键 / id_strategy 概念，
     * 可 append 的前提是「端点类型 + frequency 完全一致」（这三项不可变更），
     * 属性只允许新增、不允许删除——否则仍报 {@code SCHEMA_MISMATCH}。
     */
    public static ObjectNode appendableEdgeLabel(JsonNode def, JsonNode actual) {
        if (!sameText(actual.get("source_label"), def.get("source_label"))) {
            return null;
        }
        if (!sameText(actual.get("target_label"), def.get("target_label"))) {
            return null;
        }
        if (!sameText(actual.get("frequency"), def.get("frequency"))) {
            return null;
        }
        return appendable(def, actual);
    }

    /** 两个 appendable* 的公共尾部：属性只增不减，且新增里「实际未标可空」的才需要补 nullable_keys。 */
    private static ObjectNode appendable(JsonNode def, JsonNode actual) {
        LinkedHashSet<String> actualProps = nameSet(actual.get("properties"));
        LinkedHashSet<String> defProps = nameSet(def.get("properties"));
        // 期望里没有、实际存在的属性无法通过 append 删除，必须报 SCHEMA_MISMATCH
        for (String property : actualProps) {
            if (!defProps.contains(property)) {
                return null;
            }
        }
        ArrayNode extraProperties = Json.arr();
        for (JsonNode property : array(def, "properties")) {
            if (!actualProps.contains(JsonValues.jsString(property))) {
                extraProperties.add(property.textValue());
            }
        }
        if (extraProperties.isEmpty()) {
            return null;
        }
        LinkedHashSet<String> actualNullable = nameSet(actual.get("nullable_keys"));
        ArrayNode extraNullableKeys = Json.arr();
        for (JsonNode key : array(def, "nullable_keys")) {
            String name = JsonValues.jsString(key);
            if (containsText(extraProperties, name) && !actualNullable.contains(name)) {
                extraNullableKeys.add(key.textValue());
            }
        }
        ObjectNode result = Json.obj();
        result.set("extraProperties", extraProperties);
        result.set("extraNullableKeys", extraNullableKeys);
        return result;
    }

    // ── 初始化 ──

    /**
     * 初始化/补齐 schema（幂等）。
     *
     * <p>写入顺序按 {@link #LABEL_KINDS}：property key → vertex label → edge label → index label，
     * 每个 kind 内先记 reuse、再 create、最后 append。<b>只有 create 出来的 indexlabels 会等 Task</b>
     * （{@code client.createSchema} 对其它 kind 恒返回 {@code taskId:null}）。
     *
     * @param options  {@code {dryRun}}；{@code dryRun===true} 时只出计划，一个请求都不写
     * @param progress 事件流 {@code {phase:'schema', kind, name, status[, taskId|properties]}}
     */
    public static ObjectNode ensureSchema(HugeGraphClient client, JsonNode options, Consumer<JsonNode> progress) {
        JsonNode opts = options == null ? Json.obj() : options;
        Consumer<JsonNode> listener = progress == null ? event -> {
        } : progress;
        ObjectNode existing = Json.obj();
        for (String kind : LABEL_KINDS) {
            existing.set(kind, client.schema(kind));
        }
        ObjectNode plan = planSchema(existing);
        ObjectNode summary = summarizePlan(plan);

        if (isTrue(opts, "dryRun")) {
            double totalCreate = 0d;
            double totalAppend = 0d;
            for (String kind : LABEL_KINDS) {
                totalCreate += summary.get(kind).get("create").size();
                totalAppend += summary.get(kind).get("append").size();
            }
            ObjectNode result = Json.obj();
            result.put("dryRun", true);
            result.put("graph", client.graph());
            result.set("plan", summary);
            Json.putNumber(result, "totalCreate", totalCreate);
            Json.putNumber(result, "totalAppend", totalAppend);
            return result;
        }

        ObjectNode created = emptyKindMap();
        ObjectNode reused = emptyKindMap();
        ObjectNode appended = emptyKindMap();
        ArrayNode tasks = Json.arr();

        for (String kind : LABEL_KINDS) {
            JsonNode bucket = plan.get(kind);
            for (JsonNode name : bucket.get("reuse")) {
                ((ArrayNode) reused.get(kind)).add(name.textValue());
                listener.accept(schemaEvent(kind, name.textValue(), "reused"));
            }
            for (JsonNode def : bucket.get("create")) {
                String name = def.get("name").asText();
                ObjectNode outcome = client.createSchema(kind, def);
                if (outcome.get("created").asBoolean()) {
                    ((ArrayNode) created.get(kind)).add(name);
                    listener.accept(schemaEvent(kind, name, "created"));
                } else {
                    ((ArrayNode) reused.get(kind)).add(name);
                    listener.accept(schemaEvent(kind, name, "reused"));
                }
                JsonNode taskId = outcome.get("taskId");
                if (taskId != null && !taskId.isNull() && !taskId.isMissingNode()) {
                    ObjectNode waited = client.waitTask(taskId);
                    tasks.add(taskRecord(kind, name, taskId, waited.get("status").asText()));
                    ObjectNode event = schemaEvent(kind, name, "task-" + waited.get("status").asText());
                    event.set("taskId", taskId);
                    listener.accept(event);
                }
            }
            // 已有 label 只缺新增属性：走 action=append 演进，避免整库 schema 重建
            for (JsonNode item : bucket.get("append")) {
                String name = item.get("def").get("name").asText();
                ObjectNode outcome = "edgelabels".equals(kind)
                        ? client.appendEdgeLabelProperties(name, item.get("extraProperties"), item.get("extraNullableKeys"))
                        : client.appendVertexLabelProperties(name, item.get("extraProperties"), item.get("extraNullableKeys"));
                ((ArrayNode) appended.get(kind)).add(name);
                ObjectNode event = schemaEvent(kind, name, "appended");
                event.set("properties", item.get("extraProperties").deepCopy());
                listener.accept(event);
                JsonNode taskId = outcome.get("taskId");
                if (taskId != null && !taskId.isNull() && !taskId.isMissingNode()) {
                    ObjectNode waited = client.waitTask(taskId);
                    tasks.add(taskRecord(kind, name, taskId, waited.get("status").asText()));
                }
            }
        }

        ObjectNode result = Json.obj();
        result.put("dryRun", false);
        result.put("graph", client.graph());
        result.set("created", created);
        result.set("reused", reused);
        result.set("appended", appended);
        result.set("tasks", tasks);
        return result;
    }

    public static ObjectNode ensureSchema(HugeGraphClient client, JsonNode options) {
        return ensureSchema(client, options, null);
    }

    /** 只读巡检：schema 名称 + 每个顶点 label 的当前计数。 */
    public static ObjectNode inspectGraph(HugeGraphClient client) {
        ObjectNode schemaLists = Json.obj();
        for (String kind : LABEL_KINDS) {
            schemaLists.set(kind, client.schema(kind));
        }
        ObjectNode counts = Json.obj();
        double totalVertices = 0d;
        for (JsonNode label : schemaLists.get("vertexlabels")) {
            String name = label.get("name").asText();
            double count = client.countVertices(name);
            Json.putNumber(counts, name, count);
            totalVertices += count;
        }
        ObjectNode schema = Json.obj();
        for (String kind : LABEL_KINDS) {
            ArrayNode names = Json.arr();
            for (JsonNode item : schemaLists.get(kind)) {
                names.add(item.get("name").asText());
            }
            schema.set(kind, names);
        }
        ObjectNode result = Json.obj();
        result.put("graph", client.graph());
        result.put("url", client.url());
        result.set("counts", counts);
        Json.putNumber(result, "totalVertices", totalVertices);
        result.set("schema", schema);
        return result;
    }

    /**
     * 重置图：数据 + schema。
     *
     * <p>四条出口的顺序不可换：非法 mode → {@code INVALID_RESET_MODE}；非 dryRun 且
     * {@code confirm !== true} → {@code RESET_CONFIRM_REQUIRED}；dryRun → 只回巡检结果；
     * {@code mode==='schema'} 且仍有顶点 → {@code RESET_DATA_PRESENT}。
     *
     * @param options {@code {confirm, mode('all'|'data'|'schema'), dryRun, batch}}
     */
    public static ObjectNode resetGraph(HugeGraphClient client, JsonNode options, Consumer<JsonNode> progress) {
        JsonNode opts = options == null ? Json.obj() : options;
        JsonNode modeNode = opts.get("mode");
        String mode = JsonValues.truthy(modeNode) ? JsonValues.jsString(modeNode) : "all";
        if (!List.of("all", "data", "schema").contains(mode)) {
            throw bare("INVALID_RESET_MODE", "未知重置模式: " + mode);
        }
        boolean dryRun = isTrue(opts, "dryRun");
        if (!dryRun && !isTrue(opts, "confirm")) {
            throw bare("RESET_CONFIRM_REQUIRED", "重置属于破坏性操作，必须显式传入 confirm=true（CLI 使用 --yes）");
        }
        ObjectNode inspection = inspectGraph(client);
        if (dryRun) {
            ObjectNode result = Json.obj();
            result.put("dryRun", true);
            result.put("mode", mode);
            result.set("inspection", inspection);
            return result;
        }
        double totalVertices = inspection.get("totalVertices").asDouble();
        if ("schema".equals(mode) && totalVertices > 0d) {
            throw bare("RESET_DATA_PRESENT",
                    "schema-only 重置要求先清空数据，当前仍有 " + JsNumbers.toString(totalVertices) + " 个顶点");
        }

        double batch = Math.max(1d, orDefault(jsNumberOf(opts, "batch"), 1_000d));
        Consumer<JsonNode> listener = progress == null ? event -> {
        } : progress;
        ObjectNode dropped = Json.obj();
        ObjectNode deleted = Json.obj();
        for (String kind : DELETE_KINDS) {
            deleted.set(kind, Json.arr());
        }
        ArrayNode tasks = Json.arr();

        if ("all".equals(mode) || "data".equals(mode)) {
            ObjectNode counts = JsonValues.asObject(inspection.get("counts"));
            ObjectNode dropOptions = Json.obj();
            Json.putNumber(dropOptions, "batch", batch);
            Iterator<String> labels = counts.fieldNames();
            while (labels.hasNext()) {
                String label = labels.next();
                double count = counts.get(label).asDouble();
                if (count == 0d) {
                    ObjectNode empty = Json.obj();
                    empty.put("label", label);
                    Json.putNumber(empty, "initial", 0);
                    Json.putNumber(empty, "dropped", 0);
                    Json.putNumber(empty, "rounds", 0);
                    dropped.set(label, empty);
                    continue;
                }
                ObjectNode begin = Json.obj();
                begin.put("phase", "reset");
                begin.put("step", "drop-data");
                begin.put("label", label);
                Json.putNumber(begin, "count", count);
                listener.accept(begin);
                ObjectNode outcome = client.dropVertices(label, dropOptions);
                dropped.set(label, outcome);
                ObjectNode done = Json.obj();
                done.put("phase", "reset");
                done.put("step", "drop-data");
                done.put("label", label);
                done.put("status", "done");
                Json.putNumber(done, "dropped", outcome.get("dropped").asDouble());
                listener.accept(done);
            }
        }

        if ("all".equals(mode) || "schema".equals(mode)) {
            ObjectNode schema = JsonValues.asObject(inspection.get("schema"));
            for (String kind : DELETE_KINDS) {
                for (JsonNode nameNode : schema.get(kind)) {
                    String name = nameNode.asText();
                    ObjectNode begin = Json.obj();
                    begin.put("phase", "reset");
                    begin.put("step", "delete-schema");
                    begin.put("kind", kind);
                    begin.put("name", name);
                    listener.accept(begin);
                    ObjectNode outcome = client.deleteSchema(kind, name);
                    if (outcome.get("deleted").asBoolean()) {
                        ((ArrayNode) deleted.get(kind)).add(name);
                    }
                    JsonNode taskId = outcome.get("taskId");
                    if (taskId != null && !taskId.isNull() && !taskId.isMissingNode()) {
                        ObjectNode waited = client.waitTask(taskId);
                        tasks.add(taskRecord(kind, name, taskId, waited.get("status").asText()));
                    }
                }
            }
        }

        ObjectNode result = Json.obj();
        result.put("dryRun", false);
        result.put("mode", mode);
        result.put("graph", client.graph());
        result.set("inspection", inspection);
        result.set("dropped", dropped);
        result.set("deleted", deleted);
        result.set("tasks", tasks);
        return result;
    }

    public static ObjectNode resetGraph(HugeGraphClient client, JsonNode options) {
        return resetGraph(client, options, null);
    }

    // ── 内部助手 ──

    private static ObjectNode schemaEvent(String kind, String name, String status) {
        ObjectNode event = Json.obj();
        event.put("phase", "schema");
        event.put("kind", kind);
        event.put("name", name);
        event.put("status", status);
        return event;
    }

    private static ObjectNode taskRecord(String kind, String name, JsonNode taskId, String status) {
        ObjectNode record = Json.obj();
        record.put("kind", kind);
        record.put("name", name);
        record.set("taskId", taskId);
        record.put("status", status);
        return record;
    }

    private static ObjectNode emptyKindMap() {
        ObjectNode result = Json.obj();
        for (String kind : LABEL_KINDS) {
            result.set(kind, Json.arr());
        }
        return result;
    }

    private static ArrayNode definitions(String kind) {
        return (ArrayNode) SCHEMA.get(kind);
    }

    private static JsonNode findByName(ArrayNode list, String name) {
        for (JsonNode item : list) {
            JsonNode candidate = item.get("name");
            if (candidate != null && name.equals(candidate.asText())) {
                return item;
            }
        }
        return null;
    }

    private static ArrayNode array(JsonNode parent, String field) {
        JsonNode value = parent == null ? null : parent.get(field);
        return JsonValues.isArray(value) ? JsonValues.asArray(value) : Json.arr();
    }

    private static void requireText(String kind, String name, String field, JsonNode def, JsonNode actual) {
        if (!sameText(actual.get(field), def.get(field))) {
            mismatch(kind, name, field, def.get(field), actual.get(field));
        }
    }

    private static void requireArray(String kind, String name, String field, JsonNode def, JsonNode actual) {
        if (!sameArray(actual.get(field), def.get(field))) {
            mismatch(kind, name, field, def.get(field), actual.get(field));
        }
    }

    /** {@code String(actual.x) !== String(def.x)}：缺失与 null 都串成 {@code "undefined"} / {@code "null"}。 */
    private static boolean sameText(JsonNode actual, JsonNode expected) {
        return stringifyForCompare(actual).equals(stringifyForCompare(expected));
    }

    private static String stringifyForCompare(JsonNode value) {
        if (value == null || value.isMissingNode()) {
            return "undefined";
        }
        return JsonValues.jsString(value);
    }

    /** {@code JSON.stringify(sorted(a)) === JSON.stringify(sorted(b))}；非数组按空数组处理。 */
    private static boolean sameArray(JsonNode left, JsonNode right) {
        return Json.stringify(sorted(left)).equals(Json.stringify(sorted(right)));
    }

    /** JS 的 {@code Array#sort()} 缺省比较器按 {@code String(x)} 的 UTF-16 码元序排（不是 localeCompare）。 */
    private static ArrayNode sorted(JsonNode value) {
        List<JsonNode> items = new ArrayList<>();
        if (JsonValues.isArray(value)) {
            for (JsonNode item : value) {
                items.add(item);
            }
        }
        items.sort((left, right) -> stringifyForCompare(left).compareTo(stringifyForCompare(right)));
        ArrayNode result = Json.arr();
        items.forEach(result::add);
        return result;
    }

    private static LinkedHashSet<String> nameSet(JsonNode value) {
        LinkedHashSet<String> names = new LinkedHashSet<>();
        if (JsonValues.isArray(value)) {
            for (JsonNode item : value) {
                names.add(JsonValues.jsString(item));
            }
        }
        return names;
    }

    private static boolean containsText(ArrayNode values, String text) {
        for (JsonNode item : values) {
            if (JsonValues.jsString(item).equals(text)) {
                return true;
            }
        }
        return false;
    }

    /** Node 侧是裸 {@code new Error(msg)} + {@code err.code} + {@code err.detail}，不是 HugeGraphError。 */
    private static RemoteServiceException mismatch(String kind, String name, String field,
                                                   JsonNode expected, JsonNode actual) {
        ObjectNode detail = Json.obj();
        detail.put("kind", kind);
        detail.put("name", name);
        detail.put("field", field);
        detail.set("expected", expected == null || expected.isMissingNode() ? NullNode.getInstance() : expected);
        detail.set("actual", actual == null || actual.isMissingNode() ? NullNode.getInstance() : actual);
        throw bare("SCHEMA_MISMATCH", "schema 不兼容: " + kind + "/" + name + "." + field
                + " 期望 " + literal(expected) + "，实际 " + literal(actual))
                .withDetail("detail", detail);
    }

    private static RemoteServiceException bare(String code, String message) {
        return new RemoteServiceException("Error", code, message);
    }

    /** {@code JSON.stringify(value)}：undefined 在 JS 里会得到 {@code undefined}（不是字符串）。 */
    private static String literal(JsonNode value) {
        if (value == null || value.isMissingNode()) {
            return "undefined";
        }
        return Json.stringify(value);
    }

    /** {@code options.x === true}：严格布尔真，字符串 {@code "true"} 与数字 {@code 1} 都不算。 */
    private static boolean isTrue(JsonNode parent, String field) {
        JsonNode value = parent == null ? null : parent.get(field);
        return value != null && value.isBoolean() && value.booleanValue();
    }

    private static Double jsNumberOf(JsonNode parent, String field) {
        JsonNode value = parent == null ? null : parent.get(field);
        return value == null || value.isMissingNode() ? null : JsonValues.jsNumber(value);
    }

    private static double orDefault(Double value, double fallback) {
        return value == null || Double.isNaN(value) || value == 0d ? fallback : value;
    }

    // ── schema 常量 ──

    private static ArrayNode propertyKeys() {
        ArrayNode keys = Json.arr();
        String[][] single = {
                {"graph_id", "TEXT", "SINGLE"},
                {"biz_id", "TEXT", "SINGLE"},
                {"node_type", "TEXT", "SINGLE"},
                {"name", "TEXT", "SINGLE"},
                {"title", "TEXT", "SINGLE"},
                {"node_role", "TEXT", "SINGLE"},
                {"func_id", "TEXT", "SINGLE"},
                {"menu", "TEXT", "SINGLE"},
                {"scope_in", "TEXT", "LIST"},
                {"navigation_terms", "TEXT", "LIST"},
                {"description", "TEXT", "SINGLE"},
                {"scene_type", "TEXT", "SINGLE"},
                {"scene_index", "INT", "SINGLE"},
                {"leaf_ref", "TEXT", "SINGLE"},
                {"scene_ref", "TEXT", "SINGLE"},
                // 关系边业务属性：易混淆功能说明（CONFUSABLE_WITH 边专用，可空）
                {"confusable_note", "TEXT", "SINGLE"},
                {"text", "TEXT", "SINGLE"},
                {"text_kind", "TEXT", "SINGLE"},
                {"embedding", "DOUBLE", "LIST"},
                // 场景元数据（semantic_definition / retrieval_profile / execution_binding）扁平属性
                {"sd_intent_type", "TEXT", "SINGLE"},
                {"sd_user_goal", "TEXT", "SINGLE"},
                {"sd_description", "TEXT", "SINGLE"},
                {"sd_boundary_definition", "TEXT", "SINGLE"},
                {"rp_aliases", "TEXT", "LIST"},
                {"rp_recall_terms", "TEXT", "LIST"},
                {"rp_recall_term_sets", "TEXT", "LIST"},
                {"rp_negative_examples", "TEXT", "LIST"},
                {"eb_execution_mode", "TEXT", "SINGLE"},
                {"eb_readiness", "TEXT", "SINGLE"},
                {"eb_route_type", "TEXT", "SINGLE"},
                {"eb_requires_confirmation", "BOOLEAN", "SINGLE"},
                {"eb_navigation_path", "TEXT", "SINGLE"},
                {"eb_api_or_workflow_id", "TEXT", "SINGLE"},
                {"eb_api_or_workflow_params", "TEXT", "SINGLE"},
                // 部署清单（DeployMeta）：记录上一轮成功部署的向量指纹与应有数量。
                // meta_key 刻意不含 graph_id，避免被「按 graph_id 清库」误删。
                {"meta_key", "TEXT", "SINGLE"},
                {"payload", "TEXT", "SINGLE"},
                {"updated_at", "TEXT", "SINGLE"},
        };
        for (String[] entry : single) {
            keys.add(propertyKey(entry[0], entry[1], entry[2]));
        }
        return keys;
    }

    private static ObjectNode propertyKey(String name, String dataType, String cardinality) {
        ObjectNode key = Json.obj();
        key.put("name", name);
        key.put("data_type", dataType);
        key.put("cardinality", cardinality);
        return key;
    }

    private static ArrayNode sceneMetaProperties() {
        ArrayNode names = Json.arr();
        SCENE_META_LIST.forEach(names::add);
        return names;
    }

    private static ArrayNode sceneProperties() {
        ArrayNode names = Json.arr();
        SCENE_BASE_PROPERTIES.forEach(names::add);
        SCENE_META_LIST.forEach(names::add);
        return names;
    }

    private static ArrayNode vertexLabels() {
        ArrayNode labels = Json.arr();
        labels.add(vertexLabel("FunctionNode", FUNCTION_NODE_PROPERTIES, FUNCTION_NODE_PROPERTIES));
        List<String> scene = new ArrayList<>(SCENE_BASE_PROPERTIES);
        scene.addAll(SCENE_META_LIST);
        labels.add(vertexLabel("Scene", scene, scene));
        labels.add(vertexLabel("SceneText", SCENE_TEXT_PROPERTIES, SCENE_TEXT_PROPERTIES));
        labels.add(vertexLabel("DeployMeta", DEPLOY_META_PROPERTIES, DEPLOY_META_PROPERTIES));
        return labels;
    }

    private static ObjectNode vertexLabel(String name, List<String> properties, List<String> nullableKeys) {
        ObjectNode label = Json.obj();
        label.put("name", name);
        label.put("id_strategy", "CUSTOMIZE_STRING");
        label.set("primary_keys", Json.arr());
        label.set("properties", strings(properties));
        label.set("nullable_keys", strings(nullableKeys));
        return label;
    }

    private static ArrayNode edgeLabels() {
        ArrayNode labels = Json.arr();
        labels.add(edgeLabel("HAS_CHILD", "FunctionNode", "FunctionNode", List.of("graph_id"), List.of()));
        labels.add(edgeLabel("HAS_SCENE", "FunctionNode", "Scene", List.of("graph_id"), List.of()));
        labels.add(edgeLabel("HAS_TEXT", "Scene", "SceneText", List.of("graph_id"), List.of()));
        // 横切关系边带业务属性（与 Neo4j 的 SET r += row.props 保持同一字段范围）：
        // confusable_note = 易混淆功能说明，是当前唯一有内容的关系属性；可空，允许无说明的关系。
        labels.add(edgeLabel("CONFUSABLE_WITH", "FunctionNode", "FunctionNode",
                List.of("graph_id", "confusable_note"), List.of("confusable_note")));
        labels.add(edgeLabel("SAME_AS", "FunctionNode", "FunctionNode", List.of("graph_id"), List.of()));
        return labels;
    }

    private static ObjectNode edgeLabel(String name, String sourceLabel, String targetLabel,
                                        List<String> properties, List<String> nullableKeys) {
        ObjectNode label = Json.obj();
        label.put("name", name);
        label.put("source_label", sourceLabel);
        label.put("target_label", targetLabel);
        label.put("frequency", "SINGLE");
        label.set("properties", strings(properties));
        label.set("nullable_keys", strings(nullableKeys));
        return label;
    }

    private static ArrayNode indexLabels() {
        ArrayNode labels = Json.arr();
        labels.add(indexLabel("function_node_graph_id", "VERTEX_LABEL", "FunctionNode", "graph_id"));
        labels.add(indexLabel("function_node_node_type", "VERTEX_LABEL", "FunctionNode", "node_type"));
        labels.add(indexLabel("scene_graph_id", "VERTEX_LABEL", "Scene", "graph_id"));
        labels.add(indexLabel("scene_text_graph_id", "VERTEX_LABEL", "SceneText", "graph_id"));
        labels.add(indexLabel("has_child_graph_id", "EDGE_LABEL", "HAS_CHILD", "graph_id"));
        labels.add(indexLabel("has_scene_graph_id", "EDGE_LABEL", "HAS_SCENE", "graph_id"));
        labels.add(indexLabel("has_text_graph_id", "EDGE_LABEL", "HAS_TEXT", "graph_id"));
        labels.add(indexLabel("confusable_with_graph_id", "EDGE_LABEL", "CONFUSABLE_WITH", "graph_id"));
        labels.add(indexLabel("same_as_graph_id", "EDGE_LABEL", "SAME_AS", "graph_id"));
        labels.add(indexLabel("deploy_meta_meta_key", "VERTEX_LABEL", "DeployMeta", "meta_key"));
        return labels;
    }

    private static ObjectNode indexLabel(String name, String baseType, String baseValue, String field) {
        ObjectNode label = Json.obj();
        label.put("name", name);
        label.put("base_type", baseType);
        label.put("base_value", baseValue);
        label.put("index_type", "SECONDARY");
        label.set("fields", strings(List.of(field)));
        return label;
    }

    /**
     * 隔离方案早期版本遗留的复合二级索引名（{@code (graph_id, biz_id)}）。
     *
     * <p>HugeGraph 不允许同一 base type 上出现前缀重复的二级索引：库里一旦有
     * {@code function_node_graph_id_biz_id(graph_id, biz_id)}，再创建 schema 必需的
     * {@code function_node_graph_id(graph_id)} 就会报
     * {@code Repeated new index label ... with fields [graph_id] due to existed ...}。
     * 而逻辑命名空间隔离只需单列 {@code graph_id} 索引即可（顶点主键是 {@code id}，
     * 业务 id 在 {@code biz_id}），所以这些复合索引要清掉，让 schema 重新对齐。
     */
    private static final List<String> LEGACY_ISOLATION_INDEXES = List.of(
            "function_node_graph_id_biz_id", "scene_graph_id_biz_id", "scene_text_graph_id_biz_id");

    /**
     * 删除遗留的复合二级索引（幂等：不存在即跳过），返回 {@code {dropped, absent, tasks}}。
     *
     * <p>必须在 {@code ensureSchema} <b>之前</b>调用，否则单列索引创建会被前缀冲突挡下。
     * 索引删除是异步 Task，需等待完成后再走 schema 校验。
     */
    public static ObjectNode dropLegacyIsolationIndexes(HugeGraphClient client, Consumer<JsonNode> progress) {
        Consumer<JsonNode> listener = progress == null ? event -> {
        } : progress;
        ArrayNode list = client.schema("indexlabels");
        ArrayNode dropped = Json.arr();
        ArrayNode absent = Json.arr();
        ArrayNode tasks = Json.arr();
        for (String name : LEGACY_ISOLATION_INDEXES) {
            if (findByName(list, name) == null) {
                absent.add(name);
                continue;
            }
            ObjectNode outcome = client.deleteSchema("indexlabels", name);
            JsonNode deleted = outcome.get("deleted");
            if (deleted == null || !deleted.asBoolean()) {
                absent.add(name);
                continue;
            }
            dropped.add(name);
            listener.accept(schemaEvent("indexlabels", name, "dropped"));
            JsonNode taskId = outcome.get("taskId");
            if (taskId != null && !taskId.isNull() && !taskId.isMissingNode()) {
                ObjectNode waited = client.waitTask(taskId);
                tasks.add(taskRecord("indexlabels", name, taskId, waited.get("status").asText()));
            }
        }
        ObjectNode result = Json.obj();
        result.set("dropped", dropped);
        result.set("absent", absent);
        result.set("tasks", tasks);
        return result;
    }

    private static ObjectNode schema() {
        ObjectNode schema = Json.obj();
        schema.set("propertykeys", PROPERTY_KEYS);
        schema.set("vertexlabels", VERTEX_LABELS);
        schema.set("edgelabels", EDGE_LABELS);
        schema.set("indexlabels", INDEX_LABELS);
        return schema;
    }

    private static ArrayNode strings(List<String> values) {
        ArrayNode names = Json.arr();
        values.forEach(names::add);
        return names;
    }
}
