package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.JsObjectKeys;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.vectorqa.VectorQaConfig.Field;
import com.graphbuilder.core.vectorqa.VectorQaRunParams.RunParams;
import com.graphbuilder.core.vectorqa.VectorQaTexts.IdRecord;
import com.graphbuilder.core.vectorqa.VectorQaTexts.Placeholder;
import com.graphbuilder.core.vectorqa.VectorQaTexts.TextItem;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.ToIntFunction;
import java.util.regex.Pattern;

/**
 * <b>可选文本体检</b>，对应 Node {@code tools/vector-qa/checks.js} 的 {@code textChecks}（:900–:976）
 * 与它唯一的私有依赖 {@code PLACEHOLDER_RE}（:27）。
 *
 * <p>这是 §6.4 的「文本体检」面板：字段缺失（v0.2 D1）、占位 / 过短 / 同名（D2）、
 * 条数分布（Q1）、含 XX 占位符（Q4）。它<b>不碰向量、不碰数据集</b>——只读
 * {@code ds.records}、{@code config.fields} 与 {@code params} 的两个键
 * （{@link RunParams#thinFields()} / {@link RunParams#minTextLength()}），
 * 所以 {@link #textChecks} 的签名收的是 {@code List<IdRecord>} 而不是整个
 * {@link VectorQaDataset}（后者要到 V3b-4 的 {@code runChecks} 才需要）。
 *
 * <p>九处必须逐字照抄的反直觉口径（golden 的 {@code textchecks} 段 57 例逐条钉）：
 * <ul>
 *   <li><b>{@code fieldMissing} 的行序是「字段优先」</b>：两层循环是
 *       {@code config.fields} 在外、{@code records} 在内 ⇒ 两列 × 两记录的产物是
 *       「列1/记录1、列1/记录2、列2/记录1、列2/记录2」，<b>不是</b>「记录1 的两列、记录2 的两列」。
 *       前端按这个顺序渲染，翻面就是另一张表。</li>
 *   <li><b>缺失判据是真值检查而不是「键存在」</b>：Node 写的是
 *       {@code if ((rec.fieldCounts || {})[f.column]) return;} ⇒ 计数<b>存在但是 0</b>
 *       与「键压根不存在」产物相同（都算缺失）；而计数是<b>负数</b>时反而算「有内容」
 *       （JS 里 {@code -1} 是真值）。Java 侧对应 {@code kept != null && kept != 0}。</li>
 *   <li><b>{@code otherTexts} 名不副实</b>：它取的是 {@code rec.texts.length}，
 *       即该记录的<b>全部</b>文本条数，既没扣掉本列、也没扣掉别的列。
 *       按名字直译成「其他列的条数」就错了。</li>
 *   <li><b>{@code thin} 在单个记录内先扫 {@code placeholders} 再扫 {@code texts}</b>，
 *       记录之间按 {@code records} 顺序 ⇒ 两类行是<b>交错</b>的，不是分层的。
 *       占位词行<b>无条件</b>记入：不看 {@code thinSet}、不看长度、也不参与
 *       {@code same_as_name} / {@code short} 的判定（它之所以在这里，是因为它没被向量化）。</li>
 *   <li><b>{@code same_as_name} 与 {@code short} 是 {@code else if}</b>：文本既等于功能名又短于阈值时
 *       <b>只记 {@code same_as_name}</b>（⇒ {@code summary.thin.count} 是 1 不是 2）。
 *       而同名判据带 {@code rec.name &&} 前置 ⇒ <b>空功能名 + 空文本</b>会落到
 *       {@code short}（{@code 0 < minTextLength}），不会误判成同名。</li>
 *   <li><b>{@code col} 取的是 {@code t.fields.find(c => thinSet.has(c))}</b>，即
 *       <b>{@code t.fields} 里的第一个</b>命中列，既不是「最后一个」也不是 config 序里的第一个。
 *       一条去重文本可以同属两列（{@code extractTexts} 会把来源列都 push 进来），
 *       于是 {@code fields} 的顺序直接决定产物里的 {@code column}。</li>
 *   <li><b>长度判据数的是 UTF-16 码元</b>：{@code t.text.length < params.minTextLength}
 *       （严格小于）。JS 的 {@code .length} 与 Java 的 {@link String#length()} 都是码元数
 *       ⇒ 一个 emoji（代理对）算 <b>2</b>，天然对齐；改用 {@code codePointCount} 就会分叉。</li>
 *   <li><b>两张直方图的键都是 JS 对象的键</b>：{@code textCountHistogram} 的键是<b>数字</b>
 *       （条数）⇒ 一律按数值升序，与插入序无关；{@code textCountByKind} 的键是
 *       {@code config.fields[].kind}（用户填的字符串）⇒ 整数样的类型名会被提到最前。
 *       Java 侧前者用 {@link TreeMap}、后者用 {@link JsObjectKeys#order(Map)}。</li>
 *   <li><b>{@code summary.fieldMissing} 的键是表格列名</b> ⇒ 同样吃 JS 的整数样键规则：
 *       列名叫 {@code 0} / {@code 10} / {@code 2024} 时会被提前并按<b>数值</b>升序排
 *       （{@code 10} 在 {@code 2024} 之前），而 {@code fieldMissing} <b>数组</b>的行序仍是 config 序
 *       ⇒ 同一个产物里两种顺序并存。</li>
 * </ul>
 *
 * <p>三张明细表的<b>行键序各不相同</b>（{@link MissingRow} 是「列在前」、
 * {@link ThinRow} 与 {@link PlaceholderRow} 是「id 在前」，后者还少一列 {@code column}）
 * ⇒ 刻意不共用 DTO。{@link ThinSummary} 的第四个键在 Node 侧叫 {@code short}，
 * 是 Java 保留字 ⇒ record 组件写成 {@code shortRows}，但 {@code toJson()} 必须写 {@code short}。
 *
 * <p>{@code reasonLabel} 的三条中文文案由前端<b>直接渲染</b>（红线：label 文字照抄），
 * 其中「过短」那条是模板串 {@code 少于 ${minTextLength} 字} ⇒ 文案随参数变。
 *
 * @see VectorQaTexts#extractTexts 产出 {@code records} 的那一层
 * @see VectorQaRunParams#normalizeRunParams 产出 {@code thinFields} / {@code minTextLength} 的那一层
 */
