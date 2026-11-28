package com.graphbuilder.core.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.backend.GraphBackendGolden.EventClock;
import com.graphbuilder.core.backend.GraphBackendGolden.FakeTransport;
import com.graphbuilder.core.backend.GraphBackendGolden.Handler;
import com.graphbuilder.core.backend.GraphBackendGolden.Outcome;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.graphbuilder.core.backend.GraphBackendGolden.NO_SLEEP;
import static com.graphbuilder.core.backend.GraphBackendGolden.arr;
import static com.graphbuilder.core.backend.GraphBackendGolden.assertCase;
import static com.graphbuilder.core.backend.GraphBackendGolden.assertSectionCovered;
import static com.graphbuilder.core.backend.GraphBackendGolden.assertSectionSize;
import static com.graphbuilder.core.backend.GraphBackendGolden.markCovered;
import static com.graphbuilder.core.backend.GraphBackendGolden.obj;
import static com.graphbuilder.core.backend.GraphBackendGolden.script;
import static com.graphbuilder.core.backend.GraphBackendGolden.shapeError;
import static com.graphbuilder.core.backend.GraphBackendGolden.testCase;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * E / F 两段对拍（{@code hgSchemaStatic} 29 + {@code hgSchemaFlow} 24）。
 *
 * <p><b>E 段</b>是 schema 常量与三个只读纯函数。这里的价值不在"能不能跑"，而在
 * <b>逐字一致</b>：{@code PROPERTY_KEYS} 的 33 条定义（含 {@code data_type} /
 * {@code cardinality}）、三个 {@code VERTEX_LABELS} 的属性表、九个 {@code INDEX_LABELS}
 * 都会被 {@code createSchema} 原样 POST 给 HugeGraph，字段名或顺序错一个就是线上建不出索引。
 * {@code planSchema} 的三桶划分（create / reuse / append）决定了「已上线的图能不能平滑演进」——
 * 只多属性走 {@code action=append}，其余一律报 {@code SCHEMA_MISMATCH} 拦住，不静默重建。
 *
 * <p><b>F 段</b>需要一个假 HugeGraph 服务端：schema 的读（GET 列表）与写（POST 建 /
 * PUT 追加 / DELETE 删）共用同一条 URL，只靠 method 区分，所以 {@link #schemaServer} 按
 * <b>method + path</b> 分派，而不是按 URL 片段。它同时兼任 {@code /gremlin} 的计数应答
 * （按脚本里的 {@code hasLabel("X")} 取值队列），于是 {@code inspectGraph} 与
 * {@code resetGraph} 的完整轮次都能在内存里跑完。
 *
 * <p>F 段载荷的 {@code calls} 是<b>调用次数</b>（不是明细数组）：一次 {@code ensureSchema}
 * 全量建库要发 47 个请求，明细会把 golden 撑到几 MB，而"发了多少个"已经足以钉住
 * 「reuse 不发请求、只有 indexlabels 等 Task」这类关键行为。
 *
 * <p>golden 重算方式见 docs/03-parity-testing.md §3.12。
 */
@DisplayName("HugeGraph schema：常量 / 规划 / ensureSchema / inspectGraph / resetGraph")
class HugeGraphSchemaTest {

    private static final String STATIC_SECTION = "hgSchemaStatic";
    private static final String FLOW = "hgSchemaFlow";

    private static final String URL = "http://hg:8080";

    /** {@code script.match(/hasLabel\("([^"]+)"\)/)}：假服务端靠它认出在数哪个 label。 */
    private static final Pattern HAS_LABEL = Pattern.compile("hasLabel\\(\"([^\"]+)\"\\)");

    private static final Pattern TASK_PATH = Pattern.compile("/tasks/([^/?]+)");

    private static final Pattern SCHEMA_PATH = Pattern.compile(
            "/schema/(propertykeys|vertexlabels|edgelabels|indexlabels)(?:/([^/?]+))?");

    private static final List<String> RESET_MODES = List.of("all", "data", "schema");

    // ══════════════ 驱动器 ══════════════

    @FunctionalInterface
    private interface FlowAction {
        JsonNode apply(HugeGraphClient client, Consumer<JsonNode> progress);
    }

    /** E 段：纯函数，载荷只有 {@code {result}} 或 {@code {error}}。 */
    private static void staticCase(String name, java.util.function.Supplier<JsonNode> action) {
        ObjectNode payload = Json.obj();
        try {
            JsonNode value = action.get();
            payload.set("result", value == null ? NullNode.getInstance() : value);
        } catch (RuntimeException error) {
            payload.set("error", shapeError(error));
        }
        assertCase(STATIC_SECTION, name, payload);
    }

    /** F 段：{@code {result|error, progress, calls:<次数>}}。 */
    private static void flowCase(String name, ObjectNode config, FlowAction action) {
        EventClock clock = new EventClock();
        FakeTransport transport = new FakeTransport(schemaServer(config), clock);
        ObjectNode options = Json.obj();
        options.put("url", URL);
        options.put("graph", "hugegraph");
        options.put("graphspace", "DEFAULT");
        Json.putNumber(options, "retries", 0d);
        HugeGraphClient client = HugeGraphClient.create(options, transport, clock.supplier(), NO_SLEEP);

        ArrayNode progress = Json.arr();
        Consumer<JsonNode> listener = event -> progress.add(event.deepCopy());
        ObjectNode payload = Json.obj();
        try {
            JsonNode value = action.apply(client, listener);
            payload.set("result", value == null ? NullNode.getInstance() : value);
        } catch (RuntimeException error) {
            payload.set("error", shapeError(error));
        }
        payload.set("progress", progress);
        Json.putNumber(payload, "calls", transport.callCount());
        assertCase(FLOW, name, payload);
    }

    // ══════════════ E. 常量与只读规划 ══════════════

    /** Jackson 的 {@code fieldNames()} 是 {@code Iterator}，而 {@code jsObjectKeys} 要 {@code Iterable}。 */
    private static List<String> fieldNames(JsonNode object) {
        List<String> names = new ArrayList<>();
        object.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static JsonNode definition(String kind, int index) {
        return HugeGraphSchema.SCHEMA.get(kind).get(index);
    }

    /** dump 脚本的 {@code existingFrom(SCHEMA, kind, name, patch)}：克隆定义再打补丁。 */
    private static ObjectNode existingFrom(String kind, String name, ObjectNode patch) {
        ObjectNode found = null;
        for (JsonNode item : HugeGraphSchema.SCHEMA.get(kind)) {
            if (name.equals(item.get("name").asText())) {
                found = item.deepCopy();
                break;
            }
        }
        assertThat(found).as("SCHEMA.%s 里应有 %s", kind, name).isNotNull();
        // Object.assign 的键序口径：已存在的键原位覆盖，新键才追加到尾部
        found.setAll(patch);
        return found;
    }

    private static ArrayNode scenePropertiesWithout(String... excluded) {
        List<String> skip = List.of(excluded);
        ArrayNode out = Json.arr();
        for (JsonNode item : HugeGraphSchema.SCENE_PROPERTIES) {
            if (!skip.contains(item.asText())) {
                out.add(item.asText());
            }
        }
        return out;
    }

    @Test
    @DisplayName("常量：33 个属性键 / 3 个顶点 label / 5 个边 label / 9 个索引 label 逐字对拍")
    void schemaConstants() {
        ObjectNode result = Json.obj();
        result.set("LABEL_KINDS", arr(HugeGraphSchema.LABEL_KINDS));
        result.set("PROPERTY_KEYS", HugeGraphSchema.PROPERTY_KEYS.deepCopy());
        result.set("SCENE_META_PROPERTIES", HugeGraphSchema.SCENE_META_PROPERTIES.deepCopy());
        result.set("SCENE_PROPERTIES", HugeGraphSchema.SCENE_PROPERTIES.deepCopy());
        result.set("VERTEX_LABELS", HugeGraphSchema.VERTEX_LABELS.deepCopy());
        result.set("EDGE_LABELS", HugeGraphSchema.EDGE_LABELS.deepCopy());
        result.set("INDEX_LABELS", HugeGraphSchema.INDEX_LABELS.deepCopy());
        result.set("SCHEMA_KEYS", arr(fieldNames(HugeGraphSchema.SCHEMA)));
        Json.putNumber(result, "propertyKeyCount", HugeGraphSchema.PROPERTY_KEYS.size());
        Json.putNumber(result, "vertexLabelCount", HugeGraphSchema.VERTEX_LABELS.size());
        Json.putNumber(result, "edgeLabelCount", HugeGraphSchema.EDGE_LABELS.size());
        Json.putNumber(result, "indexLabelCount", HugeGraphSchema.INDEX_LABELS.size());
        assertCase(STATIC_SECTION, "constants", obj("result", result));
    }

    @Test
    @DisplayName("planSchema：全缺 → 全 create；全在 → 全 reuse；非数组按空数组")
    void planBasics() {
        staticCase("planEmpty", () -> HugeGraphSchema.planSchema(Json.obj()));
        staticCase("planNotArray", () -> HugeGraphSchema.planSchema(obj("propertykeys", obj("name", "x"))));
        staticCase("planFullReuse", () -> HugeGraphSchema.planSchema(HugeGraphSchema.SCHEMA.deepCopy()));
    }

    /**
     * {@code planSchema(null)}：<b>刻意偏离</b>（对齐台账 #69 的双向登记手法）。
     *
     * <p>Node 侧 {@code existing[kind]} 直接空引用崩溃，golden 如实记下 V8 的 TypeError 文案；
     * 引擎内部的报错文本不构成契约，Java 侧把 null 当「什么都没有」处理，等价于
     * {@code planSchema({})}（全量 create）。两边都断言，任一方变化都会红。
     */
    @Test
    @DisplayName("planSchema(null)：Node 抛 V8 TypeError，Java 视作空 schema")
    void planNullTolerated() {
        JsonNode golden = testCase(STATIC_SECTION, "planNull");
        assertThat(golden.path("error").path("name").asText()).isEqualTo("TypeError");
        assertThat(golden.path("error").path("message").asText())
                .isEqualTo("Cannot read properties of null (reading 'propertykeys')");
        assertThat(Json.stringify(HugeGraphSchema.planSchema(null)))
                .isEqualTo(Json.stringify(HugeGraphSchema.planSchema(Json.obj())));
        markCovered(STATIC_SECTION, "planNull");
    }

    @Test
    @DisplayName("planSchema：属性顺序不同仍算 reuse（sameArray 走排序后比较）")
    void planReorderedProperties() {
        ObjectNode existing = Json.obj();
        existing.set("propertykeys", HugeGraphSchema.SCHEMA.get("propertykeys").deepCopy());
        ArrayNode vertexLabels = HugeGraphSchema.SCHEMA.get("vertexlabels").deepCopy();
        for (JsonNode item : vertexLabels) {
            if ("FunctionNode".equals(item.get("name").asText())) {
                ArrayNode properties = (ArrayNode) item.get("properties");
                ArrayNode reversed = Json.arr();
                for (int index = properties.size() - 1; index >= 0; index--) {
                    reversed.add(properties.get(index));
                }
                ((ObjectNode) item).set("properties", reversed);
            }
        }
        existing.set("vertexlabels", vertexLabels);
        existing.set("edgelabels", HugeGraphSchema.SCHEMA.get("edgelabels").deepCopy());
        existing.set("indexlabels", HugeGraphSchema.SCHEMA.get("indexlabels").deepCopy());
        staticCase("planReorderedProperties", () -> HugeGraphSchema.planSchema(existing));
    }

    @Test
    @DisplayName("planSchema：只多不缺 → append 桶（带 def/actual/extraProperties/extraNullableKeys）")
    void planAppendBuckets() {
        ObjectNode vertexExisting = Json.obj();
        vertexExisting.set("propertykeys", HugeGraphSchema.SCHEMA.get("propertykeys").deepCopy());
        vertexExisting.set("vertexlabels", arr(existingFrom("vertexlabels", "Scene", obj(
                "properties", scenePropertiesWithout("rp_negative_examples", "eb_navigation_path"),
                "nullable_keys", scenePropertiesWithout("rp_negative_examples", "eb_navigation_path", "sd_intent_type")))));
        vertexExisting.set("edgelabels", Json.arr());
        vertexExisting.set("indexlabels", Json.arr());
        staticCase("planAppendVertexLabel", () -> HugeGraphSchema.planSchema(vertexExisting));

        ObjectNode edgeExisting = obj(
                "propertykeys", Json.arr(),
                "vertexlabels", Json.arr(),
                "edgelabels", arr(existingFrom("edgelabels", "CONFUSABLE_WITH",
                        obj("properties", arr("graph_id"), "nullable_keys", Json.arr()))),
                "indexlabels", Json.arr());
        staticCase("planAppendEdgeLabel", () -> HugeGraphSchema.planSchema(edgeExisting));
    }

    @Test
    @DisplayName("planSchema：顶点 label 的四种不兼容（多出的实际属性 / id_strategy / primary_keys / 缺属性）")
    void planVertexLabelMismatches() {
        ArrayNode withLegacy = scenePropertiesWithout("rp_negative_examples");
        withLegacy.add("legacy_prop");
        planMismatch("planVertexLabelExtraActualProp", "vertexlabels", "Scene", obj("properties", withLegacy));
        planMismatch("planVertexLabelIdStrategy", "vertexlabels", "Scene", obj("id_strategy", "PRIMARY_KEY"));
        planMismatch("planVertexLabelPrimaryKeys", "vertexlabels", "Scene", obj("primary_keys", arr("graph_id")));
        planMismatch("planVertexLabelMissingProp", "vertexlabels", "SceneText", obj("properties", arr("graph_id")));
    }

    @Test
    @DisplayName("planSchema：属性键与边 label / 索引 label 的字段级不兼容")
    void planOtherMismatches() {
        planMismatch("planPropertyKeyDataType", "propertykeys", "scene_index", obj("data_type", "TEXT"));
        planMismatch("planPropertyKeyCardinality", "propertykeys", "scope_in", obj("cardinality", "SINGLE"));
        planMismatch("planEdgeLabelSourceLabel", "edgelabels", "HAS_SCENE", obj("source_label", "Scene"));
        planMismatch("planEdgeLabelTargetLabel", "edgelabels", "HAS_SCENE", obj("target_label", "FunctionNode"));
        planMismatch("planEdgeLabelFrequency", "edgelabels", "HAS_SCENE", obj("frequency", "MULTIPLE"));
        planMismatch("planEdgeLabelExtraActualProp", "edgelabels", "SAME_AS",
                obj("properties", arr("graph_id", "legacy")));
        planMismatch("planIndexLabelBaseType", "indexlabels", "scene_graph_id", obj("base_type", "EDGE_LABEL"));
        planMismatch("planIndexLabelBaseValue", "indexlabels", "scene_graph_id", obj("base_value", "SceneText"));
        planMismatch("planIndexLabelIndexType", "indexlabels", "scene_graph_id", obj("index_type", "RANGE"));
        planMismatch("planIndexLabelFields", "indexlabels", "scene_graph_id",
                obj("fields", arr("graph_id", "biz_id")));
    }

    /** 现有 schema 只放一个被改坏的定义，其余三类为空 → 期望抛 SCHEMA_MISMATCH。 */
    private static void planMismatch(String name, String kind, String defName, ObjectNode patch) {
        JsonNode existing = obj(kind, arr(existingFrom(kind, defName, patch)));
        staticCase(name, () -> HugeGraphSchema.planSchema(existing));
    }

    @Test
    @DisplayName("validateExisting：一致时静默返回（JS 的 undefined），不一致时抛 SCHEMA_MISMATCH + detail")
    void validateExistingOutcomes() {
        staticCase("validateExistingOk", () -> {
            HugeGraphSchema.validateExisting("propertykeys",
                    definition("propertykeys", 0), definition("propertykeys", 0).deepCopy());
            // Node 返回 undefined；dump 脚本把它记成字符串 'undefined'
            return com.fasterxml.jackson.databind.node.TextNode.valueOf("undefined");
        });
        staticCase("validateExistingThrows", () -> {
            HugeGraphSchema.validateExisting("indexlabels", definition("indexlabels", 0),
                    existingFrom("indexlabels", "function_node_graph_id", obj("index_type", "RANGE")));
            return obj("threw", false);
        });
    }

    @Test
    @DisplayName("appendable*：完全一致或没有新增属性时返回 null（走严格校验）")
    void appendableOutcomes() {
        staticCase("appendableVertexLabelNull", () -> HugeGraphSchema.appendableVertexLabel(
                definition("vertexlabels", 1).deepCopy(), definition("vertexlabels", 1).deepCopy()));
        staticCase("appendableVertexLabelExtra", () -> HugeGraphSchema.appendableVertexLabel(
                definition("vertexlabels", 1).deepCopy(),
                existingFrom("vertexlabels", "Scene",
                        obj("properties", arr("graph_id", "biz_id"), "nullable_keys", arr("graph_id")))));
        staticCase("appendableEdgeLabelNull", () -> HugeGraphSchema.appendableEdgeLabel(
                definition("edgelabels", 0).deepCopy(), definition("edgelabels", 0).deepCopy()));
        staticCase("appendableEdgeLabelExtra", () -> HugeGraphSchema.appendableEdgeLabel(
                definition("edgelabels", 3).deepCopy(),
                existingFrom("edgelabels", "CONFUSABLE_WITH",
                        obj("properties", arr("graph_id"), "nullable_keys", Json.arr()))));
        // actual 没有 properties / nullable_keys（undefined）：只有 vertex 侧能补出 nullable_keys
        staticCase("appendableUndefinedProps", () -> obj(
                "vertex", HugeGraphSchema.appendableVertexLabel(
                        obj("name", "X", "id_strategy", "CUSTOMIZE_STRING", "primary_keys", Json.arr(),
                                "properties", arr("a"), "nullable_keys", arr("a")),
                        obj("name", "X", "id_strategy", "CUSTOMIZE_STRING", "primary_keys", Json.arr())),
                "edge", HugeGraphSchema.appendableEdgeLabel(
                        obj("name", "Y", "source_label", "A", "target_label", "B", "frequency", "SINGLE",
                                "properties", arr("a"), "nullable_keys", Json.arr()),
                        obj("name", "Y", "source_label", "A", "target_label", "B", "frequency", "SINGLE"))));
    }

    // ══════════════ F. 假 HugeGraph 服务端 ══════════════

    /**
     * dump 脚本 {@code schemaServer(config)} 的等价物。
     *
     * <p>不复用 {@code GraphBackendGolden.router}：schema 的读与写共用同一条 URL，
     * 只有 method 能区分，而 {@code router} 只看 URL 片段。计数走 {@code counts}，
     * 值既可以是定值也可以是<b>值队列</b>（{@code resetDataMode} 需要「巡检读到 2 →
     * drop 初值 2 → 轮后重数 0」三值）。
     */
    private static Handler schemaServer(ObjectNode config) {
        ObjectNode state = Json.obj();
        state.set("existing", obj("propertykeys", Json.arr(), "vertexlabels", Json.arr(),
                "edgelabels", Json.arr(), "indexlabels", Json.arr()));
        Json.putNumber(state, "createStatus", 201d);
        state.set("createBody", Json.obj());
        state.putNull("createTaskId");
        state.set("createTaskIdKinds", arr("indexlabels"));
        state.set("alreadyExistsKinds", Json.arr());
        Json.putNumber(state, "appendStatus", 200d);
        state.set("appendBody", Json.obj());
        Json.putNumber(state, "deleteStatus", 200d);
        state.set("deleteBody", Json.obj());
        state.set("deleteNotFoundKinds", Json.arr());
        state.set("taskBody", obj("task_status", "success"));
        state.set("counts", Json.obj());
        state.set("gremlinData", Json.arr());
        if (config != null) {
            state.setAll(config);
        }
        Map<String, Integer> consumed = new LinkedHashMap<>();

        return (url, request, index) -> {
            String path = url.replaceFirst("^https?://[^/]+", "");
            String method = request.method();
            if ("/gremlin".equals(path)) {
                String text = script(request);
                Matcher label = HAS_LABEL.matcher(text);
                if (text.contains(".count()") && label.find()) {
                    return Outcome.data(arr(countFor(state, consumed, label.group(1))));
                }
                return Outcome.data(state.get("gremlinData"));
            }
            if (TASK_PATH.matcher(path).find()) {
                return Outcome.json(state.get("taskBody"));
            }
            Matcher schema = SCHEMA_PATH.matcher(path);
            if (schema.find()) {
                String kind = schema.group(1);
                String name = schema.group(2);
                if ("GET".equals(method) && name == null) {
                    return Outcome.json(obj(kind, state.get("existing").get(kind)));
                }
                if ("POST".equals(method)) {
                    if (containsText(state.get("alreadyExistsKinds"), kind)) {
                        return Outcome.json(400, obj("message", kind + " 'x' already exists"));
                    }
                    int status = (int) state.get("createStatus").asDouble();
                    JsonNode taskId = state.get("createTaskId");
                    if (taskId != null && !taskId.isNull() && containsText(state.get("createTaskIdKinds"), kind)) {
                        return Outcome.json(status, arr(taskId));
                    }
                    return Outcome.json(status, state.get("createBody"));
                }
                if ("PUT".equals(method)) {
                    return Outcome.json((int) state.get("appendStatus").asDouble(), state.get("appendBody"));
                }
                if ("DELETE".equals(method)) {
                    if (containsText(state.get("deleteNotFoundKinds"), kind)) {
                        return Outcome.json(404, Json.obj());
                    }
                    return Outcome.json((int) state.get("deleteStatus").asDouble(), state.get("deleteBody"));
                }
            }
            return Outcome.json(Json.obj());
        };
    }

    private static double countFor(ObjectNode state, Map<String, Integer> consumed, String label) {
        JsonNode value = state.get("counts").get(label);
        if (JsonValues.isArray(value)) {
            int cursor = consumed.getOrDefault(label, 0);
            consumed.put(label, cursor + 1);
            return value.get(Math.min(cursor, value.size() - 1)).asDouble();
        }
        return value == null || value.isNull() || value.isMissingNode() ? 0d : value.asDouble();
    }

    private static boolean containsText(JsonNode list, String value) {
        if (!JsonValues.isArray(list)) {
            return false;
        }
        for (JsonNode item : list) {
            if (value.equals(item.asText())) {
                return true;
            }
        }
        return false;
    }

    /** {@code fullSchema()}：四类定义齐全，因此 ensureSchema 全走 reuse、resetGraph 有的可删。 */
    private static ObjectNode fullSchema() {
        ObjectNode existing = Json.obj();
        for (String kind : HugeGraphSchema.LABEL_KINDS) {
            existing.set(kind, HugeGraphSchema.SCHEMA.get(kind).deepCopy());
        }
        return existing;
    }

    private static ObjectNode zeroCounts() {
        return obj("FunctionNode", 0d, "Scene", 0d, "SceneText", 0d);
    }

    // ══════════════ F. ensureSchema ══════════════

    @Test
    @DisplayName("ensureSchema dryRun：只出计划（名字列表 + totalCreate/totalAppend），一个写请求都不发")
    void ensureSchemaDryRun() {
        flowCase("ensureSchemaDryRunEmpty", Json.obj(),
                (client, progress) -> HugeGraphSchema.ensureSchema(client, obj("dryRun", true), progress));
        flowCase("ensureSchemaDryRunFull", obj("existing", fullSchema()),
                (client, progress) -> HugeGraphSchema.ensureSchema(client, obj("dryRun", true), progress));
        // 不传 onProgress：进度数组必须保持空
        flowCase("ensureSchemaDryRunNoCallback", Json.obj(),
                (client, progress) -> HugeGraphSchema.ensureSchema(client, obj("dryRun", true)));
    }

    @Test
    @DisplayName("ensureSchema 实跑：47 个定义按 kind 顺序建，只有 indexlabels 会等 Task")
    void ensureSchemaReal() {
        flowCase("ensureSchemaRealEmpty", obj("createTaskId", 31d),
                (client, progress) -> HugeGraphSchema.ensureSchema(client, Json.obj(), progress));
        flowCase("ensureSchemaRealEmptyNoTask", Json.obj(),
                (client, progress) -> HugeGraphSchema.ensureSchema(client, Json.obj(), progress));
        flowCase("ensureSchemaRealFull", obj("existing", fullSchema()),
                (client, progress) -> HugeGraphSchema.ensureSchema(client, Json.obj(), progress));
        // 服务端回 400 already exists → 归到 reused 而不是失败
        flowCase("ensureSchemaAlreadyExists",
                obj("alreadyExistsKinds", arr("propertykeys", "vertexlabels", "edgelabels", "indexlabels")),
                (client, progress) -> HugeGraphSchema.ensureSchema(client, Json.obj(), progress));
    }

    @Test
    @DisplayName("ensureSchema 演进：Scene 与 CONFUSABLE_WITH 只缺属性 → 走 action=append")
    void ensureSchemaAppend() {
        ObjectNode existing = fullSchema();
        patchDefinition(existing, "vertexlabels", "Scene", node -> {
            node.set("properties", scenePropertiesWithout("rp_negative_examples"));
            node.set("nullable_keys", scenePropertiesWithout("rp_negative_examples", "sd_intent_type"));
        });
        patchDefinition(existing, "edgelabels", "CONFUSABLE_WITH", node -> {
            node.set("properties", arr("graph_id"));
            node.set("nullable_keys", Json.arr());
        });
        flowCase("ensureSchemaAppendVertexAndEdge", obj("existing", existing),
                (client, progress) -> HugeGraphSchema.ensureSchema(client, Json.obj(), progress));
    }

    @Test
    @DisplayName("ensureSchema 三条失败出口：Task 失败 / create 5xx / append 4xx（progress 记到失败前）")
    void ensureSchemaFailures() {
        flowCase("ensureSchemaTaskFailed",
                obj("createTaskId", 31d, "taskBody", obj("task_status", "failed", "task_result", "index boom")),
                (client, progress) -> HugeGraphSchema.ensureSchema(client, Json.obj(), progress));
        flowCase("ensureSchemaCreateFailure",
                obj("createStatus", 500d, "createBody", obj("exception", "E", "message", "nope")),
                (client, progress) -> HugeGraphSchema.ensureSchema(client, Json.obj(), progress));
        ObjectNode existing = fullSchema();
        patchDefinition(existing, "vertexlabels", "SceneText", node -> node.set("properties", arr("graph_id")));
        flowCase("ensureSchemaAppendFailure",
                obj("existing", existing, "appendStatus", 400d, "appendBody", obj("message", "append rejected")),
                (client, progress) -> HugeGraphSchema.ensureSchema(client, Json.obj(), progress));
    }

    private static void patchDefinition(ObjectNode existing, String kind, String name,
                                        Consumer<ObjectNode> patch) {
        for (JsonNode item : existing.get(kind)) {
            if (name.equals(item.get("name").asText())) {
                patch.accept((ObjectNode) item);
                return;
            }
        }
        throw new AssertionError("existing." + kind + " 里应有 " + name);
    }

    // ══════════════ F. inspectGraph / resetGraph ══════════════

    @Test
    @DisplayName("inspectGraph：4 次 schema 读 + 每个顶点 label 一次计数")
    void inspectGraphOutcomes() {
        flowCase("inspectGraphEmpty", Json.obj(), (client, progress) -> HugeGraphSchema.inspectGraph(client));
        flowCase("inspectGraphWithSchema",
                obj("existing", fullSchema(), "counts", obj("FunctionNode", 12d, "Scene", 30d, "SceneText", 7d)),
                (client, progress) -> HugeGraphSchema.inspectGraph(client));
    }

    @Test
    @DisplayName("resetGraph 的前三条出口：非法 mode / 缺 confirm / confirm 不是严格布尔 true")
    void resetGuards() {
        flowCase("resetInvalidMode", Json.obj(),
                (client, progress) -> HugeGraphSchema.resetGraph(client,
                        obj("mode", "nope", "confirm", true), progress));
        flowCase("resetNoConfirm", Json.obj(),
                (client, progress) -> HugeGraphSchema.resetGraph(client, Json.obj(), progress));
        flowCase("resetConfirmNotTrue", Json.obj(),
                (client, progress) -> HugeGraphSchema.resetGraph(client, obj("confirm", "yes"), progress));
    }

    @Test
    @DisplayName("resetGraph：dryRun 免 confirm；schema-only 仍有数据时拦下来")
    void resetDryRunAndSchemaMode() {
        ObjectNode withData = obj("existing", fullSchema(),
                "counts", obj("FunctionNode", 3d, "Scene", 0d, "SceneText", 0d));
        flowCase("resetDryRunNeedsNoConfirm", withData.deepCopy(),
                (client, progress) -> HugeGraphSchema.resetGraph(client, obj("dryRun", true), progress));
        flowCase("resetSchemaModeWithData", withData.deepCopy(),
                (client, progress) -> HugeGraphSchema.resetGraph(client,
                        obj("mode", "schema", "confirm", true), progress));
        flowCase("resetSchemaModeEmpty", obj("existing", fullSchema(), "counts", zeroCounts()),
                (client, progress) -> HugeGraphSchema.resetGraph(client,
                        obj("mode", "schema", "confirm", true), progress));
    }

    @Test
    @DisplayName("resetGraph：data / all 两种 mode 的 drop 轮次、schema 删除与 Task 等待")
    void resetDataAndAllModes() {
        // FunctionNode 的计数是三值队列：inspectGraph 读一次 + dropVertices 初值 + 轮后重数
        ObjectNode counts = obj("FunctionNode", arr(2d, 2d, 0d), "Scene", 0d, "SceneText", 0d);
        flowCase("resetDataMode", obj("existing", fullSchema(), "counts", counts.deepCopy()),
                (client, progress) -> HugeGraphSchema.resetGraph(client,
                        obj("mode", "data", "confirm", true, "batch", 100d), progress));
        flowCase("resetAllMode",
                obj("existing", fullSchema(), "counts", counts.deepCopy(), "deleteBody", obj("task_id", 5d)),
                (client, progress) -> HugeGraphSchema.resetGraph(client,
                        obj("mode", "all", "confirm", true), progress));
    }

    @Test
    @DisplayName("resetGraph 的默认值：mode 缺省 all、batch 0 回落 1000、404 的删除不计入 deleted")
    void resetDefaults() {
        flowCase("resetDeleteNotFound",
                obj("existing", fullSchema(), "counts", zeroCounts(), "deleteNotFoundKinds", arr("indexlabels")),
                (client, progress) -> HugeGraphSchema.resetGraph(client, obj("confirm", true), progress));
        flowCase("resetBatchDefaults", obj("existing", fullSchema(), "counts", zeroCounts()),
                (client, progress) -> HugeGraphSchema.resetGraph(client,
                        obj("confirm", true, "batch", 0d), progress));
        flowCase("resetModeDefaultsToAll", obj("existing", fullSchema(), "counts", zeroCounts()),
                (client, progress) -> HugeGraphSchema.resetGraph(client, obj("confirm", true), progress));
    }

    @Test
    @DisplayName("mode 词表与删除顺序：deleted 的键序是 indexlabels → edgelabels → vertexlabels → propertykeys")
    void modeAndDeleteOrder() {
        assertThat(RESET_MODES).containsExactly("all", "data", "schema");
        JsonNode deleted = testCase(FLOW, "resetAllMode").path("result").path("deleted");
        assertThat(deleted.isObject()).isTrue();
        assertThat(JsonValues.jsObjectKeys(fieldNames(deleted)))
                .containsExactly("indexlabels", "edgelabels", "vertexlabels", "propertykeys");
        assertThat(JsonValues.jsObjectKeys(fieldNames(HugeGraphSchema.SCHEMA)))
                .containsExactlyElementsOf(HugeGraphSchema.LABEL_KINDS);
    }

    @AfterAll
    static void goldenGuards() {
        assertSectionSize(STATIC_SECTION);
        assertSectionSize(FLOW);
        assertSectionCovered(STATIC_SECTION, FLOW);
    }
}
