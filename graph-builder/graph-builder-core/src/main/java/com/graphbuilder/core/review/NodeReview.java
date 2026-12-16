package com.graphbuilder.core.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;

import java.util.ArrayList;
import java.util.List;

/**
 * 逐节点 / 逐边 AI 字段审核的**纯函数**部分，移植自 {@code routes/graph-builder-tools.js}
 * 的 {@code buildFieldLines} / {@code buildTemplateFieldSpec} / prompt 组装 / item 归一。
 *
 * <p>文案常量全部在 {@link NodeReviewText}（由 {@code parity/emit-nodereview-text.py}
 * 从 Node 源机械抽取，不手抄）。路由编排与出网在
 * {@code server/service/NodeReviewService.java}。
 *
 * <p><b>四处必须逐字对齐的 JS 语义</b>：
 * <ol>
 *   <li>{@code Object.keys(data || {})} 的枚举序——「数组索引样式」的键按数值升序排在最前
 *       （{@link JsonValues#jsObjectKeys}），且 {@code data} 是字符串 / 数组时键是**下标**；</li>
 *   <li>{@code raw.join(', ')} 的元素转换走 {@link JsonValues#jsString}（对象成
 *       {@code [object Object]}、null / undefined 成空串），而**对象值**走
 *       {@code JSON.stringify}（{@link Json#stringify}，数字用 JS 字面量）；</li>
 *   <li>{@code t.type === elementType} 是**严格**比较，而 {@code elementType} 已被
 *       {@code String()} 过 ⇒ 模板里写成数字的 {@code type} **永不匹配**；</li>
 *   <li>{@code String(rv.severity || '').trim()}（判定）与 {@code String(rv.severity).trim()}
 *       （取值）是**两个表达式**，只在 severity 为假值时有别——而那种情况判定就已经落空了，
 *       于是两者恒等；保留两次调用只为逐字镜像 Node。</li>
 * </ol>
 *
 * <p><b>两处刻意比 Node 宽松</b>（Node 在这两条上会抛 TypeError，而
 * {@code handleGraphBuilderToolsRequest} 既不 await 也不 catch ⇒ 响应永不写出、客户端挂起）：
 * {@code reviews} 数组里的 {@code null} 条目、以及回复正文是字面量 {@code null}。
 * Java 侧一律按「跳过 / 无发现」处理，详见 {@code docs/03-parity-testing.md} §7.20 #205。
 */
public final class NodeReview {

    private NodeReview() {
    }

    // ── 0. 请求体归一 ─────────────────────────────────────────────────────

    /**
     * {@code handleNodeReview} 开头那七行归一（Node {@code routes/graph-builder-tools.js:103-121}）。
     *
     * <p>字段口径全部走 JS 的属性读取与真值判定，于是这些「看起来该报错」的输入其实合法：
     * <ul>
     *   <li>{@code element} 是字符串 ⇒ {@code element.data} / {@code element.id} 都是
     *       {@code undefined}，于是 {@code elementId} 为空、400；</li>
     *   <li>{@code id} 是空白串 ⇒ {@code String('  ' || '')} <b>非空</b>、通过 400 门禁，
     *       一路带进 contextLine 与 sha12 种子；</li>
     *   <li>{@code id} 是 {@code 0} / {@code false} / {@code null} ⇒ 假值、折成空串、400；</li>
     *   <li>{@code data} 是字符串或数组 ⇒ {@code Object.keys} 的键是<b>下标</b>，
     *       于是逐字符 / 逐元素都成了「字段」；</li>
     *   <li>{@code fieldKeys} 不是数组 ⇒ 折成空数组、走「全部顶层键」的回落分支。</li>
     * </ul>
     *
     * @param element      {@code body.element || {}}（保留原值，contextLine 要读 source/target）
     * @param data         {@code element.data || {}}
     * @param elementId    {@code String(element.id || '')}——<b>不 trim</b>
     * @param kind         {@code String(element.kind || 'node')}——<b>不 trim、不小写</b>
     * @param fieldKeys    {@code Array.isArray(body.fieldKeys) ? body.fieldKeys : []}
     * @param assetId      {@code String(body.assetId || '').trim()}
     * @param groupKey     {@code String(body.groupKey || '').trim()}
     */
    public record Request(JsonNode element, JsonNode data, String elementId, String kind,
                          JsonNode fieldKeys, String assetId, String groupKey) {
    }

