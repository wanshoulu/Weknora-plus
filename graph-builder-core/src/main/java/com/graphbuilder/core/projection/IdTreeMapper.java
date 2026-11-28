package com.graphbuilder.core.projection;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.json.Timestamps;
import com.graphbuilder.core.source.SourceModel;
import com.graphbuilder.core.text.CsvParser;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 功能 ID 树确定性映射器（无 LLM）——移植自 {@code tools/id-tree-mapper.js} 的
 * {@code buildDocumentFromIdTree}。
 *
 * <p>源表格自带「功能ID + 上级功能ID」精确外键时，树的组装是 O(n) 的确定性 join：
 * <ul>
 *   <li>节点：每行一个，{@code id = <TYPE>:<sha1(功能ID)[0..10]>}，同名不同 ID 各自保留原「功能名称」；</li>
 *   <li>边：上级功能ID → 功能ID 的 has_child，一条不多一条不少；另有相同/易混淆功能列产出的
 *       same_as / confusable_with 语义关系边（ID 优先、菜单路径兜底解析端点）；</li>
 *   <li>节点类型只看结构：根 → ROOT；无子 → LEAF；深度 1 → DOMAIN；其余 → CATEGORY；</li>
 *   <li>是否意图：叶子恒为意图；非叶子以源表显式列「是否为意图节点」为准（未填视为非意图）。</li>
 * </ul>
 *
 * <p>本类落地 {@code buildDocumentFromIdTree}、两个列检测器（{@code detectIdTreeColumns} /
 * {@code detectPathTreeColumns}）、{@code parseTabularSections}（多表文本 → 表格区段，批次 2D）、
 * {@code inferSceneType} 与它们依赖的确定性助手。同文件里的 {@code buildDocumentFromPathTree}
 * （路径前缀建树，319 行）唯一调用方是 {@code POST /extract}，属 Phase 3，见 docs/01-module-mapping.md。
 *
 * <p>三处 JS 语义必须照抄，否则节点 id / 边 id 与 Node 版分叉：
 * <ul>
 *   <li>{@code hash} 是 sha1 十六进制的<b>前 10 位</b>，输入是 {@code String(value)}；</li>
 *   <li>has_child 的边 id 用**节点 id**拼（{@code ROOT:xxx->LEAF:yyy}），关系边的 id 用**功能 ID**
 *       拼（{@code R2|R3}）——两者不同源，弄反会得到完全不同的边 id；</li>
 *   <li>关系对去重的键按 {@code funcId} 的 UTF-16 码位序比较（Java 的 {@code compareTo} 同口径），
 *       方向取首次遇到的那一行。</li>
 * </ul>
 */
public final class IdTreeMapper {

    /** 行级 ID 格式校验：外键值必须是紧凑的字母数字/下划线/连字符（≤32 位）。 */
    public static final Pattern ID_FORMAT = SourceModel.ID_FORMAT;

    /** 父链遍历的深度上限（防环）。 */
    private static final int DEPTH_GUARD = 64;

    /**
     * 场景类型确定性推断规则：查询类词优先（「转账查询」应是 QUERY 不是 DO），
     * 再 CANCEL / CHANGE / DO / ASK；都不命中缺省 QUERY（银行功能以查询态为主）。
     */
    private static final List<Map.Entry<String, Pattern>> SCENE_TYPE_RULES = List.of(
            Map.entry("QUERY", Pattern.compile("查询|查看|搜索|浏览|明细|记录|列表|显示|获取|找出|导出|下载|画像|报告")),
            Map.entry("CANCEL", Pattern.compile("删除|解约|取消|注销|解除|关闭|停用|退订")),
            Map.entry("CHANGE", Pattern.compile("修改|变更|调整|更换|重置|编辑|维护|更新")),
            Map.entry("DO", Pattern.compile("办理|开通|购买|申购|赎回|签约|订阅|申请|转入|转出|充值|提现|缴费|还款|转账|汇款|开户|激活|领取|定投|购买")),
            Map.entry("ASK", Pattern.compile("说明|介绍|规则|须知|公告|指南|帮助|怎么办|怎么弄")));

    /** 模板未声明该节点类型时的兜底字段集（与 Node 侧同一个字面量集合）。 */
    private static final Set<String> DEFAULT_DECLARED = Set.of("title", "node_role", "menu", "scope_in", "func_id");

    /**
     * 表头别名表（归一小写后精确匹配）——照抄 Node 侧 id-tree-mapper.js 的字面量顺序，
     * 顺序即优先级：同一张表里若同时出现「业务功能的关键词组」与「功能词组」，取前者。
     *
     * <p>⚠️「业务功能ID」是意图编码不是树外键，有意排除在 {@code ID_ALIASES} 之外
     * （它单独进 {@code CAPABILITY_ALIASES}）：意图关联表继续走 LLM 路径，不得误建树。
     */
    private static final List<String> ID_ALIASES = List.of("功能id", "菜单id", "id", "menu_id", "menuid", "menu-id");
    private static final List<String> PARENT_ID_ALIASES = List.of("上级功能id", "父功能id", "父菜单id", "上级菜单id",
            "父id", "上级id", "parent_id", "parentid", "parent_menu_id", "parentmenuid", "parent-menu-id", "pid");
    private static final List<String> NAME_ALIASES = List.of("功能名称", "菜单名称", "菜单名", "名称", "name", "功能");
    private static final List<String> PATH_ALIASES = List.of("功能菜单路径", "菜单路径", "功能全路径");
    private static final List<String> DESCRIPTION_ALIASES =
            List.of("业务功能说明/描述", "业务功能说明", "功能描述", "业务描述", "描述");
    private static final List<String> BOUNDARY_DEFINITION_ALIASES =
            List.of("业务功能边界定义", "业务功能边界", "功能边界定义", "业务边界定义", "功能边界");
    private static final List<String> KEYWORDS_ALIASES = List.of("业务功能的关键词", "业务功能关键词", "关键词");
    private static final List<String> TERM_SETS_ALIASES =
            List.of("业务功能的关键词组", "业务功能的词组", "功能词组", "词组", "recall_term_sets");
    private static final List<String> QUESTIONS_ALIASES =
            List.of("业务功能的关联问题", "业务功能关联问题", "关联问题", "业务功能问法", "相似问法");
    private static final List<String> NEGATIVES_ALIASES =
            List.of("业务功能的负例问法", "业务功能负例问法", "负例问法", "负例", "negative_examples");
    private static final List<String> CAPABILITY_ALIASES = List.of("业务功能id", "能力id", "capability_id", "业务功能编码");
    private static final List<String> JUMP_PARAMS_ALIASES =
            List.of("业务功能跳转参数", "跳转参数", "跳转参数值", "jump_params");
    private static final List<String> INTENT_FLAG_ALIASES =
            List.of("是否为意图节点", "是否为意图", "是否涉及用户意图", "涉及用户意图", "是否意图", "intent_flag");
    private static final List<String> LEVEL_ALIASES = List.of("功能层级", "层级", "级别");
    private static final List<String> SAME_ID_ALIASES = List.of("相同的功能id", "相同功能的功能id", "相同功能id", "相同功能");
    private static final List<String> SAME_PATH_ALIASES = List.of("相同功能的菜单路径", "相同功能菜单路径", "相同功能路径");
    private static final List<String> CONFUSED_ID_ALIASES =
            List.of("易混淆的功能id", "易混淆功能的功能id", "易混淆功能id", "易混淆功能");
    private static final List<String> CONFUSED_PATH_ALIASES =
            List.of("易混淆功能的菜单路径", "易混淆功能菜单路径", "易混淆功能路径");
    private static final List<String> CONFUSED_NOTE_ALIASES = List.of("易混淆关系说明", "易混淆功能说明", "易混淆原因");

    /** 填写标记后缀（模板骨架列名常带「★人工必填」，含内嵌换行变体）。 */
    private static final Pattern HEADER_MARKER = Pattern.compile("\\s*[★✳✱*]\\s*.*$");
    private static final Pattern PARENT_PREFIX_CN = Pattern.compile("^(父|上级)");
    private static final Pattern PARENT_PREFIX_EN = Pattern.compile("^parent_");

    private IdTreeMapper() {
    }

    /** 一行源表在建树过程中的中间态（对应 Node 侧的 record 对象）。 */
    private static final class Record {
        private String funcId = "";
        private String name = "";
        private String parentId = "";
        private String path = "";
        private String description = "";
        private String boundaryDefinition = "";
        private List<String> keywords = List.of();
        private List<String> termSets = List.of();
        private List<String> questions = List.of();
        private List<String> negatives = List.of();
        private List<String> capabilityRefs = List.of();
        private String jumpParam = "";
        private Boolean intentExplicit;
        private List<String> sameIds = List.of();
        private List<String> samePaths = List.of();
        private List<String> confusedIds = List.of();
        private List<String> confusedPaths = List.of();
        private List<String> confusedNotes = List.of();
        private String level = "";
        private int rowNumber;
        private int depth;
        private boolean hasChildren;
        private boolean intentFlag;
        private String nodeType = "CATEGORY";
    }

    /** 关系解析结果：命中记录（via=id/path）、歧义命中、或解析不到（null）。 */
    private static final class RelationTarget {
        private final Record record;
        private final boolean ambiguous;

        private RelationTarget(Record record, boolean ambiguous) {
            this.record = record;
            this.ambiguous = ambiguous;
        }

        private static RelationTarget of(Record record) {
            return new RelationTarget(record, false);
        }

        private static RelationTarget ambiguous() {
            return new RelationTarget(null, true);
        }
    }

