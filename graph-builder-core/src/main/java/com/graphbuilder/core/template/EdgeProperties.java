package com.graphbuilder.core.template;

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
 * 边属性白名单，移植自 {@code tools/edge-properties.js}——全仓唯一的「边能带哪些属性」判定源。
 *
 * <p>存在的理由：边的属性在四个环节各自为政（建图置空 / 投影写说明字段 / 增强提案写
 * {@code relation_category + evidence + generator} / 手工编辑任意写），导致同一类关系在不同入口
 * 属性集合互不相交，甚至写出模板未声明的字段，直接触发 {@code PROPERTY_NOT_IN_SCHEMA} /
 * {@code ENUM_VALUE_INVALID} 阻断发布。本类只做一件事：按模板 {@code edge_types[type].fields}
 * 裁掉未声明字段，并归一枚举值。
 *
 * <p>契约（与模板字段声明严格对齐）：
 * <ul>
 *   <li>{@code same_as} 语义是「同一功能」，不带任何描述性属性 → 恒定返回空对象，
 *       不依赖模板是否声明（即使模板误加字段也不写）；</li>
 *   <li>{@code confusable_with} 只保留模板声明的字段（说明性内容收敛为唯一字段
 *       {@code confusable_note}）；</li>
 *   <li>枚举值不在 {@code options} 内时丢弃该字段（宁缺不错，避免阻断发布）；</li>
 *   <li>{@code has_child} 及其他类型按模板声明透传。</li>
 * </ul>
 */
public final class EdgeProperties {

    /** 语义上不允许携带属性的边类型（与模板声明解耦，防止模板漂移带出脏数据）。 */
    public static final List<String> ATTRIBUTE_FREE_EDGE_TYPES = List.of("same_as");

    /**
     * 模板里一个边字段的声明。
     *
     * <p>{@code options} 保留原始节点而不是收成 {@code List<String>}：枚举比对走 JS 的
     * {@code indexOf}（严格相等），字段值未必是字符串（模板允许 {@code number} 型枚举），
     * 提前转字符串会让 {@code 1} 与 {@code "1"} 互相认出来。
     */
    public record FieldDefinition(String type, List<JsonNode> options) {

        public ObjectNode toJson() {
            ObjectNode node = Json.obj();
            node.put("type", type);
            ArrayNode list = Json.arr();
            options.forEach(option -> list.add(option.deepCopy()));
            node.set("options", list);
            return node;
        }
    }

    private EdgeProperties() {
    }

    /**
     * 从模板建立「边类型 → 字段定义表」。
     *
     * <p>两处 key 口径不对称，是 Node 源码的原样保留，不要「顺手统一」：
     * 索引键取 {@code text(edgeType.type)}（<b>已 trim</b>），而字段键取 {@code field.key}
     * 的原始字符串形式（<b>未 trim</b>）——后者只用 trim 后的值做非空判定。
     */
    public static Map<String, Map<String, FieldDefinition>> buildFieldIndex(JsonNode template) {
        Map<String, Map<String, FieldDefinition>> index = new LinkedHashMap<>();
        JsonNode edgeTypes = template != null && JsonValues.isArray(template.get("edge_types"))
                ? template.get("edge_types") : Json.arr();
        for (JsonNode edgeType : edgeTypes) {
            // JS: if (!edgeType || !text(edgeType.type)) return;
            if (!JsonValues.truthy(edgeType)) {
                continue;
            }
            String type = JsonValues.jsText(edgeType.get("type"));
            if (type.isEmpty()) {
                continue;
            }
            Map<String, FieldDefinition> fields = new LinkedHashMap<>();
            JsonNode declared = JsonValues.isArray(edgeType.get("fields")) ? edgeType.get("fields") : Json.arr();
            for (JsonNode field : declared) {
                if (!JsonValues.truthy(field) || JsonValues.jsText(field.get("key")).isEmpty()) {
                    continue;
                }
                List<JsonNode> options = new ArrayList<>();
                if (JsonValues.isArray(field.get("options"))) {
                    field.get("options").forEach(options::add);
                }
                fields.put(JsonValues.jsString(field.get("key")),
                        new FieldDefinition(JsonValues.jsText(field.get("type")), options));
            }
            index.put(type, fields);
        }
        return index;
    }

    /** 把 {@link #buildFieldIndex} 的产物序列化回模板形态，供对拍与调试直接比对。 */
    public static ObjectNode toJson(Map<String, Map<String, FieldDefinition>> index) {
        ObjectNode node = Json.obj();
        if (index == null) {
            return node;
        }
        index.forEach((type, fields) -> {
            ObjectNode fieldsNode = Json.obj();
            fields.forEach((key, definition) -> fieldsNode.set(key, definition.toJson()));
            node.set(type, fieldsNode);
        });
        return node;
    }

    /** 该边类型是否允许携带属性（{@code same_as} 恒定不允许）。 */
    public static boolean acceptsProperties(JsonNode edgeType) {
        return !ATTRIBUTE_FREE_EDGE_TYPES.contains(JsonValues.jsText(edgeType));
    }

    /**
     * 按模板白名单裁剪边属性。
     *
     * @param edgeType   边类型
     * @param properties 候选属性（来源不限：源表元数据 / 提案 / 手工编辑）
     * @param fieldIndex {@link #buildFieldIndex} 的产物，null 表示无模板
     * @return 仅含模板声明且值合法的属性；无模板或类型未声明时返回空对象
     */
    public static ObjectNode sanitizeEdgeProperties(JsonNode edgeType, JsonNode properties,
                                                    Map<String, Map<String, FieldDefinition>> fieldIndex) {
        ObjectNode result = Json.obj();
        String type = JsonValues.jsText(edgeType);
        if (!acceptsType(type)) {
            return result;
        }
        // JS: !properties || typeof properties !== 'object' || Array.isArray(properties)
        if (!JsonValues.isObject(properties)) {
            return result;
        }
        Map<String, FieldDefinition> fields = fieldIndex == null ? null : fieldIndex.get(type);
        if (fields == null) {
            return result;
        }
        // 遍历顺序即 properties 的键序（JS 的 Object.keys），裁完仍要保持原序
        List<String> keys = new ArrayList<>();
        properties.fieldNames().forEachRemaining(keys::add);
        for (String key : keys) {
            FieldDefinition definition = fields.get(key);
            if (definition == null) {
                continue;
            }
            JsonNode value = properties.get(key);
            // 空值不写：与行构建「存在即有效」口径一致。空串按 JS 的 === '' 判定，不 trim
            if (value == null || value.isNull() || value.isMissingNode()) {
                continue;
            }
            if (value.isTextual() && value.textValue().isEmpty()) {
                continue;
            }
            if (value.isArray() && value.isEmpty()) {
                continue;
            }
            if ("enum".equals(definition.type()) && !containsStrict(definition.options(), value)) {
                continue;
            }
            result.set(key, value.deepCopy());
        }
        return result;
    }

    /** {@link #acceptsProperties} 的字符串版：{@code ATTRIBUTE_FREE_EDGE_TYPES.indexOf(type) < 0}。 */
    private static boolean acceptsType(String type) {
        return !ATTRIBUTE_FREE_EDGE_TYPES.contains(type);
    }

    /** {@code options.indexOf(value) >= 0}：JS 的严格相等在 JSON 标量上等价于节点相等。 */
    private static boolean containsStrict(List<JsonNode> options, JsonNode value) {
        for (JsonNode option : options) {
            if (option.equals(value)) {
                return true;
            }
        }
        return false;
    }
}
