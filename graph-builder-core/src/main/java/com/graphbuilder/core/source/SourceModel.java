package com.graphbuilder.core.source;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.json.Timestamps;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * SourceModel —— 源表加载数据模型（单一语义真源）。
 *
 * <p>移植自 {@code tools/source-model.js}。定位与 Node 侧一致：
 * <ul>
 *   <li>建图产物 GraphDocument 由本模型确定性投影得到（graph-projector）；</li>
 *   <li>未审核的增强建议存放在 pending 叠加层，不进入规范值、不参与投影与冲突检测；</li>
 *   <li>未知列原样保存在 {@code row.raw}，导出时回写；</li>
 *   <li>1 功能 1 场景：一行 ↔ 一个节点 ↔ 一个场景。</li>
 * </ul>
 *
 * <p>摘要口径（{@link #digest}）必须与 Node 侧逐字节一致：只覆盖语义内容
 * （schema/columns/headers/rows/derived），rows 中 raw 的已知列副本被剔除，
 * 未知列保留并参与摘要，保证未知列不被静默丢弃。
 */
public final class SourceModel {

    public static final int SCHEMA_VERSION = 2;

    public static final Pattern ID_FORMAT = Pattern.compile("^[0-9A-Za-z_-]{1,32}$");

    /** 可渲染行状态：只有这三种状态的行参与质检与投影。 */
    public static final Set<String> RENDERABLE_STATUS = Set.of("valid", "synthesized", "generated_id");

    private static final Set<String> CAP_STOPWORDS =
            Set.of("无", "暂无", "没有", "none", "n/a", "na", "-", "/");

    /** 默认列名映射（源表 v1.7 口径），顺序即 COLUMN_KEYS 顺序。 */
    private static final Map<String, String> DEFAULT_COLUMNS = new LinkedHashMap<>();

    static {
        DEFAULT_COLUMNS.put("funcId", "功能ID");
        DEFAULT_COLUMNS.put("parentId", "上级功能ID");
        DEFAULT_COLUMNS.put("name", "功能名称");
        DEFAULT_COLUMNS.put("path", "功能菜单路径");
        DEFAULT_COLUMNS.put("description", "业务功能说明/描述");
        DEFAULT_COLUMNS.put("keywords", "业务功能的关键词");
        DEFAULT_COLUMNS.put("termSets", "业务功能的词组");
        DEFAULT_COLUMNS.put("aliases", "业务功能的关联问题");
        DEFAULT_COLUMNS.put("negatives", "业务功能的负例问法");
        DEFAULT_COLUMNS.put("capability", "业务功能ID");
        DEFAULT_COLUMNS.put("jumpParams", "业务功能跳转参数");
        DEFAULT_COLUMNS.put("intentFlag", "是否为意图");
        DEFAULT_COLUMNS.put("level", "功能层级");
        DEFAULT_COLUMNS.put("sameId", "相同功能的功能ID");
        DEFAULT_COLUMNS.put("samePath", "相同功能的菜单路径");
        DEFAULT_COLUMNS.put("confusedId", "易混淆功能的功能ID");
        DEFAULT_COLUMNS.put("confusedPath", "易混淆功能的菜单路径");
        DEFAULT_COLUMNS.put("confusedNote", "易混淆功能说明");
    }

    public static final List<String> COLUMN_KEYS = List.copyOf(DEFAULT_COLUMNS.keySet());

    /** {@code derived} 的三个固定子键，序即 {@code Object.assign} 目标字面量的落键序。 */
    private static final List<String> DERIVED_KEYS = List.of("sceneType", "relationMeta", "capabilityMeta");

    private static final Pattern COMMA_SPLIT = Pattern.compile("[,，、]");
    private static final Pattern SEMICOLON_SPLIT = Pattern.compile("[;；]");
    private static final Pattern MULTI_REF_SPLIT = Pattern.compile("[,，、;；]");
    private static final Pattern CONFUSED_NOTE_SPLIT = Pattern.compile("[;；\\n]");

    private SourceModel() {
    }

    /**
     * 默认列名映射的只读视图。
     *
     * <p>⚠ 必须保序：{@code Map.copyOf} 的迭代顺序是<b>未定义</b>的（JDK 内部加了随机盐），
     * 而这份映射的键序就是 {@link #COLUMN_KEYS}，会被直接铺进导出 Excel 的表头与
     * {@code normalize} 的 {@code columns}。用 {@code LinkedHashMap} 包一层只读视图。
     */
    public static Map<String, String> defaultColumns() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(DEFAULT_COLUMNS));
    }

    // ── 分隔口径 ──

    /** 逗号类分隔 —— 仅供能力码（业务功能ID）使用。 */
    public static List<String> splitComma(JsonNode value) {
        return split(COMMA_SPLIT, value);
    }

    /**
     * 分号类分隔 —— 语义素材（关联问法 / 关键词 / 关键词组 / 负例）的唯一分隔口径。
     * 刻意不兼容逗号兜底：问句内天然含逗号，按逗号切会把一句话碎成多段。
     */
    public static List<String> splitSemicolon(JsonNode value) {
        return split(SEMICOLON_SPLIT, value);
    }

    public static List<String> splitMultiRef(JsonNode value) {
        return split(MULTI_REF_SPLIT, value);
    }

    /** 易混淆功能说明拆分：按「；」为主分隔，兼容半角分号与换行；刻意不按逗号切。 */
    public static List<String> splitConfusedNotes(JsonNode value) {
        return split(CONFUSED_NOTE_SPLIT, value);
    }

    private static List<String> split(Pattern pattern, JsonNode value) {
        List<String> result = new ArrayList<>();
        for (String part : pattern.split(text(value))) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                result.add(trimmed);
            }
        }
        return result;
    }

    // ── 归一化 ──

    /** 对应 source-model.js 的 normalize：补齐 schema/origin/sourceFile/columns/derived/pending 并重算摘要。 */
    public static ObjectNode normalize(JsonNode model) {
        ObjectNode next = JsonValues.isObject(model) ? ((ObjectNode) model).deepCopy() : Json.obj();
        next.put("schema", SCHEMA_VERSION);
        if (!JsonValues.text(next.get("origin"))) {
            next.put("origin", "import");
        }

        ObjectNode sourceFile = Json.obj();
        sourceFile.put("name", "");
        sourceFile.put("sheet", "");
        sourceFile.put("importedAt", Timestamps.now());
        JsonNode existingSourceFile = next.get("sourceFile");
        if (JsonValues.isObject(existingSourceFile)) {
            existingSourceFile.fields().forEachRemaining(entry -> sourceFile.set(entry.getKey(), entry.getValue()));
        }
        next.set("sourceFile", sourceFile);

        ObjectNode columns = Json.obj();
        DEFAULT_COLUMNS.forEach(columns::put);
        JsonNode existingColumns = next.get("columns");
        if (JsonValues.isObject(existingColumns)) {
            existingColumns.fields().forEachRemaining(entry -> columns.set(entry.getKey(), entry.getValue()));
        }
        next.set("columns", columns);

        ArrayNode headers = Json.arr();
        if (JsonValues.isArray(next.get("headers"))) {
            for (JsonNode header : next.get("headers")) {
                String value = text(header);
                if (!value.isEmpty()) {
                    headers.add(value);
                }
            }
        }
        next.set("headers", headers);

        ArrayNode rows = Json.arr();
        JsonNode existingRows = next.get("rows");
        if (JsonValues.isArray(existingRows)) {
            for (int index = 0; index < existingRows.size(); index += 1) {
                rows.add(normalizeRow(existingRows.get(index), index));
            }
        }
        next.set("rows", rows);

        next.set("derived", normalizeDerived(next.get("derived")));
        next.set("pending", normalizePending(next.get("pending")));

        next.put("canonicalDigest", digest(next));
        next.put("pendingDigest", pendingDigest(next));
        return next;
    }

    /**
     * {@code Object.assign({sceneType:{}, relationMeta:{}, capabilityMeta:{}}, next.derived || {})}。
     *
     * <p>⚠ 键序口径：{@code Object.assign} 是<b>往目标上覆盖</b>，目标已有的三个键<b>留在原位</b>，
     * 源里多出来的键（{@code extra} 之类）才<b>追加到末尾</b>。所以
     * {@code {sceneType:{X:1}, extra:2}} 归一后是 {@code sceneType, relationMeta, capabilityMeta, extra}，
     * <b>不是</b> {@code sceneType, extra, relationMeta, capabilityMeta}（台账 #178）。
     * 这个顺序会进 {@code canonicalDigest} 的稳定序列化前的原始产物，也会写进草稿文件。
     *
     * <p>随后那轮 {@code forEach} 把非对象值就地重置成 {@code {}}——就地，位置不变。
     */
    private static ObjectNode normalizeDerived(JsonNode derived) {
        ObjectNode result = Json.obj();
        for (String key : DERIVED_KEYS) {
            result.set(key, Json.obj());
        }
        if (JsonValues.isObject(derived)) {
            derived.fields().forEachRemaining(entry -> result.set(entry.getKey(), entry.getValue()));
        }
        for (String key : DERIVED_KEYS) {
            if (!JsonValues.isObject(result.get(key))) {
                result.set(key, Json.obj());
            }
        }
        return result;
    }

    /**
     * {@code next.pending = (truthy && typeof === 'object') ? next.pending : {schema:1,batchId:'',items:[]}}，
     * 随后只在 {@code items} 不是数组时补一个空数组。
     *
     * <p>⚠ 两处容易写错的口径（台账 #179）：
     * <ul>
     *   <li>Node <b>不给</b>已存在的 pending 补 {@code schema} / {@code batchId}：传 {@code {}} 得到
     *       {@code {items:[]}}。补上这两个键会让 {@code pendingDigest} 与 Node 分叉——
     *       而草稿源模型是<b>落盘后再 normalize</b> 的，摘要一变就等于「源变了」，
     *       review-apply 会误判 sourceChanged；</li>
     *   <li>{@code typeof [] === 'object'} 且 {@code []} 为真值 ⇒ 数组<b>原样透传</b>，
     *       之后那行 {@code next.pending.items = []} 挂的是数组上的命名属性，
     *       {@code JSON.stringify} 直接忽略 ⇒ 产物仍是 {@code []}。</li>
     * </ul>
     *
     * <p>Node 这里是<b>就地改</b>调用方的 {@code model.pending}（{@code Object.assign({}, model)} 是浅拷贝），
     * Java 侧统一改副本、不污染入参——产物内容一致，只是没有那个别名副作用。
     */
    private static JsonNode normalizePending(JsonNode pending) {
        if (JsonValues.truthy(pending) && (JsonValues.isObject(pending) || JsonValues.isArray(pending))) {
            JsonNode copy = pending.deepCopy();
            if (copy.isArray()) {
                return copy;
            }
            ObjectNode result = (ObjectNode) copy;
            if (!JsonValues.isArray(result.get("items"))) {
                result.set("items", Json.arr());
            }
            return result;
        }
        ObjectNode fallback = Json.obj();
        fallback.put("schema", 1);
        fallback.put("batchId", "");
        fallback.set("items", Json.arr());
        return fallback;
    }

    /** 行归一化：字段名与 Node 侧完全一致（前端与导出脚本按这些键读值）。 */
    public static ObjectNode normalizeRow(JsonNode row, int index) {
        ObjectNode result = Json.obj();
        JsonNode rowNumber = row == null ? null : row.get("rowNumber");
        result.put("rowNumber", JsonValues.isFiniteNumber(rowNumber) ? rowNumber.intValue() : index + 2);
        result.put("funcId", textField(row, "funcId"));
        result.put("parentId", textField(row, "parentId"));
        result.put("name", textField(row, "name"));
        result.put("path", textField(row, "path"));
        result.put("description", textField(row, "description"));
        String boundaryDefinition = textField(row, "boundaryDefinition");
        if (!boundaryDefinition.isEmpty()) {
            result.put("boundaryDefinition", boundaryDefinition);
        }
        result.set("keywords", textArray(row == null ? null : row.get("keywords")));
        result.set("termSets", textArray(row == null ? null : row.get("termSets")));
        result.set("aliases", textArray(row == null ? null : row.get("aliases")));
        result.set("negatives", textArray(row == null ? null : row.get("negatives")));
        result.set("capabilityRefs", filterCapRefs(textArray(row == null ? null : row.get("capabilityRefs"))));
        result.put("jumpParam", filterJumpParam(row == null ? null : row.get("jumpParam")));
        JsonNode intentFlag = row == null ? null : row.get("intentFlag");
        if (intentFlag != null && intentFlag.isBoolean()) {
            result.put("intentFlag", intentFlag.booleanValue());
        } else {
            result.putNull("intentFlag");
        }
        result.put("level", textField(row, "level"));
        result.set("sameIds", textArray(row == null ? null : row.get("sameIds")));
        result.set("samePaths", textArray(row == null ? null : row.get("samePaths")));
        result.set("confusedIds", textArray(row == null ? null : row.get("confusedIds")));
        result.set("confusedPaths", textArray(row == null ? null : row.get("confusedPaths")));
        result.set("confusedNotes", textArray(row == null ? null : row.get("confusedNotes")));
        String rowStatus = textField(row, "rowStatus");
        result.put("rowStatus", rowStatus.isEmpty() ? "valid" : rowStatus);
        JsonNode raw = row == null ? null : row.get("raw");
        result.set("raw", JsonValues.isObject(raw) ? raw.deepCopy() : Json.obj());
        return result;
    }

    // ── 构建：原始表格行 → 源模型 ──

    /**
     * {@code normalizeColumnMap} 的键映射：SourceModel 的列名 → {@code detectIdTreeColumns} /
     * {@code detectPathTreeColumns} 产物的列名。顺序与 {@link #COLUMN_KEYS} 一致。
     */
    private static final Map<String, String> DETECT_COLUMN_KEYS = new LinkedHashMap<>();

    /** {@code /[>＞]/}：菜单路径的分段符，半角与全角都要认。 */
    private static final Pattern PATH_SEPARATOR = Pattern.compile("[>＞]");

    /** 规范数组下标：{@code 0} 或不带前导零的正整数，且不超过 9 位（JS 的 canonical numeric string）。 */
    private static final Pattern CANONICAL_INDEX = Pattern.compile("^(?:0|[1-9][0-9]*)$");

    static {
        DETECT_COLUMN_KEYS.put("funcId", "idColumn");
        DETECT_COLUMN_KEYS.put("parentId", "parentIdColumn");
        DETECT_COLUMN_KEYS.put("name", "nameColumn");
        DETECT_COLUMN_KEYS.put("path", "pathColumn");
        DETECT_COLUMN_KEYS.put("description", "descriptionColumn");
        DETECT_COLUMN_KEYS.put("boundaryDefinition", "boundaryDefinitionColumn");
        DETECT_COLUMN_KEYS.put("keywords", "keywordsColumn");
        DETECT_COLUMN_KEYS.put("termSets", "termSetsColumn");
        DETECT_COLUMN_KEYS.put("aliases", "questionsColumn");
        DETECT_COLUMN_KEYS.put("negatives", "negativesColumn");
        DETECT_COLUMN_KEYS.put("capability", "capabilityColumn");
        DETECT_COLUMN_KEYS.put("jumpParams", "jumpParamsColumn");
        DETECT_COLUMN_KEYS.put("intentFlag", "intentFlagColumn");
        DETECT_COLUMN_KEYS.put("level", "levelColumn");
        DETECT_COLUMN_KEYS.put("sameId", "sameIdColumn");
        DETECT_COLUMN_KEYS.put("samePath", "samePathColumn");
        DETECT_COLUMN_KEYS.put("confusedId", "confusedIdColumn");
        DETECT_COLUMN_KEYS.put("confusedPath", "confusedPathColumn");
        DETECT_COLUMN_KEYS.put("confusedNote", "confusedNoteColumn");
    }

    /**
     * 对应 {@code normalizeColumnMap(columns, headers)}：把列检测器的映射收敛成 SourceModel 的列名。
     *
     * <p>缺失的列回落成 {@code "__" + key} <b>虚拟列</b>——这样投影器与建树器<b>恒能取到值</b>
     * （取到的是 {@code undefined}），不必逐处判空；而 {@code columns.intentFlag} 这类
     * 「列是否存在」的真值判定因此<b>恒为真</b>（见 {@link #fromRows} 里那处三元）。
     *
     * <p>⚠ Node 的第二个形参 {@code headers} <b>压根没被用到</b>，Java 侧因此不收这个参数（不是漏了）。
     */
    public static ObjectNode normalizeColumnMap(JsonNode columns) {
        JsonNode source = JsonValues.orObject(columns);
        ObjectNode result = Json.obj();
        for (String key : COLUMN_KEYS) {
            String actual = text(source.get(DETECT_COLUMN_KEYS.get(key)));
            result.put(key, actual.isEmpty() ? "__" + key : actual);
        }
        String boundary = text(source.get("boundaryDefinitionColumn"));
        if (!boundary.isEmpty()) {
            result.put("boundaryDefinition", boundary);
        }
        return result;
    }

    /**
     * 从「原始表格行」构建源模型（ID 树口径）。
     *
     * <p>对应 {@code source-model.js} 的 {@code fromRows}：{@code rows} 是对象数组（键 = 原始表头），
     * {@code columns} 是 {@code detectIdTreeColumns} 的返回值。{@code rowStatus} 四态
     * （{@code valid} / {@code missing_id} / {@code invalid_id} / {@code duplicate_id}）在这里判定，
     * 去重用 {@code Object.create(null)} 建的索引 ⇒ 原型链上的键（{@code toString} 之类）不算重复。
     *
     * <p>{@code rowNumber} 恒为 {@code index + 2}（表头占第 1 行）。
     */
    public static ObjectNode fromRows(JsonNode options) {
        JsonNode opts = JsonValues.orObject(options);
        List<JsonNode> rows = jsArrayElements(opts.get("rows"));
        ArrayNode headers = resolveHeaders(opts.get("headers"), rows);
        ObjectNode columns = normalizeColumnMap(opts.get("columns"));
        Set<String> seen = new LinkedHashSet<>();
        ArrayNode modelRows = Json.arr();
        for (int index = 0; index < rows.size(); index += 1) {
            JsonNode row = rows.get(index);
            String funcId = text(readCell(row, columnOf(columns, "funcId")));
            String rowStatus = "valid";
            if (funcId.isEmpty()) {
                rowStatus = "missing_id";
            } else if (!ID_FORMAT.matcher(funcId).matches()) {
                rowStatus = "invalid_id";
            } else if (!seen.add(funcId)) {
                rowStatus = "duplicate_id";
            }
            ObjectNode input = rowInput(row, columns, index);
            input.put("rowNumber", index + 2);
            input.put("funcId", funcId);
            input.put("parentId", text(readCell(row, columnOf(columns, "parentId"))));
            input.put("rowStatus", rowStatus);
            modelRows.add(normalizeRow(input, index));
        }
        return normalize(modelOf(opts, "import", columns, headers, modelRows));
    }

    /**
     * 从「只有菜单路径、没有上级ID」的表格构建源模型：路径前缀合成中间节点，
     * 并给合成节点生成稳定的 {@code funcId}，从而统一走 ID 树投影。
     *
     * <p>对应 {@code source-model.js} 的 {@code fromPathRows}。三处必须钉住的口径：
     * <ul>
     *   <li>合成行（{@code rowStatus: 'synthesized'}）的 {@code rowNumber} 恒为 <b>2</b>——
     *       Node 传的是 {@code normalizeRow({rowNumber: null, …}, 0)}，而 {@code Number.isFinite(null)}
     *       是 false ⇒ 回落到 {@code index + 2 = 2}。<b>不是 null、也不是各自不同的行号</b>；</li>
     *   <li>行序是「路径<b>首次出现</b>的深度优先序」，orphan 行（路径为空 / 路径重复）
     *       一律 {@code concat} 在<b>所有</b>节点之后；</li>
     *   <li>{@code funcId} 三态（缺 / 非法 / 重复）都判成 {@code generated_id}，
     *       随后被 {@code __sm_<sha1(segments.join('>'))>} 覆盖；重复的那一行也会被覆盖，
     *       于是「两行同一个 ID」在产物里变成「一个保留原 ID、一个换成生成 ID」。</li>
     * </ul>
     *
     * <p>⚠ Node 那个 {@code else if (node.record.funcId && ID_FORMAT.test(…) && !usedIds[…])}
     * 分支是<b>死代码</b>：{@code rowStatus !== 'valid'} 且 ID 合法，只可能是
     * {@code usedIds[rawId]} 已为真（重复），于是 {@code !usedIds[…]} 恒为假。
     * Java 侧照抄这条分支并加注释，反向验证里「删掉它」是等价变异（见 §3.21）。
     */
    public static ObjectNode fromPathRows(JsonNode options) {
        JsonNode opts = JsonValues.orObject(options);
        List<JsonNode> rows = jsArrayElements(opts.get("rows"));
        ArrayNode headers = resolveHeaders(opts.get("headers"), rows);
        ObjectNode columns = normalizeColumnMap(opts.get("columns"));
        List<PathNode> nodes = new ArrayList<>();
        Map<String, PathNode> byKey = new LinkedHashMap<>();
        Set<String> usedIds = new LinkedHashSet<>();
        List<ObjectNode> orphans = new ArrayList<>();

        for (int index = 0; index < rows.size(); index += 1) {
            JsonNode row = rows.get(index);
            String pathText = text(readCell(row, columnOf(columns, "path")));
            List<String> segments = pathSegments(pathText);
            if (segments.isEmpty()) {
                orphans.add(orphanRow(row, columns, index, pathText, "missing_path"));
                continue;
            }
            PathNode node = ensurePathNode(segments, nodes, byKey);
            if (node.record != null) {
                orphans.add(orphanRow(row, columns, index, pathText, "duplicate_path"));
                continue;
            }
            String rawId = text(readCell(row, columnOf(columns, "funcId")));
            String rowStatus = "valid";
            if (rawId.isEmpty() || !ID_FORMAT.matcher(rawId).matches()) {
                rowStatus = "generated_id";
            } else if (!usedIds.add(rawId)) {
                rowStatus = "generated_id";
            }
            ObjectNode input = rowInput(row, columns, index);
            input.put("rowNumber", index + 2);
            input.put("funcId", rawId);
            input.put("parentId", "");
            String name = text(readCell(row, columnOf(columns, "name")));
            input.put("name", name.isEmpty() ? node.name : name);
            input.put("rowStatus", rowStatus);
            node.record = normalizeRow(input, index);
            String recordName = text(node.record.get("name"));
            if (!recordName.isEmpty()) {
                node.name = recordName;
            }
        }

        for (PathNode node : nodes) {
            String recordId = node.record == null ? "" : text(node.record.get("funcId"));
            String recordStatus = node.record == null ? "" : text(node.record.get("rowStatus"));
            if (node.record != null && "valid".equals(recordStatus) && !recordId.isEmpty()) {
                node.funcId = recordId;
            } else if (node.record != null && !recordId.isEmpty()
                    && ID_FORMAT.matcher(recordId).matches() && !usedIds.contains(recordId)) {
                node.funcId = recordId;
            } else {
                node.funcId = generatedFuncId(String.join(">", node.segments));
                if (node.record != null) {
                    node.record.put("funcId", node.funcId);
                }
            }
        }

        ArrayNode modelRows = Json.arr();
        for (PathNode node : nodes) {
            ObjectNode base = node.record;
            if (base == null) {
                ObjectNode input = Json.obj();
                input.putNull("rowNumber");
                input.put("funcId", node.funcId);
                input.put("name", node.name);
                input.put("path", String.join(">", node.segments));
                input.put("rowStatus", "synthesized");
                input.set("raw", Json.obj());
                base = normalizeRow(input, 0);
            }
            base.put("funcId", node.funcId);
            base.put("parentId", node.parent == null ? "" : node.parent.funcId);
            base.put("path", String.join(">", node.segments));
            if (!text(base.get("name")).isEmpty()) {
                base.put("name", text(base.get("name")));
            } else {
                base.put("name", node.name);
            }
            modelRows.add(base);
        }
        orphans.forEach(modelRows::add);
        return normalize(modelOf(opts, "path-tree", columns, headers, modelRows));
    }

    /**
     * 对应 {@code validate(model)}：先 {@link #normalize}，再逐行判四类错误 + 一类告警。
     *
     * <p>三处口径：{@code rowStatus === 'synthesized'} 的行<b>整体跳过</b>（合成节点没有 funcId 是正常的）；
     * {@code SCHEMA_ID_MISSING} 的 finding <b>没有 {@code funcId} 键</b>且命中后 {@code return}
     * ⇒ 同一行的其余检查全部跳过；其余四类 finding 的键序都是 {@code rule, row, funcId, message}。
     */
    public static ObjectNode validate(JsonNode model) {
        ObjectNode normalized = normalize(model);
        ArrayNode errors = Json.arr();
        ArrayNode warnings = Json.arr();
        Set<String> seen = new LinkedHashSet<>();
        for (JsonNode row : normalized.get("rows")) {
            if ("synthesized".equals(text(row.get("rowStatus")))) {
                continue;
            }
            JsonNode rowNumber = row.get("rowNumber");
            String funcId = text(row.get("funcId"));
            if (funcId.isEmpty()) {
                errors.add(finding("SCHEMA_ID_MISSING", rowNumber, null, "功能ID为空"));
                continue;
            }
            if (!ID_FORMAT.matcher(funcId).matches()) {
                errors.add(finding("SCHEMA_ID_INVALID", rowNumber, funcId, "功能ID格式非法"));
            }
            if (!seen.add(funcId)) {
                errors.add(finding("STRUCT_DUP_ID", rowNumber, funcId, "功能ID重复"));
            }
            if (text(row.get("name")).isEmpty()) {
                warnings.add(finding("SEM_NAME_MISSING", rowNumber, funcId, "功能名称为空"));
            }
            String parentId = text(row.get("parentId"));
            if (!parentId.isEmpty() && parentId.equals(funcId)) {
                errors.add(finding("STRUCT_PARENT_SELF", rowNumber, funcId, "上级功能ID 等于自身"));
            }
        }
        ObjectNode result = Json.obj();
        result.put("valid", errors.isEmpty());
        result.set("errors", errors);
        result.set("warnings", warnings);
        return result;
    }

    /** {@code fromRows} 与 {@code fromPathRows} 共用的 16 个语义字段（funcId/parentId/name/rowStatus 由调用方补）。 */
    private static ObjectNode rowInput(JsonNode row, JsonNode columns, int index) {
        ObjectNode input = Json.obj();
        input.put("name", text(readCell(row, columnOf(columns, "name"))));
        input.put("path", text(readCell(row, columnOf(columns, "path"))));
        input.put("description", text(readCell(row, columnOf(columns, "description"))));
        String boundaryDefinition = text(readCell(row, columnOf(columns, "boundaryDefinition")));
        if (!boundaryDefinition.isEmpty()) {
            input.put("boundaryDefinition", boundaryDefinition);
        }
        input.set("keywords", arrayOf(splitSemicolon(readCell(row, columnOf(columns, "keywords")))));
        input.set("termSets", arrayOf(splitSemicolon(readCell(row, columnOf(columns, "termSets")))));
        input.set("aliases", arrayOf(splitSemicolon(readCell(row, columnOf(columns, "aliases")))));
        input.set("negatives", arrayOf(splitSemicolon(readCell(row, columnOf(columns, "negatives")))));
        input.set("capabilityRefs",
                arrayOf(filterCapRefs(splitComma(readCell(row, columnOf(columns, "capability"))))));
        input.put("jumpParam", filterJumpParam(readCell(row, columnOf(columns, "jumpParams"))));
        String intentColumn = columnOf(columns, "intentFlag");
        // Node 写的是 `columns.intentFlag ? parseIntentFlag(…) : null`；normalizeColumnMap 恒给出
        // 非空列名（缺失时是 `__intentFlag` 虚拟列），所以这个三元**永远走真分支**——照抄但不假装它有用。
        if (intentColumn.isEmpty()) {
            input.putNull("intentFlag");
        } else {
            Boolean flag = parseIntentFlag(readCell(row, intentColumn));
            if (flag == null) {
                input.putNull("intentFlag");
            } else {
                input.put("intentFlag", flag.booleanValue());
            }
        }
        input.put("level", text(readCell(row, columnOf(columns, "level"))));
        input.set("sameIds", arrayOf(splitMultiRef(readCell(row, columnOf(columns, "sameId")))));
        input.set("samePaths", arrayOf(splitMultiRef(readCell(row, columnOf(columns, "samePath")))));
        input.set("confusedIds", arrayOf(splitMultiRef(readCell(row, columnOf(columns, "confusedId")))));
        input.set("confusedPaths", arrayOf(splitMultiRef(readCell(row, columnOf(columns, "confusedPath")))));
        input.set("confusedNotes", arrayOf(splitConfusedNotes(readCell(row, columnOf(columns, "confusedNote")))));
        input.set("raw", rawCopy(row));
        return input;
    }

    /** orphan 行只带 5 个字段（其余由 {@link #normalizeRow} 补默认），{@code raw} 照样保留未知列。 */
    private static ObjectNode orphanRow(JsonNode row, JsonNode columns, int index, String pathText, String status) {
        ObjectNode input = Json.obj();
        input.put("rowNumber", index + 2);
        input.put("funcId", text(readCell(row, columnOf(columns, "funcId"))));
        input.put("name", text(readCell(row, columnOf(columns, "name"))));
        input.put("path", pathText);
        input.put("rowStatus", status);
        input.set("raw", rawCopy(row));
        return normalizeRow(input, index);
    }

    /** {@code normalize({schema, origin, sourceFile, columns, headers, rows, derived})} 的入参组装。 */
    private static ObjectNode modelOf(JsonNode opts, String defaultOrigin, ObjectNode columns,
                                      ArrayNode headers, ArrayNode rows) {
        ObjectNode model = Json.obj();
        model.put("schema", SCHEMA_VERSION);
        JsonNode origin = opts.get("origin");
        model.put("origin", JsonValues.truthy(origin) ? text(origin) : defaultOrigin);

        ObjectNode sourceFile = Json.obj();
        sourceFile.put("name", text(opts.get("fileName")));
        sourceFile.put("sheet", text(opts.get("sheetName")));
        JsonNode importedAt = opts.get("importedAt");
        // ⚠ 原值透传：`opts.importedAt || new Date().toISOString()`，传数字就落数字（同 #168 的口径）
        if (JsonValues.truthy(importedAt)) {
            sourceFile.set("importedAt", importedAt.deepCopy());
        } else {
            sourceFile.put("importedAt", Timestamps.now());
        }
        model.set("sourceFile", sourceFile);

        model.set("columns", columns);
        model.set("headers", headers);
        model.set("rows", rows);
        JsonNode derived = opts.get("derived");
        if (JsonValues.truthy(derived)) {
            model.set("derived", derived.deepCopy());
        }
        return model;
    }

    /** {@code Array.isArray(headers) ? headers.slice() : Object.keys(rows[0] || {})}。 */
    private static ArrayNode resolveHeaders(JsonNode headers, List<JsonNode> rows) {
        ArrayNode result = Json.arr();
        if (JsonValues.isArray(headers)) {
            headers.forEach(result::add);
            return result;
        }
        JsonNode first = rows.isEmpty() ? null : rows.get(0);
        for (String key : objectKeysOf(first == null ? Json.obj() : first)) {
            result.add(key);
        }
        return result;
    }

    /**
     * {@code pathText.split(/[>＞]/).map(s => s.trim()).filter(Boolean)}——菜单路径切段。
     *
     * <p>半角 {@code >} 与全角 {@code ＞} 都算分隔符；段两侧空白被 trim 掉、空段被丢掉，
     * 所以 {@code "  甲 ＞  乙  "} 与 {@code "甲>乙"} 是同一个路径。
     * {@code source-model.fromPathRows} 与 {@code id-tree-mapper.buildDocumentFromPathTree}
     * 共用这一份口径（Node 侧是两处各写一遍的同一段代码）。
     */
    public static List<String> pathSegments(String pathText) {
        List<String> segments = new ArrayList<>();
        for (String part : PATH_SEPARATOR.split(pathText, -1)) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                segments.add(trimmed);
            }
        }
        return segments;
    }

    /** {@code ensureNode(segments)}：递归建父，{@code byKey} 的键是 {@code JSON.stringify(segments)}。 */
    private static PathNode ensurePathNode(List<String> segments, List<PathNode> nodes, Map<String, PathNode> byKey) {
        String key = Json.write(arrayOf(segments));
        PathNode existing = byKey.get(key);
        if (existing != null) {
            return existing;
        }
        PathNode parent = segments.size() > 1
                ? ensurePathNode(segments.subList(0, segments.size() - 1), nodes, byKey)
                : null;
        PathNode node = new PathNode();
        node.segments = List.copyOf(segments);
        node.parent = parent;
        String last = segments.get(segments.size() - 1);
        node.name = last == null ? "" : last;
        byKey.put(key, node);
        nodes.add(node);
        if (parent != null) {
            parent.children += 1;
        }
        return node;
    }

    /** {@code readCell(row, column)}：row 或 column 为假值时回空串，否则回**原值节点**（可能是 undefined）。 */
    private static JsonNode readCell(JsonNode row, String column) {
        if (!JsonValues.truthy(row) || column == null || column.isEmpty()) {
            return TextNode.valueOf("");
        }
        return jsProperty(row, column);
    }

    /** {@code rawCopy(row)}：{@code Object.keys(row || {})} 的每个键都浅拷贝一份（含未知列）。 */
    private static ObjectNode rawCopy(JsonNode row) {
        ObjectNode raw = Json.obj();
        for (String key : objectKeysOf(row)) {
            raw.set(key, jsProperty(row, key).deepCopy());
        }
        return raw;
    }

    /**
     * JS 的 {@code Object.keys(value)}：对象取自有键（按 JS 的枚举序，见 {@link JsonValues#jsObjectKeys}）、
     * 数组取下标、<b>字符串也取下标</b>（{@code Object.keys('abc')} 是 {@code ['0','1','2']}），
     * 其余（数字 / 布尔 / null / undefined）为空。
     */
    static List<String> objectKeysOf(JsonNode value) {
        if (JsonValues.isObject(value)) {
            List<String> names = new ArrayList<>();
            value.fieldNames().forEachRemaining(names::add);
            return JsonValues.jsObjectKeys(names);
        }
        int length;
        if (JsonValues.isArray(value)) {
            length = value.size();
        } else if (value != null && value.isTextual()) {
            length = value.textValue().length();
        } else {
            return List.of();
        }
        List<String> keys = new ArrayList<>(length);
        for (int index = 0; index < length; index += 1) {
            keys.add(Integer.toString(index));
        }
        return keys;
    }

    /**
     * JS 的 {@code value[key]}：对象按字段、数组与<b>字符串</b>按规范下标（字符串取单个 UTF-16 码元），
     * 取不到一律 {@code undefined}。
     */
    private static JsonNode jsProperty(JsonNode value, String key) {
        if (value == null || value.isMissingNode() || value.isNull()) {
            return MissingNode.getInstance();
        }
        if (value.isTextual()) {
            String text = value.textValue();
            int index = canonicalIndex(key, text.length());
            return index < 0 ? MissingNode.getInstance() : TextNode.valueOf(String.valueOf(text.charAt(index)));
        }
        if (JsonValues.isArray(value)) {
            int index = canonicalIndex(key, value.size());
            return index < 0 ? MissingNode.getInstance() : value.get(index);
        }
        JsonNode child = value.get(key);
        return child == null ? MissingNode.getInstance() : child;
    }

    /** 规范数组下标 → 落在 {@code [0, length)} 的下标，否则 {@code -1}。 */
    private static int canonicalIndex(String key, int length) {
        if (key == null || key.length() > 9 || !CANONICAL_INDEX.matcher(key).matches()) {
            return -1;
        }
        int index = Integer.parseInt(key);
        return index < length ? index : -1;
    }

    private static String columnOf(JsonNode columns, String key) {
        return JsonValues.asText(columns.get(key));
    }

    private static List<JsonNode> jsArrayElements(JsonNode value) {
        List<JsonNode> elements = new ArrayList<>();
        if (JsonValues.isArray(value)) {
            value.forEach(elements::add);
        }
        return elements;
    }

    private static ArrayNode arrayOf(List<String> values) {
        ArrayNode result = Json.arr();
        values.forEach(result::add);
        return result;
    }

    private static ObjectNode finding(String rule, JsonNode rowNumber, String funcId, String message) {
        ObjectNode result = Json.obj();
        result.put("rule", rule);
        if (rowNumber != null && rowNumber.isNumber()) {
            result.put("row", rowNumber.intValue());
        } else {
            result.putNull("row");
        }
        if (funcId != null) {
            result.put("funcId", funcId);
        }
        result.put("message", message);
        return result;
    }

    /** {@code fromPathRows} 的路径节点（对应 Node 的 {@code ensureNode} 闭包对象）。 */
    private static final class PathNode {
        private List<String> segments = List.of();
        private PathNode parent;
        private int children;
        private ObjectNode record;
        private String funcId = "";
        private String name = "";
    }

    // ── 摘要 ──

    /** {@code 'sha256:' + sha256(stableStringify(canonicalPayload(model)))} */
    public static String digest(JsonNode model) {
        return "sha256:" + Json.sha256Hex(stableStringify(canonicalPayload(model)));
    }

    /**
     * {@code sha256(stableStringify((model && model.pending) || {schema:1, items:[]}))}。
     *
     * <p>⚠ 回落分支的字面量<b>没有 {@code batchId}</b>（与 {@link #normalize} 里那个三键回落不同），
     * 且判定是 JS 的 {@code ||} 真值口径：{@code []} 为真值 ⇒ 数组也算「有 pending」，不进回落。
     */
    public static String pendingDigest(JsonNode model) {
        JsonNode pending = model == null ? null : model.get("pending");
        if (!JsonValues.truthy(pending) || !(JsonValues.isObject(pending) || JsonValues.isArray(pending))) {
            ObjectNode fallback = Json.obj();
            fallback.put("schema", 1);
            fallback.set("items", Json.arr());
            pending = fallback;
        }
        return "sha256:" + Json.sha256Hex(stableStringify(pending));
    }

    public static ObjectNode canonicalPayload(JsonNode model) {
        ObjectNode payload = Json.obj();
        payload.set("schema", model == null ? null : model.get("schema"));
        payload.set("columns", model == null ? null : model.get("columns"));
        payload.set("headers", model == null ? null : model.get("headers"));
        payload.set("rows", digestRows(model));
        payload.set("derived", model == null ? null : model.get("derived"));
        return payload;
    }

    private static ArrayNode digestRows(JsonNode model) {
        Set<String> knownHeaders = new java.util.HashSet<>();
        JsonNode columns = model == null ? null : model.get("columns");
        if (JsonValues.isObject(columns)) {
            for (String key : COLUMN_KEYS) {
                String header = JsonValues.trimmedField(columns, key);
                if (!header.isEmpty()) {
                    knownHeaders.add(header);
                }
            }
        }
        ArrayNode rows = Json.arr();
        JsonNode rawRows = model == null ? null : model.get("rows");
        if (!JsonValues.isArray(rawRows)) {
            return rows;
        }
        for (JsonNode row : rawRows) {
            ObjectNode copy = JsonValues.isObject(row) ? ((ObjectNode) row).deepCopy() : Json.obj();
            JsonNode raw = copy.get("raw");
            if (JsonValues.isObject(raw)) {
                ObjectNode filtered = Json.obj();
                raw.fields().forEachRemaining(entry -> {
                    if (!knownHeaders.contains(entry.getKey())) {
                        filtered.set(entry.getKey(), entry.getValue());
                    }
                });
                copy.set("raw", filtered);
            }
            rows.add(copy);
        }
        return rows;
    }

    /** 键排序后的规范化序列化，对应 stableValue + JSON.stringify。 */
    public static String stableStringify(JsonNode value) {
        return Json.write(stableValue(value));
    }

    public static JsonNode stableValue(JsonNode value) {
        if (value == null || value.isNull() || value.isValueNode()) {
            return value;
        }
        if (value.isArray()) {
            ArrayNode copy = Json.arr();
            for (JsonNode item : value) {
                copy.add(stableValue(item));
            }
            return copy;
        }
        Map<String, JsonNode> sorted = new TreeMap<>();
        value.fields().forEachRemaining(entry -> sorted.put(entry.getKey(), stableValue(entry.getValue())));
        ObjectNode copy = Json.obj();
        sorted.forEach(copy::set);
        return copy;
    }

    // ── 投影行化 ──

    /**
     * 供投影器使用：把规范值序列化为 ID 树映射器可消费的行/列（对应 {@code toRows}）。
     *
     * <p>返回 {@code {model, rows, columns}}：{@code rows} 是按表头文本取值的「表格行」，
     * {@code columns} 是把规范字段名翻译成表头文本的映射（{@code funcId → idColumn} 等）。
     * 只有 {@link #RENDERABLE_STATUS} 里的行参与投影，被排除的行仍留在 {@code model.rows}
     * 里（投影器据此产出「有 N 行未参与投影」告警）。
     *
     * <p>两处必须照抄的顺序细节：① 先按 {@link #COLUMN_KEYS} 把每个表头预填成空串，再逐字段覆盖——
     * 自定义列映射里两个字段撞到同一个表头时，JS 的对象键位置由**首次**插入决定，值由最后一次赋值决定；
     * ② 关键词类字段用全角「；」连接，能力码用半角「,」连接（导出时要能被同一套分隔符解析回来）。
     */
    public static ObjectNode toRows(JsonNode model) {
        ObjectNode normalized = normalize(model);
        JsonNode columns = normalized.get("columns");
        ArrayNode rows = Json.arr();
        for (JsonNode row : list(normalized.get("rows"))) {
            if (!RENDERABLE_STATUS.contains(JsonValues.asText(row.get("rowStatus")))) {
                continue;
            }
            rows.add(tabularRow(columns, row));
        }
        ObjectNode preparedColumns = Json.obj();
        preparedColumns.put("idColumn", columnName(columns, "funcId"));
        preparedColumns.put("parentIdColumn", columnName(columns, "parentId"));
        preparedColumns.put("nameColumn", columnName(columns, "name"));
        preparedColumns.put("pathColumn", columnName(columns, "path"));
        preparedColumns.put("descriptionColumn", columnName(columns, "description"));
        if (columns.has("boundaryDefinition")) {
            preparedColumns.put("boundaryDefinitionColumn", columnName(columns, "boundaryDefinition"));
        }
        preparedColumns.put("keywordsColumn", columnName(columns, "keywords"));
        preparedColumns.put("termSetsColumn", columnName(columns, "termSets"));
        preparedColumns.put("questionsColumn", columnName(columns, "aliases"));
        preparedColumns.put("negativesColumn", columnName(columns, "negatives"));
        preparedColumns.put("capabilityColumn", columnName(columns, "capability"));
        preparedColumns.put("jumpParamsColumn", columnName(columns, "jumpParams"));
        preparedColumns.put("intentFlagColumn", columnName(columns, "intentFlag"));
        preparedColumns.put("levelColumn", columnName(columns, "level"));
        preparedColumns.put("sameIdColumn", columnName(columns, "sameId"));
        preparedColumns.put("samePathColumn", columnName(columns, "samePath"));
        preparedColumns.put("confusedIdColumn", columnName(columns, "confusedId"));
        preparedColumns.put("confusedPathColumn", columnName(columns, "confusedPath"));
        preparedColumns.put("confusedNoteColumn", columnName(columns, "confusedNote"));
        ObjectNode result = Json.obj();
        result.set("model", normalized);
        result.set("rows", rows);
        result.set("columns", preparedColumns);
        return result;
    }

    // ── 图谱反推 ──

    /**
     * 从 GraphDocument 反推源模型（辅助建图同步 / 历史回填），对应 {@code fromGraphDocument}。
     *
     * <p>{@code options.previous} 用于保留 raw 未知列、原表头、行号与未变化的推导元数据；
     * {@code options.origin} 覆盖来源标记（缺省 {@code graph-backfill}，有 previous 时沿用其 origin）。
     *
     * <p>取值口径（重要）：图谱侧「字段是否存在」优先于「值是否为空」。场景里写了
     * {@code aliases: []} 表示用户主动清空，必须还原为空，不能回退到 previous；只有字段在图谱中
     * 完全不存在（未承载该信息）时才用 previous 补全——所以这里到处是 {@code JsonValues.has}
     * 而不是 {@code truthy}。
     *
     * <p>两处 JS 对象语义必须复刻，否则行序与摘要都会漂：
     * <ul>
     *   <li>{@code Object.keys(rowsByFuncId)} 的枚举序：形如 {@code "10001"} 的「数组索引样式」键
     *       按数值升序排在最前，{@code "00000"} 这类非规范数字串才按插入序排在后面
     *       （见 {@link JsonValues#jsObjectKeys}）；</li>
     *   <li>{@code derived.sceneType} 同理按 funcId 建索引，落盘前也要按同一口径重排。</li>
     * </ul>
     *
     * <p>返回的模型带一个额外键 {@code warnings}（不参与 {@code canonicalDigest}：
     * 摘要只取 schema/columns/headers/rows/derived 白名单字段）。
     */
    public static ObjectNode fromGraphDocument(JsonNode document, JsonNode options) {
        JsonNode opts = JsonValues.orObject(options);
        ObjectNode previous = JsonValues.truthy(opts.get("previous")) ? normalize(opts.get("previous")) : null;
        List<JsonNode> nodes = list(document == null ? null : document.get("nodes"));
        List<JsonNode> edges = list(document == null ? null : document.get("edges"));
        ArrayNode warnings = Json.arr();
        if (previous == null) {
            warnings.add("缺少 previous 源模型：功能层级/原始表头/未知列/行号无法从图谱还原，已按规范列重建");
        }

        Map<String, JsonNode> previousByFuncId = new LinkedHashMap<>();
        Map<String, JsonNode> previousSceneType = new LinkedHashMap<>();
        if (previous != null) {
            for (JsonNode row : list(previous.get("rows"))) {
                String funcId = text(row.get("funcId"));
                if (!funcId.isEmpty()) {
                    previousByFuncId.put(funcId, row);
                }
            }
            JsonNode sceneType = previous.path("derived").get("sceneType");
            if (JsonValues.isObject(sceneType)) {
                sceneType.fields().forEachRemaining(entry -> previousSceneType.put(entry.getKey(), entry.getValue()));
            }
        }

        Map<String, JsonNode> nodeById = new LinkedHashMap<>();
        Map<String, String> funcIdByNodeId = new LinkedHashMap<>();
        for (JsonNode node : nodes) {
            String nodeId = jsKey(node.get("id"));
            nodeById.put(nodeId, node);
            String funcId = nodeFuncId(node);
            if (funcId.isEmpty() || !ID_FORMAT.matcher(funcId).matches()) {
                funcId = generatedFuncId(nodeId);
            }
            funcIdByNodeId.put(nodeId, funcId);
        }

        Map<String, String> parentByFuncId = new LinkedHashMap<>();
        for (JsonNode edge : edges) {
            if (!"has_child".equals(JsonValues.asText(edge.get("type")))) {
                continue;
            }
            String parent = funcIdByNodeId.get(jsKey(edge.get("source")));
            String child = funcIdByNodeId.get(jsKey(edge.get("target")));
            if (parent != null && !parent.isEmpty() && child != null && !child.isEmpty()) {
                parentByFuncId.put(child, parent);
            }
        }

        Map<String, ObjectNode> rowsByFuncId = new LinkedHashMap<>();
        Map<String, JsonNode> sceneTypes = new LinkedHashMap<>();
        Map<String, JsonNode> relationMeta = new LinkedHashMap<>();
        Map<String, JsonNode> capabilityMeta = new LinkedHashMap<>();
        if (previous != null) {
            previousSceneType.forEach(sceneTypes::put);
            JsonNode previousCapabilityMeta = previous.path("derived").get("capabilityMeta");
            if (JsonValues.isObject(previousCapabilityMeta)) {
                previousCapabilityMeta.fields().forEachRemaining(entry -> capabilityMeta.put(entry.getKey(), entry.getValue()));
            }
        }

        for (JsonNode node : nodes) {
            String funcId = funcIdByNodeId.get(jsKey(node.get("id")));
            if (funcId == null || funcId.isEmpty()) {
                continue;
            }
            JsonNode prev = previousByFuncId.get(funcId);
            List<JsonNode> scenes = parseScenes(node);
            JsonNode scene = scenes.isEmpty() ? Json.obj() : scenes.get(0);
            JsonNode retrieval = JsonValues.orObject(scene.get("retrieval_profile"));
            JsonNode semantic = JsonValues.orObject(scene.get("semantic_definition"));
            JsonNode bindings = JsonValues.orObject(scene.get("bindings"));
            JsonNode execution = JsonValues.orObject(scene.get("execution_binding"));
            JsonNode properties = JsonValues.orObject(node.get("properties"));
            String title = firstNonEmpty(nodeTitle(node), prev == null ? "" : text(prev.get("name")), funcId);
            String path = firstNonEmpty(nodeMenu(node), prev == null ? "" : text(prev.get("path")), title);
            // 关键词双来源：意图行取场景 recallTerms（语义权威），非意图行只有 navigation_terms 承载
            ArrayNode keywords;
            if (JsonValues.has(retrieval, "recallTerms")) {
                keywords = jsAsArray(retrieval.get("recallTerms"));
            } else if (JsonValues.isArray(properties.get("navigation_terms"))) {
                keywords = textArray(properties.get("navigation_terms"));
            } else {
                keywords = previousArray(prev, "keywords");
            }
            String description = JsonValues.has(semantic, "description")
                    ? text(semantic.get("description"))
                    : firstNonEmpty(text(properties.get("description")), prev == null ? "" : text(prev.get("description")));
            String boundaryDefinition = JsonValues.has(semantic, "boundaryDefinition")
                    ? text(semantic.get("boundaryDefinition"))
                    : (prev == null ? "" : text(prev.get("boundaryDefinition")));

            ObjectNode candidate = Json.obj();
            if (prev != null && JsonValues.truthy(prev.get("rowNumber"))) {
                candidate.set("rowNumber", prev.get("rowNumber").deepCopy());
            } else {
                candidate.putNull("rowNumber");
            }
            candidate.put("funcId", funcId);
            String parent = parentByFuncId.get(funcId);
            candidate.put("parentId", parent != null && !parent.isEmpty()
                    ? parent
                    : firstNonEmpty(prev == null ? "" : text(prev.get("parentId")), ""));
            candidate.put("name", title);
            candidate.put("path", path);
            candidate.put("description", description);
            if (!boundaryDefinition.isEmpty()) {
                candidate.put("boundaryDefinition", boundaryDefinition);
            }
            candidate.set("keywords", keywords);
            // 以下列表字段一律「存在即为准」：场景里写了空数组代表用户主动清空，不得回退 prev
            candidate.set("termSets", JsonValues.has(retrieval, "recallTermSets")
                    ? jsAsArray(retrieval.get("recallTermSets")) : previousArray(prev, "termSets"));
            candidate.set("aliases", JsonValues.has(retrieval, "aliases")
                    ? jsAsArray(retrieval.get("aliases")) : previousArray(prev, "aliases"));
            candidate.set("negatives", JsonValues.has(retrieval, "negativeExamples")
                    ? jsAsArray(retrieval.get("negativeExamples")) : previousArray(prev, "negatives"));
            candidate.set("capabilityRefs", JsonValues.has(bindings, "capabilities")
                    ? jsAsArray(bindings.get("capabilities")) : previousArray(prev, "capabilityRefs"));
            candidate.put("jumpParam", JsonValues.has(execution, "apiOrWorkflowParams")
                    ? text(execution.get("apiOrWorkflowParams"))
                    : (prev == null ? "" : text(prev.get("jumpParam"))));
            // intentFlag 三态在图谱中只体现为「有无场景」，无法反推「待确认」：有 prev 一律沿用
            if (prev != null) {
                candidate.set("intentFlag", prev.get("intentFlag") == null
                        ? NullNode.getInstance() : prev.get("intentFlag").deepCopy());
            } else {
                candidate.put("intentFlag", !scenes.isEmpty() || "LEAF".equals(JsonValues.asText(node.get("type"))));
            }
            candidate.put("level", prev != null && JsonValues.truthy(prev.get("level")) ? text(prev.get("level")) : "");
            candidate.put("rowStatus", "valid");
            candidate.set("raw", prev == null ? Json.obj() : JsonValues.orObject(prev.get("raw")).deepCopy());
            rowsByFuncId.put(funcId, normalizeRow(candidate, 0));

            JsonNode sceneType = scene.get("scene_type");
            if (JsonValues.truthy(sceneType)) {
                JsonNode prevMeta = previousSceneType.get(funcId);
                ObjectNode meta = Json.obj();
                meta.put("value", text(sceneType));
                meta.put("source", prevMeta != null && JsonValues.truthy(prevMeta.get("source"))
                        ? text(prevMeta.get("source"))
                        : (inferredSceneType(scene) ? "rule" : "graph"));
                sceneTypes.put(funcId, meta);
            }
        }

        for (JsonNode edge : edges) {
            String type = JsonValues.asText(edge.get("type"));
            if (!"same_as".equals(type) && !"confusable_with".equals(type)) {
                continue;
            }
            String fromFunc = funcIdByNodeId.get(jsKey(edge.get("source")));
            String toFunc = funcIdByNodeId.get(jsKey(edge.get("target")));
            if (fromFunc == null || fromFunc.isEmpty() || toFunc == null || toFunc.isEmpty()
                    || fromFunc.equals(toFunc)) {
                continue;
            }
            ObjectNode row = rowsByFuncId.get(fromFunc);
            JsonNode target = nodeById.get(jsKey(edge.get("target")));
            JsonNode source = nodeById.get(jsKey(edge.get("source")));
            if (row == null) {
                continue;
            }
            // 关系必须双向登记：图谱里一条边只表达一次，源表的两列却是互指的
            JsonNode properties = JsonValues.orObject(edge.get("properties"));
            String note = "confusable_with".equals(type) ? text(properties.get("confusable_note")) : "";
            applyRelationSide(row, toFunc, target, type, note);
            ObjectNode targetRow = rowsByFuncId.get(toFunc);
            if (targetRow != null) {
                applyRelationSide(targetRow, fromFunc, source, type, note);
            }
            if ("confusable_with".equals(type) && !note.isEmpty()) {
                ObjectNode meta = Json.obj();
                meta.put("type", type);
                meta.put("note", note);
                meta.put("source", firstNonEmpty(text(properties.get("source")), "graph"));
                relationMeta.put(fromFunc + ">" + toFunc, meta);
            }
        }

        // 回填源表头/未知列：优先沿用 previous；否则用规范列名生成可导出的表
        ObjectNode columns = Json.obj();
        if (previous != null) {
            previous.get("columns").fields().forEachRemaining(entry -> columns.set(entry.getKey(), entry.getValue()));
        } else {
            DEFAULT_COLUMNS.forEach(columns::put);
        }
        ArrayNode headers = Json.arr();
        if (previous != null && previous.get("headers").size() > 0) {
            previous.get("headers").forEach(header -> headers.add(header.deepCopy()));
        } else {
            Set<String> unique = new LinkedHashSet<>();
            for (String key : COLUMN_KEYS) {
                unique.add(columnName(columns, key));
            }
            unique.forEach(headers::add);
        }
        ArrayNode rows = Json.arr();
        for (String funcId : JsonValues.jsObjectKeys(rowsByFuncId.keySet())) {
            rows.add(rowsByFuncId.get(funcId));
        }
        // 保留 previous 中未被图覆盖的非法行（缺失ID/重复ID/路径异常），避免同步时丢原始数据
        if (previous != null) {
            for (JsonNode row : list(previous.get("rows"))) {
                if (RENDERABLE_STATUS.contains(text(row.get("rowStatus")))) {
                    continue;
                }
                if (rowsByFuncId.containsKey(text(row.get("funcId")))) {
                    continue;
                }
                rows.add(row.deepCopy());
            }
        }
        for (int index = 0; index < rows.size(); index += 1) {
            ObjectNode row = (ObjectNode) rows.get(index);
            if (!JsonValues.truthy(row.get("rowNumber"))) {
                row.put("rowNumber", index + 2);
            }
            if (previous == null && row.get("raw").size() == 0) {
                row.set("raw", tabularRow(columns, row));
            }
        }

        ObjectNode payload = Json.obj();
        payload.put("schema", SCHEMA_VERSION);
        payload.set("origin", JsonValues.truthy(opts.get("origin")) ? opts.get("origin").deepCopy()
                : (previous != null && JsonValues.truthy(previous.get("origin"))
                        ? previous.get("origin").deepCopy() : TextNode.valueOf("backfill")));
        JsonNode metadata = document == null ? null : document.get("metadata");
        ObjectNode sourceFile = Json.obj();
        sourceFile.put("name", text(metadata == null ? null : metadata.get("sourceFileName")));
        sourceFile.put("sheet", text(metadata == null ? null : metadata.get("sheetName")));
        JsonNode generatedAt = metadata == null ? null : metadata.get("generated_at");
        if (JsonValues.truthy(generatedAt)) {
            sourceFile.set("importedAt", generatedAt.deepCopy());
        } else {
            sourceFile.put("importedAt", Timestamps.now());
        }
        payload.set("sourceFile", sourceFile);
        payload.set("columns", columns);
        payload.set("headers", headers);
        payload.set("rows", rows);
        ObjectNode derived = Json.obj();
        derived.set("sceneType", jsKeyed(sceneTypes));
        derived.set("relationMeta", jsKeyed(relationMeta));
        derived.set("capabilityMeta", jsKeyed(capabilityMeta));
        payload.set("derived", derived);
        payload.set("pending", previous == null ? NullNode.getInstance() : previous.get("pending").deepCopy());
        ObjectNode result = normalize(payload);
        result.set("warnings", warnings);
        return result;
    }

    /** 关系边的一侧登记：same_as 写 sameIds/samePaths，confusable_with 另需把说明按位置对齐。 */
    private static void applyRelationSide(ObjectNode row, String otherFuncId, JsonNode otherNode,
                                          String type, String note) {
        String otherPath = otherNode == null ? "" : nodeMenu(otherNode);
        if ("same_as".equals(type)) {
            pushUnique(row, "sameIds", otherFuncId);
            if (!otherPath.isEmpty()) {
                pushUnique(row, "samePaths", otherPath);
            }
            return;
        }
        pushUnique(row, "confusedIds", otherFuncId);
        if (!otherPath.isEmpty()) {
            pushUnique(row, "confusedPaths", otherPath);
        }
        if (note.isEmpty()) {
            return;
        }
        // confusedNotes 与 confusedIds 按位置一一对应：缺失位置用 '' 占位，
        // 否则中间某条无说明会把后续说明整体错位到前一条关系上
        ArrayNode notes = (ArrayNode) row.get("confusedNotes");
        ArrayNode ids = (ArrayNode) row.get("confusedIds");
        while (notes.size() < ids.size() - 1) {
            notes.add("");
        }
        int at = indexOfText(ids, otherFuncId);
        if (at < 0) {
            return;
        }
        while (notes.size() <= at) {
            notes.add("");
        }
        notes.set(at, note);
    }

    private static void pushUnique(ObjectNode row, String field, String value) {
        ArrayNode array = (ArrayNode) row.get(field);
        if (indexOfText(array, value) < 0) {
            array.add(value);
        }
    }

    private static int indexOfText(ArrayNode array, String value) {
        for (int index = 0; index < array.size(); index += 1) {
            if (value.equals(text(array.get(index)))) {
                return index;
            }
        }
        return -1;
    }

    /** 一行 → 表格行（表头文本为键）：{@link #toRows} 与反推时补 {@code raw} 共用同一套序列化。 */
    private static ObjectNode tabularRow(JsonNode columns, JsonNode row) {
        ObjectNode out = Json.obj();
        for (String key : COLUMN_KEYS) {
            out.put(columnName(columns, key), "");
        }
        out.put(columnName(columns, "funcId"), text(row.get("funcId")));
        out.put(columnName(columns, "parentId"), text(row.get("parentId")));
        out.put(columnName(columns, "name"), text(row.get("name")));
        out.put(columnName(columns, "path"), text(row.get("path")));
        out.put(columnName(columns, "description"), text(row.get("description")));
        if (columns.has("boundaryDefinition")) {
            out.put(columnName(columns, "boundaryDefinition"), text(row.get("boundaryDefinition")));
        }
        out.put(columnName(columns, "keywords"), String.join("；", strings(row.get("keywords"))));
        out.put(columnName(columns, "termSets"), String.join("；", strings(row.get("termSets"))));
        out.put(columnName(columns, "aliases"), String.join("；", strings(row.get("aliases"))));
        out.put(columnName(columns, "negatives"), String.join("；", strings(row.get("negatives"))));
        out.put(columnName(columns, "capability"), String.join(",", strings(row.get("capabilityRefs"))));
        out.put(columnName(columns, "jumpParams"), text(row.get("jumpParam")));
        out.put(columnName(columns, "intentFlag"), intentFlagText(booleanOrNull(row.get("intentFlag"))));
        out.put(columnName(columns, "level"), text(row.get("level")));
        out.put(columnName(columns, "sameId"), String.join("；", strings(row.get("sameIds"))));
        out.put(columnName(columns, "samePath"), String.join("；", strings(row.get("samePaths"))));
        out.put(columnName(columns, "confusedId"), String.join("；", strings(row.get("confusedIds"))));
        out.put(columnName(columns, "confusedPath"), String.join("；", strings(row.get("confusedPaths"))));
        out.put(columnName(columns, "confusedNote"), String.join("；", strings(row.get("confusedNotes"))));
        return out;
    }

    private static String columnName(JsonNode columns, String key) {
        return JsonValues.asText(columns == null ? null : columns.get(key));
    }

    private static Boolean booleanOrNull(JsonNode value) {
        return JsonValues.isBoolean(value) ? JsonValues.booleanValue(value) : null;
    }

    private static List<String> strings(JsonNode value) {
        List<String> result = new ArrayList<>();
        for (JsonNode item : list(value)) {
            result.add(text(item));
        }
        return result;
    }

    private static List<JsonNode> list(JsonNode value) {
        List<JsonNode> result = new ArrayList<>();
        if (JsonValues.isArray(value)) {
            value.forEach(result::add);
        }
        return result;
    }

    /** JS: {@code asArray}——数组原样，null/undefined 变空数组，其它标量包成单元素数组。 */
    private static ArrayNode jsAsArray(JsonNode value) {
        if (JsonValues.isArray(value)) {
            return ((ArrayNode) value).deepCopy();
        }
        ArrayNode result = Json.arr();
        if (value != null && !value.isNull() && !value.isMissingNode()) {
            result.add(value.deepCopy());
        }
        return result;
    }

    private static ArrayNode previousArray(JsonNode previousRow, String field) {
        return previousRow == null ? Json.arr() : jsAsArray(previousRow.get(field));
    }

    /** 按 JS 对象枚举序落键：数组索引样式键数值升序在前，其余按插入序。 */
    private static ObjectNode jsKeyed(Map<String, JsonNode> entries) {
        ObjectNode result = Json.obj();
        for (String key : JsonValues.jsObjectKeys(entries.keySet())) {
            result.set(key, entries.get(key).deepCopy());
        }
        return result;
    }

    /** JS 的对象键：{@code String(value)}（缺失时是字面量 {@code "undefined"}）。 */
    private static String jsKey(JsonNode value) {
        return value == null || value.isMissingNode() ? "undefined" : JsonValues.jsString(value);
    }

    private static String firstNonEmpty(String... values) {
        for (String value : values) {
            if (value != null && !value.isEmpty()) {
                return value;
            }
        }
        return "";
    }

    /** {@code properties.scenes} → 场景数组：字符串按 JSON 解析，解析失败或不是数组都算没有场景。 */
    private static List<JsonNode> parseScenes(JsonNode node) {
        JsonNode raw = node == null ? null : JsonValues.orObject(node.get("properties")).get("scenes");
        if (raw == null || raw.isNull() || raw.isMissingNode()) {
            return List.of();
        }
        if (JsonValues.isArray(raw)) {
            return list(raw);
        }
        if (!JsonValues.truthy(raw)) {
            return List.of();
        }
        try {
            JsonNode parsed = Json.read(JsonValues.jsString(raw));
            return JsonValues.isArray(parsed) ? list(parsed) : List.of();
        } catch (RuntimeException error) {
            return List.of();
        }
    }

    private static boolean inferredSceneType(JsonNode scene) {
        JsonNode inferred = scene.get("_inferred");
        if (!JsonValues.isArray(inferred)) {
            return false;
        }
        for (JsonNode item : inferred) {
            if ("scene_type".equals(text(item))) {
                return true;
            }
        }
        return false;
    }

    private static String nodeTitle(JsonNode node) {
        JsonNode properties = JsonValues.orObject(node == null ? null : node.get("properties"));
        return text(firstTruthy(properties.get("title"), properties.get("name"), properties.get("menu")));
    }

    private static String nodeFuncId(JsonNode node) {
        JsonNode properties = JsonValues.orObject(node == null ? null : node.get("properties"));
        JsonNode provenance = node == null ? null : node.get("provenance");
        return text(firstTruthy(properties.get("func_id"),
                provenance == null ? null : provenance.get("funcId")));
    }

    /** {@code properties.menu} 优先，否则 {@code scope_in > 标题}（与投影侧同一口径）。 */
    private static String nodeMenu(JsonNode node) {
        JsonNode properties = JsonValues.orObject(node == null ? null : node.get("properties"));
        if (JsonValues.truthy(properties.get("menu"))) {
            return text(properties.get("menu"));
        }
        List<String> segments = new ArrayList<>();
        if (JsonValues.isArray(properties.get("scope_in"))) {
            for (JsonNode item : properties.get("scope_in")) {
                String value = text(item);
                if (!value.isEmpty()) {
                    segments.add(value);
                }
            }
        }
        String title = nodeTitle(node);
        if (!title.isEmpty()) {
            segments.add(title);
        }
        return String.join(">", segments);
    }

    private static JsonNode firstTruthy(JsonNode... values) {
        for (JsonNode value : values) {
            if (JsonValues.truthy(value)) {
                return value;
            }
        }
        return NullNode.getInstance();
    }

    // ── 小工具 ──

    public static String text(JsonNode value) {
        return JsonValues.jsText(value);
    }

    private static String textField(JsonNode row, String key) {
        return row == null ? "" : text(row.get(key));
    }

    private static ArrayNode textArray(JsonNode value) {
        ArrayNode result = Json.arr();
        if (JsonValues.isArray(value)) {
            for (JsonNode item : value) {
                String entry = text(item);
                if (!entry.isEmpty()) {
                    result.add(entry);
                }
            }
        }
        return result;
    }

    /** 能力码停用词过滤：源表常以「无」等占位表示未映射能力，不得进注册表/意图判定。 */
    public static List<String> filterCapRefs(List<String> refs) {
        List<String> result = new ArrayList<>();
        for (String item : refs) {
            if (item != null && !item.isEmpty() && !CAP_STOPWORDS.contains(item.toLowerCase())) {
                result.add(item);
            }
        }
        return result;
    }

    private static ArrayNode filterCapRefs(ArrayNode refs) {
        ArrayNode result = Json.arr();
        for (JsonNode item : refs) {
            String value = JsonValues.asText(item);
            if (!value.isEmpty() && !CAP_STOPWORDS.contains(value.toLowerCase())) {
                result.add(value);
            }
        }
        return result;
    }

    /** 业务功能跳转参数：单值字符串，仅过滤「无/暂无」等占位，非空才落场景 execution_binding。 */
    public static String filterJumpParam(JsonNode value) {
        String raw = text(value);
        return !raw.isEmpty() && !CAP_STOPWORDS.contains(raw.toLowerCase()) ? raw : "";
    }

    /** 意图标记解析：是/y/yes/true/1 → true；否/n/no/false/0 → false；其它 → null。 */
    public static Boolean parseIntentFlag(JsonNode value) {
        String raw = text(value).toLowerCase();
        if (raw.isEmpty()) {
            return null;
        }
        if (Set.of("是", "y", "yes", "true", "1").contains(raw)) {
            return Boolean.TRUE;
        }
        if (Set.of("否", "n", "no", "false", "0").contains(raw)) {
            return Boolean.FALSE;
        }
        return null;
    }

    public static String intentFlagText(Boolean value) {
        if (Boolean.TRUE.equals(value)) {
            return "是";
        }
        if (Boolean.FALSE.equals(value)) {
            return "否";
        }
        return "";
    }

    /** 自动生成的功能 ID：{@code __sm_ + sha1(seed)[0..12]}。 */
    public static String generatedFuncId(String seed) {
        return "__sm_" + Json.sha1Hex(seed).substring(0, 12);
    }

    /** 行是否可渲染（参与投影与质检）。 */
    public static boolean isRenderable(JsonNode row) {
        return row != null && RENDERABLE_STATUS.contains(JsonValues.asText(row.get("rowStatus")));
    }
}
