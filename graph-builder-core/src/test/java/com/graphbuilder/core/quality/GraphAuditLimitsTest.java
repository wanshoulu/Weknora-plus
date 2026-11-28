package com.graphbuilder.core.quality;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static com.graphbuilder.core.quality.GraphAuditGolden.assertSegment;
import static com.graphbuilder.core.quality.GraphAuditGolden.minimalTemplate;
import static com.graphbuilder.core.quality.GraphAuditGolden.template;

/**
 * A/B 两段对拍：{@code AUDIT_LIMITS} 的 13 个常量（键序即契约）与
 * {@code deriveEntityTypes} / {@code deriveRelationTypes}（→ {@link AssetRules}）。
 *
 * <p>limits 不是「配置项」而是<b>成本契约</b>：{@code nodeCap}/{@code edgeCap} 决定小图与分治的分界，
 * {@code auditConcurrency} 决定同一时刻的在途模型请求数，{@code maxFindings} 决定合并后的输出规模。
 * 任一处改动都会同时改变 prompt 长度、调用次数与响应形状，所以整表逐字对拍而不是抽查几个值。
 *
 * <p>B 段的五个模板变体里，{@code corrupt} 与 {@code missing} 在 Node 侧是「读文件失败 → catch →
 * 返回空表」，而 Java 的 {@link AssetRules} 收的是<b>已解析</b>的 {@link JsonNode}——
 * 调用方（{@code POST /audit}）在此之前必然已经 {@code loadTemplate} 成功（坏模板直接 500，
 * 见 golden 的 {@code routes.auditTemplateCorrupt}），所以这两种情况在 Java 侧同为 {@code null}，
 * 派生结果都是空表。四条用例因此断言的是同一个 Java 输入，按台账 #104 的手法双向登记路径差异。
 *
 * <p>另有一处 {@code Object.keys} 与 {@code JSON.stringify} 在 JS 内部就<b>自相矛盾</b>的口径差
 * （{@code type: undefined} 的键「存在但序列化时被丢」），见 {@link #fieldKeyLists}。
 */
@DisplayName("质检上限常量与资产领域语义派生：整表键序 / 五种模板变体的回落")
class GraphAuditLimitsTest {

    private static final String LIMITS = "limits";
    private static final String ASSET_RULES = "assetRules";

    @AfterAll
    static void guardSections() {
        GraphAuditGolden.assertSectionSize(LIMITS);
        GraphAuditGolden.assertSectionSize(ASSET_RULES);
        GraphAuditGolden.assertSectionCovered(LIMITS, ASSET_RULES);
    }

    private static List<String> keysOf(JsonNode node) {
        List<String> keys = new ArrayList<>();
        node.fieldNames().forEachRemaining(keys::add);
        return keys;
    }

    private static String keyArray(JsonNode node) {
        return Json.stringify(GraphAuditGolden.textArray(keysOf(node)));
    }

    /**
     * {@code fields.map(f => Object.keys(f))}：字段对象的键序。
     *
     * <p>{@code type} 要<b>补回去</b>：Node 的字段是对象字面量 {@code {key, label, type: f.type,
     * required, options}}，五个键<b>恒被声明</b>，模板没写 {@code type} 时值是 {@code undefined}——
     * {@code Object.keys} 照样看得见，只有 {@code JSON.stringify} 会把它丢掉。Java 的
     * {@link ObjectNode} 只有后者那一个口径（见 {@code entityTypesFull} 里 DOMAIN 的第一个字段），
     * 于是这里按 Node 的声明序把 {@code type} 插回第 3 位，两个口径各自对拍、互不掩盖。
     */
    private static String fieldKeyLists(JsonNode derived, String typeName) {
        ArrayNode result = Json.arr();
        for (JsonNode field : derived.path(typeName).path("fields")) {
            List<String> keys = new ArrayList<>(keysOf(field));
            if (!keys.contains("type")) {
                keys.add(2, "type");
            }
            result.add(GraphAuditGolden.textArray(keys));
        }
        return Json.stringify(result);
    }

    @Test
    @DisplayName("AUDIT_LIMITS 的 13 个常量与键序逐字一致")
    void limitsTable() {
        assertSegment(LIMITS, "all", Json.stringify(GraphAudit.limits()));
        assertSegment(LIMITS, "keys", keyArray(GraphAudit.limits()));
    }

    @Test
    @DisplayName("完整模板：实体/关系语义表逐字一致，desc 由 label 与字段说明拼成")
    void deriveFromFullTemplate() {
        ObjectNode entityTypes = AssetRules.deriveEntityTypes(template());
        ObjectNode relationTypes = AssetRules.deriveRelationTypes(template());
        assertSegment(ASSET_RULES, "entityTypesFull", Json.stringify(entityTypes));
        assertSegment(ASSET_RULES, "relationTypesFull", Json.stringify(relationTypes));
        assertSegment(ASSET_RULES, "entityTypeKeysFull", keyArray(entityTypes));
        assertSegment(ASSET_RULES, "relationTypeKeysFull", keyArray(relationTypes));
        assertSegment(ASSET_RULES, "entityFieldKeysFull", fieldKeyLists(entityTypes, "DOMAIN"));
        assertSegment(ASSET_RULES, "relationFieldKeysFull", fieldKeyLists(relationTypes, "uses_slot"));
    }

    @Test
    @DisplayName("极简模板：label 缺 → 回落类型名，source/target_types 缺 → 回落「? → ?」")
    void deriveFromMinimalTemplate() {
        assertSegment(ASSET_RULES, "entityTypesMinimal",
                Json.stringify(AssetRules.deriveEntityTypes(minimalTemplate())));
        assertSegment(ASSET_RULES, "relationTypesMinimal",
                Json.stringify(AssetRules.deriveRelationTypes(minimalTemplate())));
    }

    @Test
    @DisplayName("模板损坏 / 模板缺失：Node 读文件失败静默空表，Java 侧同为 null 输入")
    void deriveFromUnreadableTemplate() {
        assertSegment(ASSET_RULES, "entityTypesCorrupt", Json.stringify(AssetRules.deriveEntityTypes(null)));
        assertSegment(ASSET_RULES, "relationTypesCorrupt", Json.stringify(AssetRules.deriveRelationTypes(null)));
        assertSegment(ASSET_RULES, "entityTypesMissing", Json.stringify(AssetRules.deriveEntityTypes(null)));
        assertSegment(ASSET_RULES, "relationTypesMissing", Json.stringify(AssetRules.deriveRelationTypes(null)));
    }

    @Test
    @DisplayName("模板缺 node_types：(template.node_types || []) 回落空表，两个方向互不影响")
    void deriveWithoutTypeArrays() {
        ObjectNode edgeOnly = Json.readObject("{\"edge_types\":[]}");
        assertSegment(ASSET_RULES, "entityTypesAbsentNodeTypes",
                Json.stringify(AssetRules.deriveEntityTypes(edgeOnly)));
        assertSegment(ASSET_RULES, "relationTypesAbsentNodeTypes",
                Json.stringify(AssetRules.deriveRelationTypes(edgeOnly)));
    }
}