    public static Request readRequest(JsonNode body) {
        JsonNode element = orEmpty(propertyOf(body, "element"));
        JsonNode data = orEmpty(propertyOf(element, "data"));
        JsonNode id = propertyOf(element, "id");
        JsonNode kind = propertyOf(element, "kind");
        JsonNode fieldKeys = propertyOf(body, "fieldKeys");
        return new Request(
                element,
                data,
                stringOrEmpty(id),
                JsonValues.truthy(kind) ? JsonValues.jsString(kind) : NodeReviewText.KIND_DEFAULT,
                JsonValues.isArray(fieldKeys) ? fieldKeys : Json.arr(),
                trimmedOrEmpty(body, "assetId"),
                trimmedOrEmpty(body, "groupKey"));
    }

    /** {@code value || {}}。 */
    private static JsonNode orEmpty(JsonNode value) {
        return JsonValues.truthy(value) ? value : Json.obj();
    }

    /** {@code String(value || '')}。 */
    private static String stringOrEmpty(JsonNode value) {
        return JsonValues.truthy(value) ? JsonValues.jsString(value) : "";
    }

    // ── A. buildFieldLines ────────────────────────────────────────────────

    /**
     * Node: {@code buildFieldLines(data, fieldKeys)}。
     *
     * <p>{@code fieldKeys} 非空数组时**只**审核这些键（含 {@code raw}，也含 data 里不存在的键
     * ——那种键的值折成空串再落成「（空）」）；否则回落成 {@code Object.keys(data || {})}
     * 并**排除 {@code raw}**。整串为空表示「没有可审核的字段」，路由据此直接 200 + 空 items
     * 而**不调模型**。
     */
    public static String fieldLines(JsonNode data, JsonNode fieldKeys) {
        List<String> keys = new ArrayList<>();
        if (JsonValues.isArray(fieldKeys) && fieldKeys.size() > 0) {
            for (JsonNode key : fieldKeys) {
                keys.add(JsonValues.jsString(key));
            }
        } else {
            for (String key : jsKeys(data)) {
                if (!NodeReviewText.RAW_FIELD_KEY.equals(key)) {
                    keys.add(key);
                }
            }
        }
        StringBuilder text = new StringBuilder();
        for (int index = 0; index < keys.size(); index += 1) {
            if (index > 0) {
                text.append('\n');
            }
            String key = keys.get(index);
            String value = displayValue(propertyOf(data, key));
            text.append(NodeReviewText.FIELD_LINE_PREFIX)
                    .append(key)
                    .append(NodeReviewText.FIELD_LINE_COLON)
                    .append(value.isEmpty() ? NodeReviewText.FIELD_EMPTY : value);
        }
        return text.toString();
    }

    /**
     * Node 的取值三分支：数组 {@code join(', ')} / 对象 {@code JSON.stringify} /
     * 其余 {@code String(raw).trim()}（{@code undefined} 与 {@code null} 先折成空串）。
     */
    private static String displayValue(JsonNode raw) {
        if (JsonValues.isArray(raw)) {
            return jsJoin(raw, NodeReviewText.FIELD_ARRAY_JOIN);
        }
        if (raw != null && raw.isObject()) {
            return Json.stringify(raw);
        }
        if (raw == null || raw.isNull() || raw.isMissingNode()) {
            return "";
        }
        return JsonValues.jsTrim(JsonValues.jsString(raw));
    }

    // ── B. buildTemplateFieldSpec ─────────────────────────────────────────