    /**
     * 表头是否构成 ID 树（ID 列 + 上级/父 ID 列同时存在）。
     *
     * <p>全仓唯一的 ID 树列检测器：兼容「功能ID / 菜单ID / menu_id」与「上级功能ID / 父菜单ID / pid」
     * 两套历史别名；<b>父列配对优先</b>——父列名剥去「父 / 上级 / parent_」前缀后若与某列精确相等，
     * 该列即配对 ID 列（避免「上级功能ID」错配到同表另一张「菜单ID」上）。不满足时返回 {@code null}，
     * 由调用方回退到路径树或 LLM 路径。
     *
     * @param headers 原始表头数组（返回的列名是<b>原值</b>，不是归一值——行数据按原列名取值）
     */
    public static ObjectNode detectIdTreeColumns(JsonNode headers) {
        List<String> headerList = headerList(headers);
        if (headerList.size() < 2) {
            return null;
        }
        String parentIdColumn = findByAliases(headerList, PARENT_ID_ALIASES);
        if (parentIdColumn == null) {
            return null;
        }
        String pairTarget = PARENT_PREFIX_EN.matcher(PARENT_PREFIX_CN.matcher(normalizeHeader(parentIdColumn))
                .replaceFirst("")).replaceFirst("");
        String idColumn = null;
        if (!pairTarget.isEmpty()) {
            for (String header : headerList) {
                if (normalizeHeader(header).equals(pairTarget)) {
                    idColumn = header;
                    break;
                }
            }
        }
        if (idColumn == null) {
            idColumn = findByAliases(headerList, ID_ALIASES);
        }
        if (idColumn == null || idColumn.equals(parentIdColumn)) {
            return null;
        }
        ObjectNode columns = Json.obj();
        columns.put("idColumn", idColumn);
        columns.put("parentIdColumn", parentIdColumn);
        putCommonColumns(columns, headerList, idColumn);
        return columns;
    }

    /**
     * 降级检测：无「上级功能ID」但有「功能ID + 功能菜单路径」列对（路径前缀建树）。
     *
     * <p>路径段数即深度、前缀即父——单一权威源时路径可靠（历史上的错挂是 ID 与路径两列打架，
     * 不是路径本身不可靠）。检测到父列时一律返回 {@code null}：有父列就走 ID join，不降级。
     */
    public static ObjectNode detectPathTreeColumns(JsonNode headers) {
        List<String> headerList = headerList(headers);
        if (headerList.size() < 2) {
            return null;
        }
        if (findByAliases(headerList, PARENT_ID_ALIASES) != null) {
            return null;
        }
        String idColumn = findByAliases(headerList, ID_ALIASES);
        String pathColumn = findByAliases(headerList, PATH_ALIASES);
        if (idColumn == null || pathColumn == null || idColumn.equals(pathColumn)) {
            return null;
        }
        ObjectNode columns = Json.obj();
        columns.put("idColumn", idColumn);
        columns.put("pathColumn", pathColumn);
        putCommonColumns(columns, headerList, idColumn);
        columns.putNull("parentIdColumn");
        return columns;
    }

    /** 两套检测器共享的列映射（顺序即 Node 侧对象字面量的键序，JSON 输出必须一致）。 */
    private static void putCommonColumns(ObjectNode columns, List<String> headerList, String idColumn) {
        putNullable(columns, "nameColumn", orFallback(findByAliases(headerList, NAME_ALIASES), idColumn));
        putNullable(columns, "pathColumn", findByAliases(headerList, PATH_ALIASES));
        putNullable(columns, "descriptionColumn", findByAliases(headerList, DESCRIPTION_ALIASES));
        putNullable(columns, "boundaryDefinitionColumn", findByAliases(headerList, BOUNDARY_DEFINITION_ALIASES));
        putNullable(columns, "keywordsColumn", findByAliases(headerList, KEYWORDS_ALIASES));
        putNullable(columns, "termSetsColumn", findByAliases(headerList, TERM_SETS_ALIASES));
        putNullable(columns, "questionsColumn", findByAliases(headerList, QUESTIONS_ALIASES));
        putNullable(columns, "negativesColumn", findByAliases(headerList, NEGATIVES_ALIASES));
        putNullable(columns, "capabilityColumn", findByAliases(headerList, CAPABILITY_ALIASES));
        putNullable(columns, "jumpParamsColumn", findByAliases(headerList, JUMP_PARAMS_ALIASES));
        putNullable(columns, "intentFlagColumn", findByAliases(headerList, INTENT_FLAG_ALIASES));
        putNullable(columns, "levelColumn", findByAliases(headerList, LEVEL_ALIASES));
        putNullable(columns, "sameIdColumn", findByAliases(headerList, SAME_ID_ALIASES));
        putNullable(columns, "samePathColumn", findByAliases(headerList, SAME_PATH_ALIASES));
        putNullable(columns, "confusedIdColumn", findByAliases(headerList, CONFUSED_ID_ALIASES));
        putNullable(columns, "confusedPathColumn", findByAliases(headerList, CONFUSED_PATH_ALIASES));
        putNullable(columns, "confusedNoteColumn", findByAliases(headerList, CONFUSED_NOTE_ALIASES));
    }

    /** JS 的 {@code null} 会被 JSON.stringify 保留成键，Java 侧必须显式 putNull（不能省略）。 */
    private static void putNullable(ObjectNode target, String key, String value) {
        if (value == null) {
            target.putNull(key);
        } else {
            target.put(key, value);
        }
    }

    private static String orFallback(String value, String fallback) {
        return value == null ? fallback : value;
    }

    /** JS {@code Array.isArray(headers) ? headers : []}，元素统一按 {@code String(value)} 取文本。 */
    private static List<String> headerList(JsonNode headers) {
        List<String> result = new ArrayList<>();
        if (JsonValues.isArray(headers)) {
            for (JsonNode header : headers) {
                result.add(header == null || header.isNull() ? "" : JsonValues.jsString(header));
            }
        }
        return result;
    }

    /**
     * 表头清洗：剥离「★人工必填」等填写标记后缀，再小写归一（ASCII 大小写不敏感）。
     *
     * <p>正则必须与 JS 同口径：{@code .*} 不跨行、{@code $} 只匹配输入末尾（Java 默认行为与 JS 一致，
     * 不像 Perl/Python 会容忍末尾换行）；且是<b>非全局</b>替换——只吃第一个标记。
     */
    private static String normalizeHeader(String header) {
        String raw = header == null ? "" : header;
        return HEADER_MARKER.matcher(raw.trim()).replaceFirst("").trim().toLowerCase(Locale.ROOT);
    }

    /** 按别名优先级找列，返回<b>原始</b>表头（行数据取值用原列名）；找不到返回 {@code null}。 */
    private static String findByAliases(List<String> headers, List<String> aliases) {
        List<String> normalized = new ArrayList<>(headers.size());
        for (String header : headers) {
            normalized.add(normalizeHeader(header));
        }
        for (String alias : aliases) {
            int at = normalized.indexOf(alias);
            if (at >= 0) {
                return headers.get(at);
            }
        }
        return null;
    }

    /** {@code ## Sheet: <名>} 区段标记；名字两侧的空格/制表符吃掉，中间原样保留。 */
    private static final Pattern SHEET_MARKER = Pattern.compile("^## Sheet:[ \\t]*(.+)[ \\t]*$");

    /**
     * 把「多表拼接成的纯文本」切回表格区段，对应 {@code id-tree-mapper.parseTabularSections}。
     *
     * <p>输入是 {@code POST /parse-document} 对 xlsx 的文本化结果：每个 sheet 一段，段首一行
     * {@code ## Sheet: <名>}，其后是该表的 CSV。之所以要在文本上再切一次，是因为抽取链路
     * （{@code /extract}）统一只传字符串，表格结构在这一层被压平过。
     *
     * <p>三条判定纪律：
     * <ul>
     *   <li><b>解析失败即丢弃</b>，而不是抛错。散文、说明文字、坏 CSV 都会失败，返回空数组让
     *       调用方回退到 LLM 路径；只有 {@code headers.length > 0} 的区段才算「这是一张表」。</li>
     *   <li><b>末行截断重试一次</b>。文本通道有 19 万字符上限，截断点很可能落在引号中间，
     *       整段 CSV 会因「引号未闭合」作废；丢掉最后一行再解析，前缀行仍是完整记录，
     *       确定性建树照常进行——否则一次截断就把「零 LLM 的 ID 直连」退化成几十分钟的串行抽取。</li>
     *   <li><b>标记行之前的散行自成一段</b>（{@code name} 为空串）。上传的 xlsx 第一个 sheet
     *       常是填写说明，这段通常解析不出表头而被丢弃，但如果它确实是表，也不该被静默吞掉。</li>
     * </ul>
     *
     * @param content 拼接后的文本；{@code null} 或全空白返回空数组（Node: {@code String(content || '')}）
     * @return 区段数组，每项 {@code {name, headers, rows}}；{@code rows} 是
     *         {@link CsvParser#parse} 的「表头 → 单元格」对象数组
     */
    public static ArrayNode parseTabularSections(String content) {
        ArrayNode sections = Json.arr();
        String raw = content == null ? "" : content;
        if (raw.trim().isEmpty()) {
            return sections;
        }

        List<ObjectNode> pending = new ArrayList<>();
        List<String> plainParts = new ArrayList<>();
        ObjectNode current = null;
        ArrayNode currentLines = null;
        for (String line : raw.split("\\r?\\n", -1)) {
            Matcher matched = SHEET_MARKER.matcher(line);
            if (matched.matches()) {
                if (current != null) {
                    pending.add(current);
                } else if (!plainParts.isEmpty()) {
                    pending.add(section("", plainParts));
                    plainParts = new ArrayList<>();
                }
                current = Json.obj();
                current.put("name", matched.group(1).trim());
                currentLines = Json.arr();
                current.set("lines", currentLines);
                continue;
            }
            if (current != null) {
                currentLines.add(line);
            } else {
                plainParts.add(line);
            }
        }
        if (current != null) {
            pending.add(current);
        } else if (!plainParts.isEmpty()) {
            pending.add(section("", plainParts));
        }

        for (ObjectNode entry : pending) {
            String name = entry.get("name").asText();
            List<String> lines = new ArrayList<>();
            entry.get("lines").forEach(item -> lines.add(item.asText()));
            String csv = String.join("\n", lines);
            ObjectNode parsed = parseSection(name, csv);
            if (parsed != null) {
                sections.add(parsed);
            }
        }
        return sections;
    }

