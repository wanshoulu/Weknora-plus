package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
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
 * <b>等价 ID</b> 的四个纯函数，对应 Node {@code tools/vector-qa/checks.js} 的
 * {@code equivalenceIndex} / {@code groupOf} / {@code parseEquivalenceText} /
 * {@code suggestEquivalenceByName}（原文件 :219–:281）。
 *
 * <p>等价 ID 是「几个 ID 其实是同一个业务对象」的人工声明：留一法判定时，
 * 命中组内<b>任意一个</b> ID 都算判对（{@link VectorQaChecks#judge} 的 {@code group}
 * 就是这里的产物）。所以这一类错一个字，报告里的「误判」就会成片翻面。
 *
 * <p>三条口径必须逐字照抄：
 * <ul>
 *   <li><b>{@link #equivalenceIndex} 里同一组的所有成员共享<b>同一个</b> {@link Set} 对象</b>，
 *       而且<b>成员序 ≠ 键序</b>：合并 {@code [["A","B"],["B","C"]]} 时，
 *       成员序是 {@code [B, C, A]}（先 {@code new Set(g)} 得 B、C，再并入 prev 的 A），
 *       而 Map 的<b>键序</b>仍是首次出现序 {@code A, B, C}。两个序都是可观测的
 *       （键序决定前端列表的展示顺序、成员序决定「组内还有哪些 ID」的展开顺序），
 *       所以两侧都用 {@link LinkedHashMap} / {@link LinkedHashSet}，<b>不能</b>换成
 *       {@code HashMap} / {@code HashSet}。</li>
 *   <li><b>{@link #parseEquivalenceText} 的分隔符类是 {@code [；;，,、\s]+}，其中 {@code \s}
 *       是 JS 的宽空白集</b>（含不换行空格 U+00A0、全角空格 U+3000、BOM U+FEFF），
 *       Java 的 {@code Pattern} 里 {@code \s} 只有 {@code [ \t\n\x0B\f\r]} ⇒ 直接用正则
 *       会让「全角空格分隔的两行 ID」黏成一条。这里因此<b>手写扫描</b>并以
 *       {@link JsonValues#isJsWhitespace} 为唯一判据——那份字符集与 {@code jsTrim}
 *       同源，另抄一份必然漂移（台账 #148）。</li>
 *   <li><b>行分割是 {@code /\r?\n/}，单独的 {@code \r} 不算换行</b>：
 *       {@code "A；B\rC；D"} 是<b>一行四个 ID</b>（{@code \r} 属 {@code \s} ⇒ 被当分隔符）。
 *       另外 JS 的 {@code split} <b>保留</b>尾部空串 ⇒ Java 侧必须
 *       {@code Pattern.split(text, -1)}，用默认的 {@code split(regex)} 会少算行号，
 *       「第 N 行只有 1 个 ID」的 N 就错了。</li>
 * </ul>
 *
 * <p>golden 的 {@code equivalence} 段（55 例）逐条对拍；重算方式见
 * {@code docs/03-parity-testing.md} §3.31。
 */
public final class VectorQaEquivalence {

    /** 「N 个 ID 不在任务中」这条告警最多列多少个（Node 的 {@code [...unknown].slice(0, 20)}）。 */
    public static final int UNKNOWN_IDS_SHOWN = 20;

    /** 超出 {@link #UNKNOWN_IDS_SHOWN} 时追加的后缀（<b>前面带一个空格</b>）。 */
    public static final String UNKNOWN_IDS_MORE = " …";

    /** 「只有 1 个 ID」的告警模板；{@code %d} 是 <b>1 起</b>的行号，空行照样占号。 */
    public static final String WARNING_SINGLE_ID = "第 %d 行只有 1 个 ID，已忽略";

    /** 行分隔符 {@code /\r?\n/}：必须显式要求 {@code \n}，单独的 {@code \r} 不是换行。 */
    private static final Pattern LINE_BREAK = Pattern.compile("\\r?\\n");

    /** 组内分隔符里的标点部分（空白部分走 {@link JsonValues#isJsWhitespace}）。 */
    private static final String SEPARATOR_PUNCTUATION = "；;，,、";

    private VectorQaEquivalence() {
    }

    // ── equivalenceIndex / groupOf ──

    /**
     * {@code equivalenceIndex(groups)}：等价 ID 清单 → {@code id → 组内全部 ID}。
     *
     * <p>⚠ 传递闭包是<b>靠共享同一个 Set 对象</b>做出来的，不是靠反复扫描：
     * 每读一个新组就 {@code new LinkedHashSet<>(group)}，把组内每个 ID 已知的旧集合
     * 并进来，最后让新集合里的每个 ID 都指向<b>它</b>。于是
     * {@code [["A","B"],["C","D"],["B","C"]]} 之后 A/B/C/D 四个键指向同一个 4 元集合。
     *
     * @param groups 每组一个 ID 列表；{@code null} 等价于空清单（Node 的 {@code (groups || [])}）。
     *               组内不是列表（Node 侧传字符串）时 Java 的类型系统直接挡掉，
     *               对拍用例把这一支记成「抛」
     * @return 键序 = ID 首次出现序；值序 = 见类注释的第一条
     */
    public static Map<String, Set<String>> equivalenceIndex(List<List<String>> groups) {
        Map<String, Set<String>> index = new LinkedHashMap<>();
        if (groups == null) {
            return index;
        }
        for (List<String> group : groups) {
            Set<String> merged = new LinkedHashSet<>(group);
            for (String id : group) {
                Set<String> previous = index.get(id);
                if (previous != null) {
                    merged.addAll(previous);
                }
            }
            for (String id : merged) {
                index.put(id, merged);
            }
        }
        return index;
    }

    /**
     * {@code groupOf(eqIndex, id)}：取该 ID 的等价组，没登记过就返回只含它自己的单元素集合。
     *
     * <p>⚠ {@code eqIndex} 为 {@code null} 时这里直接 NPE（Node 是
     * {@code TypeError: Cannot read properties of null}）——{@code runChecks} 恒传
     * {@link #equivalenceIndex} 的产物，所以这一支只在「有人绕过 runChecks 直接调」时可达，
     * 刻意<b>不加</b>空值兜底：兜住会把调用方的 bug 变成静默的「每个 ID 自成一组」。
     */
    public static Set<String> groupOf(Map<String, Set<String>> eqIndex, String id) {
        Set<String> found = eqIndex.get(id);
        return found != null ? found : new LinkedHashSet<>(List.of(id));
    }

    // ── parseEquivalenceText ──

    /**
     * 等价 ID 清单的解析产物：{@code { groups, warnings }}。
     *
     * <p>{@code groups} 只收「≥ 2 个 ID」的行；0 个 ID 的行<b>静默跳过</b>（不报警），
     * 1 个 ID 的行报「第 N 行只有 1 个 ID，已忽略」。未知 ID 的告警是<b>汇总成一条、
     * 追加在最后</b>的，所以它永远排在所有逐行告警之后。
     */
    public record Parsed(List<List<String>> groups, List<String> warnings) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            ArrayNode groupArray = out.putArray("groups");
            for (List<String> group : groups) {
                ArrayNode ids = groupArray.addArray();
                group.forEach(ids::add);
            }
            ArrayNode warningArray = out.putArray("warnings");
            warnings.forEach(warningArray::add);
            return out;
        }
    }

    /**
     * {@code parseEquivalenceText(text, knownIds)}：清单文本 → 分组。
     *
     * <p>每行一组，组内 ID 用「；」「;」「，」「,」、顿号或（JS 口径的）空白分隔，
     * 行内<b>去重且保首次出现序</b>（Node 的 {@code [...new Set(...)]}）。
     *
     * @param text     任意 JSON 值：Node 是 {@code String(text || '')}，所以
     *                 {@code 0} / {@code false} / {@code null} / 缺键 一律折成空串
     *                 （⚠ {@code 0} 折成 {@code ""} 而<b>不是</b> {@code "0"}）
     * @param knownIds <b>三态</b>：{@code null} = 没传（不查未知 ID）；
     *                 <b>空集合也是「传了」</b>（JS 里空 Set 是真值 ⇒ 所有 ID 都算未知）
     */
    public static Parsed parseEquivalenceText(JsonNode text, Set<String> knownIds) {
        List<List<String>> groups = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        Set<String> unknown = new LinkedHashSet<>();
        String source = JsonValues.truthy(text) ? JsonValues.jsString(text) : "";
        String[] lines = LINE_BREAK.split(source, -1);
        for (int index = 0; index < lines.length; index += 1) {
            List<String> ids = splitIds(lines[index]);
            if (ids.isEmpty()) {
                continue;
            }
            if (ids.size() < 2) {
                warnings.add(String.format(WARNING_SINGLE_ID, index + 1));
                continue;
            }
            if (knownIds != null) {
                for (String id : ids) {
                    if (!knownIds.contains(id)) {
                        unknown.add(id);
                    }
                }
            }
            groups.add(ids);
        }
        if (!unknown.isEmpty()) {
            warnings.add(unknownWarning(unknown));
        }
        return new Parsed(groups, warnings);
    }

    /** {@code `${size} 个 ID 不在任务中：` + 前 20 个（顿号连接）+ (size > 20 ? ' …' : '')}。 */
    private static String unknownWarning(Set<String> unknown) {
        List<String> all = new ArrayList<>(unknown);
        StringBuilder builder = new StringBuilder()
                .append(all.size())
                .append(" 个 ID 不在任务中：")
                .append(String.join("、", all.subList(0, Math.min(UNKNOWN_IDS_SHOWN, all.size()))));
        if (all.size() > UNKNOWN_IDS_SHOWN) {
            builder.append(UNKNOWN_IDS_MORE);
        }
        return builder.toString();
    }

    /**
     * {@code [...new Set(line.split(/[；;，,、\s]+/).map((s) => s.trim()).filter(Boolean))]}。
     *
     * <p>手写扫描而不是 {@code Pattern.split}：正则里没法引用
     * {@link JsonValues#isJsWhitespace} 那份字符集（抄一份就漂移）。
     * 只取「极大非分隔符串」等价于 JS 的「split 后丢掉前导/尾部空串」，
     * 而 {@code .trim()} 在这里是<b>恒等操作</b>（片段两端不可能有 JS 空白，
     * 空白本身就是分隔符）——仍然照抄，是为了让「trim 用哪套字符集」这件事只有一处答案。
     */
    private static List<String> splitIds(String line) {
        Set<String> ids = new LinkedHashSet<>();
        int length = line.length();
        int start = 0;
        while (start < length) {
            if (isSeparator(line.charAt(start))) {
                start += 1;
                continue;
            }
            int end = start;
            while (end < length && !isSeparator(line.charAt(end))) {
                end += 1;
            }
            String piece = JsonValues.jsTrim(line.substring(start, end));
            if (!piece.isEmpty()) {
                ids.add(piece);
            }
            start = end;
        }
        return new ArrayList<>(ids);
    }

    /** {@code [；;，,、\s]} 的单字符判定；{@code \s} 走 {@link JsonValues#isJsWhitespace}。 */
    private static boolean isSeparator(char character) {
        return SEPARATOR_PUNCTUATION.indexOf(character) >= 0 || JsonValues.isJsWhitespace(character);
    }

    // ── suggestEquivalenceByName ──

    /** 一组同名候选：{@code { name, ids }}（{@code ids} 已剔除排除项，保原序）。 */
    public record Group(String name, List<String> ids) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("name", name);
            ArrayNode idArray = out.putArray("ids");
            ids.forEach(idArray::add);
            return out;
        }
    }

    /**
     * 同名建议的产物：{@code { groups, sameName, skipped, droppedIds }}。
     *
     * <p>⚠ {@code sameName} 数的是<b>组</b>（同名 ID ≥ 2 的名字个数），不是 ID 个数；
     * {@code droppedIds} 是<b>被排除掉的 ID 总数</b>（跨组累加），
     * {@code skipped} 是「排除后不足 2 个因而没给出候选」的组数。
     */
    public record Suggestion(List<Group> groups, int sameName, int skipped, int droppedIds) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            ArrayNode groupArray = out.putArray("groups");
            groups.forEach(group -> groupArray.add(group.toJson()));
            out.put("sameName", sameName);
            out.put("skipped", skipped);
            out.put("droppedIds", droppedIds);
            return out;
        }
    }

    /** {@code suggestEquivalenceByName} 只读的两把键（Node 那边是鸭子类型，这里显式化）。 */
    private record NameId(String id, JsonNode name) {
    }

    /**
     * {@code suggestEquivalenceByName(records, excludedIds)}：按同名生成等价 ID 候选。
     *
     * <p>只给<b>候选</b>，由用户核对后再作为等价 ID 清单保存——所以产物里带着
     * {@code name}，前端好让人一眼看出「凭什么说这俩是一回事」。
     *
     * <p>入参用 {@link JsonNode} 而不是 {@link VectorQaTexts.IdRecord} 是为了照抄 Node 的
     * {@code String(r.name || '').trim()}：{@code name} 是数字 {@code 12} 与字符串
     * {@code "12"} 会<b>并成一组</b>，而 {@code 0} / {@code false} 是假值 ⇒ 折成空串 ⇒
     * <b>整条记录被跳过</b>（不是名字 {@code "0"} / {@code "false"}）。真实数据里
     * {@code name} 恒为 {@code cellText(...).trim()} 的字符串，这一支纯粹是防御性的，
     * 但它是可观测的，所以钉住。
     *
     * @param records     {@code texts.json} 的 {@code ids} 数组（只读 {@code id} 与 {@code name}）
     * @param excludedIds 不参与配组的 ID（排除非意图节点时用）；{@code null} / 非数组 = 不排除
     */
    public static Suggestion suggestEquivalenceByName(JsonNode records, JsonNode excludedIds) {
        List<NameId> pairs = new ArrayList<>();
        if (records != null && records.isArray()) {
            for (JsonNode record : records) {
                pairs.add(new NameId(idOf(record), record == null ? null : record.get("name")));
            }
        }
        return suggest(pairs, excludedSet(excludedIds));
    }

    /**
     * {@link #suggestEquivalenceByName(JsonNode, JsonNode)} 的类型化入口，给 V7 的端点用
     * （{@code IdRecord.name()} 已经是 trim 过的字符串，两个入口产物逐字相同）。
     */
    public static Suggestion suggestEquivalenceByName(List<VectorQaTexts.IdRecord> records,
                                                     List<String> excludedIds) {
        List<NameId> pairs = new ArrayList<>();
        for (VectorQaTexts.IdRecord record : records) {
            pairs.add(new NameId(record.id(),
                    record.name() == null ? null : TextNode.valueOf(record.name())));
        }
        return suggest(pairs, excludedIds == null ? Set.of() : new LinkedHashSet<>(excludedIds));
    }

    private static Suggestion suggest(List<NameId> pairs, Set<String> excluded) {
        Map<String, List<String>> byName = new LinkedHashMap<>();
        for (NameId pair : pairs) {
            String name = JsonValues.truthy(pair.name())
                    ? JsonValues.jsTrim(JsonValues.jsString(pair.name()))
                    : "";
            if (name.isEmpty()) {
                continue;
            }
            byName.computeIfAbsent(name, key -> new ArrayList<>()).add(pair.id());
        }
        List<Group> groups = new ArrayList<>();
        int sameName = 0;
        int skipped = 0;
        int droppedIds = 0;
        for (Map.Entry<String, List<String>> entry : byName.entrySet()) {
            List<String> ids = entry.getValue();
            if (ids.size() < 2) {
                continue;
            }
            sameName += 1;
            List<String> kept = new ArrayList<>();
            for (String id : ids) {
                if (!excluded.contains(id)) {
                    kept.add(id);
                }
            }
            droppedIds += ids.size() - kept.size();
            if (kept.size() < 2) {
                skipped += 1;
            } else {
                groups.add(new Group(entry.getKey(), kept));
            }
        }
        return new Suggestion(groups, sameName, skipped, droppedIds);
    }

    /** {@code new Set(excludedIds || [])}；非数组一律当空（Node 那边传字符串会被拆成字符，语料外）。 */
    private static Set<String> excludedSet(JsonNode excludedIds) {
        Set<String> excluded = new LinkedHashSet<>();
        if (excludedIds != null && excludedIds.isArray()) {
            for (JsonNode item : excludedIds) {
                excluded.add(JsonValues.jsString(item));
            }
        }
        return excluded;
    }

    /**
     * {@code r.id}：Node 原样保留值，这里统一收成字符串。
     *
     * <p>不是简化——{@code texts.json} 的 id 恒为 {@code cellText(row[idIdx]).trim()}
     * （{@code tools/vector-qa/texts.js:237}），语料里也没有非字符串 id ⇒ 两侧同果。
     */
    private static String idOf(JsonNode record) {
        return record == null ? "undefined" : JsonValues.jsString(record.get("id"));
    }
}
