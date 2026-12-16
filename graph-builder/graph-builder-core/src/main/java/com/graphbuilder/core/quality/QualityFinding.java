package com.graphbuilder.core.quality;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.source.SourceModel;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 质检 finding（统一形态）。字段与 Node 侧 {@code createEmitter().emit()} 产物逐一对应，
 * 序列化顺序保持一致，前端与豁免存储（quality-ignores）按这些键读值。
 *
 * <p>{@code origin='deterministic'} 的 finding 才参与计分；LLM 语义追加项
 * （{@code origin='semantic'}）只进入质检面板。
 *
 * <p>{@code origin} 键的位置有两种，都是 Node 侧 {@code Object.assign} 的直接后果，
 * 不能统一：确定性 finding 在 {@code emit()} 里就把 {@code origin} 写在 {@code subject}
 * 之后；语义 finding 由 {@code buildFinding} 产出时**没有** origin 键，是
 * {@code appendFindings} 用 {@code Object.assign({}, finding, {origin: ...})} 追加的，
 * 于是落在整个对象的**最后**（{@code rescan} / {@code status} 之后）。LLM 缓存文件里存的
 * 是追加前的形态，因此 {@code origin} 为 null 时整个键都不输出。
 */
public final class QualityFinding {

    private final String id;
    private final String ruleId;
    private final String code;
    private final String layer;
    private final String category;
    private final String severity;
    private final String engine;
    private final String subject;
    private final String origin;
    private final boolean originLast;
    private final boolean blocking;
    private final String title;
    private final String message;
    private final String suggestion;
    private final Map<String, Object> target;
    private final JsonNode values;
    private final EnhanceTrigger enhance;
    private final String rescan;
    private final String status;

    public QualityFinding(String id, QualityRule rule, String origin, String title, String message,
                          String suggestion, Map<String, Object> target, JsonNode values,
                          EnhanceTrigger enhance) {
        this(id, rule, origin, title, message, suggestion, target, values, enhance, null);
    }

    public QualityFinding(String id, QualityRule rule, String origin, String title, String message,
                          String suggestion, Map<String, Object> target, JsonNode values,
                          EnhanceTrigger enhance, String status) {
        this(id, rule.id(), rule.code(), rule.layer(), rule.category(), rule.severity(), rule.engine(),
                rule.subject(), origin, false,
                // 严重度与层级由注册表决定（源表全 warning / 图谱全 error）
                "error".equals(rule.severity()) && rule.blocking(),
                title, message, suggestion, target, values, enhance, rule.rescan(), status);
    }

    private QualityFinding(String id, String ruleId, String code, String layer, String category,
                           String severity, String engine, String subject, String origin, boolean originLast,
                           boolean blocking, String title, String message, String suggestion,
                           Map<String, Object> target, JsonNode values, EnhanceTrigger enhance,
                           String rescan, String status) {
        this.id = id;
        this.ruleId = ruleId;
        this.code = code;
        this.layer = layer;
        this.category = category;
        this.severity = severity;
        this.engine = engine;
        this.subject = subject;
        this.origin = origin;
        this.originLast = originLast;
        this.blocking = blocking;
        this.title = title;
        this.message = message;
        this.suggestion = suggestion;
        this.target = target;
        this.values = values;
        this.enhance = enhance;
        this.rescan = rescan;
        this.status = status;
    }

    /**
     * LLM 语义 finding（Node: {@code quality-semantic.buildFinding}）。
     *
     * <p>与确定性产物的两处刻意差异：{@code blocking} 恒为 false（语义规则全是 warning，
     * 不参与发布门禁），且不写 {@code origin} 键——它由 {@link QualityScan#appendFindings}
     * 在并入报告时追加到最后。
     */
    public static QualityFinding semantic(String id, QualityRule rule, String title, String message,
                                          String suggestion, Map<String, Object> target, JsonNode values,
                                          EnhanceTrigger enhance) {
        return new QualityFinding(id, rule.id(), rule.code(), rule.layer(), rule.category(), rule.severity(),
                rule.engine(), rule.subject(), null, false, false, title, message, suggestion,
                target, values, enhance, rule.rescan(), null);
    }

    public String id() {
        return id;
    }

    public String ruleId() {
        return ruleId;
    }

    public String code() {
        return code;
    }

    public String severity() {
        return severity;
    }

    public String layer() {
        return layer;
    }

    public String category() {
        return category;
    }

    public String engine() {
        return engine;
    }

    public String origin() {
        return origin;
    }

    public boolean blocking() {
        return blocking;
    }

    public EnhanceTrigger enhance() {
        return enhance;
    }

    public Map<String, Object> target() {
        return target;
    }

    public JsonNode values() {
        return values;
    }

    public String suggestion() {
        return suggestion;
    }

    public String title() {
        return title;
    }

    public String message() {
        return message;
    }

    /** 增量重扫状态：new / persisted / reused；非增量扫描为 null（JSON 中不出现该键）。 */
    public String status() {
        return status;
    }

    public QualityFinding withStatus(String value) {
        return new QualityFinding(id, ruleId, code, layer, category, severity, engine, subject, origin,
                originLast, blocking, title, message, suggestion, target, values, enhance, rescan, value);
    }

