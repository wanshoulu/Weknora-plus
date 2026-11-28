package com.graphbuilder.core.quality;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 缺口填充 + 确定性实体消解，移植自 {@code tools/graph-quality-tools.js}（290 行纯函数）。
 *
 * <p>七个出口全部无 IO、无时钟、无随机，因此整段是<b>确定性对拍</b>（不需要录制模型响应）：
 * <ul>
 *   <li>{@link #isPlaceholderValue} —— 占位符判定（与前端 deepAgent「待补充」约定对齐）；</li>
 *   <li>{@link #collectFillGaps} —— 占位符 + 空必填字段 → 缺口清单（{@code cap} 防 prompt 膨胀）；</li>
 *   <li>{@link #buildFillPrompt} —— 原文取证填充 prompt（只许从 sourceText 取证，无依据即跳过）；</li>
 *   <li>{@link #parseFillResponse} —— 解析模型回包（围栏 / 顶层数组 / {@code fills} 键 / 大括号切片兜底）；</li>
 *   <li>{@link #applyFills} —— 白名单式应用（节点存在 + 字段在模板声明 + 当前值是占位 + 新值非空）；</li>
 *   <li>{@link #normalizeNodeName} —— 名称归一（全角折半、U+3000、尾标点剥离、空白折叠、小写）；</li>
 *   <li>{@link #resolveDuplicateNodes} —— 同类型同名合并到信息量最大的节点，边重定向 + 去自环 + 去重边。</li>
 * </ul>
 *
 * <p><b>与 {@link QualityScan#normalizeTerm} 不是同一个函数</b>：那个把标点<b>全部</b>删掉
 * （服务于「别名重复」判定），本类只剥<b>尾部软标点</b>且刻意保留闭合括号，于是
 * {@code （新版）！} 与 {@code （新版）} 归一到同一个名字，而 {@code 张。三} 不会被改成 {@code 张三}。
 * 两者各自对着 Node 抄，不能合并。
 *
 * <p><b>空白口径</b>：JS 的 {@code \s} 与 {@code String.prototype.trim()} 认的空白比 Java 宽
 * （含 U+00A0 / U+1680 / U+2000-200A / U+2028 / U+2029 / U+202F / U+205F / U+3000 / U+FEFF），
 * 而 U+200B 零宽空格<b>不</b>在其中。本类一律走 {@link #jsTrim} 与 {@link #JS_SPACES_RUN}，
 * 直接用 {@code String.trim()} 会让「名字里带不换行空格」的节点在两侧归一出不同结果。
 *
 * <p><b>对 null 的容忍</b>：Node 的 {@code collectFillGaps} 遇到 {@code nodes} 里的 {@code null}
 * 会踩 {@code n.type} 抛 TypeError、{@code applyFills} 遇到 {@code fills} 里的 {@code null} 会踩
 * {@code fill.nodeId} 抛 TypeError、{@code resolveDuplicateNodes(null)} 会踩 {@code document.edges}
 * 抛 TypeError。Java 侧一律按「跳过 / 当空文档」处理，并按台账 #104 的手法双向登记：
 * golden 如实记下 V8 的报错原文，测试同时断言 Java 的容忍行为。引擎内部的报错文本不构成契约。
 */
public final class GraphQualityTools {

    /** 占位词表：与 Node 的 {@code PLACEHOLDER_TOKENS} 逐项同序。 */
    public static final List<String> PLACEHOLDER_TOKENS =
            List.of("待补充", "待定", "todo", "tbd", "占位");

    /** {@code collectFillGaps} 的默认上限（{@code cap || 40}，0 也回落到它）。 */
    public static final int DEFAULT_GAP_CAP = 40;

    /** prompt 里来源材料的截断长度（UTF-16 码元）。 */
    public static final int SOURCE_TEXT_LIMIT = 30000;

    /** {@code applied[].evidence} 的截断长度（UTF-16 码元）。 */
    public static final int EVIDENCE_LIMIT = 200;

    /** {@code POST /fill-gaps} 的系统提示词，与 {@code routes/org-graph.js:3175} 逐字相同。 */
    public static final String FILL_SYSTEM_PROMPT =
            "你是知识图谱补全专家。严格依据来源材料取证填值，材料中没有依据的缺口直接跳过，绝不编造。"
                    + "只输出单个合法 JSON 对象，不输出任何解释。";

    /** 数组型字段：填充值按换行/分号切成多项。 */
    private static final List<String> MULTI_VALUE_FIELD_TYPES = List.of("multi_enum", "tags");

    /** JS 的 {@code \s}（= {@code String.prototype.trim()} 的字符集），比 Java 的宽。 */
    private static final String JS_SPACE =
            "\t\n\u000b\f\r \u00a0\u1680\u2000\u2001\u2002\u2003\u2004\u2005\u2006\u2007\u2008\u2009\u200a"
                    + "\u2028\u2029\u202f\u205f\u3000\ufeff";

    private static final Pattern JS_SPACES_RUN = Pattern.compile("[" + JS_SPACE + "]+");

    /**
     * 只剥「软」尾标点，<b>不含闭合括号</b>：{@code （新版）！} 剥后为 {@code (新版)}，
     * 与 {@code （新版）} 归一到同一名字。字符集与 Node 的 {@code TRAILING_PUNCT} 逐项相同。
     */
    private static final Pattern TRAILING_PUNCT =
            Pattern.compile("[。．.、,，;；：:！!？?~～_\\-·•" + JS_SPACE + "]+$");

    /** 数组型字段的切分式，对应 {@code /\n+|；|;/}。 */
    private static final Pattern MULTI_VALUE_SPLIT = Pattern.compile("\\n+|；|;");

    /** 模型常把 JSON 裹在 markdown 围栏里；{@code (?:json)?} 大小写敏感，故 ```` ```JSON ```` 不算语言标注。 */
    private static final Pattern FENCED_JSON = Pattern.compile("```(?:json)?\\s*([\\s\\S]*?)```");

    /**
     * 严格解析器：JS 的 {@code JSON.parse} 要求整串<b>恰好</b>是一个 JSON 值，而 Jackson 默认
     * 读完第一个值就停（{@code '{"a":1} 后面还有 }'} 会被它当成合法）。{@code parseFillResponse}
     * 的「大括号切片兜底」正是靠这次失败才触发的，放宽就会走错分支。
     */
    private static final ObjectReader STRICT_JSON =
            Json.mapper().reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private GraphQualityTools() {
    }

    // ── 占位符判定 ──

    /**
     * JS: {@code isPlaceholderValue(value)}。
     *
     * <p>只有三种「空」：nullish、trim 后为空、trim + 小写后<b>全等</b>某个占位词（{@code 待补充了}
     * 不算）；空数组算空。数字、布尔、对象一律<b>非</b>占位——于是 {@code 0} 与 {@code false}
     * 是合法业务值，不会被填充流程覆盖掉。
     */
    public static boolean isPlaceholderValue(JsonNode value) {
        if (value == null || value.isNull() || value.isMissingNode()) {
            return true;
        }
        if (value.isTextual()) {
            String trimmed = jsTrim(value.textValue());
            if (trimmed.isEmpty()) {
                return true;
            }
            return PLACEHOLDER_TOKENS.contains(trimmed.toLowerCase(Locale.ROOT));
        }
        if (value.isArray()) {
            return value.isEmpty();
        }
        return false;
    }

    // ── 缺口收集 ──

    /**
     * JS: {@code String(p.name || p.title || p.goal || node.id || '')}——四级<b>真值</b>回落，
     * 空串 / {@code 0} / {@code null} 都会继续往下掉。
     */
    public static String nodeLabel(JsonNode node) {
        JsonNode properties = node == null ? null : node.get("properties");
        for (String key : new String[]{"name", "title", "goal"}) {
            JsonNode candidate = properties == null ? null : properties.get(key);
            if (JsonValues.truthy(candidate)) {
                return JsonValues.jsString(candidate);
            }
        }
        JsonNode id = node == null ? null : node.get("id");
        return JsonValues.truthy(id) ? JsonValues.jsString(id) : "";
    }

    /**
     * 占位符 + 空必填字段 → 缺口清单。
     *
     * <p>两处容易写错的口径：
     * <ul>
     *   <li><b>双层循环都带 {@code gaps.length < limit}</b>，所以截断会发生在<b>节点中途</b>
     *       （第 5 个缺口可能只填了某节点的前两个必填字段）；</li>
     *   <li>{@code current} 走 {@code String(value)}，于是 {@code [1,2]} → {@code "1,2"}、
     *       {@code {a:1}} → {@code "[object Object]"}、{@code []} → {@code ""}。</li>
     * </ul>
     *
     * @param cap 上限；{@code 0} 回落到 {@link #DEFAULT_GAP_CAP}，负数照原值生效（等价于「不收集」）
     */
    public static ArrayNode collectFillGaps(JsonNode document, JsonNode template, int cap) {
        int limit = cap == 0 ? DEFAULT_GAP_CAP : cap;
        Map<String, List<JsonNode>> fieldsByType = fieldsByType(template);
        ArrayNode gaps = Json.arr();
        JsonNode nodes = document == null ? null : document.get("nodes");
        if (!JsonValues.isArray(nodes)) {
            return gaps;
        }
        for (int index = 0; index < nodes.size() && gaps.size() < limit; index += 1) {
            JsonNode node = nodes.get(index);
            JsonNode type = node == null ? null : node.get("type");
            for (JsonNode field : fieldsByType.getOrDefault(JsonValues.jsString(type), List.of())) {
                if (gaps.size() >= limit) {
                    break;
                }
                if (!JsonValues.truthy(field.get("required"))) {
                    continue;
                }
                JsonNode value = propertyOf(node, JsonValues.jsString(field.get("key")));
                if (!isPlaceholderValue(value)) {
                    continue;
                }
                ObjectNode gap = Json.obj();
                setUnlessUndefined(gap, "nodeId", node == null ? null : node.get("id"));
                setUnlessUndefined(gap, "nodeType", type);
                gap.put("nodeLabel", nodeLabel(node));
                setUnlessUndefined(gap, "field", field.get("key"));
                setUnlessUndefined(gap, "fieldLabel", orFallback(field.get("label"), field.get("key")));
                gap.put("fieldType", stringifyOrFallback(field.get("type"), "string"));
                gap.put("current", stringifyOrEmpty(value));
                gaps.add(gap);
            }
        }
        return gaps;
    }

    /** {@code template.node_types → {type: fields}}；同名类型后者胜，缺 {@code fields} 记空表。 */
    private static Map<String, List<JsonNode>> fieldsByType(JsonNode template) {
        Map<String, List<JsonNode>> result = new LinkedHashMap<>();
        JsonNode nodeTypes = template == null ? null : template.get("node_types");
        if (!JsonValues.isArray(nodeTypes)) {
            return result;
        }
        for (JsonNode nodeType : nodeTypes) {
            JsonNode fields = nodeType == null ? null : nodeType.get("fields");
            List<JsonNode> list = new ArrayList<>();
            if (JsonValues.isArray(fields)) {
                fields.forEach(list::add);
            }
            result.put(JsonValues.jsString(nodeType == null ? null : nodeType.get("type")), list);
        }
        return result;
    }

    // ── prompt 组装 ──

    /**
     * 原文取证填充 prompt。<b>整段文本是契约</b>：模型对措辞敏感，改一个字都可能让取证质量漂移，
     * 所以 golden 的 D 段逐字钉住全文（含 {@code JSON.stringify(current)} 的引号与转义）。
     *
     * <p>{@code mentionedTypes} 去重保证每个 nodeType 只出现一行 schema；{@code sourceText} 走
     * {@code String(x || '').slice(0, 30000)}（UTF-16 码元截断，可能切裂代理对，两侧同行为）。
     */
    public static String buildFillPrompt(JsonNode gaps, JsonNode template, JsonNode sourceText) {
        List<String> lines = new ArrayList<>();
        lines.add("任务：为知识图谱节点的缺失/占位字段补全。只能依据下方「来源材料」取证填写，"
                + "材料中没有依据的字段直接跳过（不要编造）。");
        lines.add("");
        lines.add("图谱 schema（节点类型 → 字段）：");
        Set<String> mentionedTypes = new LinkedHashSet<>();
        List<JsonNode> gapList = new ArrayList<>();
        if (JsonValues.isArray(gaps)) {
            gaps.forEach(gapList::add);
        }
        JsonNode nodeTypes = template == null ? null : template.get("node_types");
        for (JsonNode gap : gapList) {
            JsonNode type = gap.get("nodeType");
            if (!mentionedTypes.add(JsonValues.jsString(type))) {
                continue;
            }
            JsonNode fields = null;
            if (JsonValues.isArray(nodeTypes)) {
                for (JsonNode candidate : nodeTypes) {
                    if (candidate != null && strictEquals(candidate.get("type"), type)) {
                        fields = candidate.get("fields");
                        break;
                    }
                }
            }
            StringBuilder schema = new StringBuilder("- ")
                    .append(JsonValues.jsString(type)).append('：');
            List<String> rendered = new ArrayList<>();
            if (JsonValues.isArray(fields)) {
                for (JsonNode field : fields) {
                    rendered.add(JsonValues.jsString(field.get("key"))
                            + (JsonValues.truthy(field.get("required")) ? "(必填)" : "(可选)"));
                }
            }
            lines.add(schema.append(String.join(", ", rendered)).toString());
        }
        lines.add("");
        lines.add("待填充缺口（" + gapList.size() + " 个）：");
        for (int index = 0; index < gapList.size(); index += 1) {
            JsonNode gap = gapList.get(index);
            lines.add((index + 1) + ". nodeId=" + JsonValues.jsString(gap.get("nodeId"))
                    + " | type=" + JsonValues.jsString(gap.get("nodeType"))
                    + " | field=" + JsonValues.jsString(gap.get("field"))
                    + "（" + JsonValues.jsString(gap.get("fieldLabel"))
                    + "，" + JsonValues.jsString(gap.get("fieldType")) + "）"
                    + " | 当前值=" + jsonStringify(gap.get("current"))
                    + " | 节点名=" + JsonValues.jsString(gap.get("nodeLabel")));
        }
        lines.add("");
        lines.add("来源材料（唯一取证依据）：");
        lines.add(slice(stringifyOrFallback(sourceText, ""), SOURCE_TEXT_LIMIT));
        lines.add("");
        lines.add("输出单个合法 JSON 对象（不要 markdown 围栏）：");
        lines.add(fillOutputShape());
        lines.add("fills 只包含有材料依据的缺口；无依据的缺口不要出现在输出中。");
        return String.join("\n", lines);
    }

    /** prompt 末尾那段固定的输出格式示例（{@code JSON.stringify} 的产物，键序即契约）。 */
    private static String fillOutputShape() {
        ObjectNode sample = Json.obj();
        sample.put("nodeId", "缺口中的 nodeId");
        sample.put("field", "缺口中的 field");
        sample.put("value", "依据材料填写的值（数组型字段用换行分隔多项）");
        sample.put("evidence", "来源材料中的原句依据（≤80 字）");
        ArrayNode fills = Json.arr();
        fills.add(sample);
        ObjectNode shape = Json.obj();
        shape.set("fills", fills);
        return Json.stringify(shape);
    }

    // ── 回包解析 ──

    /**
     * 解析模型回包，四级容错：剥围栏 → 整串解析 → 大括号切片 → 过滤非法项。
     *
     * <p>「整串解析失败才切片」这条顺序不能反：{@code '{"fills":[…]} 后面还有 }'} 整串解析失败、
     * 切片后<b>仍然</b>失败（末花括号落到了干扰字符上），于是回 {@code []}；若把解析放宽成
     * 「读到第一个完整值就停」，这一例会凭空多出 fills。
     *
     * <p>过滤条件是 {@code f && typeof f === 'object' && f.nodeId && f.field}：{@code nodeId: 0}
     * 与 {@code nodeId: ""} 都算假值被丢掉，而 {@code nodeId: 1} 留着且<b>保留数字类型</b>。
     */
    public static ArrayNode parseFillResponse(String text) {
        String json = jsTrim(text == null ? "" : text);
        Matcher fence = FENCED_JSON.matcher(json);
        if (fence.find()) {
            json = jsTrim(fence.group(1));
        }
        JsonNode parsed = jsonParse(json);
        if (parsed == null || parsed.isNull()) {
            int start = json.indexOf('{');
            int end = json.lastIndexOf('}');
            if (start < 0 || end <= start) {
                return Json.arr();
            }
            parsed = jsonParse(json.substring(start, end + 1));
            if (parsed == null) {
                return Json.arr();
            }
        }
        JsonNode fills = null;
        if (JsonValues.truthy(parsed) && parsed.isObject() && JsonValues.isArray(parsed.get("fills"))) {
            fills = parsed.get("fills");
        }
        if (fills == null) {
            fills = JsonValues.isArray(parsed) ? parsed : Json.arr();
        }
        ArrayNode accepted = Json.arr();
        for (JsonNode item : fills) {
            if (item == null || item.isNull() || (!item.isObject() && !item.isArray())) {
                continue;
            }
            if (!JsonValues.truthy(item.get("nodeId")) || !JsonValues.truthy(item.get("field"))) {
                continue;
            }
            accepted.add(item);
        }
        return accepted;
    }

    // ── 白名单式填充 ──

    /**
     * 应用填充结果。<b>纯函数</b>：入参文档不被修改（节点与 properties 都做了浅拷贝），
     * 文档/节点上的多余键与<b>键序</b>原样保留。
     *
     * <p>五条拒绝理由逐字对齐 Node：{@code 节点不存在} / {@code 字段 X 未在模板类型 Y 中声明} /
     * {@code 字段已有非占位值，拒绝覆盖} / {@code 填充值为空} / {@code 填充值为空或仍是占位符}。
     *
     * <p>副作用是<b>累积</b>的：同一个 (nodeId, field) 的第二次填充会撞上「已有非占位值」，
     * 于是模型即使给了两个候选也只有第一个生效。
     *
     * <p>{@code applied[].nodeLabel} 取的是<b>写入之后</b>的标签——填充 {@code name} 时，
     * 标签会从原来的 id 回落变成新值，这是可观测的契约。
     */
    public static ObjectNode applyFills(JsonNode document, JsonNode fills, JsonNode template) {
        Map<String, Map<String, JsonNode>> specsByType = new LinkedHashMap<>();
        JsonNode nodeTypes = template == null ? null : template.get("node_types");
        if (JsonValues.isArray(nodeTypes)) {
            for (JsonNode nodeType : nodeTypes) {
                Map<String, JsonNode> byKey = new LinkedHashMap<>();
                JsonNode fields = nodeType == null ? null : nodeType.get("fields");
                if (JsonValues.isArray(fields)) {
                    for (JsonNode field : fields) {
                        byKey.put(JsonValues.jsString(field == null ? null : field.get("key")), field);
                    }
                }
                specsByType.put(JsonValues.jsString(nodeType == null ? null : nodeType.get("type")), byKey);
            }
        }

        ArrayNode nodes = Json.arr();
        Map<String, ObjectNode> indexById = new LinkedHashMap<>();
        JsonNode sourceNodes = document == null ? null : document.get("nodes");
        if (JsonValues.isArray(sourceNodes)) {
            for (JsonNode node : sourceNodes) {
                ObjectNode copy = copyWithProperties(node);
                nodes.add(copy);
                // 重复 id 后者胜（与 Node 的 indexById[n.id] = n 同口径）
                indexById.put(JsonValues.jsString(copy.get("id")), copy);
            }
        }

        ArrayNode applied = Json.arr();
        ArrayNode rejected = Json.arr();
        if (JsonValues.isArray(fills)) {
            for (JsonNode fill : fills) {
                if (fill == null || fill.isNull()) {
                    // Node 在这里踩 fill.nodeId 抛 TypeError；见类注释的容忍说明
                    continue;
                }
                String nodeId = stringifyOrFallback(fill.get("nodeId"), "");
                String field = stringifyOrFallback(fill.get("field"), "");
                ObjectNode node = indexById.get(nodeId);
                JsonNode before = null;
                String reason;
                if (node == null) {
                    reason = "节点不存在";
                } else {
                    Map<String, JsonNode> specs = specsByType.get(JsonValues.jsString(node.get("type")));
                    JsonNode spec = specs == null ? null : specs.get(field);
                    ObjectNode properties = propertiesOf(node);
                    if (spec == null) {
                        reason = "字段 " + field + " 未在模板类型 "
                                + JsonValues.jsString(node.get("type")) + " 中声明";
                    } else if (!isPlaceholderValue(properties.get(field))) {
                        reason = "字段已有非占位值，拒绝覆盖";
                    } else {
                        before = properties.get(field);
                        JsonNode raw = fill.get("value");
                        if (raw == null || raw.isNull() || raw.isMissingNode()) {
                            reason = "填充值为空";
                        } else if (raw.isArray()) {
                            ArrayNode items = Json.arr();
                            for (JsonNode item : raw) {
                                String text = jsTrim(JsonValues.jsString(item));
                                if (!text.isEmpty()) {
                                    items.add(text);
                                }
                            }
                            if (items.isEmpty()) {
                                reason = "填充值为空";
                            } else {
                                properties.set(field, items);
                                reason = null;
                            }
                        } else {
                            String text = jsTrim(JsonValues.jsString(raw));
                            if (text.isEmpty()
                                    || PLACEHOLDER_TOKENS.contains(text.toLowerCase(Locale.ROOT))) {
                                reason = "填充值为空或仍是占位符";
                            } else if (MULTI_VALUE_FIELD_TYPES
                                    .contains(stringifyOrFallback(spec.get("type"), ""))) {
                                properties.set(field, splitMultiValue(text));
                                reason = null;
                            } else {
                                properties.put(field, text);
                                reason = null;
                            }
                        }
                    }
                }
                if (reason != null) {
                    ObjectNode record = Json.obj();
                    record.put("nodeId", nodeId);
                    record.put("field", field);
                    record.put("reason", reason);
                    rejected.add(record);
                    continue;
                }
                ObjectNode record = Json.obj();
                record.put("nodeId", nodeId);
                setUnlessUndefined(record, "nodeType", node.get("type"));
                record.put("nodeLabel", nodeLabel(node));
                record.put("field", field);
                record.put("before", stringifyOrEmpty(before));
                record.set("value", propertiesOf(node).get(field));
                record.put("evidence", slice(stringifyOrFallback(fill.get("evidence"), ""), EVIDENCE_LIMIT));
                applied.add(record);
            }
        }

        ObjectNode result = Json.obj();
        ObjectNode documentCopy = shallowCopy(document);
        documentCopy.set("nodes", nodes);
        result.set("document", documentCopy);
        result.set("applied", applied);
        result.set("rejected", rejected);
        return result;
    }

    private static ArrayNode splitMultiValue(String text) {
        ArrayNode items = Json.arr();
        for (String part : MULTI_VALUE_SPLIT.split(text, -1)) {
            String trimmed = jsTrim(part);
            if (!trimmed.isEmpty()) {
                items.add(trimmed);
            }
        }
        return items;
    }

    // ── 确定性实体消解 ──

    /**
     * 名称归一：全角折半（U+FF01–U+FF5E 减 0xFEE0）、U+3000 转空格、空白折叠、
     * 剥尾部软标点、小写化。用于「同类型 + 同名 → 同一实体」的判定键。
     */
    public static String normalizeNodeName(JsonNode raw) {
        return normalizeNodeName(stringifyOrEmpty(raw));
    }

    public static String normalizeNodeName(String raw) {
        String source = raw == null ? "" : raw;
        StringBuilder folded = new StringBuilder(source.length());
        for (int index = 0; index < source.length(); index += 1) {
            char character = source.charAt(index);
            if (character == '\u3000') {
                folded.append(' ');
            } else if (character >= '\uFF01' && character <= '\uFF5E') {
                folded.append((char) (character - 0xFEE0));
            } else {
                folded.append(character);
            }
        }
        String collapsed = JS_SPACES_RUN.matcher(folded).replaceAll(" ");
        String stripped = TRAILING_PUNCT.matcher(jsTrim(collapsed)).replaceFirst("");
        return jsTrim(stripped).toLowerCase(Locale.ROOT);
    }

    /**
     * 同类型 + 归一化同名 → 合并到信息量最大的节点；边重定向、去自环、去重边。<b>零模型调用</b>。
     *
     * <p>四条必须照抄的口径：
     * <ul>
     *   <li><b>信息量</b> = {@code properties} 里「非 null 且 trim 后非空」的键数，降序；
     *       并列时取<b>原索引更小</b>的（JS 的 sort 稳定 + 比较器已全序）；</li>
     *   <li>模板外类型<b>不参与</b>消解，但要显式统计并告警（静默跳过会让 LLM 抽取的类型漂移
     *       看起来像「没有重复」）；{@code template} 为 null 时<b>完全不做</b>这项检查；</li>
     *   <li>{@code merges[].keptName} 是在<b>合并完该 dropped 的属性之后</b>才算的，于是三条重复时
     *       第二条记录的名字可能已被第一条合并改写；合并还会<b>直接写到调用方的节点对象</b>上
     *       （{@code nodes.slice()} 只复制数组不复制元素），入参因此不是不可变的；</li>
     *   <li>没有发生任何合并时，返回的 {@code document} 是<b>入参对象本身</b>（引用相等），
     *       有合并时才是浅拷贝。</li>
     * </ul>
     *
     * <p>{@code movedEdges} 在「丢弃判定」<b>之前</b>计数，所以一条边被重定向后又因自环/重复被丢弃时，
     * 两个计数都会加一。
     */
    public static ObjectNode resolveDuplicateNodes(JsonNode document, JsonNode template) {
        List<JsonNode> nodes = new ArrayList<>();
        JsonNode sourceNodes = document == null ? null : document.get("nodes");
        if (JsonValues.isArray(sourceNodes)) {
            sourceNodes.forEach(nodes::add);
        }
        List<JsonNode> edges = new ArrayList<>();
        JsonNode sourceEdges = document == null ? null : document.get("edges");
        if (JsonValues.isArray(sourceEdges)) {
            sourceEdges.forEach(edges::add);
        }

        Set<String> validTypes = new LinkedHashSet<>();
        JsonNode nodeTypes = template == null ? null : template.get("node_types");
        if (JsonValues.isArray(nodeTypes)) {
            for (JsonNode nodeType : nodeTypes) {
                validTypes.add(JsonValues.jsString(nodeType == null ? null : nodeType.get("type")));
            }
        }
        boolean hasTemplate = JsonValues.truthy(template);

        Map<String, List<Integer>> groups = new LinkedHashMap<>();
        List<JsonNode> unknownTypeNodes = new ArrayList<>();
        for (int index = 0; index < nodes.size(); index += 1) {
            JsonNode node = nodes.get(index);
            if (node == null || !JsonValues.truthy(node.get("id"))) {
                continue;
            }
            String name = normalizeNodeName(nodeLabel(node));
            if (name.isEmpty()) {
                continue;
            }
            JsonNode type = node.get("type");
            if (hasTemplate && JsonValues.truthy(type) && !validTypes.contains(JsonValues.jsString(type))) {
                unknownTypeNodes.add(node);
                continue;
            }
            groups.computeIfAbsent(stringifyOrFallback(type, "_") + "::" + name, key -> new ArrayList<>())
                    .add(index);
        }

        List<String> warnings = new ArrayList<>();
        if (hasTemplate && !unknownTypeNodes.isEmpty()) {
            Set<String> unknownTypes = new LinkedHashSet<>();
            for (JsonNode node : unknownTypeNodes) {
                unknownTypes.add(JsonValues.jsString(node.get("type")));
            }
            warnings.add(unknownTypeNodes.size() + " 个节点类型（" + String.join(", ", unknownTypes)
                    + "）不在当前模板中，未参与消解；类型漂移常来自 LLM 抽取，建议先校对节点类型");
        }

        Map<String, JsonNode> keepOf = new LinkedHashMap<>();
        ArrayNode merges = Json.arr();
        int multiGroups = 0;
        for (List<Integer> indexes : groups.values()) {
            if (indexes.size() < 2) {
                continue;
            }
            multiGroups += 1;
            List<Integer> ranked = new ArrayList<>(indexes);
            ranked.sort((left, right) -> {
                int delta = propertyCount(nodes.get(right)) - propertyCount(nodes.get(left));
                return delta != 0 ? delta : Integer.compare(left, right);
            });
            int keepIndex = ranked.get(0);
            ObjectNode kept = asObject(nodes.get(keepIndex));
            for (int index : indexes) {
                if (index == keepIndex) {
                    continue;
                }
                ObjectNode dropped = asObject(nodes.get(index));
                ObjectNode keptProperties = ensureProperties(kept);
                JsonNode droppedProperties = dropped.get("properties");
                if (droppedProperties != null && droppedProperties.isObject()) {
                    for (String key : JsonValues.jsObjectKeys(fieldNames(droppedProperties))) {
                        JsonNode existing = keptProperties.get(key);
                        if (existing == null || existing.isNull()
                                || jsTrim(stringifyOrEmpty(existing)).isEmpty()) {
                            keptProperties.set(key, droppedProperties.get(key));
                        }
                    }
                }
                keepOf.put(JsonValues.jsString(dropped.get("id")), kept.get("id"));
                ObjectNode merge = Json.obj();
                merge.set("keptId", kept.get("id"));
                merge.put("keptName", nodeLabel(kept));
                merge.set("droppedId", dropped.get("id"));
                merge.put("droppedName", nodeLabel(dropped));
                merge.put("type", stringifyOrFallback(dropped.get("type"), "_"));
                merges.add(merge);
            }
        }

        ObjectNode result = Json.obj();
        if (merges.isEmpty()) {
            // 无合并：document 原样返回（引用相等），edges 不参与任何计算
            result.set("document", document == null ? NullNode.getInstance() : document);
            result.set("merges", merges);
            result.set("stats", stats(0, 0, 0, 0));
            result.set("warnings", textArray(warnings));
            return result;
        }

        ArrayNode keptNodes = Json.arr();
        for (JsonNode node : nodes) {
            if (!keepOf.containsKey(JsonValues.jsString(node == null ? null : node.get("id")))) {
                keptNodes.add(node == null ? NullNode.getInstance() : node);
            }
        }
        Set<String> seenEdges = new LinkedHashSet<>();
        ArrayNode keptEdges = Json.arr();
        int movedEdges = 0;
        int droppedEdges = 0;
        for (JsonNode edge : edges) {
            if (!JsonValues.truthy(edge)) {
                continue;
            }
            JsonNode source = edge.get("source");
            JsonNode target = edge.get("target");
            JsonNode from = redirect(keepOf, source);
            JsonNode to = redirect(keepOf, target);
            if (!strictEquals(from, source) || !strictEquals(to, target)) {
                movedEdges += 1;
            }
            if (strictEquals(from, to)) {
                droppedEdges += 1;
                continue;
            }
            String key = JsonValues.jsString(from) + "|" + JsonValues.jsString(to)
                    + "|" + stringifyOrFallback(edge.get("type"), "");
            if (!seenEdges.add(key)) {
                droppedEdges += 1;
                continue;
            }
            ObjectNode copy = shallowCopy(edge);
            copy.set("source", from);
            copy.set("target", to);
            keptEdges.add(copy);
        }

        ObjectNode documentCopy = shallowCopy(document);
        documentCopy.set("nodes", keptNodes);
        documentCopy.set("edges", keptEdges);
        result.set("document", documentCopy);
        result.set("merges", merges);
        result.set("stats", stats(multiGroups, merges.size(), movedEdges, droppedEdges));
        result.set("warnings", textArray(warnings));
        return result;
    }

    /** {@code keepOf[e.source] || e.source}：命中就用被保留节点的 id 原值，否则用原端点。 */
    private static JsonNode redirect(Map<String, JsonNode> keepOf, JsonNode endpoint) {
        JsonNode mapped = keepOf.get(JsonValues.jsString(endpoint));
        return JsonValues.truthy(mapped) ? mapped : endpoint;
    }

    /** {@code p[k] !== null && p[k] !== undefined && String(p[k]).trim() !== ''} 的键数。 */
    private static int propertyCount(JsonNode node) {
        JsonNode properties = node == null ? null : node.get("properties");
        if (properties == null || !properties.isObject()) {
            return 0;
        }
        int count = 0;
        for (String key : fieldNames(properties)) {
            JsonNode value = properties.get(key);
            if (value == null || value.isNull()) {
                continue;
            }
            if (!jsTrim(stringifyOrEmpty(value)).isEmpty()) {
                count += 1;
            }
        }
        return count;
    }

    private static ObjectNode stats(int groups, int mergedNodes, int movedEdges, int droppedEdges) {
        ObjectNode stats = Json.obj();
        stats.put("groups", groups);
        stats.put("mergedNodes", mergedNodes);
        stats.put("movedEdges", movedEdges);
        stats.put("droppedEdges", droppedEdges);
        return stats;
    }

    // ── JS 语义小工具 ──

    /** JS 的 {@code String.prototype.trim()}（认 U+00A0 / U+3000 / U+FEFF 等 Java 不认的空白）。 */
    private static String jsTrim(String text) {
        return JsonValues.jsTrim(text);
    }

    /** JS: {@code value === undefined || value === null ? '' : String(value)}。 */
    private static String stringifyOrEmpty(JsonNode value) {
        return value == null || value.isNull() || value.isMissingNode() ? "" : JsonValues.jsString(value);
    }

    /** JS: {@code String(value || fallback)}——假值（{@code ''} / {@code 0} / {@code false}）一律走回落。 */
    private static String stringifyOrFallback(JsonNode value, String fallback) {
        return JsonValues.truthy(value) ? JsonValues.jsString(value) : fallback;
    }

    /** JS: {@code a || b}（返回原值而不是字符串）。 */
    private static JsonNode orFallback(JsonNode value, JsonNode fallback) {
        return JsonValues.truthy(value) ? value : fallback;
    }

    /** JS 的 {@code ===}：{@code undefined} 只与 {@code undefined} 相等，不与 {@code null} 相等。 */
    private static boolean strictEquals(JsonNode left, JsonNode right) {
        boolean leftMissing = left == null || left.isMissingNode();
        boolean rightMissing = right == null || right.isMissingNode();
        if (leftMissing || rightMissing) {
            return leftMissing && rightMissing;
        }
        return left.equals(right);
    }

    /**
     * JS 的 {@code JSON.stringify(value)}，含「值为 {@code undefined} 时返回 undefined 而不是
     * {@code "null"}」这条：拼进 prompt 时会变成字面量 {@code undefined}。
     */
    private static String jsonStringify(JsonNode value) {
        return value == null || value.isMissingNode() ? "undefined" : Json.stringify(value);
    }

    /** JS 的 {@code String(x).slice(0, limit)}：按 UTF-16 码元截断，不补省略号。 */
    private static String slice(String text, int limit) {
        return text.length() <= limit ? text : text.substring(0, limit);
    }

    /** JS 的 {@code JSON.parse}：整串必须恰好是一个值；失败返回 Java {@code null}（不抛）。 */
    private static JsonNode jsonParse(String text) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        try {
            JsonNode parsed = STRICT_JSON.readTree(text);
            return parsed == null || parsed.isMissingNode() ? null : parsed;
        } catch (IOException | RuntimeException error) {
            return null;
        }
    }

    /** {@code JSON.stringify} 会丢掉值为 {@code undefined} 的键，所以这里的 null 要<b>不写</b>而非写 null。 */
    private static void setUnlessUndefined(ObjectNode target, String key, JsonNode value) {
        if (value != null && !value.isMissingNode()) {
            target.set(key, value);
        }
    }

    /** {@code n.properties[f.key]}：properties 不是对象（或为假值）时等价于取不到。 */
    private static JsonNode propertyOf(JsonNode node, String key) {
        JsonNode properties = node == null ? null : node.get("properties");
        return properties != null && properties.isObject() ? properties.get(key) : null;
    }

    /** {@code {...node, properties: {...node.properties}}}：properties 原位替换，没有则追加到末尾。 */
    private static ObjectNode copyWithProperties(JsonNode node) {
        ObjectNode copy = shallowCopy(node);
        ObjectNode properties = Json.obj();
        JsonNode source = copy.get("properties");
        if (source != null && source.isObject()) {
            source.fields().forEachRemaining(entry -> properties.set(entry.getKey(), entry.getValue()));
        }
        copy.set("properties", properties);
        return copy;
    }

    /** {@code {...value}}：非对象按空对象处理（JS 展开字符串/数组会得到索引键，图文档里不存在）。 */
    private static ObjectNode shallowCopy(JsonNode value) {
        ObjectNode copy = Json.obj();
        if (value != null && value.isObject()) {
            value.fields().forEachRemaining(entry -> copy.set(entry.getKey(), entry.getValue()));
        }
        return copy;
    }

    /** {@code kept.properties = kept.properties || {}}；原本没有 properties 时会凭空造一个。 */
    private static ObjectNode ensureProperties(ObjectNode node) {
        JsonNode existing = node.get("properties");
        if (existing != null && existing.isObject()) {
            return (ObjectNode) existing;
        }
        ObjectNode properties = Json.obj();
        if (!JsonValues.truthy(existing)) {
            node.set("properties", properties);
        }
        return properties;
    }

    private static ObjectNode asObject(JsonNode node) {
        return node instanceof ObjectNode object ? object : shallowCopy(node);
    }

    private static ObjectNode propertiesOf(ObjectNode node) {
        JsonNode properties = node.get("properties");
        return properties instanceof ObjectNode object ? object : Json.obj();
    }

    private static List<String> fieldNames(JsonNode node) {
        List<String> names = new ArrayList<>();
        Iterator<String> iterator = node.fieldNames();
        while (iterator.hasNext()) {
            names.add(iterator.next());
        }
        return names;
    }

    private static ArrayNode textArray(List<String> values) {
        ArrayNode array = Json.arr();
        values.forEach(array::add);
        return array;
    }
}