    /**
     * Node: {@code buildTemplateFieldSpec(assetId, kind, element)} 里**读盘之后**的那一半。
     *
     * <p>{@code template} 为 null 表示「资产没有模板文件或模板损坏」——Node 那一侧是
     * {@code JSON.parse(readFileSync)} 抛错后被 catch 成 {@code return ''}，
     * 于是这里同样返回空串（prompt 里整个模板小节消失）。
     *
     * <p>{@code kind} 只有严格等于 {@code "edge"} 才走边通道（{@code 'EDGE'} 大写不算），
     * 读的是 {@code data.edgeType} 与 {@code template.edge_types}。
     */
    public static String templateFieldSpec(JsonNode template, String kind, JsonNode element) {
        if (template == null || template.isNull() || template.isMissingNode() || !template.isObject()) {
            return "";
        }
        boolean edge = NodeReviewText.KIND_EDGE.equals(kind);
        JsonNode data = propertyOf(element, "data");
        if (!JsonValues.truthy(data)) {
            data = Json.obj();
        }
        JsonNode typeNode = propertyOf(data, edge ? "edgeType" : "nodeType");
        String elementType = JsonValues.truthy(typeNode) ? JsonValues.jsString(typeNode) : "";

        JsonNode typesNode = template.get(edge ? "edge_types" : "node_types");
        ArrayNode types = JsonValues.isArray(typesNode) ? (ArrayNode) typesNode : Json.arr();
        JsonNode typeDef = null;
        for (JsonNode candidate : types) {
            JsonNode candidateType = propertyOf(candidate, "type");
            if (JsonValues.truthy(candidate) && candidateType != null
                    && candidateType.isTextual() && elementType.equals(candidateType.textValue())) {
                typeDef = candidate;
                break;
            }
        }
        if (typeDef == null && types.size() == 1) {
            typeDef = types.get(0);
        }
        if (!JsonValues.truthy(typeDef)) {
            return "";
        }

        JsonNode fieldsNode = typeDef.get("fields");
        ArrayNode fields = JsonValues.isArray(fieldsNode) ? (ArrayNode) fieldsNode : Json.arr();
        List<String> lines = new ArrayList<>();
        for (JsonNode field : fields) {
            JsonNode key = propertyOf(field, "key");
            if (!JsonValues.truthy(field) || !JsonValues.truthy(key)) {
                continue;
            }
            List<String> flags = new ArrayList<>();
            flags.add(JsonValues.truthy(field.get("required"))
                    ? NodeReviewText.SPEC_REQUIRED : NodeReviewText.SPEC_OPTIONAL);
            JsonNode options = field.get("options");
            if (JsonValues.isArray(options) && options.size() > 0) {
                flags.add(NodeReviewText.SPEC_ENUM_PREFIX
                        + jsJoin(options, NodeReviewText.SPEC_ENUM_JOIN));
            }
            JsonNode description = field.get("description");
            String suffix = JsonValues.truthy(description)
                    ? NodeReviewText.SPEC_DESC_PREFIX + JsonValues.jsString(description) : "";
            JsonNode label = field.get("label");
            lines.add(NodeReviewText.SPEC_LINE_PREFIX
                    + JsonValues.jsString(key)
                    + NodeReviewText.SPEC_LINE_OPEN
                    + (JsonValues.truthy(label) ? JsonValues.jsString(label) : JsonValues.jsString(key))
                    + NodeReviewText.SPEC_LINE_SEP
                    + String.join(NodeReviewText.SPEC_LINE_SEP, flags)
                    + NodeReviewText.SPEC_LINE_CLOSE
                    + suffix);
        }
        if (lines.isEmpty()) {
            return "";
        }
        JsonNode label = typeDef.get("label");
        String title = JsonValues.truthy(label)
                ? JsonValues.jsString(label) : JsonValues.jsString(typeDef.get("type"));
        return NodeReviewText.SPEC_HEADER_PREFIX + title + NodeReviewText.SPEC_HEADER_SUFFIX
                + String.join("\n", lines);
    }

    // ── C. contextLine 与 prompt ──────────────────────────────────────────