    /**
     * 单个区段的 CSV 解析：失败先丢末行重试一次，仍失败则返回 {@code null}（被调用方过滤掉）。
     *
     * <p>返回 {@code null} 而不是空区段，是因为 Node 侧的
     * {@code {name, headers: [], rows: []}} 紧接着就被 {@code filter(s => s.headers.length > 0)}
     * 丢掉——空区段从来不进结果，直接不产出与过滤后的产物等价。
     */
    private static ObjectNode parseSection(String name, String csv) {
        if (csv.trim().isEmpty()) {
            return null;
        }
        try {
            return filledSection(name, CsvParser.parse(csv));
        } catch (RuntimeException error) {
            if (!CsvParser.isParseInvalid(error)) {
                throw error;
            }
            int lastNewline = csv.lastIndexOf('\n');
            if (lastNewline > 0) {
                try {
                    ArrayNode records = CsvParser.parse(csv.substring(0, lastNewline));
                    if (!records.isEmpty()) {
                        return filledSection(name, records);
                    }
                } catch (RuntimeException ignored) {
                    // 丢掉末行仍解析不出：整段作废，交回 LLM 路径
                }
            }
            return null;
        }
    }

    /**
     * 解析成功的区段：{@code headers} 取首条记录的键序（Node: {@code Object.keys(records[0])}），
     * 因此「表头顺序」由 {@link CsvParser} 保证与原 CSV 一致。
     */
    private static ObjectNode filledSection(String name, ArrayNode records) {
        if (records.isEmpty()) {
            return null;
        }
        ObjectNode section = Json.obj();
        section.put("name", name);
        ArrayNode headers = Json.arr();
        records.get(0).fieldNames().forEachRemaining(headers::add);
        section.set("headers", headers);
        section.set("rows", records);
        return section;
    }

    private static ObjectNode section(String name, List<String> lines) {
        ObjectNode entry = Json.obj();
        entry.put("name", name);
        ArrayNode array = Json.arr();
        lines.forEach(array::add);
        entry.set("lines", array);
        return entry;
    }

