package com.graphbuilder.core.source;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * SourceModel → 表格导出规划，对应 {@code tools/source-excel.js}。
 *
 * <p>导出原则是「原样还原」：主表沿用原始表头与列序，未知列原样回写，推导字段只作为
 * <b>扩展列</b>插在锚点列（默认「备注」）之后。因此 {@link #DEFAULT_EXPORT_COLUMNS} 是空表——
 * 场景类型、关系/能力元数据、行状态、源模型摘要这些都是引擎派生状态，不属于业务源表，
 * 默认导出它们会让「导出文档 vs 原始文档」的比对被噪声淹没。模板确需追加时在
 * {@code source_model.export_columns} 显式声明。
 *
 * <p>与 Node 的唯一结构差异：本类<b>不产生字节</b>。{@code XLSX.write} 属于容器序列化，
 * 按 docs/00-migration-plan.md §2.2 隔离在 server 模块的 {@code XlsxWriter} SPI 后面，
 * core 只交出 {@link ExportPlan#aoa()}（表头行 + 数据行）与 {@link ExportPlan#sheetName()}。
 * 这样 core 不感知任何第三方表格库，导出逻辑本身也能纯内存对拍。
 */
public final class SourceExcel {

    /** 全角分号：源表多值列的分隔符，与 {@code SourceModel.splitSemicolon} 的写侧对应。 */
    private static final String SEMICOLON = "；";

    private static final Pattern XLSX_SUFFIX = Pattern.compile("\\.xlsx$", Pattern.CASE_INSENSITIVE);

    /** Excel 工作表名上限 31 字符（超出会被 Excel 拒收），与 Node 的 {@code slice(0, 31)} 同口径。 */
    private static final int SHEET_NAME_MAX_CHARS = 31;

    private static final String DEFAULT_SHEET_NAME = "功能树";

    private SourceExcel() {
    }

    /**
     * 扩展列兜底清单：<b>空</b>。
     *
     * <p>「易混淆功能说明」不在这里——它是源表标准列（{@code columns.confusedNote} 映射），
     * 存在于 {@code model.headers} 中，走原位写值路径（见 {@link #exportSourceModel} 的 inPlace 分支）。
     */
    public static ArrayNode defaultExportColumns() {
        return Json.arr();
    }

    /**
     * 解析模板声明的扩展列清单，对应 {@code exportColumns}。
     *
     * <p>两处 JS 语义必须照抄：字符串项<b>不 trim</b>（{@code {key: item, name: item}} 原样），
     * 对象项才走 {@code text()} 归一并允许 {@code name} 缺省回落到 {@code key}；
     * 之后按 {@code name} 去重，先到先得。
     */
    public static ArrayNode exportColumns(JsonNode template) {
        JsonNode configured = template;
        if (JsonValues.isObject(configured)) {
            configured = configured.get("source_model");
        } else {
            configured = null;
        }
        JsonNode declared = null;
        if (JsonValues.isObject(configured) && JsonValues.isArray(configured.get("export_columns"))) {
            declared = configured.get("export_columns");
        }
        ArrayNode result = Json.arr();
        Set<String> seen = new LinkedHashSet<>();
        for (JsonNode item : declared == null ? defaultExportColumns() : declared) {
            String key;
            String name;
            if (item != null && item.isTextual()) {
                key = item.textValue();
                name = item.textValue();
            } else {
                JsonNode keyNode = JsonValues.isObject(item) ? item.get("key") : null;
                JsonNode nameNode = JsonValues.isObject(item) ? item.get("name") : null;
                key = JsonValues.jsText(keyNode);
                String declaredName = JsonValues.jsText(nameNode);
                name = declaredName.isEmpty() ? JsonValues.jsText(keyNode) : declaredName;
            }
            // JS: filter(item => item.key && item.name)——空串即假值
            if (key.isEmpty() || name.isEmpty() || !seen.add(name)) {
                continue;
            }
            ObjectNode column = Json.obj();
            column.put("key", key);
            column.put("name", name);
            result.add(column);
        }
        return result;
    }

    /** 扩展列插入锚点，对应 {@code exportAnchor}：{@code insert_after} 优先于 {@code after}，都缺省时用「备注」。 */
    public static String exportAnchor(JsonNode template) {
        JsonNode conf = JsonValues.isObject(template) ? template.get("source_model") : null;
        JsonNode anchor = null;
        if (JsonValues.isObject(conf)) {
            anchor = JsonValues.truthy(conf.get("insert_after")) ? conf.get("insert_after") : conf.get("after");
        }
        String value = JsonValues.jsText(anchor);
        return value.isEmpty() ? "备注" : value;
    }

    /**
     * 导出规划：{@code exportSourceModel} 去掉 {@code buffer} 之后的全部产物。
     *
     * @param aoa        表头行 + 数据行，交给 {@code XlsxWriter} 序列化成工作簿
     * @param sheetName  已按 31 字符截断、空则回落「功能树」的最终表名
     * @param headers    输出表头（= {@code aoa} 首行），控制器按它是否为空决定要不要下发摘要头
     * @param extraColumns 模板声明的扩展列全集（含原位写值那些），与 Node 的 {@code extraColumns: allExtras} 一致
     */
    public record ExportPlan(String fileName, String sheetName, ArrayNode headers, ArrayNode extraColumns,
                             ArrayNode aoa, int rowCount, ArrayNode warnings) {
    }

    /**
     * 规划一次导出，对应 {@code exportSourceModel}。
     *
     * <p>列序处理分三步，顺序不可换：
     * <ol>
     *   <li>与标准列<b>同名</b>的扩展列留在原位写值（否则每次导出都改列序，往返后表头对不上源表）；</li>
     *   <li>从业务表头里剔掉其余扩展列名——这是「二次导出」的幂等保证；</li>
     *   <li>剩余扩展列插到锚点列之后，锚点不存在时追加到末尾。</li>
     * </ol>
     *
     * <p>单元格取值三级优先：扩展列（按 {@code allExtras} 的 key 取派生值，<b>不是</b> {@code extras}，
     * 原位标准列也要走这里）→ 标准列（{@code serializeField}）→ 原始单元格原样回写。
     *
     * @param options {@code {template, fileName, sheetName, assetId}}，可为 null
     */
    public static ExportPlan exportSourceModel(JsonNode modelInput, JsonNode options) {
        JsonNode opts = JsonValues.orObject(options);
        ObjectNode model = SourceModel.normalize(modelInput);
        JsonNode columns = model.get("columns");
        ArrayNode allExtras = exportColumns(opts.get("template"));

        List<String> standardNames = new ArrayList<>();
        for (String key : SourceModel.COLUMN_KEYS) {
            standardNames.add(JsonValues.jsString(columns.get(key)));
        }
        Set<String> standardNameSet = new LinkedHashSet<>(standardNames);

        ArrayNode headers = Json.arr();
        JsonNode modelHeaders = model.get("headers");
        if (JsonValues.isArray(modelHeaders) && modelHeaders.size() > 0) {
            headers.addAll((ArrayNode) modelHeaders);
        } else {
            Set<String> unique = new LinkedHashSet<>(standardNames);
            unique.forEach(headers::add);
        }

        List<String> headerNames = new ArrayList<>();
        headers.forEach(header -> headerNames.add(header.asText()));

        Set<String> inPlaceNames = new LinkedHashSet<>();
        for (JsonNode item : allExtras) {
            String name = item.get("name").asText();
            if (standardNameSet.contains(name) && headerNames.contains(name)) {
                inPlaceNames.add(name);
            }
        }
        ArrayNode extras = Json.arr();
        for (JsonNode item : allExtras) {
            if (!inPlaceNames.contains(item.get("name").asText())) {
                extras.add(item.deepCopy());
            }
        }
        Set<String> extraNames = new LinkedHashSet<>();
        extras.forEach(item -> extraNames.add(item.get("name").asText()));

        ArrayNode kept = Json.arr();
        List<String> keptNames = new ArrayList<>();
        for (JsonNode header : headers) {
            if (!extraNames.contains(header.asText())) {
                kept.add(header.deepCopy());
                keptNames.add(header.asText());
            }
        }

        String anchor = exportAnchor(opts.get("template"));
        int insertAt = keptNames.indexOf(anchor);
        insertAt = insertAt >= 0 ? insertAt + 1 : keptNames.size();

        ArrayNode outputHeaders = Json.arr();
        for (int index = 0; index < insertAt; index += 1) {
            outputHeaders.add(kept.get(index).deepCopy());
        }
        extras.forEach(item -> outputHeaders.add(item.get("name").asText()));
        for (int index = insertAt; index < kept.size(); index += 1) {
            outputHeaders.add(kept.get(index).deepCopy());
        }

        Map<String, String> keyByHeader = headerToKey(model);
        ArrayNode warnings = Json.arr();
        ArrayNode aoa = Json.arr();
        aoa.add(outputHeaders);
        int rowCount = 0;
        for (JsonNode row : list(model.get("rows"))) {
            if ("synthesized".equals(JsonValues.asText(row.get("rowStatus")))) {
                // 路径合成节点是引擎补出来的，不写回业务主表
                continue;
            }
            JsonNode raw = row.get("raw");
            if (!JsonValues.isObject(raw) || raw.isEmpty()) {
                warnings.add("第 " + JsonValues.jsString(row.get("rowNumber")) + " 行缺少原始单元格数据，已导出规范值");
            }
            Map<String, JsonNode> extra = extraValues(model, row);
            ArrayNode cells = Json.arr();
            for (JsonNode headerNode : outputHeaders) {
                cells.add(cellOf(headerNode, allExtras, extra, keyByHeader, row));
            }
            aoa.add(cells);
            rowCount += 1;
        }

        String sheetName = firstTruthyText(opts.get("sheetName"),
                model.path("sourceFile").get("sheet"), DEFAULT_SHEET_NAME);
        if (sheetName.length() > SHEET_NAME_MAX_CHARS) {
            sheetName = sheetName.substring(0, SHEET_NAME_MAX_CHARS);
        }
        if (sheetName.isEmpty()) {
            sheetName = DEFAULT_SHEET_NAME;
        }

        String assetId = JsonValues.truthy(opts.get("assetId")) ? JsonValues.jsString(opts.get("assetId")) : "source-model";
        String baseName = JsonValues.truthy(opts.get("fileName"))
                ? JsonValues.jsString(opts.get("fileName"))
                : assetId + "-source.xlsx";
        String fileName = XLSX_SUFFIX.matcher(baseName).find() ? baseName : baseName + ".xlsx";

        return new ExportPlan(fileName, sheetName, outputHeaders, allExtras, aoa, rowCount, warnings);
    }

    /** 单元格取值：扩展列 → 标准列序列化 → 原始单元格原样回写。 */
    private static JsonNode cellOf(JsonNode headerNode, ArrayNode allExtras, Map<String, JsonNode> extra,
                                   Map<String, String> keyByHeader, JsonNode row) {
        String header = headerNode.asText();
        for (JsonNode item : allExtras) {
            if (item.get("name").asText().equals(header)) {
                JsonNode value = extra.get(item.get("key").asText());
                return value == null ? TextNode.valueOf("") : value;
            }
        }
        String key = keyByHeader.get(header);
        if (key != null && !key.isEmpty()) {
            return TextNode.valueOf(serializeField(key, row));
        }
        JsonNode raw = row.get("raw");
        if (JsonValues.isObject(raw) && raw.has(header) && !raw.get(header).isMissingNode()) {
            return cellValue(raw.get(header));
        }
        return TextNode.valueOf("");
    }

    /** JS 的 {@code undefined} / {@code null} 落进 AOA 后读回都是空串，这里统一收敛成 {@code ""}。 */
    private static JsonNode cellValue(JsonNode value) {
        if (value == null || value.isNull() || value.isMissingNode()) {
            return TextNode.valueOf("");
        }
        return value.deepCopy();
    }

    /** {@code Object.create(null)} + 后写覆盖前写：同名列以 {@code COLUMN_KEYS} 中靠后的那个为准。 */
    private static Map<String, String> headerToKey(JsonNode model) {
        Map<String, String> map = new LinkedHashMap<>();
        JsonNode columns = model.get("columns");
        for (String key : SourceModel.COLUMN_KEYS) {
            map.put(JsonValues.jsString(columns.get(key)), key);
        }
        JsonNode boundary = columns.get("boundaryDefinition");
        if (boundary != null && !boundary.isMissingNode()) {
            map.put(JsonValues.jsString(boundary), "boundaryDefinition");
        }
        return map;
    }

    private static String serializeField(String key, JsonNode row) {
        return switch (key) {
            case "funcId" -> JsonValues.asText(row.get("funcId"));
            case "parentId" -> JsonValues.asText(row.get("parentId"));
            case "name" -> JsonValues.asText(row.get("name"));
            case "path" -> JsonValues.asText(row.get("path"));
            case "description" -> JsonValues.asText(row.get("description"));
            case "boundaryDefinition" -> JsonValues.asText(row.get("boundaryDefinition"));
            case "keywords" -> join(row.get("keywords"), SEMICOLON);
            case "termSets" -> join(row.get("termSets"), SEMICOLON);
            case "aliases" -> join(row.get("aliases"), SEMICOLON);
            case "negatives" -> join(row.get("negatives"), SEMICOLON);
            case "capability" -> join(row.get("capabilityRefs"), ",");
            case "jumpParams" -> JsonValues.asText(row.get("jumpParam"));
            case "intentFlag" -> SourceModel.intentFlagText(boolOrNull(row.get("intentFlag")));
            case "level" -> JsonValues.asText(row.get("level"));
            case "sameId" -> join(row.get("sameIds"), SEMICOLON);
            case "samePath" -> join(row.get("samePaths"), SEMICOLON);
            case "confusedId" -> join(row.get("confusedIds"), SEMICOLON);
            case "confusedPath" -> join(row.get("confusedPaths"), SEMICOLON);
            case "confusedNote" -> join(row.get("confusedNotes"), SEMICOLON);
            default -> "";
        };
    }

    private static Boolean boolOrNull(JsonNode value) {
        return value != null && value.isBoolean() ? value.booleanValue() : null;
    }

    private static String join(JsonNode array, String separator) {
        List<String> parts = new ArrayList<>();
        for (JsonNode item : list(array)) {
            parts.add(JsonValues.jsString(item));
        }
        return String.join(separator, parts);
    }

    private static List<JsonNode> list(JsonNode array) {
        List<JsonNode> items = new ArrayList<>();
        if (JsonValues.isArray(array)) {
            array.forEach(items::add);
        }
        return items;
    }

    /** 派生列取值：场景类型、易混淆说明、关系/能力元数据、行状态、源模型摘要。 */
    private static Map<String, JsonNode> extraValues(JsonNode model, JsonNode row) {
        JsonNode derived = JsonValues.orObject(model.get("derived"));
        String funcId = JsonValues.asText(row.get("funcId"));
        JsonNode scene = derived.path("sceneType").get(funcId);
        boolean hasScene = JsonValues.truthy(scene);
        List<JsonNode[]> relations = relationEntries(derived, funcId);

        // 易混淆说明取值优先级与投影一致：源表列（row.confusedNotes）优先，其次 derived.relationMeta.note
        Map<String, String> noteByTarget = new LinkedHashMap<>();
        for (JsonNode[] entry : relations) {
            JsonNode meta = entry[3];
            if (!JsonValues.isObject(meta) || !"confusable_with".equals(JsonValues.asText(meta.get("type")))) {
                continue;
            }
            String from = JsonValues.asText(entry[1]);
            String to = JsonValues.asText(entry[2]);
            String targetId = from.equals(funcId) ? to : from;
            JsonNode noteNode = JsonValues.truthy(meta.get("note")) ? meta.get("note") : meta.get("confusable_note");
            String note = JsonValues.jsText(noteNode);
            if (!note.isEmpty()) {
                noteByTarget.put(targetId, note);
            }
        }
        List<JsonNode> notes = list(row.get("confusedNotes"));
        List<String> noteCells = new ArrayList<>();
        List<JsonNode> confusedIds = list(row.get("confusedIds"));
        for (int index = 0; index < confusedIds.size(); index += 1) {
            String targetId = JsonValues.jsString(confusedIds.get(index));
            String fromRow = index < notes.size() ? JsonValues.jsText(notes.get(index)) : "";
            noteCells.add(fromRow.isEmpty() ? noteByTarget.getOrDefault(targetId, "") : fromRow);
        }

        ObjectNode relationMeta = Json.obj();
        for (JsonNode[] entry : relations) {
            relationMeta.set(JsonValues.asText(entry[0]), cellValue(entry[3]));
        }
        ObjectNode capabilityMeta = Json.obj();
        JsonNode capabilityMetaSource = derived.get("capabilityMeta");
        for (JsonNode code : list(row.get("capabilityRefs"))) {
            String codeText = JsonValues.jsString(code);
            JsonNode meta = JsonValues.isObject(capabilityMetaSource) ? capabilityMetaSource.get(codeText) : null;
            if (JsonValues.truthy(meta)) {
                capabilityMeta.set(codeText, meta.deepCopy());
            }
        }

        Map<String, JsonNode> extra = new LinkedHashMap<>();
        extra.put("scene_type", hasScene ? cellValue(scene.get("value")) : TextNode.valueOf(""));
        extra.put("scene_type_source", hasScene ? cellValue(scene.get("source")) : TextNode.valueOf(""));
        extra.put("confused_note", TextNode.valueOf(String.join(SEMICOLON, noteCells)));
        extra.put("relation_meta", TextNode.valueOf(relationMeta.isEmpty() ? "" : Json.stringify(relationMeta)));
        extra.put("capability_meta", TextNode.valueOf(capabilityMeta.isEmpty() ? "" : Json.stringify(capabilityMeta)));
        extra.put("row_status", cellValue(row.get("rowStatus")));
        extra.put("source_digest", cellValue(model.get("canonicalDigest")));
        return extra;
    }

    /**
     * 收集与 {@code funcId} 相关的关系元数据条目，对应 {@code relationEntries}。
     *
     * <p>键形如 {@code "10002>10001"}；{@code split('>')} 在 JS 里按<b>全部</b>分隔符切，
     * 只取前两段，所以 {@code "a>b>c"} 的 from/to 是 {@code a}/{@code b}，第三段被丢弃。
     * 遍历顺序必须走 {@link JsonValues#jsObjectKeys}：能力码理论上可以是纯数字串，
     * 那种键在 JS 里会按数值升序排到最前面。
     */
    private static List<JsonNode[]> relationEntries(JsonNode derived, String funcId) {
        JsonNode meta = JsonValues.truthy(derived.get("relationMeta")) ? derived.get("relationMeta") : Json.obj();
        List<JsonNode[]> result = new ArrayList<>();
        if (!JsonValues.isObject(meta)) {
            return result;
        }
        ObjectNode object = (ObjectNode) meta;
        List<String> keys = new ArrayList<>();
        object.fieldNames().forEachRemaining(keys::add);
        for (String key : JsonValues.jsObjectKeys(keys)) {
            String[] parts = key.split(">", -1);
            String to = parts.length > 1 ? parts[1] : null;
            if (!parts[0].equals(funcId) && (to == null || !to.equals(funcId))) {
                continue;
            }
            result.add(new JsonNode[]{TextNode.valueOf(key), TextNode.valueOf(parts[0]),
                    to == null ? NullNode.getInstance() : TextNode.valueOf(to), object.get(key)});
        }
        return result;
    }

    /** {@code a || b || fallback} 的文本版：按 JS 真值语义挑第一个非假值。 */
    private static String firstTruthyText(JsonNode first, JsonNode second, String fallback) {
        if (JsonValues.truthy(first)) {
            return JsonValues.jsString(first);
        }
        return JsonValues.truthy(second) ? JsonValues.jsString(second) : fallback;
    }
}
