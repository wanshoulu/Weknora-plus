package com.graphbuilder.core.quality;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 模板 → 资产级「领域语义说明」（对应 {@code routes/org-graph.js:240} 的
 * {@code deriveEntityTypes} 与 {@code :261} 的 {@code deriveRelationTypes}）。
 *
 * <p>Node 侧这两个函数是 {@code buildRegistryAsset} 的内部实现，只把结果挂在资产对象上；
 * Java 侧的 {@code AssetDefinition} 是按注册表记录构造的 record，塞派生字段要动既有的
 * 四个构造点（含三个测试），收益不抵风险，因此抽成这里的纯函数：调用方拿已经
 * {@code loadTemplate} 出来的模板现场派生。
 *
 * <p><b>与 Node 的一处等价性</b>：Node 传的是模板<b>路径</b>并自己 {@code readFileSync}，
 * 坏模板 {@code catch} 后静默返回空表。这里传的是已解析的 {@link JsonNode}——调用方
 * （{@code /audit-stream}）在此之前必然已经 {@code loadTemplate} 成功（否则 500），
 * 所以「静默空表」那条分支在审核流上不可达；{@code node_types} 缺失/非数组时同样返回空表，
 * 覆盖 Node 的 {@code (template.node_types || [])}。
 *
 * <p>{@code fields} / {@code source_types} / {@code target_types} 目前只有 {@code desc}
 * 与 {@code examples} 会进质检 prompt，其余三个是给 3C {@code /generate}、3D {@code /extract}
 * 用的；一并移植是因为它们与 {@code desc} 出自同一次遍历，拆开反而要遍历两遍。
 *
 * <p>两处 JS 对象语义必须复刻：{@code JSON.stringify} 会<b>丢掉值为 undefined 的键</b>
 * （模板字段没写 {@code type} 时，派生结果里就没有 {@code type} 键，而不是 {@code null}），
 * 以及派生表的键序走 {@link JsonValues#jsObjectKeys}（类型名理论上可以是纯数字串）。
 */
public final class AssetRules {

    /** {@code buildRegistryAsset} 里 {@code generateRules} 的常量值（与模板无关）。 */
    public static final List<String> DEFAULT_RULES = List.of("没有明确证据的边不要编造");

    private AssetRules() {
    }

    /** {@code {entityTypes, relationTypes, rules}} —— {@code /audit-stream} 传给 prompt 组装的判定依据。 */
    public static ObjectNode of(JsonNode template) {
        ObjectNode result = Json.obj();
        result.set("entityTypes", deriveEntityTypes(template));
        result.set("relationTypes", deriveRelationTypes(template));
        ArrayNode rules = Json.arr();
        DEFAULT_RULES.forEach(rules::add);
        result.set("rules", rules);
        return result;
    }

    /**
     * 每个 {@code node_types[]} → {@code {desc, examples, fields}}。
     * {@code desc} = {@code (label || type)} 加上「；字段：」与逐字段的
     * {@code (label || key) + （必填）} 以「、」连接；{@code examples} 恒为空串
     * （Node 侧留作向后兼容的占位，没有别的来源）。
     */
    public static ObjectNode deriveEntityTypes(JsonNode template) {
        Map<String, JsonNode> derived = new LinkedHashMap<>();
        for (JsonNode type : array(template == null ? null : template.get("node_types"))) {
            String fieldDescriptions = fieldDescriptions(type.get("fields"));
            String label = orType(type.get("label"), type.get("type"));
            derived.put(JsonValues.jsString(type.get("type")), entity(
                    label + (fieldDescriptions.isEmpty() ? "" : "；字段：" + fieldDescriptions),
                    fields(type.get("fields"))));
        }
        return jsOrdered(derived);
    }

    /**
     * 每个 {@code edge_types[]} → {@code {desc, example, source_types, target_types, fields}}。
     * {@code desc} = {@code (label || type)} 加上「（src → tgt）」，两端各自 join {@code /}，
     * 空数组回落成 {@code ?}。
     */
    public static ObjectNode deriveRelationTypes(JsonNode template) {
        Map<String, JsonNode> derived = new LinkedHashMap<>();
        for (JsonNode type : array(template == null ? null : template.get("edge_types"))) {
            JsonNode sourceTypes = orEmptyArray(type.get("source_types"));
            JsonNode targetTypes = orEmptyArray(type.get("target_types"));
            ObjectNode value = Json.obj();
            value.put("desc", orType(type.get("label"), type.get("type"))
                    + "（" + joinSlash(sourceTypes) + " → " + joinSlash(targetTypes) + "）");
            value.put("example", "");
            value.set("source_types", sourceTypes.deepCopy());
            value.set("target_types", targetTypes.deepCopy());
            value.set("fields", fields(type.get("fields")));
            derived.put(JsonValues.jsString(type.get("type")), value);
        }
        return jsOrdered(derived);
    }

    private static ObjectNode entity(String description, ArrayNode fields) {
        ObjectNode value = Json.obj();
        value.put("desc", description);
        value.put("examples", "");
        value.set("fields", fields);
        return value;
    }

    /** {@code (fields || []).map(f => ({key, label: label || key, type, required: !!required, options: options || []}))}。 */
    private static ArrayNode fields(JsonNode raw) {
        ArrayNode result = Json.arr();
        for (JsonNode field : array(raw)) {
            ObjectNode item = Json.obj();
            setUnlessAbsent(item, "key", field.get("key"));
            setUnlessAbsent(item, "label", truthyOr(field.get("label"), field.get("key")));
            setUnlessAbsent(item, "type", field.get("type"));
            item.put("required", JsonValues.truthy(field.get("required")));
            item.set("options", orEmptyArray(field.get("options")).deepCopy());
            result.add(item);
        }
        return result;
    }

    /** {@code (fields || []).map(f => (f.label || f.key) + (f.required ? '（必填）' : '')).join('、')}。 */
    private static String fieldDescriptions(JsonNode raw) {
        StringBuilder builder = new StringBuilder();
        for (JsonNode field : array(raw)) {
            if (builder.length() > 0) {
                builder.append('、');
            }
            builder.append(JsonValues.jsString(truthyOr(field.get("label"), field.get("key"))));
            if (JsonValues.truthy(field.get("required"))) {
                builder.append("（必填）");
            }
        }
        return builder.toString();
    }

    /** {@code label || type}：label 假值时回落类型名，结果按 {@code String()} 参与拼接。 */
    private static String orType(JsonNode label, JsonNode type) {
        return JsonValues.jsString(JsonValues.truthy(label) ? label : type);
    }

    private static JsonNode truthyOr(JsonNode value, JsonNode fallback) {
        return JsonValues.truthy(value) ? value : fallback;
    }

    private static JsonNode orEmptyArray(JsonNode value) {
        return JsonValues.isArray(value) ? value : Json.arr();
    }

    /** {@code value || []} 之后 {@code join('/')}，空数组回落 {@code ?}。 */
    private static String joinSlash(JsonNode array) {
        StringBuilder builder = new StringBuilder();
        for (JsonNode item : array) {
            if (builder.length() > 0) {
                builder.append('/');
            }
            builder.append(item == null || item.isNull() || item.isMissingNode() ? "" : JsonValues.jsString(item));
        }
        return builder.length() == 0 ? "?" : builder.toString();
    }

    /**
     * JS: {@code target[key] = value}，而 {@code JSON.stringify} 会丢掉值为 {@code undefined}
     * 的键。Jackson 里「undefined」就是 MissingNode（键不存在），JSON {@code null} 则要保留
     * ——两者在 {@code JSON.stringify} 下的表现不同，不能混。
     */
    private static void setUnlessAbsent(ObjectNode target, String key, JsonNode value) {
        if (value != null && !value.isMissingNode()) {
            target.set(key, value.deepCopy());
        }
    }

    private static List<JsonNode> array(JsonNode value) {
        List<JsonNode> items = new ArrayList<>();
        if (JsonValues.isArray(value)) {
            value.forEach(items::add);
        }
        return items;
    }

    private static ObjectNode jsOrdered(Map<String, JsonNode> entries) {
        ObjectNode result = Json.obj();
        for (String key : JsonValues.jsObjectKeys(entries.keySet())) {
            result.set(key, entries.get(key));
        }
        return result;
    }
}