    /**
     * ID 树 → 图谱文档（纯函数、确定性）。
     *
     * @param options {@code {rows, columns, template, fileName, sheetName}}；
     *                {@code columns} 缺 idColumn / parentIdColumn 时返回
     *                {@code {document: null, stats: {error: 'ID_TREE_COLUMNS_REQUIRED'}}}
     * @return {@code {document, stats}}
     */
    public static ObjectNode buildDocumentFromIdTree(JsonNode options) {
        JsonNode opts = JsonValues.orObject(options);
        List<JsonNode> rows = array(opts.get("rows"));
        JsonNode columns = opts.get("columns");
        String idColumn = JsonValues.asText(columns == null ? null : columns.get("idColumn"));
        String parentIdColumn = JsonValues.asText(columns == null ? null : columns.get("parentIdColumn"));
        if (columns == null || idColumn.isEmpty() || parentIdColumn.isEmpty()) {
            ObjectNode failure = Json.obj();
            failure.putNull("document");
            ObjectNode error = Json.obj();
            error.put("error", "ID_TREE_COLUMNS_REQUIRED");
            failure.set("stats", error);
            return failure;
        }
        JsonNode template = JsonValues.truthy(opts.get("template")) ? opts.get("template") : null;
        String fileName = text(opts.get("fileName"));
        if (fileName.isEmpty()) {
            fileName = "id-tree-source";
        }
        String generatedAt = Timestamps.now();

        // 模板字段对齐：主标签字段（title/name/…）与各类型声明字段集——只写模板声明的 key
        // （未声明的进 Schema 校验会报 PROPERTY_NOT_IN_SCHEMA，追溯值始终保留在 provenance 里不丢）
        Map<String, String> primaryByType = new LinkedHashMap<>();
        Map<String, Set<String>> declaredByType = new LinkedHashMap<>();
        for (JsonNode type : array(template == null ? null : template.get("node_types"))) {
            String name = JsonValues.asText(type.get("type"));
            List<JsonNode> fields = array(type.get("fields"));
            primaryByType.put(name, primaryKeyOf(fields));
            Set<String> declared = new LinkedHashSet<>();
            for (JsonNode field : fields) {
                declared.add(JsonValues.asText(field.get("key")));
            }
            declaredByType.put(name, declared);
        }

        ObjectNode stats = Json.obj();
        stats.put("nodeCount", 0);
        stats.put("edgeCount", 0);
        int skippedRows = 0;
        int duplicateIds = 0;
        int orphanParentRows = 0;
        ObjectNode typeCounts = Json.obj();
        int intentCount = 0;
        int sceneCount = 0;
        Map<String, Integer> relations = new LinkedHashMap<>();
        relations.put("same_as", 0);
        relations.put("confusable_with", 0);
        relations.put("unresolved", 0);
        relations.put("selfLoop", 0);
        relations.put("ambiguous", 0);
        relations.put("noteUnmatched", 0);

        // ① 行 → 记录：按功能ID 建索引（重复 ID 保留首行，后续行告警跳过）
        List<Record> records = new ArrayList<>();
        Map<String, Record> byId = new LinkedHashMap<>();
        for (int index = 0; index < rows.size(); index += 1) {
            JsonNode row = rows.get(index);
            String id = text(row.get(idColumn));
            String name = text(row.get(nameColumn(columns)));
            if (id.isEmpty()) {
                // 无 ID 一律跳过（含「ID 与名称都空」）：脏 ID 无法 join，全表皆脏时由调用方回退
                skippedRows += 1;
                continue;
            }
            if (!ID_FORMAT.matcher(id).matches()) {
                skippedRows += 1;
                continue;
            }
            if (byId.containsKey(id)) {
                duplicateIds += 1;
                continue;
            }
            Record record = new Record();
            record.funcId = id;
            record.name = name.isEmpty() ? id : name;
            record.parentId = text(row.get(parentIdColumn));
            record.path = columnText(row, columns, "pathColumn");
            record.description = columnText(row, columns, "descriptionColumn");
            record.boundaryDefinition = columnText(row, columns, "boundaryDefinitionColumn");
            record.keywords = columnSplit(row, columns, "keywordsColumn", Split.SEMICOLON);
            record.termSets = columnSplit(row, columns, "termSetsColumn", Split.SEMICOLON);
            record.questions = columnSplit(row, columns, "questionsColumn", Split.SEMICOLON);
            record.negatives = columnSplit(row, columns, "negativesColumn", Split.SEMICOLON);
            // 能力码经停用词过滤（「无」等占位不进注册表/意图判定）
            record.capabilityRefs = SourceModel.filterCapRefs(
                    columnSplit(row, columns, "capabilityColumn", Split.COMMA));
            record.jumpParam = columnJumpParam(row, columns);
            record.intentExplicit = JsonValues.asText(columns.get("intentFlagColumn")).isEmpty()
                    ? null : SourceModel.parseIntentFlag(row.get(JsonValues.asText(columns.get("intentFlagColumn"))));
            record.sameIds = columnSplit(row, columns, "sameIdColumn", Split.MULTI_REF);
            record.samePaths = columnSplit(row, columns, "samePathColumn", Split.MULTI_REF);
            record.confusedIds = columnSplit(row, columns, "confusedIdColumn", Split.MULTI_REF);
            record.confusedPaths = columnSplit(row, columns, "confusedPathColumn", Split.MULTI_REF);
            // 易混淆功能说明：按单元格顺序与 confusedIds/confusedPaths 对齐（不单独去重）
            record.confusedNotes = columnSplit(row, columns, "confusedNoteColumn", Split.CONFUSED_NOTE);
            record.level = columnText(row, columns, "levelColumn");
            record.rowNumber = index + 2; // 表头占第 1 行，与 Excel 行号对齐
            byId.put(id, record);
            records.add(record);
        }

        // 深度（ID 父链长度，根=0）——DOMAIN 判定依据
        for (Record record : records) {
            int depth = 0;
            int guard = 0;
            Record current = record.parentId.isEmpty() ? null : byId.get(record.parentId);
            while (current != null && guard++ < DEPTH_GUARD) {
                depth += 1;
                current = current.parentId.isEmpty() ? null : byId.get(current.parentId);
            }
            record.depth = depth;
        }

        // ② 意图判定 + 节点类型（只看结构 + 显式列）
        Set<String> referencedAsParent = new LinkedHashSet<>();
        // parentId → { 子功能名: [子记录...] }。存数组而非覆盖写：同名兄弟（同父下同名不同 ID）是
        // 合法数据，覆盖写会让路径兜底静默连到最后写入的那个兄弟；命中多个候选时判为「无法消歧」
        Map<String, Map<String, List<Record>>> childrenByParent = new LinkedHashMap<>();
        for (Record record : records) {
            if (record.parentId.isEmpty()) {
                continue;
            }
            referencedAsParent.add(record.parentId);
            childrenByParent
                    .computeIfAbsent(record.parentId, key -> new LinkedHashMap<>())
                    .computeIfAbsent(record.name, key -> new ArrayList<>())
                    .add(record);
        }
        List<Record> parentless = new ArrayList<>();
        for (Record record : records) {
            if (record.parentId.isEmpty()) {
                parentless.add(record);
            }
        }
        Record rootRecord = null;
        boolean multipleRoots = false;
        if (parentless.size() == 1) {
            rootRecord = parentless.get(0);
        } else if (parentless.size() > 1) {
            multipleRoots = true;
            for (Record candidate : parentless) {
                if (referencedAsParent.contains(candidate.funcId)) {
                    rootRecord = candidate;
                    break;
                }
            }
            if (rootRecord == null) {
                rootRecord = parentless.get(0);
            }
        }
        for (Record record : records) {
            record.hasChildren = referencedAsParent.contains(record.funcId);
            // 叶子恒为意图；非叶子只看显式列（未填视为非意图）
            record.intentFlag = !record.hasChildren || Boolean.TRUE.equals(record.intentExplicit);
            if (record.intentFlag) {
                intentCount += 1;
            }
        }
        for (Record record : records) {
            if (record == rootRecord) {
                record.nodeType = "ROOT";
            } else if (!record.hasChildren) {
                record.nodeType = "LEAF";
            } else if (record.depth == 1) {
                record.nodeType = "DOMAIN";
            } else {
                record.nodeType = "CATEGORY";
            }
            typeCounts.put(record.nodeType, typeCounts.path(record.nodeType).asInt(0) + 1);
        }

        // ③ 节点：同名不同 ID 各自独立（id 哈希自功能ID，非名称），保留源表功能名称
        Map<String, String> capabilityRegistryOrder = new LinkedHashMap<>();
        Map<String, ObjectNode> capabilityRegistry = new LinkedHashMap<>();
        Map<String, List<String>> referencedBy = new LinkedHashMap<>();
        for (Record record : records) {
            for (String code : record.capabilityRefs) {
                if (!capabilityRegistry.containsKey(code)) {
                    ObjectNode entry = Json.obj();
                    entry.put("id", code);
                    entry.put("title", record.name);
                    entry.put("kind", "unknown"); // 源表仅码值，kind/riskLevel/exposure 待业务补录
                    capabilityRegistry.put(code, entry);
                    referencedBy.put(code, new ArrayList<>());
                }
                referencedBy.get(code).add(record.funcId);
            }
        }

        ArrayNode nodes = Json.arr();
        for (Record record : records) {
            String type = record.nodeType;
            Set<String> declared = declaredByType.getOrDefault(type, DEFAULT_DECLARED);
            ObjectNode properties = Json.obj();
            properties.put(primaryByType.getOrDefault(type, "title"), record.name);
            if (declared.contains("node_role")) {
                properties.put("node_role", switch (type) {
                    case "ROOT" -> "root";
                    case "DOMAIN" -> "domain";
                    case "CATEGORY" -> "category";
                    default -> "leaf";
                });
            }
            if (declared.contains("func_id")) {
                properties.put("func_id", record.funcId); // 源表功能ID：同名消歧与追溯锚点
            }
            if (declared.contains("menu") && !record.path.isEmpty()) {
                properties.put("menu", record.path);
            }
            if (declared.contains("scope_in")) {
                // scope_in = ID 父链各级祖先名（根节点为空数组，满足 tags 必填）
                ArrayNode scope = Json.arr();
                if (record != rootRecord) {
                    ancestorTitles(record, byId).forEach(scope::add);
                }
                properties.set("scope_in", scope);
            }
            if (declared.contains("description") && !record.description.isEmpty()) {
                properties.put("description", record.description);
            }
            // 导航词仅取「业务功能的关键词」；关联问题不再并入（意图行进 scenes.aliases）
            if (declared.contains("navigation_terms") && !record.keywords.isEmpty()) {
                properties.set("navigation_terms", arrayOf(record.keywords));
            }
            // 场景块：意图功能整块挂载（1 功能 1 隐式场景），末位在 LEAF，非末位挂 CATEGORY/DOMAIN
            if (declared.contains("scenes") && record.intentFlag
                    && ("LEAF".equals(type) || "CATEGORY".equals(type) || "DOMAIN".equals(type))) {
                sceneCount += 1;
                ArrayNode scenes = Json.arr();
                scenes.add(buildScene(record));
                properties.put("scenes", Json.write(scenes));
            }

            ObjectNode node = Json.obj();
            node.put("id", type + ":" + hash(record.funcId));
            node.put("type", type);
            node.set("properties", properties);
            ObjectNode provenance = Json.obj();
            provenance.put("source", "tabular"); // 与前端 GraphDocument.source 联合类型对齐
            provenance.put("sourceDoc", fileName);
            provenance.put("sourceChunk", "");
            provenance.put("funcId", record.funcId);
            provenance.put("parentFuncId", record.parentId);
            provenance.put("rowNumber", record.rowNumber);
            provenance.put("generatedAt", generatedAt);
            node.set("provenance", provenance);
            node.put("confidence", 1); // 确定性组装，非 LLM 概率产物
            node.put("review_status", "pending");
            nodes.add(node);
        }

        // ④ 边：每条非空且可解析的 上级功能ID → 功能ID 恰好一条 has_child
        Map<String, String> idToNodeId = new LinkedHashMap<>();
        for (Record record : records) {
            idToNodeId.put(record.funcId, record.nodeType + ":" + hash(record.funcId));
        }
        ArrayNode edges = Json.arr();
        Set<String> edgeIds = new LinkedHashSet<>();
        for (Record record : records) {
            if (record.parentId.isEmpty()) {
                continue;
            }
            String sourceId = idToNodeId.get(record.parentId);
            if (sourceId == null) {
                orphanParentRows += 1; // 上级ID 无对应行：节点保留（不丢功能），边缺失并告警
                continue;
            }
            String targetId = idToNodeId.get(record.funcId);
            String edgeId = "edge:has_child:" + hash(sourceId + "->" + targetId);
            if (!edgeIds.add(edgeId)) {
                continue;
            }
            ObjectNode edge = Json.obj();
            edge.put("id", edgeId);
            edge.put("type", "has_child");
            edge.put("source", sourceId);
            edge.put("target", targetId);
            edge.set("properties", Json.obj());
            edge.set("provenance", edgeProvenance(fileName, generatedAt));
            edge.put("confidence", 1);
            edge.put("review_status", "pending");
            edges.add(edge);
        }

        // ④b 语义关系边（相同功能 same_as / 易混淆功能 confusable_with）
        RelationContext relationsCtx = new RelationContext(byId, idToNodeId, childrenByParent, rootRecord,
                edges, fileName, generatedAt, relations);
        boolean hasRelationColumns = !JsonValues.asText(columns.get("sameIdColumn")).isEmpty()
                || !JsonValues.asText(columns.get("samePathColumn")).isEmpty()
                || !JsonValues.asText(columns.get("confusedIdColumn")).isEmpty()
                || !JsonValues.asText(columns.get("confusedPathColumn")).isEmpty();
        if (hasRelationColumns) {
            for (Record record : records) {
                // 未解析计数：ID/路径引用均未命中本表节点的条数（供 lint REL_REF_UNRESOLVED 定位到行）
                int unresolved = 0;
                for (String id : record.sameIds) {
                    if (resolveRelationTarget(relationsCtx, id, "") == null) {
                        unresolved += 1;
                    }
                }
                for (String path : record.samePaths) {
                    if (resolveRelationTarget(relationsCtx, "", path) == null) {
                        unresolved += 1;
                    }
                }
                for (String id : record.confusedIds) {
                    if (resolveRelationTarget(relationsCtx, id, "") == null) {
                        unresolved += 1;
                    }
                }
                for (String path : record.confusedPaths) {
                    if (resolveRelationTarget(relationsCtx, "", path) == null) {
                        unresolved += 1;
                    }
                }
                if (unresolved > 0) {
                    relations.merge("unresolved", unresolved, Integer::sum);
                }
                for (RelationTarget target : relationTargets(relationsCtx, record.sameIds, record.samePaths)) {
                    addRelation(relationsCtx, "same_as", record, target, "");
                }
                // 易混淆关系带说明：说明按单元格顺序与易混淆引用一一对齐
                for (NotedTarget entry : relationTargetsWithNotes(relationsCtx, record, relations)) {
                    addRelation(relationsCtx, "confusable_with", record, entry.target(), entry.note());
                }
            }
        }

        stats.put("nodeCount", nodes.size());
        stats.put("edgeCount", edges.size());
        stats.put("skippedRows", skippedRows);
        stats.put("duplicateIds", duplicateIds);
        stats.put("orphanParentRows", orphanParentRows);
        stats.put("multipleRoots", multipleRoots);
        stats.set("typeCounts", typeCounts);
        stats.put("intentCount", intentCount);
        stats.put("sceneCount", sceneCount);
        stats.put("capabilityCount", capabilityRegistry.size());
        ObjectNode relationStats = Json.obj();
        relations.forEach(relationStats::put);
        stats.set("relations", relationStats);

        ObjectNode document = Json.obj();
        document.put("document_id", "id-tree:" + hash(fileName + ":" + records.size()));
        document.put("document_version", "1.0.0");
        document.put("asset_id", template != null && JsonValues.truthy(template.get("template_id"))
                ? JsonValues.asText(template.get("template_id")) : "id-tree");
        if (template != null) {
            ObjectNode ref = Json.obj();
            ref.set("template_id", template.get("template_id"));
            ref.set("template_version", template.get("template_version"));
            document.set("template_ref", ref);
        } else {
            document.putNull("template_ref");
        }
        document.set("nodes", nodes);
        document.set("edges", edges);
        ObjectNode metadata = Json.obj();
        metadata.put("source", "tabular:id-tree");
        metadata.put("sourceFileName", fileName);
        metadata.put("sheetName", text(opts.get("sheetName")));
        metadata.put("idColumn", idColumn);
        metadata.put("parentIdColumn", parentIdColumn);
        metadata.put("generated_at", generatedAt);
        document.set("metadata", metadata);
        // 资源注册表入文档 metadata（模板 starter_graph.metadata.v4ResourceRegistries 同形；
        // 质检报告从此处读注册表，场景 bindings 引用与此处对账防悬空）
        if (!capabilityRegistry.isEmpty()) {
            String capabilityColumn = JsonValues.asText(columns.get("capabilityColumn"));
            ObjectNode registries = Json.obj();
            ArrayNode capabilities = Json.arr();
            for (Map.Entry<String, ObjectNode> entry : capabilityRegistry.entrySet()) {
                ObjectNode capability = entry.getValue().deepCopy();
                capability.put("source", "source-table:" + (capabilityColumn.isEmpty() ? "业务功能ID" : capabilityColumn));
                capability.set("referencedBy", arrayOf(referencedBy.get(entry.getKey())));
                capabilities.add(capability);
            }
            registries.set("capabilities", capabilities);
            registries.set("faqs", Json.arr()); // 源表无 FAQ 维度（质检将如实告警，待业务补录）
            registries.set("policies", Json.arr()); // 源表无策略维度（同上）
            metadata.set("v4ResourceRegistries", registries);
        }

        ObjectNode result = Json.obj();
        result.set("document", document);
        result.set("stats", stats);
        return result;
    }

