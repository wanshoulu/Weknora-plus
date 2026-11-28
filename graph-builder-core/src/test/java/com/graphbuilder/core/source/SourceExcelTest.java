package com.graphbuilder.core.source;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 源表导出规划对拍：28 个场景取自 {@code parity/dump-docparse.js} C 段，golden 由 Node 版
 * {@code tools/source-excel.js} 实跑产出。
 *
 * <p>比对的是<b>读回后的 AOA</b>而不是字节流：SheetJS 与 Java 侧的 {@code XlsxWriter} 写出的
 * ZIP 容器（压缩级别、条目顺序、时间戳）必然不同，逐字节比对没有意义。golden 里的
 * {@code bufferBytes} / {@code bufferSha256} 只供人工排查，这里显式剔除。
 *
 * <p>导出契约的要点全部钉在这批场景上：列序幂等（二次导出不重复追加扩展列）、原位标准列不被
 * 搬到锚点后、合成行不写回、缺 raw 时逐行告警、扩展列的派生值（含 JSON 串）按插入序序列化。
 */
@DisplayName("源表导出规划：扩展列 / 锚点插列 / 列序幂等 / 派生列取值")
class SourceExcelTest {

    // ── golden 比对 ──

    /** 去掉字节流指纹后的 golden 期望值（{@code {fileName,headers,extraColumns,rowCount,warnings,aoa}}）。 */
    private static String expected(String name) {
        ObjectNode node = (ObjectNode) Json.read(DocParseGolden.segment("sourceExcel", name));
        node.remove("bufferBytes");
        node.remove("bufferSha256");
        return Json.write(node);
    }

    /** 与 dump 脚本的 {@code exportOf} 同构，只是 {@code aoa} 直接取规划结果而不是读回字节。 */
    private static String actual(SourceExcel.ExportPlan plan) {
        ObjectNode result = Json.obj();
        result.put("fileName", plan.fileName());
        result.set("headers", plan.headers());
        result.set("extraColumns", plan.extraColumns());
        result.put("rowCount", plan.rowCount());
        result.set("warnings", plan.warnings());
        ObjectNode sheet = Json.obj();
        sheet.put("name", plan.sheetName());
        sheet.set("aoa", plan.aoa());
        ArrayNode sheets = Json.arr();
        sheets.add(sheet);
        result.set("aoa", sheets);
        return Json.write(result);
    }

    private static SourceExcel.ExportPlan exportOf(String name, JsonNode model, ObjectNode options) {
        SourceExcel.ExportPlan plan = SourceExcel.exportSourceModel(model, options);
        assertThat(actual(plan)).as("sourceExcel.%s", name).isEqualTo(expected(name));
        return plan;
    }

    private static ObjectNode template(ObjectNode sourceModelConf) {
        ObjectNode template = Json.obj();
        template.set("source_model", sourceModelConf);
        return template;
    }

    private static ObjectNode options(String... keyValues) {
        ObjectNode options = Json.obj();
        for (int index = 0; index + 1 < keyValues.length; index += 2) {
            options.put(keyValues[index], keyValues[index + 1]);
        }
        return options;
    }

    private static ArrayNode columns(JsonNode... items) {
        ArrayNode array = Json.arr();
        for (JsonNode item : items) {
            array.add(item);
        }
        return array;
    }

    private static ObjectNode column(String key, String name) {
        ObjectNode column = Json.obj();
        if (key != null) {
            column.put("key", key);
        }
        if (name != null) {
            column.put("name", name);
        }
        return column;
    }

    private static ObjectNode sourceModelConf(ArrayNode exportColumns, String insertAfter, String after) {
        ObjectNode conf = Json.obj();
        if (exportColumns != null) {
            conf.set("export_columns", exportColumns);
        }
        if (insertAfter != null) {
            conf.put("insert_after", insertAfter);
        }
        if (after != null) {
            conf.put("after", after);
        }
        return conf;
    }

    // ── 扩展列清单 ──

    @Test
    @DisplayName("兜底清单为空：导出原则是原样还原，不隐式追加引擎内部列")
    void defaultColumns() {
        assertThat(Json.write(SourceExcel.defaultExportColumns()))
                .isEqualTo(DocParseGolden.segment("sourceExcel", "defaultExportColumns"));
        assertThat(Json.write(SourceExcel.exportColumns(null)))
                .isEqualTo(DocParseGolden.segment("sourceExcel", "exportColumnsNoTemplate"));
        assertThat(Json.write(SourceExcel.exportColumns(Json.obj())))
                .isEqualTo(DocParseGolden.segment("sourceExcel", "exportColumnsEmpty"));
    }

