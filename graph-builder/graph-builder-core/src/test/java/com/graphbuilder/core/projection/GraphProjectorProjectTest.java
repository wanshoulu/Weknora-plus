package com.graphbuilder.core.projection;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.source.ApplyGolden;
import com.graphbuilder.core.source.SourceModel;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 确定性投影 {@code project}，逐段对齐 {@code parity/dump-apply.js} 的 C 段 golden
 * （Node 侧 {@code tools/graph-projector.js}）。
 *
 * <p>既有的 {@link GraphProjectorTest} 只钉 {@code semanticPayload} / {@code semanticDigest}
 * 两个纯函数；本类补上「源模型 → GraphDocument」这条主干，它是 {@code POST /reviews/apply}
 * 重投影分支的唯一实现，也是 derived（辅助建图同步）模式的落地路径。
 *
 * <p>三处 JS 语义必须一致，否则摘要分叉：
 * <ul>
 *   <li>{@code derived.sceneType} 以 funcId 为键，{@code 10001} 这类数组索引样式键按数值升序枚举
 *       （见 {@link com.graphbuilder.core.json.JsonValues#jsObjectKeys}）；</li>
 *   <li>{@code node.properties && node.properties.scenes} 在 scenes 缺失时产出 {@code undefined}，
 *       JSON 里<b>整个键消失</b>——不是写成 {@code null}；</li>
 *   <li>布局 / review_status / document_id / metadata.status 全部从 {@code previousDocument} 继承，
 *       新键（如 {@code metadata.custom}）保留。</li>
 * </ul>
 */
@DisplayName("确定性投影：project / derived 三件套 / 布局继承 / 摘要")
class GraphProjectorProjectTest {

    private static final ApplyGolden GOLDEN = new ApplyGolden();

    private static final String EXPLICIT_GENERATED_AT = "2020-01-02T03:04:05.000Z";

    private static String segment(String name) {
        return ApplyGolden.segment("projector", name);
    }

    private static void assertSegment(String name, JsonNode actual) {
        assertThat(ApplyGolden.normalize(Json.write(actual)))
                .as("golden.projector.%s", name)
                .isEqualTo(ApplyGolden.normalize(segment(name)));
    }

    private static void assertSegment(String name, String actual) {
        assertThat(ApplyGolden.normalize(actual))
                .as("golden.projector.%s", name)
                .isEqualTo(ApplyGolden.normalize(segment(name)));
    }

    // ── 主干 ──

    @Test
    @DisplayName("基线投影：conflict 表 → 文档 + sourceDigest + stats")
    void basic() {
        assertSegment("basic", GOLDEN.projectedConflict());
    }

    @Test
    @DisplayName("semanticDigest：与既有 GraphProjectorTest 同口径，此处钉真实投影产物")
    void semanticDigest() {
        assertSegment("semanticDigest",
                TextNode.valueOf(GraphProjector.semanticDigest(GOLDEN.projectedConflict().get("document"))));
    }

    @Test
    @DisplayName("空模型：document 为 null + SOURCE_MODEL_EMPTY，不抛异常")
    void emptyModel() {
        assertSegment("emptyModel", GOLDEN.project(SourceModel.normalize(ApplyGolden.model(Json.arr()))));
    }

    @Test
    @DisplayName("无模板：不做字段裁剪，走兜底声明集（与 IdTreeMapper 的 noTemplate 段同源）")
    void noTemplate() {
        assertSegment("noTemplate", GraphProjector.project(GOLDEN.conflict(), Json.obj()));
    }

    @Test
    @DisplayName("relations 表：语义边进文档，stats.relations 各计数对齐")
    void relations() {
        assertSegment("relations", GOLDEN.project(GOLDEN.relations(), "relations.xlsx"));
    }

    @Test
    @DisplayName("capabilities 表：能力注册表落 metadata.v4ResourceRegistries")
    void capabilities() {
        assertSegment("capabilities", GOLDEN.project(GOLDEN.capabilities()));
    }

    @Test
    @DisplayName("脏数据表：excludedRows / skippedRows / duplicateIds 等计数与告警文案")
    void dirtyExcludedRows() {
        ObjectNode projected = GOLDEN.project(GOLDEN.dirty());
        ObjectNode result = Json.obj();
        result.set("warnings", projected.get("warnings"));
        result.set("stats", projected.get("stats"));
        assertSegment("dirtyExcludedRows", result);
    }

    // ── 继承 ──

    @Test
    @DisplayName("previousDocument：document_id / metadata.status / position / review_status 全继承，自定义键保留")
    void inheritLayout() {
        ObjectNode previous = ((ObjectNode) GOLDEN.projectedConflict().get("document")).deepCopy();
        previous.put("document_id", "doc-kept");
        ObjectNode metadata = (ObjectNode) previous.get("metadata");
        metadata.put("status", "published");
        metadata.put("custom", "保留我");
        ObjectNode firstNode = (ObjectNode) previous.get("nodes").get(0);
        ObjectNode position = Json.obj();
        position.put("x", 120);
        position.put("y", 60);
        firstNode.set("position", position);
        firstNode.put("review_status", "approved");
        ((ObjectNode) previous.get("edges").get(0)).put("review_status", "approved");

        ObjectNode options = Json.obj();
        options.set("template", GOLDEN.template());
        options.set("previousDocument", previous);
        assertSegment("inheritLayout", GraphProjector.project(GOLDEN.conflict(), options));
    }

    // ── derived 三件套 ──

    @Test
    @DisplayName("derived：sceneType 覆盖规则推断、relationMeta 补说明（same_as 永不带说明）")
    void derived() {
        ObjectNode derived = derivedOf(ApplyGolden.conflictModel().get("rows"), """
                {
                  "sceneType": {
                    "10001": {"value": "DO", "source": "human"},
                    "10002": {"value": "ASK", "source": "rule"}
                  },
                  "relationMeta": {
                    "10001>10002": {"type": "confusable_with", "note": "余额与明细的口径差异", "source": "llm"},
                    "10002>10001": {"type": "same_as", "note": "不应出现的说明", "source": "llm"}
                  },
                  "capabilityMeta": {
                    "CAP001": {"kind": "api", "riskLevel": "high", "exposure": "internal", "title": "余额查询能力"}
                  }
                }
                """);
        ObjectNode projected = GOLDEN.project(derived);
        assertSegment("derived", projected);

        JsonNode document = projected.get("document");
        ArrayNode scenes = Json.arr();
        for (JsonNode node : document.get("nodes")) {
            ObjectNode entry = Json.obj();
            entry.set("id", node.get("id"));
            // JS 的 `properties && properties.scenes`：scenes 缺失时整个键从 JSON 里消失
            JsonNode properties = node.get("properties");
            if (properties != null && properties.has("scenes")) {
                entry.set("scenes", properties.get("scenes"));
            }
            scenes.add(entry);
        }
        assertSegment("derivedScenesOnly", scenes);

        ArrayNode relationEdges = Json.arr();
        for (JsonNode edge : document.get("edges")) {
            if ("has_child".equals(edge.path("type").asText())) {
                continue;
            }
            ObjectNode entry = Json.obj();
            entry.set("id", edge.get("id"));
            entry.set("type", edge.get("type"));
            entry.set("properties", edge.get("properties"));
            relationEdges.add(entry);
        }
        assertSegment("derivedRelationsOnly", relationEdges);
    }

    @Test
    @DisplayName("derived.relationMeta 只在边自身没有 confusable_note 时兜底")
    void derivedRelations() {
        ObjectNode derived = derivedOf(ApplyGolden.relationModel().get("rows"), """
                {
                  "relationMeta": {
                    "R2>R5": {"type": "confusable_with", "note": "来自 relationMeta 的兜底说明", "source": "llm"},
                    "R3>R2": {"type": "same_as", "note": "same_as 不该出现说明", "source": "llm"},
                    "R2>R4": {"type": "confusable_with", "note": "边自身已有说明，不该被覆盖", "source": "llm"}
                  },
                  "capabilityMeta": {"NOPE": {"kind": "api"}}
                }
                """);
        ArrayNode relationEdges = Json.arr();
        for (JsonNode edge : GOLDEN.project(derived).get("document").get("edges")) {
            if ("has_child".equals(edge.path("type").asText())) {
                continue;
            }
            ObjectNode entry = Json.obj();
            entry.set("type", edge.get("type"));
            entry.set("source", edge.get("source"));
            entry.set("target", edge.get("target"));
            entry.set("properties", edge.get("properties"));
            relationEdges.add(entry);
        }
        assertSegment("derivedRelations", relationEdges);
    }

    @Test
    @DisplayName("derived.capabilityMeta：命中注册表才补字典，未知能力码（CAP_MISSING）不进文档")
    void derivedCapabilityMeta() {
        ObjectNode derived = derivedOf(ApplyGolden.capabilityModel().get("rows"), """
                {
                  "capabilityMeta": {
                    "CAP_Q": {"kind": "api", "riskLevel": "low", "exposure": "public", "title": "查询能力"},
                    "CAP_C": {"kind": "workflow", "riskLevel": "high"},
                    "CAP_MISSING": {"kind": "nope"}
                  }
                }
                """);
        assertSegment("derivedCapabilityMeta",
                GOLDEN.project(derived).get("document").path("metadata").get("v4ResourceRegistries"));
    }

    // ── 选项与摘要工具 ──

    @Test
    @DisplayName("generatedAt 选项能覆盖时钟：这条分支不参与时间戳归一，直接断言原值")
    void generatedAtOption() {
        ObjectNode options = Json.obj();
        options.set("template", GOLDEN.template());
        options.put("generatedAt", EXPLICIT_GENERATED_AT);
        JsonNode metadata = GraphProjector.project(GOLDEN.conflict(), options).get("document").get("metadata");
        assertThat(metadata.path("generated_at").asText()).isEqualTo(EXPLICIT_GENERATED_AT);
        assertSegment("generatedAtOption", metadata);
    }

    @Test
    @DisplayName("stableStringify：键按字典序递归排序，数组保序（摘要口径的地基）")
    void stableStringify() {
        ObjectNode inner = Json.obj();
        inner.put("d", 4);
        inner.put("c", 3);
        ArrayNode array = Json.arr();
        array.add(2);
        array.add(inner);
        ObjectNode value = Json.obj();
        value.put("b", 1);
        value.set("a", array);
        assertSegment("stableStringify", TextNode.valueOf(GraphProjector.stableStringify(value)));
    }

    /** {@code sourceModel.normalize({schema: 2, rows, derived})}。 */
    private static ObjectNode derivedOf(JsonNode rows, String derived) {
        ObjectNode model = Json.obj();
        model.put("schema", 2);
        model.set("rows", rows.deepCopy());
        model.set("derived", Json.read(derived));
        return SourceModel.normalize(model);
    }
}