    /**
     * 路径前缀建树（降级策略：无「上级功能ID」但有「功能菜单路径」时）。
     *
     * <p>对应 {@code id-tree-mapper.js} 的 {@code buildDocumentFromPathTree}（315 行）：
     * 路径段数即深度、前缀即父——<b>确定性组装，零 LLM</b>。行有功能ID 的保留 {@code func_id} 锚点，
     * 路径中间节点无行的自动合成（无 {@code func_id}）。列检测走 {@link #detectPathTreeColumns}。
     *
     * <p>与 {@link #buildDocumentFromIdTree} 的四处刻意差别（都由 golden 的 D 段钉住）：
     * <ul>
     *   <li><b>节点 ID 的种子是路径而不是 funcId</b>：{@code TYPE:sha1(segments.join('/') + ':' + funcId)[:10]}。
     *       合成节点没有 funcId ⇒ 种子以 {@code ':'} 结尾；有锚点时 funcId 参与哈希，
     *       所以「同路径同 ID」与「同路径不同 ID」是两个不同节点；</li>
     *   <li><b>{@code has_child} 边的 ID 只由子节点路径决定</b>（{@code edge:has_child:sha1(segments.join('/'))}），
     *       不含父路径——父路径本就是子路径的前缀，加进去是冗余；</li>
     *   <li><b>路径兜底解析端点是「整串 segments 精确匹配」</b>，不像 ID 树那样自根逐段下走，
     *       因此<b>不存在</b> ambiguous（同名兄弟）这条出口：{@code stats.relations.ambiguous}
     *       在路径树里<b>恒为 0</b>（键仍然要有，形状是契约）；</li>
     *   <li><b>合成节点的 {@code confidence} 是 0.9</b>（有 funcId 锚点的是 1），
     *       且 {@code provenance.rowNumber} 是 {@code null}。</li>
     * </ul>
     *
     * <p>意图判定与 ID 树同原则：叶子节点（无子）<b>恒为</b>意图；非叶子以源表显式列为准
     * （未填视为非意图）。合成节点没有显式列 ⇒ 非叶子即非意图。节点类型只看结构：
     * 无父 → ROOT；无子 → LEAF；深度 1 → DOMAIN；其余 → CATEGORY。
     *
     * <p>⚠ {@code document_id} 的种子含 {@code pathOrder.length}（<b>节点数</b>而不是行数）：
     * 同一份文件名、不同的行组合只要建出的节点数相同，{@code document_id} 就相同。
     */
    public static ObjectNode buildDocumentFromPathTree(JsonNode options) {
        JsonNode opts = JsonValues.orObject(options);
        List<JsonNode> rows = array(opts.get("rows"));
        JsonNode columns = opts.get("columns");
        String idColumn = JsonValues.asText(columns == null ? null : columns.get("idColumn"));
        String pathColumn = JsonValues.asText(columns == null ? null : columns.get("pathColumn"));
        if (columns == null || idColumn.isEmpty() || pathColumn.isEmpty()) {
            ObjectNode failure = Json.obj();
            failure.putNull("document");
            ObjectNode error = Json.obj();
            error.put("error", "PATH_TREE_COLUMNS_REQUIRED");
            failure.set("stats", error);
            return failure;
        }
        JsonNode template = JsonValues.truthy(opts.get("template")) ? opts.get("template") : null;
        String fileName = text(opts.get("fileName"));
        if (fileName.isEmpty()) {
            fileName = "path-tree-source";
        }
        String generatedAt = Timestamps.now();

        // 模板字段对齐：主标签字段与各类型声明字段集——只写模板声明的 key（与 ID 树同一套回落链）
        Map<String, String> primaryByType = new LinkedHashMap<>();
        Map<String, Set<String>> declaredByType = new LinkedHashMap<>();
        for (JsonNode type : array(template == null ? null : template.get("node_types"))) {
            String name = JsonValues.asText(type.get("type"));
            List<JsonNode> fields = array(type.get("fields"));
            primaryByType.put(name, primaryKeyOf(fields));
            Set<String> declared = new LinkedHashSet<>();
            for (JsonNode field : fields) {
                declared.add(JsonValues.asText(field.get("key")));
            }
            declaredByType.put(name, declared);
        }

        // ① stats 的键序即契约（typeCounts 与 relations 都是嵌套对象，位置在此刻固定）
        ObjectNode stats = Json.obj();
        int skippedRows = 0;
        int synthesizedNodes = 0;
        ObjectNode typeCounts = Json.obj();
        int intentCount = 0;
        int sceneCount = 0;
        Map<String, Integer> relations = new LinkedHashMap<>();
        relations.put("same_as", 0);
        relations.put("confusable_with", 0);
        relations.put("unresolved", 0);
        relations.put("selfLoop", 0);
        relations.put("ambiguous", 0);
        relations.put("noteUnmatched", 0);

        // ② 路径去重建节点索引：key = 前缀路径的 JSON.stringify(segments)
        Map<String, PathTreeNode> nodeByPath = new LinkedHashMap<>();
        List<PathTreeNode> pathOrder = new ArrayList<>();
        Map<String, String> capabilityRegistryOrder = new LinkedHashMap<>();
        List<String> capabilityOrder = new ArrayList<>();
        Map<String, ObjectNode> capabilityRegistry = new LinkedHashMap<>();

        for (int index = 0; index < rows.size(); index += 1) {
            JsonNode row = rows.get(index);
            String rawPath = text(row.get(pathColumn));
            List<String> segments = SourceModel.pathSegments(rawPath);
            if (segments.isEmpty()) {
                skippedRows += 1;
                continue;
            }
            PathTreeNode node = ensurePathTreeNode(segments, nodeByPath, pathOrder);
            String id = text(row.get(idColumn));
            if (node.record != null) {
                // 同一路径多行（数据透视/合并行）：保留首行，其余计入 skipped
                skippedRows += 1;
                continue;
            }
            if (!id.isEmpty() && ID_FORMAT.matcher(id).matches()) {
                node.funcId = id;
            }
            Record record = new Record();
            record.funcId = id;
            String name = text(row.get(nameColumn(columns)));
            record.name = name.isEmpty() ? node.name : name;
            record.parentId = ""; // 路径树无父 ID 列（Node 那处 `segments.length > 1 ? '' : ''` 两支同值）
            record.path = rawPath;
            record.description = columnText(row, columns, "descriptionColumn");
            record.boundaryDefinition = columnText(row, columns, "boundaryDefinitionColumn");
            record.keywords = columnSplit(row, columns, "keywordsColumn", Split.SEMICOLON);
            record.termSets = columnSplit(row, columns, "termSetsColumn", Split.SEMICOLON);
            record.questions = columnSplit(row, columns, "questionsColumn", Split.SEMICOLON);
            record.negatives = columnSplit(row, columns, "negativesColumn", Split.SEMICOLON);
            record.capabilityRefs = SourceModel.filterCapRefs(
                    columnSplit(row, columns, "capabilityColumn", Split.COMMA));
            record.jumpParam = columnJumpParam(row, columns);
            record.intentExplicit = JsonValues.asText(columns.get("intentFlagColumn")).isEmpty()
                    ? null
                    : SourceModel.parseIntentFlag(row.get(JsonValues.asText(columns.get("intentFlagColumn"))));
            record.sameIds = columnSplit(row, columns, "sameIdColumn", Split.MULTI_REF);
            record.samePaths = columnSplit(row, columns, "samePathColumn", Split.MULTI_REF);
            record.confusedIds = columnSplit(row, columns, "confusedIdColumn", Split.MULTI_REF);
            record.confusedPaths = columnSplit(row, columns, "confusedPathColumn", Split.MULTI_REF);
            record.confusedNotes = columnSplit(row, columns, "confusedNoteColumn", Split.CONFUSED_NOTE);
            record.level = columnText(row, columns, "levelColumn");
            record.rowNumber = index + 2;
            node.record = record;
            if (!record.name.isEmpty()) {
                node.name = record.name;
            }
        }

        // ③ 意图判定 + 节点类型（与 ID 树同原则）+ 能力注册表
        for (PathTreeNode node : pathOrder) {
            boolean hasChildren = !node.children.isEmpty();
            Record record = node.record;
            boolean intent = !hasChildren || (record != null && Boolean.TRUE.equals(record.intentExplicit));
            if (record != null) {
                record.intentFlag = intent;
                record.hasChildren = hasChildren;
            }
            if (node.parent == null) {
                node.nodeType = "ROOT";
            } else if (!hasChildren) {
                node.nodeType = "LEAF";
            } else if (node.segments.size() - 1 == 1) {
                node.nodeType = "DOMAIN";
            } else {
                node.nodeType = "CATEGORY";
            }
            if (intent) {
                intentCount += 1;
            }
            if (record == null) {
                synthesizedNodes += 1;
            } else {
                // referencedBy 收的是 record.funcId（**原始**单元格值，可能为空或非法），不是 node.funcId
                for (String code : record.capabilityRefs) {
                    ObjectNode entry = capabilityRegistry.get(code);
                    if (entry == null) {
                        entry = Json.obj();
                        entry.put("id", code);
                        entry.put("title", node.name);
                        entry.put("kind", "unknown"); // 源表仅码值，kind/riskLevel/exposure 待业务补录
                        entry.set("referencedBy", Json.arr());
                        capabilityRegistry.put(code, entry);
                        capabilityOrder.add(code);
                    }
                    ((ArrayNode) entry.get("referencedBy")).add(record.funcId);
                }
            }
        }

        ArrayNode nodes = Json.arr();
        for (PathTreeNode node : pathOrder) {
            String type = node.nodeType;
            typeCounts.put(type, typeCounts.path(type).asInt(0) + 1);
            Set<String> declared = declaredByType.getOrDefault(type, DEFAULT_DECLARED);
            ObjectNode properties = Json.obj();
            String declaredPrimary = primaryByType.get(type);
            properties.put(declaredPrimary == null || declaredPrimary.isEmpty() ? "title" : declaredPrimary, node.name);
            if (declared.contains("node_role")) {
                properties.put("node_role", switch (type) {
                    case "ROOT" -> "root";
                    case "DOMAIN" -> "domain";
                    case "CATEGORY" -> "category";
                    default -> "leaf";
                });
            }
            if (declared.contains("func_id") && !node.funcId.isEmpty()) {
                properties.put("func_id", node.funcId);
            }
            if (declared.contains("menu")) {
                properties.put("menu", String.join(">", node.segments));
            }
            if (declared.contains("scope_in")) {
                ArrayNode scopeIn = Json.arr();
                if (node.parent != null) {
                    ancestorTitlesOf(node).forEach(scopeIn::add);
                }
                properties.set("scope_in", scopeIn);
            }
            Record record = node.record;
            if (record != null) {
                if (declared.contains("description") && !record.description.isEmpty()) {
                    properties.put("description", record.description);
                }
                if (declared.contains("navigation_terms") && !record.keywords.isEmpty()) {
                    properties.set("navigation_terms", arrayOf(record.keywords));
                }
                boolean sceneBearing = "LEAF".equals(type) || "CATEGORY".equals(type) || "DOMAIN".equals(type);
                if (declared.contains("scenes") && record.intentFlag && sceneBearing) {
                    sceneCount += 1;
                    // 场景块以**字符串**挂在 properties.scenes 上（与 ID 树同口径）
                    ArrayNode scenes = Json.arr();
                    scenes.add(buildScene(record));
                    properties.put("scenes", Json.write(scenes));
                }
            }
            ObjectNode item = Json.obj();
            item.put("id", nodeIdOf(node));
            item.put("type", type);
            item.set("properties", properties);
            ObjectNode provenance = Json.obj();
            provenance.put("source", "tabular");
            provenance.put("sourceDoc", fileName);
            provenance.put("sourceChunk", "");
            provenance.put("funcId", node.funcId);
            provenance.put("parentFuncId", "");
            if (record == null) {
                provenance.putNull("rowNumber");
            } else {
                provenance.put("rowNumber", record.rowNumber);
            }
            provenance.put("generatedAt", generatedAt);
            provenance.put("mode", "path-tree");
            item.set("provenance", provenance);
            // 合成节点（路径中间无行）略降。⚠ 不能写成三元：int 与 double 混用会被提升成 1.0，
            // 而 Node 的 `node.funcId ? 1 : 0.9` 落盘是 `1` 与 `0.9` 两种字面量
            if (node.funcId.isEmpty()) {
                item.put("confidence", 0.9);
            } else {
                item.put("confidence", 1);
            }
            item.put("review_status", "pending");
            nodes.add(item);
        }
        // ④ 边：父路径 → 子路径
        Map<String, String> idBySegments = new LinkedHashMap<>();
        for (PathTreeNode node : pathOrder) {
            idBySegments.put(segmentKey(node.segments), nodeIdOf(node));
        }
        ArrayNode edges = Json.arr();
        for (PathTreeNode node : pathOrder) {
            if (node.parent == null) {
                continue;
            }
            ObjectNode edge = Json.obj();
            edge.put("id", "edge:has_child:" + hash(String.join("/", node.segments)));
            edge.put("type", "has_child");
            edge.put("source", idBySegments.get(segmentKey(node.parent.segments)));
            edge.put("target", idBySegments.get(segmentKey(node.segments)));
            edge.set("properties", Json.obj());
            edge.set("provenance", pathEdgeProvenance(fileName, generatedAt));
            edge.put("confidence", 1);
            edge.put("review_status", "pending");
            edges.add(edge);
        }

        // ④b 语义关系边（与 ID 树同规则）：端点 ID 优先、路径整串匹配 nodeByPath；
        //      same_as / confusable_with 均按**无向等价对**去重存单边（方向取首次遇到的行）；
        //      边属性与 has_child 一致置空（confusable_with 带说明时除外）；自环跳过、未解析计数挂行。
        Map<String, PathTreeNode> nodeByFuncId = new LinkedHashMap<>();
        for (PathTreeNode node : pathOrder) {
            if (!node.funcId.isEmpty()) {
                nodeByFuncId.putIfAbsent(node.funcId, node);
            }
        }
        boolean hasRelationColumns = !JsonValues.asText(columns.get("sameIdColumn")).isEmpty()
                || !JsonValues.asText(columns.get("samePathColumn")).isEmpty()
                || !JsonValues.asText(columns.get("confusedIdColumn")).isEmpty()
                || !JsonValues.asText(columns.get("confusedPathColumn")).isEmpty();
        if (hasRelationColumns) {
            Set<String> seenPathRelationPair = new LinkedHashSet<>();
            for (PathTreeNode node : pathOrder) {
                Record record = node.record;
                if (record == null) {
                    continue;
                }
                List<PathTreeNode> targets = new ArrayList<>();
                Set<String> seenTargets = new LinkedHashSet<>();
                for (String id : record.sameIds) {
                    pushPathTarget(targets, seenTargets, pathResolveTarget(nodeByFuncId, nodeByPath, id, ""));
                }
                for (String pathRef : record.samePaths) {
                    pushPathTarget(targets, seenTargets, pathResolveTarget(nodeByFuncId, nodeByPath, "", pathRef));
                }
                for (PathTreeNode target : targets) {
                    addPathRelation(edges, stats, relations, seenPathRelationPair, idBySegments,
                            fileName, generatedAt, "same_as", node, target, null);
                }
                // 易混淆关系：说明按「先 ID 列、后路径列」的单元格顺序对齐
                List<PathTreeNode> confusedList = new ArrayList<>();
                for (String id : record.confusedIds) {
                    confusedList.add(pathResolveTarget(nodeByFuncId, nodeByPath, id, ""));
                }
                for (String pathRef : record.confusedPaths) {
                    confusedList.add(pathResolveTarget(nodeByFuncId, nodeByPath, "", pathRef));
                }
                List<String> notes = record.confusedNotes;
                Set<String> seenConfused = new LinkedHashSet<>();
                int resolvable = 0;
                for (int position = 0; position < confusedList.size(); position += 1) {
                    PathTreeNode target = confusedList.get(position);
                    if (target == null) {
                        continue;
                    }
                    resolvable += 1;
                    String key = String.join("/", target.segments);
                    if (!seenConfused.add(key)) {
                        continue;
                    }
                    addPathRelation(edges, stats, relations, seenPathRelationPair, idBySegments,
                            fileName, generatedAt, "confusable_with", node, target,
                            position < notes.size() ? notes.get(position) : null);
                }
                // ⚠ 差额比的是「说明条数」与「**可解析**目标数」（去重之前），不是最终建出的边数
                if (notes.size() > resolvable) {
                    relations.merge("noteUnmatched", notes.size() - resolvable, Integer::sum);
                }
            }
        }
        // stats 的九个键在**最后**按 Node 那个对象字面量的顺序一次写齐（中途写会打乱键序）
        stats.put("nodeCount", nodes.size());
        stats.put("edgeCount", edges.size());
        stats.put("skippedRows", skippedRows);
        stats.put("synthesizedNodes", synthesizedNodes);
        stats.set("typeCounts", typeCounts);
        stats.put("intentCount", intentCount);
        stats.put("sceneCount", sceneCount);
        stats.put("capabilityCount", capabilityOrder.size());
        ObjectNode relationStats = Json.obj();
        relations.forEach(relationStats::put);
        stats.set("relations", relationStats);

        ObjectNode document = Json.obj();
        document.put("document_id", "path-tree:" + hash(fileName + ":" + pathOrder.size()));
        document.put("document_version", "1.0.0");
        // `(template && template.template_id) || 'path-tree'`：⚠ 原值透传——template_id 是数字时
        // asset_id 就是数字，不做 String() 归一（与 #168 同一口径）
        JsonNode templateId = template == null ? null : template.get("template_id");
        if (JsonValues.truthy(templateId)) {
            document.set("asset_id", templateId.deepCopy());
        } else {
            document.put("asset_id", "path-tree");
        }
        if (template == null) {
            document.putNull("template_ref");
        } else {
            ObjectNode templateRef = Json.obj();
            setUnlessMissing(templateRef, "template_id", template.get("template_id"));
            setUnlessMissing(templateRef, "template_version", template.get("template_version"));
            document.set("template_ref", templateRef);
        }
        document.set("nodes", nodes);
        document.set("edges", edges);
        ObjectNode metadata = Json.obj();
        metadata.put("source", "tabular:path-tree");
        metadata.put("sourceFileName", fileName);
        metadata.put("sheetName", text(opts.get("sheetName")));
        metadata.put("idColumn", idColumn);
        metadata.put("pathColumn", pathColumn);
        metadata.put("generated_at", generatedAt);
        if (!capabilityOrder.isEmpty()) {
            ObjectNode registries = Json.obj();
            ArrayNode capabilities = Json.arr();
            String capabilitySource = JsonValues.asText(columns.get("capabilityColumn"));
            for (String code : capabilityOrder) {
                ObjectNode entry = capabilityRegistry.get(code).deepCopy();
                // source 键在 Node 侧排在 kind 之后、referencedBy 之前 ⇒ 重建一次以固定键序
                ObjectNode ordered = Json.obj();
                ordered.put("id", entry.get("id").asText());
                ordered.put("title", entry.get("title").asText());
                ordered.put("kind", entry.get("kind").asText());
                ordered.put("source", "source-table:"
                        + (capabilitySource.isEmpty() ? "业务功能ID" : capabilitySource));
                ordered.set("referencedBy", entry.get("referencedBy"));
                capabilities.add(ordered);
            }
            registries.set("capabilities", capabilities);
            registries.set("faqs", Json.arr()); // 源表无 FAQ 维度（质检将如实告警，待业务补录）
            registries.set("policies", Json.arr()); // 源表无策略维度（同上）
            metadata.set("v4ResourceRegistries", registries);
        }
        document.set("metadata", metadata);

        ObjectNode result = Json.obj();
        result.set("document", document);
        result.set("stats", stats);
        return result;
    }