    @Test
    @DisplayName("清单解析：字符串项不 trim、对象项 name 回落 key、空键丢弃、按 name 去重")
    void columnShapes() {
        assertThat(Json.write(SourceExcel.exportColumns(template(
                sourceModelConf(columns(TextNode.valueOf("scene_type"), TextNode.valueOf("row_status")), null, null)))))
                .isEqualTo(DocParseGolden.segment("sourceExcel", "exportColumnsStrings"));

        assertThat(Json.write(SourceExcel.exportColumns(template(sourceModelConf(
                columns(column("scene_type", "场景类型"), column("row_status", "行状态")), null, null)))))
                .isEqualTo(DocParseGolden.segment("sourceExcel", "exportColumnsObjects"));

        assertThat(Json.write(SourceExcel.exportColumns(template(sourceModelConf(
                columns(column("scene_type", null), column(null, "只有名字"), column("", "空键")), null, null)))))
                .isEqualTo(DocParseGolden.segment("sourceExcel", "exportColumnsNameFallback"));

        assertThat(Json.write(SourceExcel.exportColumns(template(sourceModelConf(
                columns(column("scene_type", "场景类型"), column("row_status", "场景类型")), null, null)))))
                .isEqualTo(DocParseGolden.segment("sourceExcel", "exportColumnsDedupe"));

        ObjectNode notArray = sourceModelConf(null, null, null);
        notArray.put("export_columns", "scene_type");
        assertThat(Json.write(SourceExcel.exportColumns(template(notArray))))
                .isEqualTo(DocParseGolden.segment("sourceExcel", "exportColumnsNotArray"));
    }

    @Test
    @DisplayName("锚点：insert_after 优先于 after，都缺省或全空白时回落「备注」")
    void anchors() {
        assertThat(Json.write(TextNode.valueOf(SourceExcel.exportAnchor(null))))
                .isEqualTo(DocParseGolden.segment("sourceExcel", "anchorDefault"));
        assertThat(Json.write(TextNode.valueOf(SourceExcel.exportAnchor(
                template(sourceModelConf(null, "功能名称", null))))))
                .isEqualTo(DocParseGolden.segment("sourceExcel", "anchorInsertAfter"));
        assertThat(Json.write(TextNode.valueOf(SourceExcel.exportAnchor(
                template(sourceModelConf(null, null, "业务功能说明/描述"))))))
                .isEqualTo(DocParseGolden.segment("sourceExcel", "anchorAfter"));
        assertThat(Json.write(TextNode.valueOf(SourceExcel.exportAnchor(
                template(sourceModelConf(null, "功能名称", "备注"))))))
                .isEqualTo(DocParseGolden.segment("sourceExcel", "anchorInsertAfterWins"));
        assertThat(Json.write(TextNode.valueOf(SourceExcel.exportAnchor(
                template(sourceModelConf(null, "   ", null))))))
                .isEqualTo(DocParseGolden.segment("sourceExcel", "anchorBlank"));
    }

    // ── 导出规划 ──

    @Test
    @DisplayName("无模板：三列原样还原，逐行告警缺原始单元格")
    void exportNoTemplate() {
        exportOf("exportNoTemplate", SourceModel.normalize(DocParseGolden.conflictModel()), Json.obj());
    }

    @Test
    @DisplayName("扩展列插在锚点列之后；锚点不存在时追加到末尾")
    void exportWithExtrasAndMissingAnchor() {
        ObjectNode conflict = SourceModel.normalize(DocParseGolden.conflictModel());
        exportOf("exportWithExtras", conflict, options()
                .set("template", template(sourceModelConf(
                        columns(column("scene_type", "场景类型"), column("row_status", "行状态")), "功能名称", null))));
        exportOf("exportAnchorMissing", conflict, options()
                .set("template", template(sourceModelConf(columns(TextNode.valueOf("scene_type")), "不存在的列", null))));
    }

    @Test
    @DisplayName("文件名：无 .xlsx 后缀时补上（大小写不敏感），缺省用 assetId 兜底")
    void exportFileNames() {
        ObjectNode conflict = SourceModel.normalize(DocParseGolden.conflictModel());
        ObjectNode withAsset = options("fileName", "自定义名字", "assetId", "asset-a");
        exportOf("exportFileName", conflict, withAsset);
        exportOf("exportFileNameWithExt", conflict, options("fileName", "already.XLSX"));
        exportOf("exportAssetIdFallback", conflict, options("assetId", "asset-zz"));
    }

    @Test
    @DisplayName("表名：显式 sheetName 优先，超 31 字符截断")
    void exportSheetNames() {
        ObjectNode conflict = SourceModel.normalize(DocParseGolden.conflictModel());
        exportOf("exportSheetNameOption", conflict, options("sheetName", "自定义表名"));
        exportOf("exportSheetNameLong", conflict,
                options("sheetName", "一二三四五六七八九十一二三四五六七八九十一二三四五六七八九十一二三"));
    }

    @Test
    @DisplayName("表头为空时回落到全部标准列（按 COLUMN_KEYS 去重保序）")
    void exportEmptyHeaders() {
        ArrayNode rows = Json.arr();
        rows.add(DocParseGolden.row(1, "10001", "", "余额查询"));
        exportOf("exportEmptyHeaders", SourceModel.normalize(DocParseGolden.model(rows, new String[0])), Json.obj());
    }

