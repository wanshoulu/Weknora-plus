package com.graphbuilder.core.template;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.quality.EnhanceGolden;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 边属性白名单单测，逐段对齐 {@code parity/dump-enhance.js} 的 A 段 golden
 * （Node 侧 {@code tools/edge-properties.js}）。
 *
 * <p>重点钉三处容易在移植中放宽的口径：{@code same_as} 恒空（与模板声明无关）、
 * 未声明字段与越界枚举值一律丢弃（宁缺不错，避免采纳后阻断发布）、
 * 空值判定按 JS 的 {@code === ''}（<b>不 trim</b>，所以 {@code '  '} 算有值）。
 */
@DisplayName("边属性白名单：模板字段索引 / same_as 恒空 / 枚举与空值裁剪")
class EdgePropertiesTest {

    private static final EnhanceGolden GOLDEN = new EnhanceGolden();

    private static ObjectNode template() {
        return GOLDEN.template();
    }

    private static String segment(String name) {
        return EnhanceGolden.segment("edgeProperties", name);
    }

    private static Map<String, Map<String, EdgeProperties.FieldDefinition>> fieldIndex() {
        return EdgeProperties.buildFieldIndex(template());
    }

    @Test
    @DisplayName("ATTRIBUTE_FREE_EDGE_TYPES 只含 same_as，序列化后与 golden 一致")
    void attributeFreeTypes() {
        ArrayNode node = Json.arr();
        EdgeProperties.ATTRIBUTE_FREE_EDGE_TYPES.forEach(node::add);
        assertThat(Json.write(node)).isEqualTo(segment("attributeFree"));
    }

    @Test
    @DisplayName("buildFieldIndex：键序、字段定义、无模板与畸形模板的回落")
    void buildFieldIndex() {
        Map<String, Map<String, EdgeProperties.FieldDefinition>> index = fieldIndex();
        ArrayNode keys = Json.arr();
        index.keySet().forEach(keys::add);
        assertThat(Json.write(keys)).isEqualTo(segment("fieldIndexKeys"));
        assertThat(Json.write(EdgeProperties.toJson(index))).isEqualTo(segment("fieldIndex"));
        assertThat(Json.write(EdgeProperties.toJson(EdgeProperties.buildFieldIndex(null))))
                .isEqualTo(segment("fieldIndexNoTemplate"));

        // 畸形模板：null 条目、空白 type、无 fields 的 type——只有最后一个能进索引
        ObjectNode bad = Json.obj();
        ArrayNode edgeTypes = Json.arr();
        edgeTypes.addNull();
        edgeTypes.add(Json.obj().put("type", "  "));
        edgeTypes.add(Json.obj().put("type", "x"));
        bad.set("edge_types", edgeTypes);
        assertThat(Json.write(EdgeProperties.toJson(EdgeProperties.buildFieldIndex(bad))))
                .isEqualTo(segment("fieldIndexBadShape"));
    }

    @Test
    @DisplayName("acceptsProperties：same_as 恒 false，空白与 null 归一后按普通类型放行，两侧留白不放过")
    void acceptsProperties() {
        ObjectNode node = Json.obj();
        node.put("same_as", EdgeProperties.acceptsProperties(Json.obj().put("v", "same_as").get("v")));
        node.put("confusable", EdgeProperties.acceptsProperties(text("confusable_with")));
        node.put("hasChild", EdgeProperties.acceptsProperties(text("has_child")));
        node.put("blank", EdgeProperties.acceptsProperties(text("  ")));
        node.put("nullish", EdgeProperties.acceptsProperties(null));
        node.put("padded", EdgeProperties.acceptsProperties(text(" same_as ")));
        assertThat(Json.write(node)).isEqualTo(segment("accepts"));
    }

    @Test
    @DisplayName("sanitizeEdgeProperties：八类裁剪路径逐一对齐 golden")
    void sanitizeEdgeProperties() {
        Map<String, Map<String, EdgeProperties.FieldDefinition>> index = fieldIndex();
        ObjectNode node = Json.obj();
        node.set("sameAsAlwaysEmpty", EdgeProperties.sanitizeEdgeProperties(text("same_as"),
                properties("confusable_note", "x", "relation_category", "semantic"), index));
        node.set("undeclaredType", EdgeProperties.sanitizeEdgeProperties(text("nope"),
                properties("a", "1"), index));

        ArrayNode notObject = Json.arr();
        notObject.add(EdgeProperties.sanitizeEdgeProperties(text("confusable_with"), null, index));
        ArrayNode arrayValue = Json.arr();
        arrayValue.add(1);
        arrayValue.add(2);
        notObject.add(EdgeProperties.sanitizeEdgeProperties(text("confusable_with"), arrayValue, index));
        notObject.add(EdgeProperties.sanitizeEdgeProperties(text("confusable_with"), text("x"), index));
        node.set("notObject", notObject);

        node.set("noFieldIndex", EdgeProperties.sanitizeEdgeProperties(text("confusable_with"),
                properties("confusable_note", "x"), null));
        node.set("dropsUndeclared", EdgeProperties.sanitizeEdgeProperties(text("confusable_with"),
                properties("confusable_note", "说明", "generator", "ai", "relation_category", "semantic"), index));
        // 空串与 null 都丢；has_child 的 relation_category 是枚举，'structural' 越界同样被丢
        ObjectNode emptyValues = Json.obj();
        emptyValues.put("confusable_note", "");
        emptyValues.putNull("relation_category");
        node.set("dropsEmptyValues",
                EdgeProperties.sanitizeEdgeProperties(text("confusable_with"), emptyValues, index));

        ObjectNode emptyArray = Json.obj();
        emptyArray.set("confusable_note", Json.arr());
        emptyArray.put("relation_category", "clarification");
        node.set("dropsEmptyArray",
                EdgeProperties.sanitizeEdgeProperties(text("confusable_with"), emptyArray, index));

        node.set("hasChildPassthrough", EdgeProperties.sanitizeEdgeProperties(text("has_child"),
                properties("relation_category", "structural", "confusable_note", "x"), index));
        assertThat(Json.write(node)).isEqualTo(segment("sanitize"));
    }

    @Test
    @DisplayName("保留原键序：裁剪后字段顺序跟随入参，不重排")
    void keepsInsertionOrder() {
        Map<String, Map<String, EdgeProperties.FieldDefinition>> index = fieldIndex();
        ObjectNode properties = Json.obj();
        properties.put("relation_category", "clarification");
        properties.put("confusable_note", "说明");
        properties.put("undeclared", "x");
        List<String> keys = new ArrayList<>();
        EdgeProperties.sanitizeEdgeProperties(text("confusable_with"), properties, index)
                .fieldNames().forEachRemaining(keys::add);
        assertThat(keys).containsExactly("relation_category", "confusable_note");
    }

    private static JsonNode text(String value) {
        return value == null ? null : com.fasterxml.jackson.databind.node.TextNode.valueOf(value);
    }

    private static ObjectNode properties(String... pairs) {
        ObjectNode node = Json.obj();
        for (int index = 0; index < pairs.length; index += 2) {
            node.put(pairs[index], pairs[index + 1]);
        }
        return node;
    }
}