    /** 路径树的节点：{@code segments} + 结构指针 + 行记录（对应 Node 的 {@code ensureNode} 闭包对象）。 */
    private static final class PathTreeNode {
        private List<String> segments = List.of();
        private PathTreeNode parent;
        private final List<PathTreeNode> children = new ArrayList<>();
        private Record record;
        private String funcId = "";
        private String name = "";
        private String nodeType = "CATEGORY";
    }

    private static PathTreeNode ensurePathTreeNode(List<String> segments, Map<String, PathTreeNode> nodeByPath,
                                                   List<PathTreeNode> pathOrder) {
        String key = segmentKey(segments);
        PathTreeNode existing = nodeByPath.get(key);
        if (existing != null) {
            return existing;
        }
        PathTreeNode node = new PathTreeNode();
        node.segments = List.copyOf(segments);
        String last = segments.get(segments.size() - 1);
        node.name = last == null ? "" : last;
        nodeByPath.put(key, node);
        pathOrder.add(node);
        if (segments.size() > 1) {
            PathTreeNode parent = ensurePathTreeNode(segments.subList(0, segments.size() - 1), nodeByPath, pathOrder);
            node.parent = parent;
            parent.children.add(node);
        }
        return node;
    }

    /** {@code JSON.stringify(segments)}——节点索引与边端点索引共用的键。 */
    private static String segmentKey(List<String> segments) {
        return Json.write(arrayOf(segments));
    }

