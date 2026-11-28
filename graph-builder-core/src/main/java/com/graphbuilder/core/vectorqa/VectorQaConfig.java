package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 字段配置的默认值、建议、归一化与校验，对应 Node {@code tools/vector-qa/texts.js} 的
 * {@code DEFAULT_CONFIG} / {@code suggestConfig} / {@code normalizeConfig} /
 * {@code validateConfig} / {@code validateIntent} / {@code intentSummary}
 * （文本抽取那一半在 {@link VectorQaTexts}）。
 *
 * <p>归一化后的配置<b>键序固定</b>为
 * {@code sheet / idColumn / nameColumn / emptyValues / fields / intentColumn / intentValues}，
 * 字段项固定为 {@code column / kind / separators / inLibrary / asQuery}——这份配置会原样落进
 * {@code task.json} 并回给前端，键序是契约的一部分。
 *
 * <p>七处必须逐字照抄的 JS 口径：
 * <ul>
 *   <li><b>{@code str()} 只对字符串 trim</b>，其余（{@code 5} / {@code null} / {@code {}} /
 *       {@code true}）一律折成空串；trim 走 {@link JsonValues#jsTrim}（JS 宽空白集，
 *       含 U+00A0 / U+3000 / U+FEFF / U+2028），台账 #148 / #177；</li>
 *   <li><b>{@code emptyValues} 非数组才回落 {@code ['无']}</b>：显式传 {@code []} 得到
 *       <b>空表</b>（不是默认值），这条最容易写反；</li>
 *   <li><b>{@code separators} 不 trim</b>（允许空格类分隔符），只滤掉空串与非字符串；</li>
 *   <li><b>{@code inLibrary} 是 {@code !(f.inLibrary === false)}</b>：只有<b>严格 false</b>
 *       关得掉，{@code 0} / 缺失都算 true；{@code asQuery} 是 {@code !!(f.asQuery)}（真值判定）；</li>
 *   <li><b>{@code intentValues} 在未选意图标记列时一并清空</b>（取值无意义）；选了列才去重、
 *       trim、滤空；</li>
 *   <li><b>{@code suggestIntent} 按 {@link #INTENT_COLUMNS} 的顺序选列</b>（不是表头顺序），
 *       取值按 {@link #INTENT_YES_VALUES} 的顺序过滤「表中实际出现的」，且大小写敏感
 *       （{@code 'True'} 不算，{@code 'TRUE'} / {@code 'true'} 才算）；</li>
 *   <li><b>{@code Array.prototype.sort} 稳定</b>：{@code valueCounts} 按计数降序，
 *       同计数保持「首次出现序」⇒ Java 必须用 {@link List#sort}（TimSort，稳定），
 *       不能自己写快排。</li>
 * </ul>
 *
 * <p>{@code suggestIntent} 与 {@code cellText} <b>不在</b> Node 的 {@code module.exports} 里，
 * 所以它们的口径只能从公开 API 观察：golden 用 {@code config.suggestIntent*} 六例经
 * {@code suggestConfig} 间接钉，加上顶层机械抽取串 {@code intentColumnsSource} /
 * {@code intentYesValuesSource} / {@code intentValueCountsMaxSource}（A 段的
 * {@code renameWithRetry} 同法）。
 */
public final class VectorQaConfig {

    /** 自动识别的意图标记列，<b>按此顺序</b>取第一个出现在表头里的。 */
    public static final List<String> INTENT_COLUMNS = List.of("是否为意图", "是否意图");

    /** 表示「是意图」的常见取值；<b>按此顺序</b>过滤出表中实际出现的，大小写敏感。 */
    public static final List<String> INTENT_YES_VALUES =
            List.of("是", "Y", "y", "Yes", "yes", "YES", "TRUE", "true", "1");

    /** {@code valueCounts} 最多给多少种取值（超出的仍计入 {@code distinctValues}）。 */
    public static final int INTENT_VALUE_COUNTS_MAX = 20;

    private static final String DEFAULT_EMPTY_VALUE = "无";

    private final String sheet;
    private final String idColumn;
    private final String nameColumn;
    private final String intentColumn;
    private final List<String> emptyValues;
    private final List<String> intentValues;
    private final List<Field> fields;

    private VectorQaConfig(String sheet, String idColumn, String nameColumn, List<String> emptyValues,
                           List<Field> fields, String intentColumn, List<String> intentValues) {
        this.sheet = sheet;
        this.idColumn = idColumn;
        this.nameColumn = nameColumn;
        this.emptyValues = emptyValues;
        this.fields = fields;
        this.intentColumn = intentColumn;
        this.intentValues = intentValues;
    }

    /** 一个向量化字段。 */
    public record Field(String column, String kind, List<String> separators, boolean inLibrary, boolean asQuery) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("column", column);
            out.put("kind", kind);
            ArrayNode separatorArray = out.putArray("separators");
            separators.forEach(separatorArray::add);
            out.put("inLibrary", inLibrary);
            out.put("asQuery", asQuery);
            return out;
        }
    }

    /** 校验结果：{@code { ok, errors, warnings }}。 */
    public record Validation(boolean ok, List<String> errors, List<String> warnings) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("ok", ok);
            ArrayNode errorArray = out.putArray("errors");
            errors.forEach(errorArray::add);
            ArrayNode warningArray = out.putArray("warnings");
            warnings.forEach(warningArray::add);
            return out;
        }
    }

    /** 意图标记列的一种取值及其 ID 数。 */
    public record ValueCount(String value, int count) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("value", value);
            out.put("count", count);
            return out;
        }
    }

    /**
     * 意图节点汇总。
     *
     * <p>{@code nonIntentTexts} 在<b>没有</b>传抽取结果时是 JSON {@code null}
     * （Node 是 {@code textsOf ? … : null}），别折成 0——界面上「还没抽取」与
     * 「非意图节点没有文本」是两件事。{@code excludedIds} 只进运行记录，
     * 路由层的 {@code publicIntent} 会把它剥掉。
     */
    public record IntentSummary(String column, List<String> values, int intentIds, int nonIntentIds,
                                Integer nonIntentTexts, List<ValueCount> valueCounts,
                                int distinctValues, List<String> excludedIds) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("column", column);
            ArrayNode valueArray = out.putArray("values");
            values.forEach(valueArray::add);
            out.put("intentIds", intentIds);
            out.put("nonIntentIds", nonIntentIds);
            if (nonIntentTexts == null) {
                out.putNull("nonIntentTexts");
            } else {
                out.put("nonIntentTexts", nonIntentTexts);
            }
            ArrayNode countArray = out.putArray("valueCounts");
            valueCounts.forEach(count -> countArray.add(count.toJson()));
            out.put("distinctValues", distinctValues);
            ArrayNode excludedArray = out.putArray("excludedIds");
            excludedIds.forEach(excludedArray::add);
            return out;
        }
    }

    // ── 默认配置 ──

    /**
     * Node 的 {@code DEFAULT_CONFIG}：只有 {@code idColumn / nameColumn / emptyValues / fields}
     * 四个键（<b>没有</b> {@code sheet} / {@code intentColumn} / {@code intentValues}），
     * 键序即 v0.1 {@code embed_intent_graph.py} 的 {@code load_rows} 口径。
     *
     * <p>⚠ 每次调用都返回<b>深拷贝</b>。Node 侧靠 {@code Object.freeze} 递归冻结来保证
     * 「调用方改不动默认值」（golden 的 {@code deeplyFrozen} / {@code mutationThrew}），
     * Java 侧靠「不共享实例」保证同一条不变量（golden 的 {@code copyIsIndependent}）——
     * 两种手段，一个结论：拿到手的默认值随便改也污染不到别人。
     */
    public static ObjectNode defaultConfig() {
        ObjectNode config = Json.obj();
        config.put("idColumn", "功能ID");
        config.put("nameColumn", "功能名称");
        config.putArray("emptyValues").add(DEFAULT_EMPTY_VALUE);
        ArrayNode fields = config.putArray("fields");
        ObjectNode description = fields.addObject();
        description.put("column", "业务功能说明/描述");
        description.put("kind", "业务说明");
        description.putArray("separators");
        description.put("inLibrary", true);
        description.put("asQuery", false);
        ObjectNode question = fields.addObject();
        question.put("column", "业务功能关联问题");
        question.put("kind", "关联问题");
        question.putArray("separators").add("；");
        question.put("inLibrary", true);
        question.put("asQuery", true);
        return config;
    }

    // ── 建议 ──

    /**
     * {@code suggestConfig(sheets)}：表头同时含 v0.1 三列时套用默认配置（取<b>第一个</b>满足的
     * 工作表），否则返回 {@code null}。
     *
     * <p>名称列不在表头里时清空（默认配置的 {@code 功能名称} 不是必需列）；
     * 意图设置由 {@link #suggestIntent} 现算。
     */
    public static VectorQaConfig suggest(List<VectorQaSheet> sheets) {
        ObjectNode defaults = defaultConfig();
        List<String> required = new ArrayList<>();
        required.add(defaults.path("idColumn").asText());
        defaults.path("fields").forEach(field -> required.add(field.path("column").asText()));
        VectorQaSheet hit = null;
        for (VectorQaSheet candidate : sheets == null ? List.<VectorQaSheet>of() : sheets) {
            if (candidate != null && candidate.headers().containsAll(required)) {
                hit = candidate;
                break;
            }
        }
        if (hit == null) {
            return null;
        }
        defaults.put("sheet", hit.name());
        defaults.setAll(suggestIntent(hit));
        VectorQaConfig config = normalize(defaults);
        return hit.headers().contains(config.nameColumn()) ? config : config.withNameColumn("");
    }

    /**
     * {@code suggestIntent(sheet)}：表头含意图标记列<b>且</b>其中出现「是」「Y」等取值时，
     * 建议以它为意图标记列；否则返回空对象（归一化后就是「未选意图列」）。
     *
     * <p>单元格取值 trim 后<b>精确</b>匹配 {@link #INTENT_YES_VALUES}（大小写敏感）。
     */
    private static ObjectNode suggestIntent(VectorQaSheet sheet) {
        ObjectNode out = Json.obj();
        String column = null;
        for (String candidate : INTENT_COLUMNS) {
            if (sheet.headers().contains(candidate)) {
                column = candidate;
                break;
            }
        }
        if (column == null) {
            return out;
        }
        int index = sheet.headers().indexOf(column);
        Set<String> present = new LinkedHashSet<>();
        for (List<JsonNode> row : sheet.rowsOrEmpty()) {
            present.add(JsonValues.jsTrim(VectorQaTexts.cellText(VectorQaSheet.cellAt(row, index))));
        }
        List<String> values = new ArrayList<>();
        for (String candidate : INTENT_YES_VALUES) {
            if (present.contains(candidate)) {
                values.add(candidate);
            }
        }
        if (values.isEmpty()) {
            return out;
        }
        out.put("intentColumn", column);
        ArrayNode array = out.putArray("intentValues");
        values.forEach(array::add);
        return out;
    }

    // ── 归一化 ──

    /**
     * {@code normalizeConfig(raw)}：把前端传来的任意形状压成固定七键的配置。
     *
     * <p>非对象入参（{@code null} / 字符串 / 数字 / 数组）一律当空对象处理——
     * JS 的 {@code typeof [] === 'object'} 会让数组进到真分支，但数组上读
     * {@code emptyValues} / {@code fields} 都是 {@code undefined}，产物与空对象逐字相同。
     */
    public static VectorQaConfig normalize(JsonNode raw) {
        JsonNode source = raw != null && raw.isObject() ? raw : MissingNode.getInstance();
        List<String> emptyValues = new ArrayList<>();
        JsonNode emptyNode = source.get("emptyValues");
        if (emptyNode != null && emptyNode.isArray()) {
            for (JsonNode item : emptyNode) {
                String text = str(item);
                if (!text.isEmpty()) {
                    emptyValues.add(text);
                }
            }
        } else {
            emptyValues.add(DEFAULT_EMPTY_VALUE);
        }
        List<Field> fields = new ArrayList<>();
        JsonNode fieldNode = source.get("fields");
        if (fieldNode != null && fieldNode.isArray()) {
            for (JsonNode item : fieldNode) {
                JsonNode field = item != null && item.isObject() ? item : MissingNode.getInstance();
                String column = str(field.get("column"));
                String kind = str(field.get("kind"));
                List<String> separators = new ArrayList<>();
                JsonNode separatorNode = field.get("separators");
                if (separatorNode != null && separatorNode.isArray()) {
                    for (JsonNode separator : separatorNode) {
                        if (separator != null && separator.isTextual() && !separator.textValue().isEmpty()) {
                            separators.add(separator.textValue());
                        }
                    }
                }
                JsonNode library = field.get("inLibrary");
                boolean inLibrary = !(library != null && library.isBoolean() && !library.booleanValue());
                fields.add(new Field(column, kind.isEmpty() ? column : kind, separators,
                        inLibrary, JsonValues.truthy(field.get("asQuery"))));
            }
        }
        String intentColumn = str(source.get("intentColumn"));
        List<String> intentValues = new ArrayList<>();
        JsonNode intentNode = source.get("intentValues");
        if (!intentColumn.isEmpty() && intentNode != null && intentNode.isArray()) {
            Set<String> unique = new LinkedHashSet<>();
            for (JsonNode item : intentNode) {
                String text = str(item);
                if (!text.isEmpty()) {
                    unique.add(text);
                }
            }
            intentValues.addAll(unique);
        }
        return new VectorQaConfig(str(source.get("sheet")), str(source.get("idColumn")),
                str(source.get("nameColumn")), emptyValues, fields, intentColumn, intentValues);
    }

    /** {@code const str = (v) => (typeof v === 'string' ? v.trim() : '')}。 */
    private static String str(JsonNode value) {
        return value != null && value.isTextual() ? JsonValues.jsTrim(value.textValue()) : "";
    }

    // ── 校验 ──

    /**
     * {@code validateConfig(config, sheet)}（§4.3）。
     *
     * <p>顺序就是文案顺序，<b>不能重排</b>：ID 列 → 名称列 → 字段数 → 逐字段
     * （未选列 / 不在表头 / 重复 / 与 ID 列撞车 / 作查询却没分隔符）→ 至少 1 个 inLibrary
     * → 至少 1 个 asQuery。前面任何一条错都会<b>跳过</b>重复 ID 扫描与数字 ID 告警
     * （{@code if (!errors.length)}），所以「列都没选对」时不会同时刷出重复 ID 的长文案。
     * 意图校验的错误与告警总是<b>追加在最后</b>。
     */
    public Validation validate(VectorQaSheet sheet) {
        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        if (sheet == null) {
            errors.add("工作表「" + this.sheet + "」不存在");
            return new Validation(false, errors, warnings);
        }
        List<String> headers = sheet.headers();
        if (idColumn.isEmpty()) {
            errors.add("未选择 ID 列");
        } else if (!headers.contains(idColumn)) {
            errors.add("ID 列「" + idColumn + "」不在表头中");
        }
        if (!nameColumn.isEmpty() && !headers.contains(nameColumn)) {
            errors.add("名称列「" + nameColumn + "」不在表头中");
        }
        if (fields.isEmpty()) {
            errors.add("至少需要配置 1 个向量化字段");
        }
        Set<String> seenColumns = new LinkedHashSet<>();
        for (Field field : fields) {
            if (field.column().isEmpty()) {
                errors.add("存在未选择列的字段");
                continue;
            }
            if (!headers.contains(field.column())) {
                errors.add("字段列「" + field.column() + "」不在表头中");
            }
            if (seenColumns.contains(field.column())) {
                errors.add("字段列「" + field.column() + "」重复配置");
            }
            seenColumns.add(field.column());
            if (field.column().equals(idColumn)) {
                errors.add("ID 列「" + field.column() + "」不能同时作为向量化字段");
            }
            if (field.asQuery() && field.separators().isEmpty()) {
                errors.add("字段「" + field.column() + "」作查询须配置分隔符："
                        + "留一法在列内比较，一格要能拆出多条文本");
            }
        }
        if (!fields.isEmpty() && fields.stream().noneMatch(Field::inLibrary)) {
            errors.add("至少要有 1 个字段进入候选库（inLibrary）");
        }
        if (!fields.isEmpty() && fields.stream().noneMatch(Field::asQuery)) {
            errors.add("至少要有 1 个字段作为查询（asQuery），否则留一法没有查询可用");
        }
        if (errors.isEmpty()) {
            int idIndex = headers.indexOf(idColumn);
            Map<String, Integer> counts = new LinkedHashMap<>();
            int numericIds = 0;
            for (List<JsonNode> row : sheet.rows()) {
                JsonNode raw = VectorQaSheet.cellAt(row, idIndex);
                String id = JsonValues.jsTrim(VectorQaTexts.cellText(raw));
                if (id.isEmpty()) {
                    continue;
                }
                if (raw.isNumber()) {
                    numericIds++;
                }
                counts.merge(id, 1, Integer::sum);
            }
            List<Map.Entry<String, Integer>> duplicates = new ArrayList<>();
            counts.forEach((id, count) -> {
                if (count > 1) {
                    duplicates.add(Map.entry(id, count));
                }
            });
            if (!duplicates.isEmpty()) {
                StringBuilder message = new StringBuilder("ID 重复 ").append(duplicates.size()).append(" 个：");
                for (int index = 0; index < Math.min(duplicates.size(), 20); index++) {
                    if (index > 0) {
                        message.append('、');
                    }
                    message.append(duplicates.get(index).getKey()).append('×').append(duplicates.get(index).getValue());
                }
                if (duplicates.size() > 20) {
                    message.append(" …");
                }
                errors.add(message.toString());
            }
            if (numericIds > 0) {
                warnings.add(numericIds + " 个 ID 单元格是数字类型，前导零可能已丢失"
                        + "（如 00001 读成 1），建议在 Excel 中把 ID 列设为文本");
            }
        }
        Validation intent = validateIntent(sheet);
        errors.addAll(intent.errors());
        warnings.addAll(intent.warnings());
        return new Validation(errors.isEmpty(), errors, warnings);
    }

    /**
     * {@code validateIntent(config, sheet)}：只看意图标记列与取值
     * （向量化后单独修改意图设置时也用它，所以<b>不</b>重复校验字段配置）。
     *
     * <p>两条告警的口径容易看漏：
     * <ul>
     *   <li>{@code valueCounts} 被 {@link #INTENT_VALUE_COUNTS_MAX} 截断时
     *       （{@code distinctValues > valueCounts.length}）<b>跳过</b>「取值没出现」的检查——
     *       截断后看不全，硬判会误报；</li>
     *   <li>没有任何 ID 是意图节点时给告警而不是错误：开启「排除非意图节点」才发不起运行，
     *       不开就无所谓。</li>
     * </ul>
     */
    public Validation validateIntent(VectorQaSheet sheet) {
        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        if (intentColumn.isEmpty()) {
            return new Validation(true, errors, warnings);
        }
        if (sheet == null) {
            errors.add("工作表「" + this.sheet + "」不存在");
            return new Validation(false, errors, warnings);
        }
        if (!sheet.headers().contains(intentColumn)) {
            errors.add("意图标记列「" + intentColumn + "」不在表头中");
        } else if (intentColumn.equals(idColumn)) {
            errors.add("ID 列不能同时作为意图标记列");
        }
        if (intentValues.isEmpty()) {
            errors.add("已选择意图标记列，请填写表示「是意图」的取值（如 是、Y）");
        }
        if (errors.isEmpty()) {
            IntentSummary summary = intentSummary(sheet, null);
            if (summary != null) {
                Set<String> present = new LinkedHashSet<>();
                summary.valueCounts().forEach(count -> present.add(count.value()));
                List<String> absent = new ArrayList<>();
                if (summary.distinctValues() <= summary.valueCounts().size()) {
                    for (String value : intentValues) {
                        if (!present.contains(value)) {
                            absent.add(value);
                        }
                    }
                }
                if (!absent.isEmpty()) {
                    StringBuilder message = new StringBuilder("意图取值 ");
                    for (String value : absent) {
                        message.append('「').append(value).append('」');
                    }
                    warnings.add(message + " 在意图标记列中没有出现（按单元格内容精确匹配）");
                }
                if (summary.intentIds() == 0) {
                    warnings.add("按当前意图取值，没有任何 ID 是意图节点；"
                            + "开启「排除非意图节点」时将无法发起运行");
                }
            }
        }
        return new Validation(errors.isEmpty(), errors, warnings);
    }

    /**
     * {@code intentSummary(sheet, config, extracted)}：未选意图标记列，或 ID 列 / 意图标记列
     * 不在表头中时返回 {@code null}。只看 ID 不为空的行；{@code extracted} 为 {@code null} 时
     * {@code nonIntentTexts} 也是 {@code null}。
     *
     * @param extracted 抽取结果，可为 {@code null}（对应 Node 的不传第三参）
     */
    public IntentSummary intentSummary(VectorQaSheet sheet, VectorQaTexts.Extracted extracted) {
        if (sheet == null || intentColumn.isEmpty()) {
            return null;
        }
        int idIndex = sheet.headers().indexOf(idColumn);
        int column = sheet.headers().indexOf(intentColumn);
        if (idIndex < 0 || column < 0) {
            return null;
        }
        Set<String> accept = new LinkedHashSet<>(intentValues);
        Map<String, Integer> counts = new LinkedHashMap<>();
        List<String> excludedIds = new ArrayList<>();
        int intentIds = 0;
        for (List<JsonNode> row : sheet.rows()) {
            String id = JsonValues.jsTrim(VectorQaTexts.cellText(VectorQaSheet.cellAt(row, idIndex)));
            if (id.isEmpty()) {
                continue;
            }
            String value = JsonValues.jsTrim(VectorQaTexts.cellText(VectorQaSheet.cellAt(row, column)));
            counts.merge(value, 1, Integer::sum);
            if (accept.contains(value)) {
                intentIds++;
            } else {
                excludedIds.add(id);
            }
        }
        Map<String, Integer> textsOf = null;
        if (extracted != null) {
            textsOf = new LinkedHashMap<>();
            for (VectorQaTexts.IdRecord record : extracted.ids()) {
                textsOf.put(record.id(), record.texts().size());
            }
        }
        Integer nonIntentTexts = null;
        if (textsOf != null) {
            nonIntentTexts = 0;
            for (String id : excludedIds) {
                nonIntentTexts += textsOf.getOrDefault(id, 0);
            }
        }
        List<Map.Entry<String, Integer>> ordered = new ArrayList<>(counts.entrySet());
        // ⚠ 必须稳定排序：同计数保持「首次出现序」（JS 的 sort 自 ES2019 起稳定）
        ordered.sort((left, right) -> Integer.compare(right.getValue(), left.getValue()));
        List<ValueCount> valueCounts = new ArrayList<>();
        for (Map.Entry<String, Integer> entry : ordered) {
            if (valueCounts.size() >= INTENT_VALUE_COUNTS_MAX) {
                break;
            }
            valueCounts.add(new ValueCount(entry.getKey(), entry.getValue()));
        }
        return new IntentSummary(intentColumn, new ArrayList<>(intentValues), intentIds, excludedIds.size(),
                nonIntentTexts, valueCounts, counts.size(), excludedIds);
    }

    // ── 派生 ──

    /**
     * 换工作表名。Node 的路由层是<b>原地改</b> {@code config.sheet}
     * （{@code routes/vector-qa.js} 的 {@code putConfig}：只有一个工作表时自动选中），
     * Java 侧不可变 ⇒ 返回新实例，可观察产物相同。
     */
    public VectorQaConfig withSheet(String value) {
        return new VectorQaConfig(value, idColumn, nameColumn, emptyValues, fields, intentColumn, intentValues);
    }

    /** 换名称列（{@link #suggest} 在名称列不在表头时把它清空）。 */
    public VectorQaConfig withNameColumn(String value) {
        return new VectorQaConfig(sheet, idColumn, value, emptyValues, fields, intentColumn, intentValues);
    }

    public String sheet() {
        return sheet;
    }

    public String idColumn() {
        return idColumn;
    }

    public String nameColumn() {
        return nameColumn;
    }

    public List<String> emptyValues() {
        return emptyValues;
    }

    public List<Field> fields() {
        return fields;
    }

    public String intentColumn() {
        return intentColumn;
    }

    public List<String> intentValues() {
        return intentValues;
    }

    /** 七键固定序的 JSON（落 {@code task.json} 与回前端的就是它）。 */
    public ObjectNode toJson() {
        ObjectNode out = Json.obj();
        out.put("sheet", sheet);
        out.put("idColumn", idColumn);
        out.put("nameColumn", nameColumn);
        ArrayNode emptyArray = out.putArray("emptyValues");
        emptyValues.forEach(emptyArray::add);
        ArrayNode fieldArray = out.putArray("fields");
        fields.forEach(field -> fieldArray.add(field.toJson()));
        out.put("intentColumn", intentColumn);
        ArrayNode intentArray = out.putArray("intentValues");
        intentValues.forEach(intentArray::add);
        return out;
    }
}