public final class VectorQaTextChecks {

    /**
     * Node 的 {@code PLACEHOLDER_RE = /[XxＸｘ]{2,}/}（v0.2 Q4）。
     *
     * <p>字符类里的四个字符是 {@code X}(U+0058) / {@code x}(U+0078) /
     * {@code Ｘ}(U+FF38 全角大写) / {@code ｘ}(U+FF58 全角小写)，<b>任意混排</b>都算；
     * {@code {2,}} 无上界且<b>没有 {@code ^} / {@code $} 锚</b> ⇒ 出现在文本任意位置都命中。
     *
     * <p>⚠ 存的是<b>正则文本</b>而不是 {@link Pattern}：golden 的
     * {@code placeholderReSource} 机械抽取了 Node 那一行原文，夹具把两边直接比字符串，
     * 于是「Node 改了字符类而 Java 照旧绿」会当场红。
     */
    public static final String PLACEHOLDER_PATTERN = "[XxＸｘ]{2,}";

    private static final Pattern PLACEHOLDER_RE = Pattern.compile(PLACEHOLDER_PATTERN);

    /** {@code thin} 行的三种 {@code reason}（{@code else if} 结构 ⇒ 每行恰好带一个）。 */
    public static final String REASON_PLACEHOLDER = "placeholder";
    public static final String REASON_SAME_AS_NAME = "same_as_name";
    public static final String REASON_SHORT = "short";

    /** 三条 {@code reasonLabel} 的中文文案（前端直接渲染）。 */
    public static final String LABEL_PLACEHOLDER = "占位词（未向量化）";
    public static final String LABEL_SAME_AS_NAME = "与功能名称相同";
    public static final String LABEL_SHORT_PREFIX = "少于 ";
    public static final String LABEL_SHORT_SUFFIX = " 字";

    private VectorQaTextChecks() {
    }