    /**
     * Node: {@code contextParts.join(' | ')}。五段都是**真值门禁**（空串 / 0 / null 一律不出现），
     * 而「连线」那段要 {@code source && target} 同时为真——只有 source 时整段消失。
     *
     * <p>⚠ 首段用的是**原始 kind**（{@code String(element.kind || 'node')}），
     * 于是 {@code kind:'EDGE'} 会渲染成「当前审核元素：EDGE #e1」，而 prompt 正文却走
     * **节点**分支（{@code kind === 'edge'} 是严格比较）。
     */
    public static String contextLine(String kind, String elementId, JsonNode data,
                                     String groupKey, JsonNode element) {
        List<String> parts = new ArrayList<>();
        parts.add(NodeReviewText.CONTEXT_ID_PREFIX + kind + NodeReviewText.CONTEXT_ID_SEP + elementId);
        appendIfTruthy(parts, NodeReviewText.CONTEXT_NAME, propertyOf(data, "name"));
        appendIfTruthy(parts, NodeReviewText.CONTEXT_DESCRIPTION, propertyOf(data, "description"));
        appendIfTruthy(parts, NodeReviewText.CONTEXT_DOMAIN, propertyOf(data, "domain"));
        if (groupKey != null && !groupKey.isEmpty()) {
            parts.add(NodeReviewText.CONTEXT_GROUP + groupKey);
        }
        JsonNode source = propertyOf(element, "source");
        JsonNode target = propertyOf(element, "target");
        if (JsonValues.truthy(source) && JsonValues.truthy(target)) {
            parts.add(NodeReviewText.CONTEXT_EDGE + JsonValues.jsString(source)
                    + NodeReviewText.CONTEXT_ARROW + JsonValues.jsString(target));
        }
        return String.join(NodeReviewText.CONTEXT_JOIN, parts);
    }

    private static void appendIfTruthy(List<String> parts, String label, JsonNode value) {
        if (JsonValues.truthy(value)) {
            parts.add(label + JsonValues.jsString(value));
        }
    }

    /**
     * Node 的 {@code prompt} 数组 {@code .join('\n')}。
     *
     * <p><b>结构即契约</b>：公共头（首行 + 上下文小节 + 可选的模板小节 + 字段小节 +
     * 「1. 逐一检查…」与五类问题类型）→ 边分支 14 行 <b>或</b> 节点分支 15 行 → 结尾三行。
     * 模板小节只在 {@code templateSpec} 非空时出现（连带它后面那个空行），
     * 于是「有没有模板」在 prompt 里差 <b>3 行</b>而不是 1 行。
     */
    public static String buildPrompt(String kind, String contextLine, String templateSpec, String fieldLines) {
        List<String> lines = new ArrayList<>();
        lines.add(NodeReviewText.TITLE_PREFIX
                + (NodeReviewText.KIND_EDGE.equals(kind) ? NodeReviewText.TITLE_EDGE : NodeReviewText.TITLE_NODE)
                + NodeReviewText.TITLE_SUFFIX);
        lines.add("");
        lines.add(NodeReviewText.RULE);
        lines.add(NodeReviewText.SECTION_CONTEXT);
        lines.add(NodeReviewText.RULE);
        lines.add(contextLine);
        lines.add("");
        if (templateSpec != null && !templateSpec.isEmpty()) {
            lines.add(NodeReviewText.RULE);
            lines.add(templateSpec);
            lines.add("");
        }
        lines.add(NodeReviewText.RULE);
        lines.add(NodeReviewText.SECTION_FIELDS);
        lines.add(NodeReviewText.RULE);
        lines.add(fieldLines);
        lines.add("");
        lines.add(NodeReviewText.RULE);
        lines.add(NodeReviewText.SECTION_REQUIRE);
        lines.add(NodeReviewText.RULE);
        lines.addAll(List.of(NodeReviewText.REQUIRE_COMMON));
        lines.addAll(List.of(NodeReviewText.KIND_EDGE.equals(kind) ? NodeReviewText.EDGE_RULES : NodeReviewText.NODE_RULES));
        lines.addAll(List.of(NodeReviewText.PROMPT_TAIL));
        return String.join("\n", lines);
    }

    // ── D. 回包 → items ───────────────────────────────────────────────────