    /** {@code nodeType + ':' + hash(segments.join('/') + ':' + (funcId || ''))}。 */
    private static String nodeIdOf(PathTreeNode node) {
        return node.nodeType + ":" + hash(String.join("/", node.segments) + ":" + node.funcId);
    }

    private static List<String> ancestorTitlesOf(PathTreeNode node) {
        List<String> titles = new ArrayList<>();
        PathTreeNode current = node.parent;
        int guard = 0;
        while (current != null && guard++ < DEPTH_GUARD) {
            titles.add(0, current.name);
            current = current.parent;
        }
        return titles;
    }

    private static ObjectNode pathEdgeProvenance(String fileName, String generatedAt) {
        ObjectNode provenance = edgeProvenance(fileName, generatedAt);
        provenance.put("mode", "path-tree");
        return provenance;
    }

    /**
     * 端点解析：<b>ID 优先</b>（{@code nodeByFuncId} 取首次登记者），路径兜底是
     * {@code text(pathRef)} 切段后<b>整串精确匹配} {@code nodeByPath}。
     * 解析不到回 {@code null}（路径树没有 ambiguous 这条出口，见方法注释）。
     */
    private static PathTreeNode pathResolveTarget(Map<String, PathTreeNode> nodeByFuncId,
                                                  Map<String, PathTreeNode> nodeByPath,
                                                  String idRef, String pathRef) {
        if (!idRef.isEmpty() && nodeByFuncId.containsKey(idRef)) {
            return nodeByFuncId.get(idRef);
        }
        List<String> segments = SourceModel.pathSegments(text(pathRef));
        return segments.isEmpty() ? null : nodeByPath.get(segmentKey(segments));
    }

    private static void pushPathTarget(List<PathTreeNode> targets, Set<String> seen, PathTreeNode target) {
        if (target != null && seen.add(String.join("/", target.segments))) {
            targets.add(target);
        }
    }

    private static void addPathRelation(ArrayNode edges, ObjectNode stats, Map<String, Integer> relations,
                                        Set<String> seenPair, Map<String, String> idBySegments,
                                        String fileName, String generatedAt, String kind,
                                        PathTreeNode from, PathTreeNode target, String note) {
        if (target == null) {
            // ⚠ 这条分支在路径树里**不可达**：两个调用方都已把 null 过滤掉了
            //（same_as 走 pushPathTarget 的 `if (t && …)`、confusable_with 走 `if (!t) return;`）。
            // 于是 `stats.relations.unresolved` 与 `ambiguous` 在路径树里**恒为 0**（ID 树里才活着）。
            // 照抄分支而不删，是为了让「形状是契约」这件事在两侧都成立。
            relations.merge("unresolved", 1, Integer::sum);
            return;
        }
        if (target == from) {
            relations.merge("selfLoop", 1, Integer::sum);
            return;
        }
        String keyA = String.join("/", from.segments);
        String keyB = String.join("/", target.segments);
        String pairKey = kind + "|" + (keyA.compareTo(keyB) < 0 ? keyA + ">" + keyB : keyB + ">" + keyA);
        if (!seenPair.add(pairKey)) {
            return;
        }
        ObjectNode edge = Json.obj();
        edge.put("id", "edge:" + kind + ":" + hash(keyA + "|" + keyB));
        edge.put("type", kind);
        edge.put("source", idBySegments.get(segmentKey(from.segments)));
        edge.put("target", idBySegments.get(segmentKey(target.segments)));
        ObjectNode properties = Json.obj();
        if ("confusable_with".equals(kind) && !text(note).isEmpty()) {
            properties.put("confusable_note", text(note));
        }
        edge.set("properties", properties);
        edge.set("provenance", pathEdgeProvenance(fileName, generatedAt));
        edge.put("confidence", 1);
        edge.put("review_status", "pending");
        edges.add(edge);
        relations.merge(kind, 1, Integer::sum);
    }

    private static void setUnlessMissing(ObjectNode target, String key, JsonNode value) {
        if (value != null && !value.isMissingNode()) {
            target.set(key, value.deepCopy());
        }
    }


    // ── 场景与执行块 ──

    /** 场景类型确定性推断（功能名关键词规则；审核阶段可人工复核并覆盖）。 */
    public static String inferSceneType(String name) {
        String value = name == null ? "" : name.trim();
        for (Map.Entry<String, Pattern> rule : SCENE_TYPE_RULES) {
            if (rule.getValue().matcher(value).find()) {
                return rule.getKey();
            }
        }
        return "QUERY";
    }

    /** 场景类型 → 执行模式（V4 §8.9 execution_binding，默认由 scene_type 推导）。 */
    static String executionModeOf(String sceneType) {
        if ("ASK".equals(sceneType) || "HELP".equals(sceneType)) {
            return "knowledge-only";
        }
        if ("QUERY".equals(sceneType)) {
            return "read-execute";
        }
        return "confirm-required"; // DO/CHANGE/CANCEL/TRANSFER/REPAY 均需确认
    }

    /**
     * 执行块：由场景类型 + 源表业务功能ID/业务功能跳转参数/菜单路径确定性推导（V4 §8.9）。
     *
     * <p>问答类只答不办（提前返回）；有能力的查询走 api、办理走 workflow；无能力（或未接好）导航兜底；
     * {@code requiresConfirmation} 按 schema 默认值显式落 true。键序即 Node 侧的赋值顺序，
     * 少一个键或多一个键都会让 {@code properties.scenes} 这串内嵌 JSON 与 Node 版不同。
     */
    private static ObjectNode buildExecutionBinding(Record record, String sceneType) {
        String executionMode = executionModeOf(sceneType);
        ObjectNode binding = Json.obj();
        binding.put("executionMode", executionMode);
        binding.put("readiness", "ready");
        if (!record.jumpParam.isEmpty()) {
            binding.put("apiOrWorkflowParams", record.jumpParam);
        }
        if ("knowledge-only".equals(executionMode)) {
            return binding;
        }
        String capability = record.capabilityRefs.isEmpty() ? "" : record.capabilityRefs.get(0);
        binding.put("routeType", !capability.isEmpty()
                ? ("read-execute".equals(executionMode) ? "api" : "workflow") : "navigation");
        if ("confirm-required".equals(executionMode)) {
            binding.put("requiresConfirmation", true);
        }
        if (!record.path.isEmpty()) {
            binding.put("navigationPath", record.path);
        }
        if (!capability.isEmpty()) {
            binding.put("apiOrWorkflowId", capability);
        }
        return binding;
    }

    /**
     * 场景块构建（V4 §8.2 结构对齐 starter_graph 示例）：召回块（别名/词组/负例）+
     * 语义块（功能名 + 描述）+ 执行块 + 绑定块（能力引用）。
     *
     * <p>{@code scene_type} 为规则推断，场景对象带 {@code _inferred} 标记，供源表反推识别规则推断值。
     */
    private static ObjectNode buildScene(Record record) {
        String sceneType = inferSceneType(record.name);
        ObjectNode scene = Json.obj();
        scene.put("scene_type", sceneType);
        ArrayNode inferred = Json.arr();
        inferred.add("scene_type");
        scene.set("_inferred", inferred);
        ObjectNode semantic = Json.obj();
        semantic.put("intentType", sceneType);
        semantic.put("userGoal", record.name);
        semantic.put("description", record.description);
        if (!record.boundaryDefinition.isEmpty()) {
            semantic.put("boundaryDefinition", record.boundaryDefinition);
        }
        scene.set("semantic_definition", semantic);
        ObjectNode retrieval = Json.obj();
        retrieval.set("aliases", arrayOf(record.questions));
        retrieval.set("recallTerms", arrayOf(record.keywords));
        retrieval.set("recallTermSets", arrayOf(record.termSets));
        retrieval.set("negativeExamples", arrayOf(record.negatives));
        scene.set("retrieval_profile", retrieval);
        scene.set("execution_binding", buildExecutionBinding(record, sceneType));
        if (!record.capabilityRefs.isEmpty()) {
            ObjectNode bindings = Json.obj();
            bindings.set("capabilities", arrayOf(record.capabilityRefs));
            scene.set("bindings", bindings);
        }
        return scene;
    }

    // ── 语义关系解析 ──

    /** 关系边解析与建边过程中的共享状态（对应 Node 侧 buildDocumentFromIdTree 的闭包变量）。 */
    private static final class RelationContext {
        private final Map<String, Record> byId;
        private final Map<String, String> idToNodeId;
        private final Map<String, Map<String, List<Record>>> childrenByParent;
        private final Record rootRecord;
        private final ArrayNode edges;
        private final String fileName;
        private final String generatedAt;
        private final Map<String, Integer> relations;
        private final Set<String> seenRelationPair = new LinkedHashSet<>();

