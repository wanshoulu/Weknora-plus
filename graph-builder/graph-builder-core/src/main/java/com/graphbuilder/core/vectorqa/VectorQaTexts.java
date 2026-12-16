package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.text.JsNumbers;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 按字段配置抽取待向量化的文本，对应 Node {@code tools/vector-qa/texts.js} 的
 * {@code cellText} / {@code splitCell} / {@code extractTexts} / {@code buildPreview} /
 * {@code uniqueTexts} / {@code queryWarnings} / {@code withoutIds}（配置那一半在
 * {@link VectorQaConfig}）。
 *
 * <p>抽取口径（方案 v0.3 §4.2）：每行取 ID（trim，空 ID 行按「整行空」与「有内容但没 ID」
 * 分别计入 {@code blankRows} 与 {@code invalidRows}）；每个字段转字符串 → 按 {@code separators}
 * <b>依次</b>拆分 → 每段 trim → 去空串与 {@code emptyValues}（后者记进 {@code placeholders}）；
 * <b>同一 ID 内</b>相同文本只留一条并把来源列/类型追加进 {@code fields} / {@code kinds}，
 * <b>跨 ID</b> 的重复全部保留（重复文本检查要用），到向量化时才全局去重。
 *
 * <p>五处必须逐字照抄的 JS 口径：
 * <ul>
 *   <li><b>{@code cellText} 是 {@code String(value)}</b>，数值走 ECMA 的
 *       {@code Number::toString}（{@link JsNumbers#toString}）。⚠ <b>不能</b>用
 *       {@link JsonValues#jsString}：它对数字走 {@link Json#numberText}，而后者在
 *       {@code |x| >= 1e21} 时退回 {@code Double.toString} ⇒ 给出 {@code "1.0E21"}，
 *       JS 的 {@code String(1e21)} 是 {@code "1e+21"}（台账 #222，golden 用例
 *       {@code texts.splitCellNumberExponential} 钉住）；</li>
 *   <li><b>trim 用 JS 宽空白集</b>（{@link JsonValues#jsTrim}，含 U+00A0 / U+3000 /
 *       U+FEFF / U+2028），{@code String.trim()} 只吃 {@code <= U+0020}（台账 #148 / #177）；</li>
 *   <li><b>{@code split} 的分隔符是字面量不是正则</b>：{@code ['::']} 要能切，
 *       {@code ['']} 会把串拆成 UTF-16 码元，而且 {@code ''.split('')} 是 <b>[]</b>
 *       而不是 {@code ['']} ⇒ 一律走 {@link #splitLiteral}，绝不能用 {@code String.split}；</li>
 *   <li><b>行可以比表头短</b>：{@code row[idx]} 越界是 {@code undefined} ⇒ 空串
 *       （{@link VectorQaSheet#cellAt}）；</li>
 *   <li><b>行号从 2 起</b>：表头算第 1 行（{@code const rowNumber = r + 2}，
 *       机械抽取串 {@code rowNumberSource} 钉住）。</li>
 * </ul>
 */
public final class VectorQaTexts {

    /** 空 ID 但有内容的行的原因文案（{@code invalidRows[].reason}）。 */
    public static final String REASON_EMPTY_ID = "ID 为空";

    /**
     * 行号偏移：表头算第 1 行，所以第 {@code r} 条数据行（0 基）的行号是 {@code r + 2}。
     * 对应 Node 的 {@code const rowNumber = r + 2}（机械抽取串 {@code rowNumberSource} 钉住）。
     */
    public static final int ROW_NUMBER_OFFSET = 2;

    private VectorQaTexts() {
    }

    /** 抽取结果：{@code { ids, invalidRows, blankRows }}。 */
    public record Extracted(List<IdRecord> ids, List<InvalidRow> invalidRows, int blankRows) {

        /** 键序固定为 {@code ids / invalidRows / blankRows}（Node 的 {@code withoutIds} 用展开保留原序）。 */
        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            ArrayNode idArray = out.putArray("ids");
            ids.forEach(record -> idArray.add(record.toJson()));
            ArrayNode invalidArray = out.putArray("invalidRows");
            invalidRows.forEach(row -> invalidArray.add(row.toJson()));
            out.put("blankRows", blankRows);
            return out;
        }

        /**
         * {@code store.readJsonSafe(texts.json)} → {@link Extracted}（批次 V6 的 worker用）。
         *
         * <p>⚠ <b>缺键一律给零值而不是抛</b>：Node 侧读回来的就是个普通对象，
         * {@code buildDataset} 只碰 {@code ids[].id / .name / .texts}，所以「少一个
         * {@code fieldCounts}」在 Node 那边根本不可观测 ⇒ Java 也不能因为对拍语料是精简形状
         * （{@code {id,name,texts}} 三键）就抛。生产路径上 {@code texts.json} 恒为
         * {@link #toJson} 的六键全形状，往返由 {@code VectorQaWorkerTest} 的 Java-only 断言钉。
         */
        public static Extracted fromJson(JsonNode node) {
            List<IdRecord> idRecords = new ArrayList<>();
            List<InvalidRow> invalid = new ArrayList<>();
            if (node != null) {
                node.path("ids").forEach(item -> idRecords.add(IdRecord.fromJson(item)));
                node.path("invalidRows").forEach(item -> invalid.add(InvalidRow.fromJson(item)));
            }
            return new Extracted(idRecords, invalid, node == null ? 0 : node.path("blankRows").asInt());
        }
    }

    /**
     * 一个 ID 的抽取结果。
     *
     * <p>{@code fieldCounts} 只数<b>留下的</b>文本（占位值不算），键序 = 配置里的字段顺序，
     * 重复列名时后者覆盖前者（与 JS 对象赋值同口径）。
     */
    public record IdRecord(String id, String name, int rowNumber, List<TextItem> texts,
                           Map<String, Integer> fieldCounts, List<Placeholder> placeholders) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("id", id);
            out.put("name", name);
            out.put("rowNumber", rowNumber);
            ArrayNode textArray = out.putArray("texts");
            texts.forEach(text -> textArray.add(text.toJson()));
            ObjectNode counts = out.putObject("fieldCounts");
            fieldCounts.forEach((column, kept) -> counts.put(column, kept));
            ArrayNode placeholderArray = out.putArray("placeholders");
            placeholders.forEach(placeholder -> placeholderArray.add(placeholder.toJson()));
            return out;
        }

        /** {@link Extracted#fromJson} 的一条；{@code fieldCounts} 的<b>键序照 JSON 原序</b>保留。 */
        public static IdRecord fromJson(JsonNode node) {
            List<TextItem> items = new ArrayList<>();
            node.path("texts").forEach(item -> items.add(TextItem.fromJson(item)));
            Map<String, Integer> counts = new LinkedHashMap<>();
            node.path("fieldCounts").fields().forEachRemaining(entry -> counts.put(entry.getKey(),
                    entry.getValue().asInt()));
            List<Placeholder> holders = new ArrayList<>();
            node.path("placeholders").forEach(item -> holders.add(Placeholder.fromJson(item)));
            return new IdRecord(node.path("id").asText(""), node.path("name").asText(""),
                    node.path("rowNumber").asInt(), items, counts, holders);
        }
    }

    /**
     * 一条去重后的文本。
     *
     * <p>{@code kinds} / {@code fields} 在抽取过程中<b>会被追加</b>（同一 ID 内同文本第二次出现时
     * 记下新的来源列与类型），所以这两个表是刻意可变的——Node 侧就是直接 push 到
     * {@code byText} 里的同一个对象上。{@code kind} 恒为<b>首次</b>出现时的类型。
     */
    public record TextItem(String text, String kind, List<String> kinds, List<String> fields) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("text", text);
            out.put("kind", kind);
            ArrayNode kindArray = out.putArray("kinds");
            kinds.forEach(kindArray::add);
            ArrayNode fieldArray = out.putArray("fields");
            fields.forEach(fieldArray::add);
            return out;
        }

        /**
         * {@link IdRecord#fromJson} 的一条。
         *
         * <p>⚠ {@code kinds} / {@code fields} 刻意给<b>可变</b> {@link ArrayList}：这两个表在
         * {@link #extractTexts} 里会被追加（见本 record 的类注释），从盘上读回来的实例虽然不会再被改，
         * 但保持同一个可变性口径，才不会让「同一个 record 两条构造路径」的调用方踩到
         * {@code UnsupportedOperationException}。
         */
        public static TextItem fromJson(JsonNode node) {
            List<String> kindList = new ArrayList<>();
            node.path("kinds").forEach(item -> kindList.add(item.asText()));
            List<String> fieldList = new ArrayList<>();
            node.path("fields").forEach(item -> fieldList.add(item.asText()));
            return new TextItem(node.path("text").asText(""), node.path("kind").asText(""),
                    kindList, fieldList);
        }
    }

    /** 命中 {@code emptyValues} 的占位值（如「无」），不进向量但要给界面看。 */
    public record Placeholder(String column, String value) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("column", column);
            out.put("value", value);
            return out;
        }

        /** {@link IdRecord#fromJson} 的一条。 */
        public static Placeholder fromJson(JsonNode node) {
            return new Placeholder(node.path("column").asText(""), node.path("value").asText(""));
        }
    }

    /** ID 为空但有内容的行。{@code rowNumber} 从 2 起。 */
    public record InvalidRow(int rowNumber, String reason) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("rowNumber", rowNumber);
            out.put("reason", reason);
            return out;
        }

        /** {@link Extracted#fromJson} 的一条。 */
        public static InvalidRow fromJson(JsonNode node) {
            return new InvalidRow(node.path("rowNumber").asInt(), node.path("reason").asText(""));
        }
    }

    /** 规模表（§4.4，与 v0.1 §3.1 同口径）。{@code byKind} 的键序 = 配置里的字段顺序。 */
    public record Preview(int idCount, int withContent, int empty, int single, int textCount,
                          Map<String, Integer> byKind, int libraryTexts, int queryTexts,
                          int uniqueTexts, int invalidRows, int blankRows) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("idCount", idCount);
            out.put("withContent", withContent);
            out.put("empty", empty);
            out.put("single", single);
            out.put("textCount", textCount);
            ObjectNode kinds = out.putObject("byKind");
            byKind.forEach((kind, count) -> kinds.put(kind, count));
            out.put("libraryTexts", libraryTexts);
            out.put("queryTexts", queryTexts);
            out.put("uniqueTexts", uniqueTexts);
            out.put("invalidRows", invalidRows);
            out.put("blankRows", blankRows);
            return out;
        }
    }

    // ── 单元格与拆分 ──

    /**
     * {@code cellText(value)}：{@code null} / {@code undefined} → 空串，其余 {@code String(value)}。
     *
     * <p>⚠ 数值必须走 {@link JsNumbers#toString} 而不是 {@link JsonValues#jsString}（见类注释）。
     */
    public static String cellText(JsonNode value) {
        if (value == null || value.isNull() || value.isMissingNode()) {
            return "";
        }
        if (value.isNumber()) {
            return JsNumbers.toString(value.doubleValue());
        }
        if (value.isTextual()) {
            return value.textValue();
        }
        return JsonValues.jsString(value);
    }

    /** {@code splitCell(value, separators)}：先 {@link #cellText}，再依次按每个分隔符拆，每段 trim。 */
    public static List<String> splitCell(JsonNode value, List<String> separators) {
        return splitCell(cellText(value), separators);
    }

    /** 同上，入参已经是字符串（{@code extractTexts} 内部走这一支）。 */
    public static List<String> splitCell(String value, List<String> separators) {
        List<String> parts = new ArrayList<>();
        parts.add(value);
        if (separators != null) {
            for (String separator : separators) {
                List<String> next = new ArrayList<>();
                for (String part : parts) {
                    next.addAll(splitLiteral(part, separator));
                }
                parts = next;
            }
        }
        List<String> trimmed = new ArrayList<>(parts.size());
        for (String part : parts) {
            trimmed.add(JsonValues.jsTrim(part));
        }
        return trimmed;
    }

    /**
     * JS 的 {@code String.prototype.split(string)}：<b>字面量</b>切分，保留首尾空段。
     *
     * <p>两个反直觉分支：空分隔符把串拆成 UTF-16 码元（emoji 会被劈成两个孤立代理项，
     * 与 JS 同），而<b>空串配空分隔符</b>得到 {@code []}（不是 {@code [""]}）。
     */
    private static List<String> splitLiteral(String text, String separator) {
        List<String> parts = new ArrayList<>();
        if (separator.isEmpty()) {
            for (int index = 0; index < text.length(); index++) {
                parts.add(String.valueOf(text.charAt(index)));
            }
            return parts;
        }
        int from = 0;
        int hit = text.indexOf(separator);
        while (hit >= 0) {
            parts.add(text.substring(from, hit));
            from = hit + separator.length();
            hit = text.indexOf(separator, from);
        }
        parts.add(text.substring(from));
        return parts;
    }

    // ── 抽取 ──

    /**
     * {@code extractTexts(sheet, config)}。
     *
     * <p>{@code config.nameColumn} 为空<b>或</b>不在表头中时，{@code name} 一律是空串
     * （Node 是 {@code nameIdx >= 0 ? … : ''}）。字段列不在表头中时 {@code indexOf} 得 -1，
     * {@link VectorQaSheet#cellAt} 折成空串 ⇒ 该字段抽不出任何文本，而不是报错
     * （报错是 {@link VectorQaConfig#validate} 的职责）。
     */
    public static Extracted extractTexts(VectorQaSheet sheet, VectorQaConfig config) {
        List<String> headers = sheet.headers();
        int idIndex = headers.indexOf(config.idColumn());
        int nameIndex = config.nameColumn().isEmpty() ? -1 : headers.indexOf(config.nameColumn());
        Set<String> emptyValues = new LinkedHashSet<>(config.emptyValues());
        List<VectorQaConfig.Field> fields = config.fields();
        int[] fieldIndexes = new int[fields.size()];
        for (int index = 0; index < fields.size(); index++) {
            fieldIndexes[index] = headers.indexOf(fields.get(index).column());
        }
        List<IdRecord> ids = new ArrayList<>();
        List<InvalidRow> invalidRows = new ArrayList<>();
        int blankRows = 0;
        List<List<JsonNode>> rows = sheet.rows();
        for (int rowIndex = 0; rowIndex < rows.size(); rowIndex++) {
            List<JsonNode> row = rows.get(rowIndex);
            int rowNumber = rowIndex + ROW_NUMBER_OFFSET;
            String id = JsonValues.jsTrim(cellText(VectorQaSheet.cellAt(row, idIndex)));
            if (id.isEmpty()) {
                if (isBlankRow(row)) {
                    blankRows++;
                } else {
                    invalidRows.add(new InvalidRow(rowNumber, REASON_EMPTY_ID));
                }
                continue;
            }
            Map<String, TextItem> byText = new LinkedHashMap<>();
            Map<String, Integer> fieldCounts = new LinkedHashMap<>();
            List<Placeholder> placeholders = new ArrayList<>();
            for (int index = 0; index < fields.size(); index++) {
                VectorQaConfig.Field field = fields.get(index);
                String raw = cellText(VectorQaSheet.cellAt(row, fieldIndexes[index]));
                int kept = 0;
                for (String text : splitCell(raw, field.separators())) {
                    if (text.isEmpty()) {
                        continue;
                    }
                    if (emptyValues.contains(text)) {
                        placeholders.add(new Placeholder(field.column(), text));
                        continue;
                    }
                    kept++;
                    TextItem hit = byText.get(text);
                    if (hit != null) {
                        if (!hit.fields().contains(field.column())) {
                            hit.fields().add(field.column());
                        }
                        if (!hit.kinds().contains(field.kind())) {
                            hit.kinds().add(field.kind());
                        }
                        continue;
                    }
                    List<String> kinds = new ArrayList<>();
                    kinds.add(field.kind());
                    List<String> sources = new ArrayList<>();
                    sources.add(field.column());
                    byText.put(text, new TextItem(text, field.kind(), kinds, sources));
                }
                fieldCounts.put(field.column(), kept);
            }
            String name = nameIndex >= 0
                    ? JsonValues.jsTrim(cellText(VectorQaSheet.cellAt(row, nameIndex)))
                    : "";
            ids.add(new IdRecord(id, name, rowNumber, new ArrayList<>(byText.values()), fieldCounts, placeholders));
        }
        return new Extracted(ids, invalidRows, blankRows);
    }

    /** {@code row.every(v => cellText(v).trim() === '')}。 */
    private static boolean isBlankRow(List<JsonNode> row) {
        for (JsonNode cell : row) {
            if (!JsonValues.jsTrim(cellText(cell)).isEmpty()) {
                return false;
            }
        }
        return true;
    }

    // ── 预览 / 去重 / 告警 / 排除 ──

    /**
     * {@code buildPreview(extracted, config)}。
     *
     * <p>{@code libraryTexts} / {@code queryTexts} 是按<b>文本的来源列集合</b>判的：一条文本只要
     * 有任意一个来源列 {@code inLibrary}（{@code asQuery}）就各计一次，所以两者可以同时命中
     * （同一文本既进候选库又作查询）。{@code byKind} 的键先按字段顺序铺 0，
     * 抽取中出现的新类型追加在后面。
     */
    public static Preview buildPreview(Extracted extracted, VectorQaConfig config) {
        Map<String, Integer> byKind = new LinkedHashMap<>();
        Map<String, VectorQaConfig.Field> fieldByColumn = new LinkedHashMap<>();
        for (VectorQaConfig.Field field : config.fields()) {
            byKind.putIfAbsent(field.kind(), 0);
            fieldByColumn.put(field.column(), field);
        }
        int withContent = 0;
        int single = 0;
        int textCount = 0;
        int libraryTexts = 0;
        int queryTexts = 0;
        Set<String> unique = new LinkedHashSet<>();
        for (IdRecord record : extracted.ids()) {
            if (record.texts().isEmpty()) {
                continue;
            }
            withContent++;
            if (record.texts().size() == 1) {
                single++;
            }
            for (TextItem text : record.texts()) {
                textCount++;
                byKind.merge(text.kind(), 1, Integer::sum);
                List<VectorQaConfig.Field> sources = new ArrayList<>();
                for (String column : text.fields()) {
                    VectorQaConfig.Field field = fieldByColumn.get(column);
                    if (field != null) {
                        sources.add(field);
                    }
                }
                if (sources.stream().anyMatch(VectorQaConfig.Field::inLibrary)) {
                    libraryTexts++;
                }
                if (sources.stream().anyMatch(VectorQaConfig.Field::asQuery)) {
                    queryTexts++;
                }
                unique.add(text.text());
            }
        }
        int idCount = extracted.ids().size();
        return new Preview(idCount, withContent, idCount - withContent, single, textCount, byKind,
                libraryTexts, queryTexts, unique.size(), extracted.invalidRows().size(), extracted.blankRows());
    }

    /** {@code uniqueTexts(extracted)}：全局去重，保持<b>首次出现</b>顺序（向量文件的行序就是它）。 */
    public static List<String> uniqueTexts(Extracted extracted) {
        Set<String> seen = new LinkedHashSet<>();
        List<String> out = new ArrayList<>();
        for (IdRecord record : extracted.ids()) {
            for (TextItem text : record.texts()) {
                if (seen.add(text.text())) {
                    out.add(text.text());
                }
            }
        }
        return out;
    }

    /**
     * {@code queryWarnings(extracted, config)}：作查询的字段里，<b>没有任何 ID</b> 在该列拆出
     * 2 条及以上文本的，列内留一法将全部无法评测 ⇒ 每个这样的字段给一条告警（字段顺序）。
     */
    public static List<String> queryWarnings(Extracted extracted, VectorQaConfig config) {
        List<String> warnings = new ArrayList<>();
        for (VectorQaConfig.Field field : config.fields()) {
            if (!field.asQuery()) {
                continue;
            }
            boolean multi = false;
            for (IdRecord record : extracted.ids()) {
                long count = record.texts().stream().filter(text -> text.fields().contains(field.column())).count();
                if (count >= 2) {
                    multi = true;
                    break;
                }
            }
            if (!multi) {
                warnings.add("字段「" + field.column() + "」没有任何 ID 拆出 2 条及以上文本，"
                        + "列内留一法的查询将全部无法评测，请检查分隔符");
            }
        }
        return warnings;
    }

    /**
     * {@code withoutIds(extracted, ids)}：排除非意图节点（这些 ID 既不作查询也不作候选）。
     *
     * <p>⚠ 空集合时 Node 直接返回<b>原对象</b>（{@code drop.size ? … : extracted}），
     * Java 侧同样返回同一实例（golden 的 {@code sameObject} 字段就是钉这条）。
     */
    public static Extracted withoutIds(Extracted extracted, Collection<String> ids) {
        Set<String> drop = ids == null ? Set.of() : new LinkedHashSet<>(ids);
        if (drop.isEmpty()) {
            return extracted;
        }
        List<IdRecord> kept = new ArrayList<>();
        for (IdRecord record : extracted.ids()) {
            if (!drop.contains(record.id())) {
                kept.add(record);
            }
        }
        return new Extracted(kept, extracted.invalidRows(), extracted.blankRows());
    }
}