    /**
     * Node: {@code rawReviews.forEach(...)} 那一段。四道丢弃门禁的**次序**是契约：
     * <ol>
     *   <li>{@code field} trim 后为空 → 丢；</li>
     *   <li>{@code issue} 与 {@code suggestion} **都**为空 → 丢（⚠ 只有 suggestion 的条目
     *       会在第 4 道门禁被丢掉，因为它的 {@code newValue} 也是空）；</li>
     *   <li>{@code newValue} 与**当前字段值**相同 → 只把 {@code newValue} 清空，条目保留；</li>
     *   <li>清空后 {@code newValue} 与 {@code issue} 都为空 → 丢。</li>
     * </ol>
     *
     * <p>当前字段值的口径与 {@link #fieldLines} 的**数组分支一致**（{@code join(', ')}），
     * 但**对象值不参与比较**（Node 这里只写了数组与「其余」两支，对象会走
     * {@code String(obj).trim()} = {@code [object Object]}）。
     */
    public static ArrayNode items(JsonNode parsed, JsonNode data, String elementId) {
        ArrayNode items = Json.arr();
        JsonNode reviews = propertyOf(parsed, "reviews");
        JsonNode source = JsonValues.isArray(reviews) ? reviews
                : (JsonValues.isArray(parsed) ? parsed : Json.arr());
        for (JsonNode review : source) {
            String field = trimmedOrEmpty(review, "field");
            if (field.isEmpty()) {
                continue;
            }
            String issue = firstTrimmed(review, "issue", "problem");
            String suggestion = firstTrimmed(review, "suggestion", "suggest");
            if (issue.isEmpty() && suggestion.isEmpty()) {
                continue;
            }
            String newValue = firstTrimmed(review, "newValue", "new_value", "value");
            JsonNode currentRaw = propertyOf(data, field);
            String currentValue;
            if (JsonValues.isArray(currentRaw)) {
                currentValue = jsJoin(currentRaw, NodeReviewText.FIELD_ARRAY_JOIN);
            } else if (currentRaw == null || currentRaw.isNull() || currentRaw.isMissingNode()) {
                currentValue = "";
            } else {
                currentValue = JsonValues.jsTrim(JsonValues.jsString(currentRaw));
            }
            if (!newValue.isEmpty() && newValue.equals(currentValue)) {
                newValue = "";
            }
            if (newValue.isEmpty() && issue.isEmpty()) {
                continue;
            }
            String severityProbe = trimmedOrEmpty(review, "severity");
            String severity = NodeReviewText.SEVERITY_DEFAULT;
            for (String allowed : NodeReviewText.SEVERITY_WHITELIST) {
                if (allowed.equals(severityProbe)) {
                    severity = JsonValues.jsTrim(JsonValues.jsString(review.get("severity")));
                    break;
                }
            }
            String issueType = firstTrimmedWithDefault(review, NodeReviewText.ISSUE_TYPE_DEFAULT,
                    "issueType", "type");

            ObjectNode payload = Json.obj();
            payload.put("field", field);
            payload.put("fieldLabel", field);
            payload.put("issueType", issueType);
            payload.put("issue", issue);
            payload.put("suggestion", suggestion);
            payload.put("newValue", newValue);
            payload.put("severity", severity);

            ObjectNode item = Json.obj();
            item.put("id", reviewId(elementId, field, issueType, newValue.isEmpty() ? issue : newValue));
            item.put("kind", NodeReviewText.ITEM_KIND);
            item.set("payload", payload);
            item.put("status", NodeReviewText.ITEM_STATUS);
            items.add(item);
        }
        return items;
    }

    /**
     * Node: {@code 'nr-' + sha12(elementId + field + issueType + (newValue || issue))}。
     * 种子是**四段直接拼接、无分隔符** ⇒ 存在构造碰撞的可能（与 {@code ExtractDigests}
     * 的 {@code |} 分隔符同类问题），这是 Node 既有设计，照抄不「修好」。
     */
    public static String reviewId(String elementId, String field, String issueType, String seed) {
        return NodeReviewText.ID_PREFIX + Json.sha1Hex(elementId + field + issueType + seed)
                .substring(0, NodeReviewText.ID_HASH_LENGTH);
    }

    // ── JS 语义助手 ───────────────────────────────────────────────────────

