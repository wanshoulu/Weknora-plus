package com.graphbuilder.core.triage;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.projection.IdTreeMapper;
import com.graphbuilder.core.text.JsNumbers;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 文档分诊（上传语料先体检，再决定是否进入全量 LLM 抽取）——移植自
 * {@code routes/org-graph.js} 的 {@code buildDocumentProfile} / {@code matchHeadersToTemplate} /
 * {@code triageRecommendation} / {@code assessCorpusRelevance} / {@code documentTriage}。
 *
 * <p>存在的理由是成本：一次全量抽取是几十次 LLM 串行调用（几十分钟、几万 token），而
 * 「这份文档根本不该抽」在抽取之前就能零成本判定——太短、乱码、与模板主题无关。
 * 因此本类刻意分成两半：
 * <ul>
 *   <li><b>确定性画像与裁决</b>（{@link #buildProfile} / {@link #matchHeaders} /
 *       {@link #recommendation}）：纯函数、零 LLM，可逐字节对拍；</li>
 *   <li><b>相关性评估</b>（{@link #relevancePrompt} + {@link #normalizeRelevance}）：单次 LLM，
 *       <b>fail-open</b>——模型不可用时返回 {@code relevant:null}，由确定性规则兜底，
 *       绝不因为「问不到模型」就把用户的文档判成无关。</li>
 * </ul>
 *
 * <p>裁决矩阵的优先级是硬约束（{@code reject} → {@code low_relevance} → {@code suggest_tabular}
 * → {@code extract}），三处顺序不能颠倒：
 * <ul>
 *   <li>画像级 {@code reject}（太短 / 乱码）先于一切，且此时<b>跳过 LLM</b>——
 *       不为了出具一个必然的拒绝结论去烧 token；</li>
 *   <li>高置信无关（{@code confidence >= 0.85}）直接硬拦，压过表格匹配度：
 *       表头对得上但内容是别的领域时，抽取只会产出垃圾节点；</li>
 *   <li>{@code reasons} 的<b>入队顺序</b>与裁决顺序不同——表格匹配度那条先入队，
 *       低相关性那条后入队，但 {@code low_relevance} 的裁决优先级更高。前端按数组顺序展示，
 *       所以「原因列表」与「结论」的排序是两套口径，必须照抄。</li>
 * </ul>
 *
 * <p>两处 JS 语义要留意：比率一律是 {@code Number(x.toFixed(n))}（见
 * {@link JsNumbers#toFixedNumber}），百分比文案用 {@code Math.round(x * 100)}（半值向 +∞ 取整，
 * 与 {@code Math.round(double)} 同口径）。
 */
public final class DocumentTriage {

    /** 画像级硬拒阈值：有效字符数下限。 */
    public static final int MIN_CHARS = 50;
    /** 画像级硬拒阈值：乱码行占比上限。 */
    public static final double MAX_GARBLED_RATIO = 0.2;
    /** 表格匹配度达到这个值就建议走「表格数据模式」（零 LLM）。 */
    public static final double TABULAR_SCORE = 0.5;
    /** 相关性置信度：达到即警告，达到 {@link #IRRELEVANT_CONFIDENCE} 即硬拒。 */
    public static final double LOW_RELEVANCE_CONFIDENCE = 0.6;
    public static final double IRRELEVANT_CONFIDENCE = 0.85;
    /** 抽取成本估算：每块约 2200 字符、每块约 8 秒、块数上限 80（与 {@code chunkContent} 对齐）。 */
    private static final int PLAN_BLOCK_CHARS = 2200;
    private static final int PLAN_MAX_BLOCKS = 80;
    private static final int PLAN_SECONDS_PER_BLOCK = 8;

    /** 相关性评估的系统提示词与 token 上限（Node: {@code callLLMJson(prompt, SYSTEM, {maxTokens:300})}）。 */
    public static final String RELEVANCE_SYSTEM = "你是语料分诊专家，输出严格 JSON，不输出任何解释。";
    public static final int RELEVANCE_MAX_TOKENS = 300;

    /** LLM 不可用时的 fail-open 文案，前端原样展示，因此逐字对齐。 */
    private static final String RELEVANCE_UNAVAILABLE =
            "相关性评估服务不可用，已跳过（仍由确定性画像规则兜底）";

    /** Node: {@code s.match(/```(?:json)?\s*([\s\S]*?)```/)}。 */
    private static final Pattern FENCED_JSON = Pattern.compile("```(?:json)?\\s*([\\s\\S]*?)```");
    private static final Pattern LINE_BREAK = Pattern.compile("\\r?\\n");
    /** 乱码判定只看替换符 U+FFFD（Node: {@code l.indexOf('\uFFFD') !== -1}）。 */
    private static final char REPLACEMENT_CHAR = '\uFFFD';

    private DocumentTriage() {
    }

    // ── 确定性画像 ──

    /**
     * 文档画像：字符数、非空行数、空行率、乱码率、表格相似度与三段样本切片。
     *
     * <p>键序 {@code chars, lines, emptyLineRatio, garbledRatio, tableLikeRatio, sample} 是契约。
     * 三处容易写错的口径：
     * <ul>
     *   <li>{@code lines} 输出的是<b>非空行</b>数，而 {@code emptyLineRatio} 的分母是
     *       <b>切分后的全部行</b>数（{@code ''.split(/\r?\n/)} 得 {@code ['']}，长度 1）；</li>
     *   <li>{@code tableLike} 只数<b>半角逗号</b>（{@code (l.match(/,/g) || []).length >= 3}），
     *       中文全角逗号不算；制表符与竖线各算一次命中；</li>
     *   <li>{@code sample} 是「开头 1200 + 中间 800 + 结尾 800」三段用 {@code \n…\n} 连接，
     *       且 {@code chars <= 800} 时<b>只取开头一段</b>（后两段是空串，被 {@code filter} 丢掉）。</li>
     * </ul>
     */
    public static ObjectNode buildProfile(String text) {
        String value = text == null ? "" : text;
        int chars = value.length();
        String[] lines = LINE_BREAK.split(value, -1);
        List<String> nonEmpty = new ArrayList<>();
        for (String line : lines) {
            if (!line.trim().isEmpty()) {
                nonEmpty.add(line);
            }
        }
        int garbled = 0;
        int tableLike = 0;
        for (String line : nonEmpty) {
            if (line.indexOf(REPLACEMENT_CHAR) >= 0) {
                garbled += 1;
            }
            int commas = 0;
            for (int index = 0; index < line.length(); index += 1) {
                if (line.charAt(index) == ',') {
                    commas += 1;
                }
            }
            if (line.indexOf('\t') >= 0 || line.indexOf('|') >= 0 || commas >= 3) {
                tableLike += 1;
            }
        }

        ObjectNode profile = Json.obj();
        profile.put("chars", chars);
        profile.put("lines", nonEmpty.size());
        Json.putNumber(profile, "emptyLineRatio", lines.length == 0 ? 0
                : JsNumbers.toFixedNumber((double) (lines.length - nonEmpty.size()) / lines.length, 3));
        Json.putNumber(profile, "garbledRatio", !nonEmpty.isEmpty()
                ? JsNumbers.toFixedNumber((double) garbled / nonEmpty.size(), 4)
                : (value.indexOf(REPLACEMENT_CHAR) >= 0 ? 1 : 0));
        Json.putNumber(profile, "tableLikeRatio", !nonEmpty.isEmpty()
                ? JsNumbers.toFixedNumber((double) tableLike / nonEmpty.size(), 4) : 0);
        profile.put("sample", sample(value, chars));
        return profile;
    }

    private static String sample(String text, int chars) {
        int mid = Math.max(0, chars / 2 - 400);
        List<String> parts = new ArrayList<>();
        parts.add(slice(text, 0, 1200));
        parts.add(chars > 800 ? slice(text, mid, Math.min(text.length(), mid + 800)) : "");
        parts.add(chars > 800 ? text.substring(Math.max(0, text.length() - 800)) : "");
        List<String> kept = new ArrayList<>();
        for (String part : parts) {
            if (!part.isEmpty()) {
                kept.add(part);
            }
        }
        return String.join("\n…\n", kept);
    }

    /** JS {@code String#slice(start, end)}：越界一律夹到边界，不抛异常。 */
    private static String slice(String text, int start, int end) {
        int from = Math.max(0, Math.min(start, text.length()));
        int to = Math.max(from, Math.min(end, text.length()));
        return text.substring(from, to);
    }

    /**
     * 画像已必然 reject（太短或乱码）时为 {@code true}：此时跳过相关性评估，
     * 不为了出具一个必然的拒绝结论去烧 token。
     */
    public static boolean isDoomed(JsonNode profile) {
        return JsonValues.jsNumber(profile.path("chars")) < MIN_CHARS
                || JsonValues.jsNumber(profile.path("garbledRatio")) > MAX_GARBLED_RATIO;
    }

    // ── 表头 ↔ 模板字段匹配 ──

    /**
     * 表头与模板字段的匹配度（确定性）。
     *
     * <p>命中判定两档，都取 {@code fields} 里的<b>第一个</b>命中项（Node: {@code Array#find}）：
     * <ul>
     *   <li>精确：{@code f.label === h || f.key === h}；</li>
     *   <li>包含：{@code f.label} 非空且 {@code !== h}，两者较短的一方长度 ≥ 2，
     *       且任一方包含另一方。「较短一方 ≥ 2」是为了不让单字列名（「甲」「乙」）
     *       命中一大片字段。</li>
     * </ul>
     *
     * <p>{@code score} 的分母是 {@code headers.length}——**含空表头**（空表头只是不参与匹配，
     * 仍然拉低匹配度，这正是「表里有一堆空列」该有的信号）。
     *
     * @return {@code {score, matchedCount, headerCount, matched}}；表头缺失或为空数组时返回 {@code null}
     */
    public static ObjectNode matchHeaders(JsonNode headers, JsonNode template) {
        if (!JsonValues.isArray(headers) || headers.isEmpty()) {
            return null;
        }
        List<ObjectNode> fields = templateFields(template);
        ArrayNode matched = Json.arr();
        for (JsonNode header : headers) {
            if (!JsonValues.truthy(header)) {
                continue;
            }
            String name = JsonValues.jsString(header);
            ObjectNode hit = null;
            for (ObjectNode field : fields) {
                String label = field.get("label").asText();
                if (label.equals(name) || field.get("key").asText().equals(name)) {
                    hit = field;
                    break;
                }
            }
            if (hit == null) {
                for (ObjectNode field : fields) {
                    String label = field.get("label").asText();
                    if (label.isEmpty() || label.equals(name)) {
                        continue;
                    }
                    if (Math.min(label.length(), name.length()) >= 2
                            && (label.contains(name) || name.contains(label))) {
                        hit = field;
                        break;
                    }
                }
            }
            if (hit != null) {
                ObjectNode entry = Json.obj();
                entry.put("header", name);
                entry.set("field", hit.get("label").deepCopy());
                entry.set("nodeType", hit.get("nodeType").deepCopy());
                matched.add(entry);
            }
        }
        ObjectNode result = Json.obj();
        Json.putNumber(result, "score", JsNumbers.toFixedNumber(
                (double) matched.size() / headers.size(), 3));
        result.put("matchedCount", matched.size());
        result.put("headerCount", headers.size());
        result.set("matched", matched);
        return result;
    }

    /** 模板里所有 {@code node_types[].fields[]} 的 {@code {nodeType, key, label}}，label 缺省回落 key。 */
    private static List<ObjectNode> templateFields(JsonNode template) {
        List<ObjectNode> fields = new ArrayList<>();
        for (JsonNode type : template == null ? NullNode.getInstance() : template.path("node_types")) {
            String nodeType = JsonValues.jsString(type.get("type"));
            for (JsonNode field : type.path("fields")) {
                String key = JsonValues.jsString(field.get("key"));
                JsonNode label = field.get("label");
                ObjectNode entry = Json.obj();
                entry.put("nodeType", nodeType);
                entry.put("key", key);
                entry.put("label", JsonValues.truthy(label) ? JsonValues.jsString(label) : key);
                fields.add(entry);
            }
        }
        return fields;
    }

    // ── 裁决矩阵 ──

    /**
     * 分诊裁决：{@code reject} 硬拒 → {@code low_relevance} 警告 → {@code suggest_tabular}
     * 建议结构化 → {@code extract} 放行。
     *
     * @param profile    {@link #buildProfile} 的产物
     * @param structure  {@link #structure} 的产物，可为 {@code null}
     * @param relevance  {@link #normalizeRelevance} 的产物，{@code null} 表示未评估（画像已必然 reject）
     * @return {@code {mode, reasons}}；{@link #triage} 命中 ID 树时会再挂一个 {@code idTree} 键
     */
    public static ObjectNode recommendation(JsonNode profile, JsonNode structure, JsonNode relevance) {
        ObjectNode result = Json.obj();
        if (JsonValues.jsNumber(profile.path("chars")) < MIN_CHARS) {
            result.put("mode", "reject");
            result.set("reasons", reasons("有效内容不足 50 字符，没有可抽取的语料"));
            return result;
        }
        double garbledRatio = JsonValues.jsNumber(profile.path("garbledRatio"));
        if (garbledRatio > MAX_GARBLED_RATIO) {
            result.put("mode", "reject");
            result.set("reasons", reasons("乱码行占比 " + Math.round(garbledRatio * 100)
                    + "%，疑似编码损坏或二进制误传，抽取只会烧 token"));
            return result;
        }

        ArrayNode reasons = Json.arr();
        JsonNode best = bestSheet(structure);
        boolean lowRelevance = relevance != null && JsonValues.isBoolean(relevance.get("relevant"))
                && !JsonValues.booleanValue(relevance.get("relevant"))
                && relevance.get("confidence").isNumber()
                && relevance.get("confidence").doubleValue() >= LOW_RELEVANCE_CONFIDENCE;
        boolean irrelevant = relevance != null && JsonValues.isBoolean(relevance.get("relevant"))
                && !JsonValues.booleanValue(relevance.get("relevant"))
                && relevance.get("confidence").isNumber()
                && relevance.get("confidence").doubleValue() >= IRRELEVANT_CONFIDENCE;
        boolean tabular = best != null && JsonValues.jsNumber(best.path("match").path("score")) >= TABULAR_SCORE;

        if (tabular) {
            JsonNode match = best.get("match");
            reasons.add("「" + best.path("name").asText("") + "」表头与模板字段匹配度 "
                    + Math.round(match.path("score").doubleValue() * 100) + "%（命中 "
                    + match.path("matchedCount").asInt() + "/" + match.path("headerCount").asInt()
                    + " 列），走表格数据模式可确定性映射、零 LLM 成本");
        }
        if (lowRelevance) {
            String contentTypes = relevance.path("contentTypes").asText("");
            reasons.add("内容与模板主题相关性低（置信 "
                    + Math.round(relevance.path("confidence").doubleValue() * 100) + "%）："
                    + relevance.path("reasons").asText("")
                    + (contentTypes.isEmpty() ? "" : "（识别为 " + contentTypes + "）"));
        }
        if (irrelevant) {
            result.put("mode", "reject");
            String contentTypes = relevance.path("contentTypes").asText("");
            result.set("reasons", reasons("文档与模板主题无关（置信 "
                    + Math.round(relevance.path("confidence").doubleValue() * 100) + "%，识别为 "
                    + (contentTypes.isEmpty() ? "无关内容" : contentTypes)
                    + "），自动抽取不会产生有效图谱。若判断有误请确认已选择正确的图谱资产。"));
            return result;
        }
        if (lowRelevance) {
            result.put("mode", "low_relevance");
            result.set("reasons", reasons);
            return result;
        }
        if (tabular) {
            result.put("mode", "suggest_tabular");
            result.set("reasons", reasons);
            return result;
        }
        if (relevance != null && JsonValues.isBoolean(relevance.get("relevant"))
                && JsonValues.booleanValue(relevance.get("relevant"))) {
            reasons.add("内容与模板相关（" + relevance.path("contentTypes").asText("") + "）："
                    + orDefault(relevance.path("reasons").asText(""), "可进入抽取"));
        }
        result.put("mode", "extract");
        result.set("reasons", reasons);
        return result;
    }

    /**
     * 匹配度最高的那张表。Node 用 {@code reduce}，比较式是
     * {@code s.match.score > (m.match ? m.match.score : -1)}——没有 {@code match} 的区段
     * 既不会当选，也不会把已选中的 best 顶掉（返回 {@code m}）。
     */
    private static JsonNode bestSheet(JsonNode structure) {
        if (!JsonValues.isArray(structure) || structure.isEmpty()) {
            return null;
        }
        JsonNode best = null;
        for (JsonNode sheet : structure) {
            JsonNode match = sheet.get("match");
            if (!JsonValues.isObject(match)) {
                continue;
            }
            double score = JsonValues.jsNumber(match.get("score"));
            double bestScore = best != null && JsonValues.isObject(best.get("match"))
                    ? JsonValues.jsNumber(best.path("match").get("score")) : -1;
            if (score > bestScore) {
                best = sheet;
            }
        }
        return best;
    }

    private static ArrayNode reasons(String single) {
        ArrayNode array = Json.arr();
        array.add(single);
        return array;
    }

    private static String orDefault(String value, String fallback) {
        return value == null || value.isEmpty() ? fallback : value;
    }

    // ── 相关性评估（单次 LLM，fail-open）──

    /**
     * 相关性评估的 prompt 全文。
     *
     * <p>逐字对齐 Node：模板节点类型渲染成 {@code <label>（<type>)} 用顿号连接，样本用三引号包裹。
     * prompt 全文进 golden，改一个字都会让对拍失败——这是刻意的，prompt 是模型行为的一部分。
     */
    public static String relevancePrompt(String sample, JsonNode template) {
        List<String> types = new ArrayList<>();
        for (JsonNode type : template == null ? NullNode.getInstance() : template.path("node_types")) {
            String name = type.get("type") == null ? "" : JsonValues.jsString(type.get("type"));
            JsonNode label = type.get("label");
            types.add((JsonValues.truthy(label) ? JsonValues.jsString(label) : name) + "（" + name + "）");
        }
        return "判断下面这份文档语料与目标图谱模板的主题相关性。\n"
                + "目标模板的节点类型：" + String.join("、", types) + "\n"
                + "文档样本（截取片段）：\n\"\"\"\n" + (sample == null ? "" : sample) + "\n\"\"\"\n"
                + "输出 JSON：{\"relevant\": true/false, \"confidence\": 0到1的小数, "
                + "\"reasons\": \"50字内理由\", \"content_types\": \"文档实际内容类型，如 产品介绍/代码/闲聊/意图清单\"}";
    }

    /**
     * 模型回包 → {@code {relevant, confidence, reasons, contentTypes}}。
     *
     * <p>四条归一都是防御性的，因为回包形状不受我们控制：
     * <ul>
     *   <li>{@code relevant} 只认<b>布尔字面量</b>——{@code "yes"} / {@code 1} 一律归 {@code null}
     *       （三态：相关 / 无关 / 说不清），把「模型嘴硬」与「模型确定」区分开；</li>
     *   <li>{@code confidence} 只认数字并夹到 {@code [0,1]}；</li>
     *   <li>{@code reasons} / {@code contentTypes} 走 {@code String(x || '')} 再截断
     *       （200 / 60 字符）——{@code String(123)} 是 {@code "123"}、{@code String(["a"])}
     *       是 {@code "a"}，见 {@link JsonValues#jsString}。</li>
     * </ul>
     *
     * @param parsed {@link #parseLlmJson} 的产物；{@code null} 时按空对象处理
     */
    public static ObjectNode normalizeRelevance(JsonNode parsed) {
        JsonNode value = JsonValues.isObject(parsed) ? parsed : Json.obj();
        ObjectNode relevance = Json.obj();
        JsonNode relevant = value.get("relevant");
        if (JsonValues.isBoolean(relevant)) {
            relevance.put("relevant", JsonValues.booleanValue(relevant));
        } else {
            relevance.putNull("relevant");
        }
        JsonNode confidence = value.get("confidence");
        if (confidence != null && confidence.isNumber()) {
            double number = confidence.doubleValue();
            // JSON.stringify(NaN) === "null"：Math.max(0, Math.min(1, NaN)) 是 NaN
            double clamped = Math.max(0, Math.min(1, number));
            if (Double.isNaN(clamped)) {
                relevance.putNull("confidence");
            } else {
                Json.putNumber(relevance, "confidence", clamped);
            }
        } else {
            relevance.putNull("confidence");
        }
        relevance.put("reasons", clip(JsonValues.truthy(value.get("reasons"))
                ? JsonValues.jsString(value.get("reasons")) : "", 200));
        relevance.put("contentTypes", clip(JsonValues.truthy(value.get("content_types"))
                ? JsonValues.jsString(value.get("content_types")) : "", 60));
        return relevance;
    }

    /** LLM 不可用 / 调用失败时的 fail-open 结果：三态归 {@code null}，由确定性规则兜底。 */
    public static ObjectNode relevanceUnavailable() {
        ObjectNode relevance = Json.obj();
        relevance.putNull("relevant");
        relevance.putNull("confidence");
        relevance.put("reasons", RELEVANCE_UNAVAILABLE);
        relevance.put("contentTypes", "");
        return relevance;
    }

    /** JS {@code String(x).slice(0, limit)}：按 UTF-16 码元截断，不补省略号。 */
    private static String clip(String value, int limit) {
        return value.length() <= limit ? value : value.substring(0, limit);
    }

    /**
     * 宽松 JSON 解析，对应 {@code routes/org-graph.js} 的私有 {@code parseLLMJson}。
     *
     * <p>与 {@code QualitySemantic.parseJsonLoose} <b>不是同一个函数</b>，差别在
     * 「找不到花括号时怎么办」：本方法仍然把原串交给 JSON 解析器，于是 {@code "[1,2,3]"}
     * 会解析成数组、{@code "123"} 会解析成数字（调用方按空对象兜底）；
     * {@code parseJsonLoose} 在这种情况下直接返回 {@code null}。两者都对着 Node 抄，
     * 不能合并。
     */
    public static JsonNode parseLlmJson(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim();
        if (value.isEmpty()) {
            // Jackson 的 readTree("") 返回 MissingNode 而不是抛错，JS 的 JSON.parse('') 抛错
            return null;
        }
        Matcher fenced = FENCED_JSON.matcher(value);
        if (fenced.find()) {
            value = fenced.group(1).trim();
        }
        int start = value.indexOf('{');
        int end = value.lastIndexOf('}');
        if (start >= 0 && end > start) {
            value = value.substring(start, end + 1);
        }
        try {
            return Json.read(value);
        } catch (RuntimeException error) {
            return null;
        }
    }

    // ── 编排 ──

    /**
     * {@code sheets} → {@code structure}：逐项归一后附上表头匹配度。
     *
     * <p>归一口径照抄 Node：{@code name} 走 {@code String(s.name || '')}（{@code null} 得空串，
     * 而不是字面量 {@code "null"}）、{@code headers} 非数组时退化成空数组、{@code rows} 走
     * {@code Number(s.rows) || 0}（NaN 与 0 同值）。
     *
     * @return 数组；{@code sheets} 不是非空数组时返回 {@code null}（键要保留，值是 null）
     */
    public static ArrayNode structure(JsonNode sheets, JsonNode template) {
        if (!JsonValues.isArray(sheets) || sheets.isEmpty()) {
            return null;
        }
        ArrayNode structure = Json.arr();
        for (JsonNode sheet : sheets) {
            ObjectNode entry = Json.obj();
            JsonNode name = sheet.get("name");
            entry.put("name", JsonValues.truthy(name) ? JsonValues.jsString(name) : "");
            JsonNode headers = sheet.get("headers");
            entry.set("headers", JsonValues.isArray(headers) ? headers.deepCopy() : Json.arr());
            double rows = JsonValues.jsNumber(sheet.get("rows"));
            // Number(s.rows) || 0：NaN 与 0 同值；整数不能落成 DoubleNode（会序列化成 3.0）
            Json.putNumber(entry, "rows", Double.isNaN(rows) ? 0 : rows);
            ObjectNode match = matchHeaders(entry.get("headers"), template);
            if (match == null) {
                entry.putNull("match");
            } else {
                entry.set("match", match);
            }
            structure.add(entry);
        }
        return structure;
    }

    /**
     * 分诊结果全文：{@code {profile, structure, relevance, plan, recommendation}}。
     *
     * <p>{@code relevance} 传 {@code null} 表示「未评估」（画像已必然 reject，
     * 见 {@link #isDoomed}）；此时键仍然存在、值为 {@code null}，前端据此显示「已跳过相关性评估」。
     *
     * <p>命中 ID 树时会在 {@code recommendation} 上<b>追加</b> {@code idTree} 键
     * （键序落在 {@code reasons} 之后），并在 {@code suggest_tabular} 时把 ID 树那条理由
     * {@code unshift} 到数组首位——ID join 零歧义，优先级高于按名称解析的通用表格映射
     * （后者有同名歧义）。{@code reject} 时不追加：结论已是拒绝，再给建树建议只会误导。
     */
    public static ObjectNode triage(String text, JsonNode template, JsonNode sheets, JsonNode relevance) {
        String value = text == null ? "" : text;
        ObjectNode profile = buildProfile(value);
        ArrayNode structure = structure(sheets, template);
        ObjectNode recommendation = recommendation(profile, structure, relevance);

        ObjectNode idTreeSheet = findIdTreeSheet(sheets);
        if (idTreeSheet != null && !"reject".equals(recommendation.path("mode").asText())) {
            ObjectNode idTree = Json.obj();
            JsonNode name = idTreeSheet.get("name");
            idTree.put("sheet", JsonValues.truthy(name) ? JsonValues.jsString(name) : "");
            recommendation.set("idTree", idTree);
            if ("suggest_tabular".equals(recommendation.path("mode").asText())) {
                ArrayNode reasons = (ArrayNode) recommendation.get("reasons");
                String sheetName = idTree.get("sheet").asText("");
                reasons.insert(0, "「" + (sheetName.isEmpty() ? "表格" : sheetName)
                        + "」含功能ID/菜单ID 外键列：可按 ID 严格组装功能树（确定性、零 LLM），已优先于通用表格映射");
            }
        }

        ObjectNode result = Json.obj();
        result.set("profile", profile);
        if (structure == null) {
            result.putNull("structure");
        } else {
            result.set("structure", structure);
        }
        if (relevance == null) {
            result.putNull("relevance");
        } else {
            result.set("relevance", relevance);
        }
        result.set("plan", plan(value.length()));
        result.set("recommendation", recommendation);
        return result;
    }

    /** 第一张「含 ID 树列对且行数 ≥ 2」的表；列检测器与 {@code /extract} 共用同一个。 */
    private static ObjectNode findIdTreeSheet(JsonNode sheets) {
        if (!JsonValues.isArray(sheets)) {
            return null;
        }
        for (JsonNode sheet : sheets) {
            if (!JsonValues.isObject(sheet)) {
                continue;
            }
            JsonNode headers = sheet.get("headers");
            double rows = JsonValues.jsNumber(sheet.get("rows"));
            if (IdTreeMapper.detectIdTreeColumns(JsonValues.isArray(headers) ? headers : Json.arr()) != null
                    && !Double.isNaN(rows) && rows >= 2) {
                return (ObjectNode) sheet;
            }
        }
        return null;
    }

    /**
     * 抽取成本估算：{@code {blocks, estSeconds, llmCalls}}。
     *
     * <p>键序是 {@code blocks, estSeconds, llmCalls}——Node 先建
     * {@code {blocks, estSeconds: 0}} 再补 {@code llmCalls}，最后<b>原位</b>覆写
     * {@code estSeconds}，所以它排在 {@code llmCalls} 之前。
     */
    public static ObjectNode plan(int textLength) {
        int blocks = Math.min(PLAN_MAX_BLOCKS,
                Math.max(1, (int) Math.ceil((double) textLength / PLAN_BLOCK_CHARS) + 1));
        ObjectNode plan = Json.obj();
        plan.put("blocks", blocks);
        plan.put("estSeconds", blocks * PLAN_SECONDS_PER_BLOCK);
        plan.put("llmCalls", blocks);
        return plan;
    }

}