        private RelationContext(Map<String, Record> byId, Map<String, String> idToNodeId,
                                Map<String, Map<String, List<Record>>> childrenByParent, Record rootRecord,
                                ArrayNode edges, String fileName, String generatedAt,
                                Map<String, Integer> relations) {
            this.byId = byId;
            this.idToNodeId = idToNodeId;
            this.childrenByParent = childrenByParent;
            this.rootRecord = rootRecord;
            this.edges = edges;
            this.fileName = fileName;
            this.generatedAt = generatedAt;
            this.relations = relations;
        }
    }

    private record NotedTarget(RelationTarget target, String note) {
    }

    private enum Split {
        COMMA, SEMICOLON, MULTI_REF, CONFUSED_NOTE
    }

    /**
     * 端点解析：ID 优先、菜单路径兜底（自根按子功能名逐段下走，首段等于根名时剔除）。
     * 同名兄弟命中多个时返回 ambiguous 标记而不是任选一个。
     */
    private static RelationTarget resolveRelationTarget(RelationContext context, String funcId, String rawPath) {
        if (!funcId.isEmpty() && context.byId.containsKey(funcId) && context.idToNodeId.containsKey(funcId)) {
            return RelationTarget.of(context.byId.get(funcId));
        }
        // 路径按 > 分段（与 功能菜单路径/路径树 同分隔符）；splitMultiRef 只负责多值拆分
        List<String> segments = new ArrayList<>();
        for (String part : Pattern.compile("[>＞]").split(rawPath == null ? "" : rawPath.trim())) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                segments.add(trimmed);
            }
        }
        if (segments.isEmpty()) {
            return null; // 空/缺失路径不兜底到根，交 unresolved 计数
        }
        if (context.rootRecord != null && segments.get(0).equals(context.rootRecord.name)) {
            segments.remove(0);
        }
        Record current = context.rootRecord;
        for (int index = 0; current != null && index < segments.size(); index += 1) {
            List<Record> candidates = context.childrenByParent
                    .getOrDefault(current.funcId, Map.of())
                    .getOrDefault(segments.get(index), List.of());
            if (candidates.size() > 1) {
                return RelationTarget.ambiguous();
            }
            current = candidates.isEmpty() ? null : candidates.get(0);
        }
        return current != null && context.idToNodeId.containsKey(current.funcId)
                ? RelationTarget.of(current) : null;
    }

    /** 按无向等价对去重的关系目标（方向取首次遇到的行）；ambiguous 不去重，每条都要单独提示人工。 */
    private static List<RelationTarget> relationTargets(RelationContext context, List<String> idRefs,
                                                        List<String> pathRefs) {
        List<RelationTarget> targets = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String id : idRefs) {
            pushTarget(targets, seen, resolveRelationTarget(context, id, ""));
        }
        for (String path : pathRefs) {
            pushTarget(targets, seen, resolveRelationTarget(context, "", path));
        }
        return targets;
    }

    private static void pushTarget(List<RelationTarget> targets, Set<String> seen, RelationTarget target) {
        if (target == null) {
            return;
        }
        if (target.ambiguous) {
            targets.add(target);
            return;
        }
        if (seen.add(target.record.funcId)) {
            targets.add(target);
        }
    }

    /**
     * 带说明的关系目标：说明与引用按「单元格顺序」对齐（先 ID 列、后路径列，与
     * {@link #relationTargets} 同序）。
     *
     * <p>宽松对齐（用户确认的口径）：说明少于引用 → 后续关系 note 为空字符串（照常建边）；
     * 说明多于引用 → 忽略多余部分，计入 {@code stats.relations.noteUnmatched} 供审计；
     * 同一个目标被多次引用时，取「首次出现」的那条说明（与去重口径一致）。
     */
    private static List<NotedTarget> relationTargetsWithNotes(RelationContext context, Record record,
                                                              Map<String, Integer> relations) {
        List<RelationTarget> resolved = new ArrayList<>();
        for (String id : record.confusedIds) {
            resolved.add(resolveRelationTarget(context, id, ""));
        }
        for (String path : record.confusedPaths) {
            resolved.add(resolveRelationTarget(context, "", path));
        }
        List<String> notes = record.confusedNotes;
        Set<String> seen = new LinkedHashSet<>();
        List<NotedTarget> result = new ArrayList<>();
        for (int index = 0; index < resolved.size(); index += 1) {
            RelationTarget target = resolved.get(index);
            if (target == null) {
                continue;
            }
            String note = index < notes.size() ? text(notes.get(index)) : "";
            if (target.ambiguous) {
                result.add(new NotedTarget(target, note));
                continue;
            }
            if (!seen.add(target.record.funcId)) {
                continue;
            }
            result.add(new NotedTarget(target, note));
        }
        // 说明数量多于「能解析的引用」→ 多余说明无法归属，记账而非静默丢弃
        int resolvable = 0;
        for (RelationTarget target : resolved) {
            if (target != null && !target.ambiguous) {
                resolvable += 1;
            }
        }
        if (notes.size() > resolvable) {
            relations.merge("noteUnmatched", notes.size() - resolvable, Integer::sum);
        }
        return result;
    }

    private static void addRelation(RelationContext context, String kind, Record from, RelationTarget target,
                                    String note) {
        if (target == null) {
            // 调用方已过滤 null（relationTargets 不会返回 null 元素）；保留分支与 Node 侧同构
            context.relations.merge("unresolved", 1, Integer::sum);
            return;
        }
        if (target.ambiguous) {
            // 路径兜底撞上同名兄弟：不猜具体是哪一个，计入 ambiguous 供人工裁决
            context.relations.merge("ambiguous", 1, Integer::sum);
            return;
        }
        if (target.record == from) {
            context.relations.merge("selfLoop", 1, Integer::sum);
            return;
        }
        String pairKey = kind + "|" + (from.funcId.compareTo(target.record.funcId) < 0
                ? from.funcId + ">" + target.record.funcId
                : target.record.funcId + ">" + from.funcId);
        if (!context.seenRelationPair.add(pairKey)) {
            return;
        }
        ObjectNode edge = Json.obj();
        edge.put("id", "edge:" + kind + ":" + hash(from.funcId + "|" + target.record.funcId));
        edge.put("type", kind);
        edge.put("source", context.idToNodeId.get(from.funcId));
        edge.put("target", context.idToNodeId.get(target.record.funcId));
        ObjectNode properties = Json.obj();
        // same_as 语义是「同一功能」，不带说明性属性；confusable_with 携带 confusable_note
        if ("confusable_with".equals(kind) && !text(note).isEmpty()) {
            properties.put("confusable_note", text(note));
        }
        edge.set("properties", properties);
        edge.set("provenance", edgeProvenance(context.fileName, context.generatedAt));
        edge.put("confidence", 1);
        edge.put("review_status", "pending");
        context.edges.add(edge);
        context.relations.merge(kind, 1, Integer::sum);
    }

    // ── 小工具 ──

    private static List<String> ancestorTitles(Record record, Map<String, Record> byId) {
        List<String> titles = new ArrayList<>();
        int guard = 0;
        Record current = record.parentId.isEmpty() ? null : byId.get(record.parentId);
        while (current != null && guard++ < DEPTH_GUARD) {
            titles.add(0, current.name);
            current = current.parentId.isEmpty() ? null : byId.get(current.parentId);
        }
        return titles;
    }

    /** 主标签字段：title 优先，其次 name，再次模板声明的第一个字段，都没有则 name。 */
    private static String primaryKeyOf(List<JsonNode> fields) {
        for (JsonNode field : fields) {
            if ("title".equals(JsonValues.asText(field.get("key")))) {
                return "title";
            }
        }
        for (JsonNode field : fields) {
            if ("name".equals(JsonValues.asText(field.get("key")))) {
                return "name";
            }
        }
        if (!fields.isEmpty()) {
            String key = JsonValues.asText(fields.get(0).get("key"));
            return key.isEmpty() ? "name" : key;
        }
        return "name";
    }

    private static ObjectNode edgeProvenance(String fileName, String generatedAt) {
        ObjectNode provenance = Json.obj();
        provenance.put("source", "tabular");
        provenance.put("sourceDoc", fileName);
        provenance.put("generatedAt", generatedAt);
        return provenance;
    }

    /** {@code crypto.createHash('sha1').update(String(value)).digest('hex').slice(0, 10)} */
    static String hash(String value) {
        return Json.sha1Hex(value).substring(0, 10);
    }

    private static String text(String value) {
        return value == null ? "" : value.trim();
    }

    private static String text(JsonNode value) {
        return JsonValues.jsText(value);
    }

    private static String nameColumn(JsonNode columns) {
        return JsonValues.asText(columns.get("nameColumn"));
    }

    private static String columnText(JsonNode row, JsonNode columns, String key) {
        String column = JsonValues.asText(columns.get(key));
        return column.isEmpty() ? "" : text(row.get(column));
    }

    private static List<String> columnSplit(JsonNode row, JsonNode columns, String key, Split split) {
        String column = JsonValues.asText(columns.get(key));
        if (column.isEmpty()) {
            return List.of();
        }
        JsonNode value = row.get(column);
        return switch (split) {
            case COMMA -> SourceModel.splitComma(value);
            case SEMICOLON -> SourceModel.splitSemicolon(value);
            case MULTI_REF -> SourceModel.splitMultiRef(value);
            case CONFUSED_NOTE -> SourceModel.splitConfusedNotes(value);
        };
    }

    private static String columnJumpParam(JsonNode row, JsonNode columns) {
        String column = JsonValues.asText(columns.get("jumpParamsColumn"));
        return column.isEmpty() ? "" : SourceModel.filterJumpParam(row.get(column));
    }

    private static List<JsonNode> array(JsonNode value) {
        List<JsonNode> result = new ArrayList<>();
        if (JsonValues.isArray(value)) {
            value.forEach(result::add);
        }
        return result;
    }

    private static ArrayNode arrayOf(List<String> values) {
        ArrayNode result = Json.arr();
        values.forEach(result::add);
        return result;
    }
}