    /** {@code String(rv[key] || '').trim()}。 */
    private static String trimmedOrEmpty(JsonNode owner, String key) {
        JsonNode value = propertyOf(owner, key);
        return JsonValues.jsTrim(JsonValues.truthy(value) ? JsonValues.jsString(value) : "");
    }

    /** {@code String(rv[a] || rv[b] || … || '').trim()}。 */
    private static String firstTrimmed(JsonNode owner, String... keys) {
        for (String key : keys) {
            JsonNode value = propertyOf(owner, key);
            if (JsonValues.truthy(value)) {
                return JsonValues.jsTrim(JsonValues.jsString(value));
            }
        }
        return "";
    }

    /** {@code String(rv[a] || rv[b] || fallback).trim()}——注意回落值**不过 {@code || ''}**。 */
    private static String firstTrimmedWithDefault(JsonNode owner, String fallback, String... keys) {
        for (String key : keys) {
            JsonNode value = propertyOf(owner, key);
            if (JsonValues.truthy(value)) {
                return JsonValues.jsTrim(JsonValues.jsString(value));
            }
        }
        return JsonValues.jsTrim(fallback);
    }

    /**
     * JS 的属性读取：对象按键、数组与字符串按**规范下标**、其余一律 null
     * （对应 {@code undefined}）。{@code null} 条目在 Node 侧会抛 TypeError（#205），
     * 这里返回 null 让调用方按「没有该字段」处理。
     */
    static JsonNode propertyOf(JsonNode owner, String key) {
        if (owner == null || owner.isNull() || owner.isMissingNode() || key == null) {
            return null;
        }
        if (owner.isObject()) {
            return owner.get(key);
        }
        if (owner.isArray() || owner.isTextual()) {
            int index = canonicalIndex(key);
            if (index < 0) {
                return null;
            }
            if (owner.isTextual()) {
                String text = owner.textValue();
                return index < text.length()
                        ? com.fasterxml.jackson.databind.node.TextNode.valueOf(String.valueOf(text.charAt(index)))
                        : null;
            }
            return index < owner.size() ? owner.get(index) : null;
        }
        return null;
    }

    /** 规范数组下标串（{@code ^(?:0|[1-9][0-9]*)$}）→ 数值；其余 -1。 */
    private static int canonicalIndex(String key) {
        if (key.isEmpty() || key.length() > 9) {
            return -1;
        }
        for (int index = 0; index < key.length(); index += 1) {
            if (!Character.isDigit(key.charAt(index))) {
                return -1;
            }
        }
        if (key.length() > 1 && key.charAt(0) == '0') {
            return -1;
        }
        return Integer.parseInt(key);
    }

    /**
     * JS: {@code Object.keys(value)}。对象走 {@link JsonValues#jsObjectKeys}（数组索引样式的键
     * 数值升序在前）；数组与字符串的键是**下标**；数字 / 布尔 / null 是空表。
     */
    static List<String> jsKeys(JsonNode value) {
        List<String> keys = new ArrayList<>();
        if (value == null || value.isNull() || value.isMissingNode()) {
            return keys;
        }
        if (value.isObject()) {
            List<String> insertion = new ArrayList<>();
            value.fieldNames().forEachRemaining(insertion::add);
            return JsonValues.jsObjectKeys(insertion);
        }
        if (value.isArray()) {
            for (int index = 0; index < value.size(); index += 1) {
                keys.add(String.valueOf(index));
            }
            return keys;
        }
        if (value.isTextual()) {
            for (int index = 0; index < value.textValue().length(); index += 1) {
                keys.add(String.valueOf(index));
            }
        }
        return keys;
    }

    /** JS: {@code array.join(separator)}——null / undefined 元素输出空串。 */
    static String jsJoin(JsonNode array, String separator) {
        StringBuilder text = new StringBuilder();
        boolean first = true;
        for (JsonNode item : array) {
            if (!first) {
                text.append(separator);
            }
            first = false;
            text.append(item == null || item.isNull() || item.isMissingNode() ? "" : JsonValues.jsString(item));
        }
        return text.toString();
    }
}