    /** Node 的 {@code `少于 ${params.minTextLength} 字`}。 */
    public static String shortLabel(int minTextLength) {
        return LABEL_SHORT_PREFIX + minTextLength + LABEL_SHORT_SUFFIX;
    }

    /** 一条「某 ID 缺某列」的明细行（键序 = {@code column / kind / id / name / otherTexts}）。 */
    public record MissingRow(String column, String kind, String id, String name, int otherTexts) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("column", column);
            out.put("kind", kind);
            out.put("id", id);
            out.put("name", name);
            out.put("otherTexts", otherTexts);
            return out;
        }
    }

    /** 一列的缺失计数（键序 = {@code missing / missingWithContent}）。 */
    public record MissingCount(int missing, int missingWithContent) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("missing", missing);
            out.put("missingWithContent", missingWithContent);
            return out;
        }
    }

    /**
     * 一条「薄弱文本」明细行（键序 = {@code id / name / column / kind / text / reason / reasonLabel}）。
     *
     * <p>{@code reason} 是 {@link #REASON_PLACEHOLDER} / {@link #REASON_SAME_AS_NAME} /
     * {@link #REASON_SHORT} 之一；占位词行的 {@code kind} 取 {@code kindOf.get(column)}，
     * 列不在 config 里时兜成空串。
     */
    public record ThinRow(String id, String name, String column, String kind, String text,
                          String reason, String reasonLabel) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("id", id);
            out.put("name", name);
            out.put("column", column);
            out.put("kind", kind);
            out.put("text", text);
            out.put("reason", reason);
            out.put("reasonLabel", reasonLabel);
            return out;
        }
    }

    /** 一条「含 XX 占位符」明细行（键序 = {@code id / name / kind / text}，比 {@link ThinRow} 少一列）。 */
    public record PlaceholderRow(String id, String name, String kind, String text) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("id", id);
            out.put("name", name);
            out.put("kind", kind);
            out.put("text", text);
            return out;
        }
    }

    /**
     * 薄弱文本的汇总（键序 = {@code count / placeholder / sameAsName / short / fields / minTextLength}）。
     *
     * <p>⚠ 第四个键在 Node 侧叫 {@code short}（Java 保留字）⇒ 组件名是 {@code shortRows}，
     * {@code toJson()} 写回 {@code short}。
     *
     * <p>{@code fields} 是 {@link RunParams#thinFields()} <b>本身</b>（Node 侧直接放数组引用）
     * ⇒ 它是 {@code pick} 过后的 <b>config 序</b>，不是用户勾选时传进来的顺序。
     */
    public record ThinSummary(int count, int placeholder, int sameAsName, int shortRows,
                              List<String> fields, int minTextLength) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("count", count);
            out.put("placeholder", placeholder);
            out.put("sameAsName", sameAsName);
            out.put("short", shortRows);
            ArrayNode fieldArray = out.putArray("fields");
            fields.forEach(fieldArray::add);
            out.put("minTextLength", minTextLength);
            return out;
        }
    }

    /**
     * XX 占位符的汇总（键序 = {@code rows / texts / ids}）。
     *
     * <p>三个计数是<b>三种口径</b>：{@code rows} 是行数（不去重）、{@code texts} 是
     * {@code new Set(text)} 的大小、{@code ids} 是 {@code new Set(id)} 的大小
     * ⇒ 同一个 ID 下的两条 {@code XX} 算两行但只算一种文本。
     */
    public record PlaceholderSummary(int rows, int texts, int ids) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("rows", rows);
            out.put("texts", texts);
            out.put("ids", ids);
            return out;
        }
    }

    /**
     * {@code summary} 五个键（键序 = {@code fieldMissing / thin / placeholderXX /
     * textCountHistogram / textCountByKind}）。
     *
     * <p>⚠ 两个 {@code Map} 的迭代序<b>就是</b>产物序：{@code fieldMissing} 与
     * {@code textCountByKind} 走 {@link JsObjectKeys#order(Map)}（JS 自有属性键序），
     * 两张直方图的<b>内层</b>是 {@link TreeMap}（数字键升序）。
     * 灌进 {@code ObjectNode} 时按迭代序 put，不要再排一次。
     */
    public record Summary(Map<String, MissingCount> fieldMissing, ThinSummary thin,
                          PlaceholderSummary placeholderXx, Map<Integer, Integer> textCountHistogram,
                          Map<String, Map<Integer, Integer>> textCountByKind) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            ObjectNode missing = out.putObject("fieldMissing");
            fieldMissing.forEach((column, count) -> missing.set(column, count.toJson()));
            out.set("thin", thin.toJson());
            out.set("placeholderXX", placeholderXx.toJson());
            out.set("textCountHistogram", histogramNode(textCountHistogram));
            ObjectNode byKind = out.putObject("textCountByKind");
            textCountByKind.forEach((kind, counts) -> byKind.set(kind, histogramNode(counts)));
            return out;
        }
    }

    /** 顶层产物（键序 = {@code summary / fieldMissing / thin / placeholder}）。 */
    public record Result(Summary summary, List<MissingRow> fieldMissing, List<ThinRow> thin,
                         List<PlaceholderRow> placeholder) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.set("summary", summary.toJson());
            ArrayNode missing = out.putArray("fieldMissing");
            fieldMissing.forEach(row -> missing.add(row.toJson()));
            ArrayNode thinArray = out.putArray("thin");
            thin.forEach(row -> thinArray.add(row.toJson()));
            ArrayNode placeholderArray = out.putArray("placeholder");
            placeholder.forEach(row -> placeholderArray.add(row.toJson()));
            return out;
        }
    }

    /** 直方图的键是<b>数字</b>⇒ 写成十进制字符串，迭代序必须是数值升序。 */
    private static ObjectNode histogramNode(Map<Integer, Integer> histogram) {
        ObjectNode node = Json.obj();
        histogram.forEach((texts, records) -> node.put(String.valueOf(texts.intValue()), records.intValue()));
        return node;
    }

    /** {@code rec.name || ''}：{@code null} 与 {@code ''} 产物相同（都是空串，不是 null）。 */
    private static String nameOrEmpty(String name) {
        return name == null || name.isEmpty() ? "" : name;
    }

    /**
     * Node 的 {@code histogram(counter)}：{@code h[n] = (h[n] || 0) + 1}，键是数字
     * ⇒ {@link TreeMap} 的升序迭代正好对上 JS 的整数样键序。
     */
    private static Map<Integer, Integer> histogram(List<IdRecord> records, ToIntFunction<IdRecord> counter) {
        TreeMap<Integer, Integer> counts = new TreeMap<>();
        for (IdRecord record : records) {
            int texts = counter.applyAsInt(record);
            counts.merge(texts, 1, Integer::sum);
        }
        return counts;
    }

    /**
     * §6.4 的可选文本检查。
     *
     * @param records {@code ds.records}（= {@code extractTexts} 的 {@code ids}）。⚠ <b>不做 null 兜底</b>：
     *                Node 侧 {@code ds.records} 是 {@code undefined} 时 {@code records.forEach} 抛
     *                {@code TypeError}，Java 这里同样让 {@code for} 抛 {@link NullPointerException}
     *                ——静默当成空表会让「数据集没建起来」这类上游故障变成一份全零的报告
     * @param config  只读 {@link VectorQaConfig#fields()}
     * @param params  只读 {@link RunParams#thinFields()} 与 {@link RunParams#minTextLength()}
     */
    public static Result textChecks(List<IdRecord> records, VectorQaConfig config, RunParams params) {
        List<IdRecord> recs = records;
        List<Field> fields = config.fields();

        // ── 字段缺失：外层是 config.fields ⇒ 行序「字段优先」 ──
        List<MissingRow> fieldMissing = new ArrayList<>();
        Map<String, MissingCount> missingSummary = new LinkedHashMap<>();
        for (Field field : fields) {
            int missing = 0;
            int missingWithContent = 0;
            for (IdRecord record : recs) {
                Map<String, Integer> counts = record.fieldCounts();
                Integer kept = counts == null ? null : counts.get(field.column());
                if (kept != null && kept != 0) {
                    continue;
                }
                missing++;
                int otherTexts = record.texts().size();
                if (otherTexts != 0) {
                    missingWithContent++;
                }
                fieldMissing.add(new MissingRow(field.column(), field.kind(), record.id(),
                        nameOrEmpty(record.name()), otherTexts));
            }
            missingSummary.put(field.column(), new MissingCount(missing, missingWithContent));
        }

        // ── 薄弱文本：单个记录内先占位词、再文本 ──
        Set<String> thinSet = new LinkedHashSet<>(params.thinFields());
        Map<String, String> kindOf = new LinkedHashMap<>();
        for (Field field : fields) {
            kindOf.put(field.column(), field.kind());
        }
        List<ThinRow> thin = new ArrayList<>();
        for (IdRecord record : recs) {
            List<Placeholder> placeholders = record.placeholders() == null ? List.of() : record.placeholders();
            for (Placeholder placeholder : placeholders) {
                String kind = kindOf.get(placeholder.column());
                thin.add(new ThinRow(record.id(), nameOrEmpty(record.name()), placeholder.column(),
                        kind == null || kind.isEmpty() ? "" : kind, placeholder.value(),
                        REASON_PLACEHOLDER, LABEL_PLACEHOLDER));
            }
            for (TextItem item : record.texts()) {
                String column = null;
                for (String candidate : item.fields()) {
                    if (thinSet.contains(candidate)) {
                        column = candidate;
                        break;
                    }
                }
                if (column == null) {
                    continue;
                }
                String name = record.name();
                if (name != null && !name.isEmpty() && item.text().equals(name)) {
                    thin.add(new ThinRow(record.id(), name, column, item.kind(), item.text(),
                            REASON_SAME_AS_NAME, LABEL_SAME_AS_NAME));
                } else if (item.text().length() < params.minTextLength()) {
                    thin.add(new ThinRow(record.id(), nameOrEmpty(name), column, item.kind(), item.text(),
                            REASON_SHORT, shortLabel(params.minTextLength())));
                }
            }
        }

        // ── XX 占位符：不带任何列过滤 ──
        List<PlaceholderRow> placeholderRows = new ArrayList<>();
        for (IdRecord record : recs) {
            for (TextItem item : record.texts()) {
                if (PLACEHOLDER_RE.matcher(item.text()).find()) {
                    placeholderRows.add(new PlaceholderRow(record.id(), nameOrEmpty(record.name()),
                            item.kind(), item.text()));
                }
            }
        }

        // ── 两张条数直方图 ──
        Map<Integer, Integer> textCountHistogram = histogram(recs, record -> record.texts().size());
        List<String> kinds = new ArrayList<>();
        for (Field field : fields) {
            if (!kinds.contains(field.kind())) {
                kinds.add(field.kind());
            }
        }
        Map<String, Map<Integer, Integer>> byKind = new LinkedHashMap<>();
        for (String kind : kinds) {
            byKind.put(kind, histogram(recs,
                    record -> (int) record.texts().stream().filter(item -> item.kinds().contains(kind)).count()));
        }

        int placeholders = 0;
        int sameAsName = 0;
        int shortRows = 0;
        for (ThinRow row : thin) {
            if (REASON_PLACEHOLDER.equals(row.reason())) {
                placeholders++;
            } else if (REASON_SAME_AS_NAME.equals(row.reason())) {
                sameAsName++;
            } else if (REASON_SHORT.equals(row.reason())) {
                shortRows++;
            }
        }
        Set<String> placeholderTexts = new LinkedHashSet<>();
        Set<String> placeholderIds = new LinkedHashSet<>();
        for (PlaceholderRow row : placeholderRows) {
            placeholderTexts.add(row.text());
            placeholderIds.add(row.id());
        }
        Summary summary = new Summary(
                JsObjectKeys.order(missingSummary),
                new ThinSummary(thin.size(), placeholders, sameAsName, shortRows,
                        params.thinFields(), params.minTextLength()),
                new PlaceholderSummary(placeholderRows.size(), placeholderTexts.size(), placeholderIds.size()),
                textCountHistogram,
                JsObjectKeys.order(byKind));
        return new Result(summary, fieldMissing, thin, placeholderRows);
    }
}