    /**
     * 并入报告时补 {@code origin}（Node: {@code Object.assign({}, finding, {origin: ...})}）。
     *
     * <p>原本就有 origin 的 finding 键位不动（{@code Object.assign} 覆盖已存在的键不改顺序）；
     * 没有 origin 的才落到最后。
     */
    public QualityFinding withOriginAppended(String fallback) {
        if (origin != null && !origin.isEmpty()) {
            return this;
        }
        return new QualityFinding(id, ruleId, code, layer, category, severity, engine, subject, fallback,
                true, blocking, title, message, suggestion, target, values, enhance, rescan, status);
    }

    public ObjectNode toJson() {
        ObjectNode node = Json.obj();
        node.put("id", id);
        node.put("ruleId", ruleId);
        node.put("code", code);
        node.put("layer", layer);
        node.put("category", category);
        node.put("severity", severity);
        node.put("engine", engine);
        node.put("subject", subject);
        if (origin != null && !originLast) {
            node.put("origin", origin);
        }
        node.put("blocking", blocking);
        node.put("title", title);
        node.put("message", message);
        node.put("suggestion", suggestion);
        node.set("target", Json.mapper().valueToTree(target));
        // JS 侧 values 为 undefined 时键不出现在 JSON 里（enhance 为 null 时则写 null），
        // 两种「空」的序列化结果不同，不能统一成 null
        if (values != null) {
            node.set("values", values);
        }
        if (enhance == null) {
            node.putNull("enhance");
        } else {
            node.set("enhance", Json.mapper().valueToTree(enhance));
        }
        node.put("rescan", rescan);
        if (status != null) {
            node.put("status", status);
        }
        if (origin != null && originLast) {
            node.put("origin", origin);
        }
        return node;
    }

    /**
     * 从 LLM 语义缓存文件里的 finding 对象还原（Node 侧直接把 {@code JSON.parse} 的结果原样回放）。
     *
     * <p>刻意不查 {@link QualityRules} 注册表：缓存是历史产物，规则表若已调整，回放时仍应保持
     * 文件里的原值（含 {@code blocking}），否则同一份缓存文件在不同版本上会给出不同结论。
     */
    public static QualityFinding fromJson(JsonNode node) {
        if (!JsonValues.isObject(node)) {
            return null;
        }
        Map<String, Object> target = new LinkedHashMap<>();
        JsonNode targetNode = node.get("target");
        if (JsonValues.isObject(targetNode)) {
            targetNode.fields().forEachRemaining(entry ->
                    target.put(entry.getKey(), Json.mapper().convertValue(entry.getValue(), Object.class)));
        }
        JsonNode values = node.get("values");
        String origin = node.has("origin") && !node.get("origin").isNull()
                ? JsonValues.asText(node.get("origin")) : null;
        String status = node.has("status") && !node.get("status").isNull()
                ? JsonValues.asText(node.get("status")) : null;
        return new QualityFinding(
                JsonValues.asText(node.get("id")),
                JsonValues.asText(node.get("ruleId")),
                JsonValues.asText(node.get("code")),
                JsonValues.asText(node.get("layer")),
                JsonValues.asText(node.get("category")),
                JsonValues.asText(node.get("severity")),
                JsonValues.asText(node.get("engine")),
                JsonValues.asText(node.get("subject")),
                origin,
                false,
                JsonValues.booleanValue(node.get("blocking")),
                JsonValues.asText(node.get("title")),
                JsonValues.asText(node.get("message")),
                JsonValues.asText(node.get("suggestion")),
                target,
                values == null || values.isNull() ? null : values.deepCopy(),
                EnhanceTrigger.fromJson(node.get("enhance")),
                JsonValues.asText(node.get("rescan")),
                status);
    }

    /**
     * finding 指纹：{@code qf-<sha1 前 16 位>}（quality-ignores 依赖此格式）。
     * 拼接顺序与分隔符必须与 Node 侧一致，否则既有豁免记录全部失配。
     */
    public static String fingerprint(String ruleId, Map<String, Object> target, String discriminator) {
        Map<String, Object> safe = target == null ? Map.of() : target;
        String key = String.join("|",
                ruleId == null ? "" : ruleId,
                textOf(safe.get("kind")),
                textOf(safe.get("funcId")),
                textOf(safe.get("nodeId")),
                textOf(safe.get("edgeId")),
                textOf(safe.get("column")),
                numberOrEmpty(safe.get("sceneIndex")),
                numberOrEmpty(safe.get("rowNumber")),
                discriminator == null ? "" : discriminator);
        return "qf-" + Json.sha1Hex(key).substring(0, 16);
    }

    private static String textOf(Object value) {
        return value == null ? "" : SourceModel.text(Json.mapper().valueToTree(value));
    }

    /** JS: {@code t.sceneIndex == null ? '' : t.sceneIndex} —— null/undefined 归空串，其它按字符串拼接。 */
    private static String numberOrEmpty(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    public static Map<String, Object> target(String kind) {
        Map<String, Object> target = new LinkedHashMap<>();
        target.put("kind", kind);
        return target;
    }
}
