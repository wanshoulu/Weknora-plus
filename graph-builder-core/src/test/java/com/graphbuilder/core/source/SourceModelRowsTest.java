package com.graphbuilder.core.source;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.projection.GraphProjector;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 源表行化（{@code toRows}）与图谱反推（{@code fromGraphDocument}），逐段对齐
 * {@code parity/dump-apply.js} 的 A 段 golden（Node 侧 {@code tools/source-model.js}）。
 *
 * <p>这两个方法是「源表 ↔ 图谱」双向映射的两端，也是 {@code POST /reviews/apply} 的硬依赖：
 * 应用审核补丁时要先把源模型行化喂给投影器重投影，derived 模式下还要反过来从图谱文档
 * 反推出一份源模型。任何一处口径漂移都会让「应用一次审核」在两个版本之间产出不同的草稿。
 *
 * <p>反推段刻意用 <b>Java 侧</b> {@link GraphProjector#project} 的产物当输入，而不是 golden 里
 * Node 侧的投影结果——这样「投影 → 反推 → 再投影」的幂等断言同时校验了两个模块，
 * 单独喂 Node 产物会把投影器的偏差藏起来。
 */
@DisplayName("源表行化与图谱反推：toRows / fromGraphDocument")
class SourceModelRowsTest {

    private static final ApplyGolden GOLDEN = new ApplyGolden();

    private static String segment(String name) {
        return ApplyGolden.segment("sourceRows", name);
    }

    private static void assertSegment(String name, JsonNode actual) {
        assertThat(ApplyGolden.normalize(Json.write(actual)))
                .as("golden.sourceRows.%s", name)
                .isEqualTo(ApplyGolden.normalize(segment(name)));
    }

    private static void assertSegment(String name, String actual) {
        assertThat(ApplyGolden.normalize(actual))
                .as("golden.sourceRows.%s", name)
                .isEqualTo(ApplyGolden.normalize(segment(name)));
    }

    // ── toRows ──

    @Test
    @DisplayName("toRows：规范化模型 + 表头文本行 + 列名映射三件套")
    void toRowsConflict() {
        assertSegment("toRowsConflict", GOLDEN.prepared(GOLDEN.conflict()));
    }

    @Test
    @DisplayName("toRows：columns 的键序固定为 18 个规范字段名（下游按名取值，序变了摘要就变）")
    void toRowsColumnKeys() {
        ArrayNode keys = Json.arr();
        GOLDEN.prepared(GOLDEN.conflict()).get("columns").fieldNames()
                .forEachRemaining(keys::add);
        assertSegment("toRowsColumnKeys", keys);
    }

    @Test
    @DisplayName("toRows：自定义列映射（编号/名称/关联问法）——行按表头文本落键，columns 跟着改")
    void toRowsCustomColumns() {
        ArrayNode rows = Json.arr();
        rows.add(ApplyGolden.list(ApplyGolden.row(1, "X1", "", "甲"), "aliases", "问甲"));
        ObjectNode model = Json.obj();
        model.put("schema", 2);
        model.set("columns", ApplyGolden.columns("funcId", "编号", "name", "名称", "aliases", "关联问法"));
        ArrayNode headers = Json.arr();
        headers.add("编号");
        headers.add("名称");
        headers.add("上级功能ID");
        headers.add("关联问法");
        model.set("headers", headers);
        model.set("rows", rows);
        assertSegment("toRowsCustomColumns", GOLDEN.prepared(SourceModel.normalize(model)));
    }

    @Test
    @DisplayName("toRows：只有 RENDERABLE_STATUS 的行进投影，deprecated 行仍留在 model.rows 里")
    void toRowsFiltersNonRenderable() {
        String funcIdColumn = ApplyGolden.columns().get("funcId").asText();
        ArrayNode renderable = Json.arr();
        for (JsonNode row : GOLDEN.prepared(GOLDEN.dirty()).get("rows")) {
            renderable.add(row.get(funcIdColumn).asText());
        }
        ArrayNode allRows = Json.arr();
        for (JsonNode row : GOLDEN.dirty().get("rows")) {
            allRows.add(row.get("funcId").asText() + ":" + row.get("rowStatus").asText());
        }
        ObjectNode result = Json.obj();
        result.set("renderable", renderable);
        result.set("allRows", allRows);
        assertSegment("toRowsFiltersNonRenderable", result);
    }

    @Test
    @DisplayName("toRows：空表不炸，rows 为空数组而 columns 依旧齐全")
    void toRowsEmpty() {
        assertSegment("toRowsEmpty", GOLDEN.prepared(SourceModel.normalize(ApplyGolden.model(Json.arr()))));
    }

    // ── fromGraphDocument ──

    @Test
    @DisplayName("fromGraphDocument：投影 → 反推 → 再投影，摘要回到同一份（幂等性是本段最值钱的断言）")
    void fromGraphDocumentRoundTrip() {
        ObjectNode document = (ObjectNode) GOLDEN.projectedConflict().get("document");
        ObjectNode derived = SourceModel.fromGraphDocument(document, options("origin", "graph-backfill"));

        assertSegment("fromGraphDocument", derived);
        assertSegment("fromGraphDocumentWarnings", derived.get("warnings"));

        ObjectNode digests = Json.obj();
        digests.put("original", GOLDEN.conflict().get("canonicalDigest").asText());
        digests.put("derived", derived.get("canonicalDigest").asText());
        digests.put("reprojected", GOLDEN.project(derived, "conflict.xlsx").get("sourceDigest").asText());
        assertSegment("fromGraphDocumentDigestStable", digests);
    }

    @Test
    @DisplayName("fromGraphDocument：带 previous 时沿用 origin / 原表头 / 行号，warnings 消失")
    void fromGraphDocumentWithPrevious() {
        ObjectNode document = (ObjectNode) GOLDEN.projectedConflict().get("document");
        ObjectNode options = Json.obj();
        options.set("previous", GOLDEN.conflict());
        options.put("origin", "sync");
        assertSegment("fromGraphDocumentWithPrevious", SourceModel.fromGraphDocument(document, options));
    }

    @Test
    @DisplayName("fromGraphDocument：语义关系边还原成 sameIds / confusedIds / confusedNotes 列")
    void fromGraphDocumentRelations() {
        ObjectNode document = (ObjectNode) GOLDEN.project(GOLDEN.relations(), "relations.xlsx").get("document");
        assertSegment("fromGraphDocumentRelations",
                SourceModel.fromGraphDocument(document, options("origin", "graph-backfill")));
    }

    @Test
    @DisplayName("fromGraphDocument：空图谱 → 空模型（origin 回落 backfill，不抛异常）")
    void fromGraphDocumentEmpty() {
        ObjectNode document = Json.obj();
        document.set("nodes", Json.arr());
        document.set("edges", Json.arr());
        assertSegment("fromGraphDocumentEmpty", SourceModel.fromGraphDocument(document, Json.obj()));
    }

    @Test
    @DisplayName("fromGraphDocument：节点缺 func_id 锚点时保留行并给出生成 ID，源文件名/表名从 metadata 取")
    void fromGraphDocumentNoFuncId() {
        ObjectNode properties = Json.obj();
        properties.put("title", "无锚点节点");
        properties.put("scenes", "[]");
        ObjectNode node = Json.obj();
        node.put("id", "LEAF:abc");
        node.put("type", "LEAF");
        node.set("properties", properties);
        ArrayNode nodes = Json.arr();
        nodes.add(node);
        ObjectNode metadata = Json.obj();
        metadata.put("sourceFileName", "orphan.xlsx");
        metadata.put("sheetName", "S1");
        metadata.put("generated_at", ApplyGolden.FIXED_NOW);
        ObjectNode document = Json.obj();
        document.set("nodes", nodes);
        document.set("edges", Json.arr());
        document.set("metadata", metadata);
        assertSegment("fromGraphDocumentNoFuncId", SourceModel.fromGraphDocument(document, Json.obj()));
    }

    private static ObjectNode options(String key, String value) {
        ObjectNode options = Json.obj();
        options.put(key, value);
        return options;
    }
}