    @Test
    @DisplayName("列序幂等：把上一次导出的表头喂回去，扩展列不会被重复追加")
    void exportRoundTrip() {
        ObjectNode template = template(sourceModelConf(columns(column("scene_type", "场景类型")), "功能名称", null));
        ObjectNode conflict = SourceModel.normalize(DocParseGolden.conflictModel());
        SourceExcel.ExportPlan first = exportOf("exportFirstPass", conflict,
                options().set("template", template));

        // dump 脚本的还原方式：读回 AOA，首行当表头，其余行按列号拼回 {rowNumber, <表头>: 单元格}
        ArrayNode headerRow = (ArrayNode) first.aoa().get(0);
        List<String> headers = new ArrayList<>();
        headerRow.forEach(header -> headers.add(header.asText()));
        ArrayNode rows = Json.arr();
        for (int index = 1; index < first.aoa().size(); index += 1) {
            ObjectNode row = Json.obj();
            row.put("rowNumber", index);
            ArrayNode cells = (ArrayNode) first.aoa().get(index);
            for (int column = 0; column < headers.size(); column += 1) {
                row.set(headers.get(column), cells.get(column));
            }
            rows.add(row);
        }
        ObjectNode roundTrip = Json.obj();
        roundTrip.put("schema", 1);
        roundTrip.set("headers", headerRow.deepCopy());
        roundTrip.set("rows", rows);
        exportOf("exportSecondPass", SourceModel.normalize(roundTrip), options().set("template", template));
    }

    @Test
    @DisplayName("合成行不写回业务主表；删掉 raw 后逐行告警且值取规范化字段")
    void exportRowStatusAndMissingRaw() {
        ArrayNode rows = Json.arr();
        rows.add(DocParseGolden.row(1, "10001", "", "余额查询"));
        ObjectNode synthesized = DocParseGolden.row(2, "SYN1", "10001", "合成节点");
        synthesized.put("rowStatus", "synthesized");
        rows.add(synthesized);
        exportOf("exportSynthesizedSkipped", SourceModel.normalize(DocParseGolden.model(rows)), Json.obj());

        ObjectNode noRaw = SourceModel.normalize(DocParseGolden.conflictModel());
        ((ArrayNode) noRaw.get("rows")).forEach(row -> ((ObjectNode) row).remove("raw"));
        exportOf("exportMissingRaw", noRaw, Json.obj());
    }

    @Test
    @DisplayName("派生列：场景类型/来源、易混淆说明、关系与能力元数据（JSON 串按插入序）、行状态、摘要")
    void exportDerivedColumns() {
        ObjectNode model = SourceModel.normalize(DocParseGolden.conflictModel());
        ObjectNode derived = Json.obj();
        ObjectNode sceneType = Json.obj();
        ObjectNode query = Json.obj();
        query.put("value", "QUERY");
        query.put("source", "rule");
        sceneType.set("10001", query);
        ObjectNode doScene = Json.obj();
        doScene.put("value", "DO");
        doScene.put("source", "explicit");
        sceneType.set("10003", doScene);
        derived.set("sceneType", sceneType);
        ObjectNode relationMeta = Json.obj();
        ObjectNode confusable = Json.obj();
        confusable.put("type", "confusable_with");
        confusable.put("note", "来自 derived 的说明");
        relationMeta.set("10002>10001", confusable);
        derived.set("relationMeta", relationMeta);
        ObjectNode capabilityMeta = Json.obj();
        ObjectNode capability = Json.obj();
        capability.put("id", "CAP001");
        capability.put("title", "余额查询");
        capability.put("kind", "query");
        capabilityMeta.set("CAP001", capability);
        derived.set("capabilityMeta", capabilityMeta);
        model.set("derived", derived);

        ArrayNode exportColumns = columns(
                column("scene_type", "场景类型"), column("scene_type_source", "场景来源"),
                column("confused_note", "易混淆功能说明"), column("relation_meta", "关系元数据"),
                column("capability_meta", "能力元数据"), column("row_status", "行状态"),
                column("source_digest", "源模型摘要"), column("unknown_key", "未知键"));
        exportOf("exportDerived", SourceModel.normalize(model),
                options().set("template", template(sourceModelConf(exportColumns, "功能名称", null))));
    }

    @Test
    @DisplayName("与标准列同名的扩展列留在原位写值，不搬到锚点后（否则每次导出都改列序）")
    void exportInPlaceStandardColumn() {
        ObjectNode conflict = DocParseGolden.conflictModel();
        conflict.set("headers", columns(TextNode.valueOf("功能ID"), TextNode.valueOf("功能名称"),
                TextNode.valueOf("上级功能ID"), TextNode.valueOf("易混淆的功能id"), TextNode.valueOf("易混淆关系说明")));
        ObjectNode withNoteColumn = SourceModel.normalize(conflict);
        exportOf("exportInPlaceStandardColumn", withNoteColumn, options().set("template",
                template(sourceModelConf(columns(column("confused_note", "易混淆关系说明"),
                        column("scene_type", "场景类型")), "功能名称", null))));
    }
}
