package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.vectorqa.VectorQaDataset.Item;
import com.graphbuilder.core.vectorqa.VectorQaRunParams.RunParams;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * <b>质检判定核</b>，对应 Node {@code tools/vector-qa/checks.js} 的排序与判定那一半：
 * {@code AGGREGATES} / {@code STATUS_LABELS} / {@code nearestCombos}（:22–:23, :159–:164）、
 * {@code rankIds}（:170–:188）、{@code compareFor}（:191–:194，<b>模块私有</b>）、
 * {@code judge}（:200–:216）、{@code topList}（:285–:287）。
 *
 * <p>这一批是「留一法」每一次判定的地基：{@code runChecks}（V3b-4）对每一条查询都走
 * {@code rankIds → judge → topList} 一遍，{@code evaluate.js} 走的是同一套。
 * 所以它们的口径错一点，报告里的名次与「正确 / 误判 / 无法区分」会<b>成片</b>翻面。
 *
 * <p>七处必须逐字照抄的反直觉口径（golden 的 {@code ranking} 段 46 例逐条钉）：
 * <ul>
 *   <li><b>{@link Ranked#max()} 与 {@link Ranked#maxJ()} 在条目创建那一刻就冻住了，之后再也不更新</b>。
 *       Node 只在 {@code if (!e) { e = { id, max: s, maxJ: j, … } }} 里写一次，
 *       循环体后续只动 {@code sum / n / votes}。它们之所以等于「最高分」，
 *       <b>全靠调用方保证 {@code sorted} 已按相似度降序</b>。喂一个未降序的
 *       {@code [[2, 0.7], [0, 0.9]]}（两条都是 ID A）就会看到 {@code max = 0.7, maxJ = 2}
 *       ——Java 侧「顺手修正」成跑动最大值，这一例立刻分叉。</li>
 *   <li><b>{@code aggregate} 不认识时落到 {@code votes / aggregateK}</b>（三元链的最后一支），
 *       <b>不是</b> {@code max}；{@link #compareFor} 同样落到非 vote 支。
 *       {@link VectorQaRunParams} 保证不会发生，但函数本身的口径要钉住。</li>
 *   <li><b>ID 平票的兜底是 UTF-16 码元序</b>（{@code a.id < b.id ? -1 : …}），
 *       <b>不是</b> {@code localeCompare} 也不是 {@link java.text.Collator}：
 *       {@code 乙}(U+4E59) 排在 {@code 甲}(U+7532) <b>之前</b>，而拼音序与 collator 都会给「甲、乙」。
 *       Java 的 {@link String#compareTo} 比的正是 char 的码元值 ⇒ 逐字相同。
 *       这条兜底还<b>压过</b> {@code per} 这个 Map 的插入序（ID 唯一 ⇒ 平票必被 ID 决定），
 *       所以插入序在产物里压根不可观察——但兜底本身必须保留。</li>
 *   <li><b>{@code compareFor('vote')} 是 {@code (a.score - b.score) || (a.max - b.max)}</b>，
 *       而 JS 的 {@code ||} 对 <b>0、-0 与 NaN 都算假</b> ⇒ 三种情况都落到 {@code max} 之差。
 *       Java 侧写成 {@code byScore != 0 ? byScore : …} 是<b>错的</b>：{@code NaN != 0} 为真，
 *       会把 NaN 直接返回而不落到第二项。</li>
 *   <li><b>{@code Array.prototype.sort} 把 NaN 比较结果当 {@code +0}</b>，且排序是<b>稳定</b>的
 *       ⇒ {@code aggregateK = 0} 配 {@code topkMean} 时 score 全是 NaN，顺序保持插入序。
 *       Java 侧用 {@code List.sort}（TimSort，同样稳定）并把比较器的 NaN 显式收成 0。</li>
 *   <li><b>{@code judge} 的三分支靠 {@code c > 0} / {@code c === 0}</b>：
 *       {@code -0 === 0} 为<b>真</b> ⇒ 差值是 {@code -0} 判「无法区分」；
 *       而 {@code NaN} 两个比较都假 ⇒ 落到 <b>「误判」</b>（不是「无法区分」）。</li>
 *   <li><b>{@code topList} 的 {@code slice(0, k)} 在 {@code k} 为负时是「去掉末尾 |k| 条」</b>：
 *       {@code slice(0, -1)} 给 <b>2 条</b>而不是空表，Java 的 {@code subList} 会直接抛。</li>
 * </ul>
 *
 * <p>{@code STATUS_LABELS} 的四个中文文案由前端<b>直接渲染</b>（红线：状态机字面量），
 * 键序即插入序，改一个字报告表头就对不上。
 *
 * <p>⚠ 这一类目前只装了<b>排序与判定</b>那一半；{@code runChecks} / {@code textChecks} /
 * {@code buildPairs} 等其余部分按 {@code docs/05-vector-qa-migration-plan.md} §4.2
 * 在 V3b-2 … V3b-4 落进来。
 */
public final class VectorQaChecks {

    /**
     * 汇总方式：<b>顺序就是契约</b>——{@link VectorQaRunParams} 用 {@code includes} 校验、
     * {@link #compareFor} 用 {@code "vote"} 分支、前端下拉框按这个序渲染。
     */
    public static final List<String> AGGREGATES = List.of("max", "topkMean", "vote");

    /** 判定状态的中文文案（键序 = Node 对象字面量的插入序，前端直接渲染）。 */
    public static final Map<String, String> STATUS_LABELS;

    /** {@code judge} 的四个状态字面量（状态机红线，另见 {@code docs/02-api-contract.md} §7.5）。 */
    public static final String STATUS_CORRECT = "correct";
    public static final String STATUS_WRONG = "wrong";
    public static final String STATUS_INDISTINGUISHABLE = "indistinguishable";
    public static final String STATUS_NOT_EVALUABLE = "not_evaluable";

    /** {@code nearestCombos} 里「全部 → 全部」那条的固定 key。 */
    private static final String COMBO_ALL = "all>all";
    private static final String COMBO_ALL_LABEL = "全部 → 全部";
    private static final String COMBO_ALL_SUFFIX = ">all";
    private static final String COMBO_ALL_LABEL_SUFFIX = " → 全部";
    private static final String COMBO_SAME_LABEL_INFIX = " → 仅";

    private static final String AGGREGATE_MAX = "max";
    private static final String AGGREGATE_TOPK_MEAN = "topkMean";
    private static final String AGGREGATE_VOTE = "vote";

    static {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put(STATUS_CORRECT, "正确");
        labels.put(STATUS_WRONG, "误判");
        labels.put(STATUS_INDISTINGUISHABLE, "无法区分");
        labels.put(STATUS_NOT_EVALUABLE, "无法评测");
        STATUS_LABELS = Collections.unmodifiableMap(labels);
    }

    private VectorQaChecks() {
    }

    // ── nearestCombos ──

    /**
     * 一种最近邻统计组合：{@code { key, label, query, candidates }}。
     *
     * <p>{@code query} / {@code candidates} 为 {@code null} 表示「不限类型」。
     */
    public record Combo(String key, String label, String query, String candidates) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("key", key);
            out.put("label", label);
            out.put("query", query);
            out.put("candidates", candidates);
            return out;
        }
    }

    /**
     * {@code nearestCombos(kinds)}：全部→全部、各类型→全部、各类型→仅同类型。
     *
     * <p>⚠ {@code kinds.length > 1} 才追加第三段 ⇒ <b>一个类型时没有 {@code q>q}</b>。
     * 另外这里<b>不去重</b>：调用方（{@code runChecks}）已经去过重，
     * 传 {@code ["query", "query"]} 会得到五条、其中两条 key 相同。
     */
    public static List<Combo> nearestCombos(List<String> kinds) {
        List<Combo> combos = new ArrayList<>();
        combos.add(new Combo(COMBO_ALL, COMBO_ALL_LABEL, null, null));
        for (String kind : kinds) {
            combos.add(new Combo(kind + COMBO_ALL_SUFFIX, kind + COMBO_ALL_LABEL_SUFFIX, kind, null));
        }
        if (kinds.size() > 1) {
            for (String kind : kinds) {
                combos.add(new Combo(kind + ">" + kind, kind + COMBO_SAME_LABEL_INFIX + kind, kind, kind));
            }
        }
        return combos;
    }

    // ── rankIds ──

    /** 一条候选：{@code { j, s }}，{@code j} 是 {@link VectorQaDataset.Item} 的下标、{@code s} 是余弦。 */
    public record Scored(int j, double s) {
    }

    /**
     * 按 ID 汇总后的一条：{@code { id, score, max, maxJ }}。
     *
     * <p>⚠ {@code max} / {@code maxJ} 是<b>首次出现时冻住</b>的值，见类注释第一条。
     * {@code score} 可以是 {@code NaN}（{@code aggregateK = 0} 配 {@code topkMean}）
     * 或 {@code -0}，两者都<b>必须</b>能原样带出去 ⇒ 类型是 {@code double} 而不是 {@code Double}。
     */
    public record Ranked(String id, double score, double max, int maxJ) {

        /** API 形状：数字走 {@link Json#jsNumber}（{@code -0.0} 写 {@code 0}、非有限值折 {@code null}）。 */
        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("id", id);
            out.set("score", Json.jsNumber(score));
            out.set("max", Json.jsNumber(max));
            out.put("maxJ", maxJ);
            return out;
        }
    }

    /** {@code rankIds} 累加用的内部条目；{@code max} / {@code maxJ} 建完就不动了。 */
    private static final class Tally {

        private final String id;
        private final double max;
        private final int maxJ;
        private double sum;
        private int count;
        private int votes;

        private Tally(String id, double max, int maxJ) {
            this.id = id;
            this.max = max;
            this.maxJ = maxJ;
        }
    }

    /**
     * {@code rankIds(sorted, items, aggregate, aggregateK)}：按 ID 汇总候选得分并排序。
     *
     * @param sorted     按相似度<b>降序</b>的候选 {@code [{ j, s }]}；⚠ 不降序时
     *                   {@code max} / {@code maxJ} 就不是最高分（见类注释第一条）
     * @param items      数据集条目表，只读 {@code id}；下标越界时这里抛
     *                   {@link IndexOutOfBoundsException}（Node 是 {@code TypeError}）
     * @param aggregate  {@link #AGGREGATES} 之一；不认识的值落到 {@code votes / aggregateK}
     * @param aggregateK {@code topkMean} 的每 ID 取前 K 条、{@code vote} 的全局前 K 名；
     *                   {@code 0} 会让 {@code topkMean} 得 {@code NaN}、{@code vote} 除零
     * @return 已按「汇总分降序 → ID 码元序升序」排好的表
     */
    public static List<Ranked> rankIds(List<Scored> sorted, List<VectorQaDataset.Item> items,
                                       String aggregate, int aggregateK) {
        Map<String, Tally> per = new LinkedHashMap<>();
        int position = 0;
        for (Scored row : sorted) {
            String id = items.get(row.j()).id();
            Tally tally = per.get(id);
            if (tally == null) {
                tally = new Tally(id, row.s(), row.j());
                per.put(id, tally);
            }
            if (tally.count < aggregateK) {
                tally.sum += row.s();
                tally.count += 1;
            }
            if (position < aggregateK) {
                tally.votes += 1;
            }
            position += 1;
        }
        List<Ranked> list = new ArrayList<>(per.size());
        for (Tally tally : per.values()) {
            double score = AGGREGATE_MAX.equals(aggregate) ? tally.max
                    : AGGREGATE_TOPK_MEAN.equals(aggregate) ? tally.sum / tally.count
                    : tally.votes / (double) aggregateK;
            list.add(new Ranked(tally.id, score, tally.max, tally.maxJ));
        }
        list.sort((left, right) -> {
            double byScore = compareFor(aggregate, right, left);
            // JS 的 sort 把 NaN 比较结果当 +0；两个比较都假时收到 0 才是同一件事
            int result = byScore > 0 ? 1 : byScore < 0 ? -1 : 0;
            return result != 0 ? result : left.id().compareTo(right.id());
        });
        return list;
    }

    /**
     * {@code compareFor(aggregate)}：汇总分比较，{@code > 0} 表示 {@code left} 领先。
     *
     * <p>Node 侧这是个返回闭包的<b>模块私有</b>函数（不在 {@code module.exports} 里），
     * 这里同样保持私有；对拍经 {@link #rankIds} 与 {@link #judge} 间接拍到
     * （生成器另外把它的源码抠成 {@code compareForSource} 机械抽取串）。
     *
     * <p>⚠ vote 模式的 {@code ||} 短路对 <b>0、-0、NaN 三种都成立</b>，
     * 所以判据是 {@code byScore == 0 || isNaN(byScore)}，<b>不能</b>写成 {@code byScore != 0}。
     */
    private static double compareFor(String aggregate, Ranked left, Ranked right) {
        double byScore = left.score() - right.score();
        if (AGGREGATE_VOTE.equals(aggregate)) {
            return byScore == 0 || Double.isNaN(byScore) ? left.max() - right.max() : byScore;
        }
        return byScore;
    }

    // ── judge ──

    /**
     * 一条查询的判定：{@code { status, rank, correct, bestOther, margin }}。
     *
     * <p>⚠ 四种状态给的键<b>一样多但值不同</b>：
     * <ul>
     *   <li>{@code not_evaluable}（组内一个候选都没有）：{@code rank} / {@code correct} /
     *       {@code margin} 全 {@code null}，但 {@code bestOther} <b>照样给</b>；</li>
     *   <li>组外没有候选：{@code status} 硬编码 {@code correct}、{@code bestOther} 与
     *       {@code margin} 是 {@code null}，{@code rank} <b>有值</b>（不走三元链）；</li>
     *   <li>其余：{@code status} 由 {@code c > 0} / {@code c === 0} 三分支决定，
     *       {@code margin} 是 {@code correct.score - bestOther.score}（可能是 {@code -0} 或 {@code NaN}）。</li>
     * </ul>
     *
     * @param rank      名次，<b>1 起</b>；只数组外且严格领先 {@code correct} 的条目
     * @param margin    {@code null} = 上面前两种状态；否则是两个 score 之差
     */
    public record Verdict(String status, Integer rank, Ranked correct, Ranked bestOther, Double margin) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("status", status);
            out.set("rank", rank == null ? NullNode.getInstance()
                    : Json.jsNumber(rank.doubleValue()));
            out.set("correct", correct == null ? NullNode.getInstance()
                    : correct.toJson());
            out.set("bestOther", bestOther == null ? NullNode.getInstance()
                    : bestOther.toJson());
            out.set("margin", margin == null ? NullNode.getInstance()
                    : Json.jsNumber(margin.doubleValue()));
            return out;
        }
    }

    /**
     * {@code judge(ranked, group, aggregate)}：判定一条查询。
     *
     * @param ranked {@link #rankIds} 的产物（<b>已排序</b>）
     * @param group  正确 ID 集合（含等价 ID），来自
     *               {@link VectorQaEquivalence#groupOf}；⚠ 空集合是合法的（⇒ 恒 {@code not_evaluable}）
     */
    public static Verdict judge(List<Ranked> ranked, Set<String> group, String aggregate) {
        Ranked correct = null;
        Ranked bestOther = null;
        for (Ranked entry : ranked) {
            if (correct == null && group.contains(entry.id())) {
                correct = entry;
            }
            if (bestOther == null && !group.contains(entry.id())) {
                bestOther = entry;
            }
        }
        if (correct == null) {
            return new Verdict(STATUS_NOT_EVALUABLE, null, null, bestOther, null);
        }
        int rank = 1;
        for (Ranked entry : ranked) {
            if (!group.contains(entry.id()) && compareFor(aggregate, entry, correct) > 0) {
                rank += 1;
            }
        }
        if (bestOther == null) {
            return new Verdict(STATUS_CORRECT, rank, correct, null, null);
        }
        double compared = compareFor(aggregate, correct, bestOther);
        String status = compared > 0 ? STATUS_CORRECT
                : compared == 0 ? STATUS_INDISTINGUISHABLE : STATUS_WRONG;
        return new Verdict(status, rank, correct, bestOther, correct.score() - bestOther.score());
    }

    // ── topList ──

    /**
     * 报告里展开的一条候选：{@code { id, name, score, text }}。
     *
     * <p>{@code text} 是<b>最相似那条文本</b>（{@code items[maxJ].text}），不是该 ID 的任意一条。
     * {@code score} 已过 {@link VectorQaMaths#round4}。
     */
    public record TopEntry(String id, String name, Double score, String text) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("id", id);
            out.put("name", name);
            out.set("score", score == null ? NullNode.getInstance()
                    : Json.jsNumber(score.doubleValue()));
            out.put("text", text);
            return out;
        }
    }

    /**
     * {@code topList(ranked, k, items, names)}：取前 k 名做成报告条目。
     *
     * @param k ⚠ JS 的 {@code slice(0, k)} 语义：负数是「去掉末尾 {@code |k|} 条」
     *          （{@code k = -1} 给 {@code size - 1} 条），超过长度<b>不补也不抛</b>
     * @param names {@code id → 名称}；缺失与空名<b>产物相同</b>（都是 {@code ""}），
     *              因为 Node 是 {@code names.get(id) || ''}
     */
    public static List<TopEntry> topList(List<Ranked> ranked, int k,
                                        List<VectorQaDataset.Item> items, Map<String, String> names) {
        int to = k < 0 ? Math.max(ranked.size() + k, 0) : Math.min(k, ranked.size());
        List<TopEntry> out = new ArrayList<>();
        for (int index = 0; index < to; index += 1) {
            Ranked entry = ranked.get(index);
            String name = names.get(entry.id());
            out.add(new TopEntry(entry.id(), name == null || name.isEmpty() ? "" : name,
                    VectorQaMaths.round4(entry.score()), items.get(entry.maxJ()).text()));
        }
        return out;
    }

    // ══════════════════════════════════════════════════════════════════════
    // runChecks（checks.js:371–:668）：库内质检的十项明细
    //
    // ⚠ 这一批的产物**原样进 API 响应**（`summary` 八个键 + `details` 十一张表），
    //   所以「值」与「键序」是同一件事：每个 record 的 `toJson()` 都按 Node 对象字面量的
    //   **书写顺序**逐字排键，展开语法（`...summarizeJudged(rows, topK)`、
    //   `{column, ...r}`、`{ids, ...pairs.summary}`）一律用 `setAll` 复刻——
    //   展开的位置就是键的位置，挪一个前端表头就错位。
    // ══════════════════════════════════════════════════════════════════════

    /** 离群文本的三档分级：{@code SEVERITIES}（:47）。 */
    public static final String SEVERITY_STRONG = "strong";
    public static final String SEVERITY_MEDIUM = "medium";
    public static final String SEVERITY_MILD = "mild";

    /**
     * 三档的<b>顺序</b>就是契约：{@code summary.outliers} 里三个计数键由
     * {@code Object.fromEntries(SEVERITIES.map(...))} 生成 ⇒ 键序恒为 strong / medium / mild，
     * 与语料里哪一档先出现<b>无关</b>。
     */
    public static final List<String> SEVERITIES =
            List.of(SEVERITY_STRONG, SEVERITY_MEDIUM, SEVERITY_MILD);

    /** 三档的中文文案（{@code SEVERITY_LABELS}，:48）；前端直接渲染（红线：状态机字面量）。 */
    public static final Map<String, String> SEVERITY_LABELS;

    /** {@code summary.distribution.method} 的两个值（红线 #18 的近似降级分支）。 */
    public static final String METHOD_EXACT = "exact";
    public static final String METHOD_HISTOGRAM = "histogram-1e-4";

    static {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put(SEVERITY_STRONG, "明显");
        labels.put(SEVERITY_MEDIUM, "较明显");
        labels.put(SEVERITY_MILD, "轻微");
        SEVERITY_LABELS = Collections.unmodifiableMap(labels);
    }

    /** {@code opts} 的三个键：等价 ID 组、矩阵落盘路径、进度回调（都可以缺省）。 */
    public record Opts(List<List<String>> equivalenceGroups, java.nio.file.Path matrixFile,
                       ProgressListener onProgress) {

        /** 什么都不给的 {@code opts}（Node 的 {@code opts = {}}）。 */
        public static final Opts EMPTY = new Opts(null, null, null);
    }

    /** {@code opts.onProgress(done, total)}：主循环每处理完一个条目调一次。 */
    public interface ProgressListener {

        void onProgress(int done, int total);
    }

    /** 一个作查询的列：{@code {column, kind, idx}}（{@code idx} 是本列的条目下标，升序）。 */
    private record QueryColumn(String column, String kind, List<Integer> idx) {
    }

    /** {@code nearestCombos} 那条组合的可变计数状态（Node 是 {@code {...c, evaluated: 0, …}}）。 */
    private static final class ComboState {

        private final Combo combo;
        private int evaluated;
        private int misses;
        private int ties;
        private final Set<String> missQueryIds = new LinkedHashSet<>();
        private final Set<String> missInvolvedIds = new LinkedHashSet<>();

        private ComboState(Combo combo) {
            this.combo = combo;
        }
    }

    /**
     * 一条离群文本的<b>中间态</b>：{@code severity} / {@code severityLabel} / {@code looWrong}
     * 三个键要等整表按 {@code gap} 降序排完、并扫完留一法结果之后才补上
     * （Node 是先在字面量里放 11 个键、之后再 {@code r.severity = …} 逐个赋值 ⇒
     * 三个键<b>恒在最后</b>，且顺序是 severity → severityLabel → looWrong）。
     */
    private static final class OutlierDraft {

        private final String id;
        private final String name;
        private final String kind;
        private final String text;
        private final String bestSameText;
        private final Double bestSameScore;
        private final String bestOtherId;
        private final String bestOtherName;
        private final String bestOtherText;
        private final Double bestOtherScore;
        private final double gap;
        private String severity;
        private String severityLabel;
        private Boolean looWrong;

        private OutlierDraft(String id, String name, String kind, String text, String bestSameText,
                             Double bestSameScore, String bestOtherId, String bestOtherName,
                             String bestOtherText, Double bestOtherScore, double gap) {
            this.id = id;
            this.name = name;
            this.kind = kind;
            this.text = text;
            this.bestSameText = bestSameText;
            this.bestSameScore = bestSameScore;
            this.bestOtherId = bestOtherId;
            this.bestOtherName = bestOtherName;
            this.bestOtherText = bestOtherText;
            this.bestOtherScore = bestOtherScore;
            this.gap = gap;
        }

        private OutlierRow toRow() {
            return new OutlierRow(id, name, kind, text, bestSameText, bestSameScore, bestOtherId,
                    bestOtherName, bestOtherText, bestOtherScore, gap, severity, severityLabel,
                    looWrong);
        }
    }

    /** 重复文本的一条：{@code {text, idCount, ids, names, kinds}}。 */
    public record DuplicateRow(String text, int idCount, List<String> ids, List<String> names,
                               List<String> kinds) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("text", text);
            out.put("idCount", idCount);
            out.set("ids", stringArray(ids));
            out.set("names", stringArray(names));
            out.set("kinds", stringArray(kinds));
            return out;
        }
    }

    /** 最近邻明细的一条：14 个键，{@code gap} 是 {@code nnScore - bestSameScore}（<b>可为负</b>）。 */
    public record NearestRow(String combo, String comboLabel, String status, String id, String name,
                             String kind, String text, String bestSameText, Double bestSameScore,
                             String nnId, String nnName, String nnText, Double nnScore, Double gap) {

        /** {@code status} 的两个值（状态机红线）。 */
        public static final String STATUS_TIE = "tie";
        public static final String STATUS_MISS = "miss";

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("combo", combo);
            out.put("comboLabel", comboLabel);
            out.put("status", status);
            out.put("id", id);
            out.put("name", name);
            out.put("kind", kind);
            out.put("text", text);
            out.put("bestSameText", bestSameText);
            out.set("bestSameScore", nullableNumber(bestSameScore));
            out.put("nnId", nnId);
            out.put("nnName", nnName);
            out.put("nnText", nnText);
            out.set("nnScore", nullableNumber(nnScore));
            out.set("gap", nullableNumber(gap));
            return out;
        }
    }

    /** 离群文本的一条：11 个键 + 事后补的 3 个键（见 {@link OutlierDraft}）。 */
    public record OutlierRow(String id, String name, String kind, String text, String bestSameText,
                             Double bestSameScore, String bestOtherId, String bestOtherName,
                             String bestOtherText, Double bestOtherScore, double gap,
                             String severity, String severityLabel, Boolean looWrong) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("id", id);
            out.put("name", name);
            out.put("kind", kind);
            out.put("text", text);
            out.put("bestSameText", bestSameText);
            out.set("bestSameScore", nullableNumber(bestSameScore));
            out.put("bestOtherId", bestOtherId);
            out.put("bestOtherName", bestOtherName);
            out.put("bestOtherText", bestOtherText);
            out.set("bestOtherScore", nullableNumber(bestOtherScore));
            out.set("gap", nullableNumber(gap));
            out.put("severity", severity);
            out.put("severityLabel", severityLabel);
            out.set("looWrong", looWrong == null ? NullNode.getInstance()
                    : booleanNode(looWrong.booleanValue()));
            return out;
        }
    }

    /** 覆盖情况的一条：{@code category} 是四分类之一（{@link CoverageRow#CATEGORY_OK} 等）。 */
    public record CoverageRow(String column, String id, String name, int textCount,
                              int libraryCount, int queryCount, int looNotEvaluable,
                              String category) {

        /** 覆盖四分类（Node 的 {@code counts} 那四个键，也是前端筛选下拉的取值）。 */
        public static final String CATEGORY_NO_QUERY = "no_query";
        public static final String CATEGORY_SINGLE_QUERY = "single_query";
        public static final String CATEGORY_BELOW_MIN = "below_min";
        public static final String CATEGORY_OK = "ok";

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("column", column);
            out.put("id", id);
            out.put("name", name);
            out.put("textCount", textCount);
            out.put("libraryCount", libraryCount);
            out.put("queryCount", queryCount);
            out.put("looNotEvaluable", looNotEvaluable);
            out.put("category", category);
            return out;
        }
    }

    /** 一个查询列的覆盖汇总：6 个键，{@code belowMin} 在没设 {@code minQueries} 时是 null。 */
    public record Coverage(int ids, int noQuery, int singleQuery, Integer belowMin,
                           Integer minQueries, int notEvaluableIds) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("ids", ids);
            out.put("noQuery", noQuery);
            out.put("singleQuery", singleQuery);
            out.set("belowMin", belowMin == null ? NullNode.getInstance()
                    : Json.jsNumber(belowMin.doubleValue()));
            out.set("minQueries", minQueries == null ? NullNode.getInstance()
                    : Json.jsNumber(minQueries.doubleValue()));
            out.put("notEvaluableIds", notEvaluableIds);
            return out;
        }
    }

    /** {@code details.looById} 的一条：{@code {column, ...idHealth.rows[i]}} ⇒ column 在最前。 */
    public record LooByIdRow(String column, VectorQaPairs.IdHealthRow row) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("column", column);
            out.setAll(row.toJson());
            return out;
        }
    }

    /**
     * {@code summary.looColumns} 的一条：<b>17 个键</b>，其中 11 个来自
     * {@link VectorQaPairs.JudgedSummary} 的<b>展开</b>（位置在 {@code kind} 之后、
     * {@code equivalentCopies} 之前）。
     */
    public record LooColumn(String column, String kind, VectorQaPairs.JudgedSummary judged,
                            int equivalentCopies, VectorQaPairs.IdTiers idTiers,
                            VectorQaPairs.WrongByRank wrongByRank, Coverage coverage) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("column", column);
            out.put("kind", kind);
            out.setAll(judged.toJson());
            out.put("equivalentCopies", equivalentCopies);
            out.set("idTiers", idTiers.toJson());
            out.set("wrongByRank", wrongByRank.toJson());
            out.set("coverage", coverage.toJson());
            return out;
        }
    }

    /** {@code summary.scale}：7 个键，⚠ 数的是<b>条目</b>不是 ID（{@code ids} 除外）。 */
    public record Scale(int items, int uniqueTexts, int dim, int ids, int idsWithContent,
                        int libraryItems, int queryItems) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("items", items);
            out.put("uniqueTexts", uniqueTexts);
            out.put("dim", dim);
            out.put("ids", ids);
            out.put("idsWithContent", idsWithContent);
            out.put("libraryItems", libraryItems);
            out.put("queryItems", queryItems);
            return out;
        }
    }

    /** {@code summary.distribution.histogram}：两个 100 长度的计数数组 + 宽度与起点。 */
    public record Histogram(double binWidth, int from, int[] intra, int[] inter) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.set("binWidth", Json.jsNumber(binWidth));
            out.put("from", from);
            out.set("intra", intArray(intra));
            out.set("inter", intArray(inter));
            return out;
        }
    }

    /**
     * {@code summary.distribution}：5 个键。
     *
     * <p>⚠ {@code inter} 在近似分支<b>多一个</b> {@code approximate: true} 键
     * （精确分支的 {@code describeSorted} 没有这个键），这是前端区分两条通道的唯一凭据。
     */
    public record Distribution(VectorQaMaths.Stats intra, VectorQaMaths.Stats inter,
                               int interAboveIntraMedian, String method, Histogram histogram) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.set("intra", intra.toJson());
            out.set("inter", inter.toJson());
            out.put("interAboveIntraMedian", interAboveIntraMedian);
            out.put("method", method);
            out.set("histogram", histogram.toJson());
            return out;
        }
    }

    /** {@code summary.nearest} 的一条：8 个键，{@code rate} 在 {@code evaluated == 0} 时是 null。 */
    public record NearestSummary(String key, String label, int evaluated, int misses, int ties,
                                 Double rate, int missQueryIds, int missInvolvedIds) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("key", key);
            out.put("label", label);
            out.put("evaluated", evaluated);
            out.put("misses", misses);
            out.put("ties", ties);
            out.set("rate", nullableNumber(rate));
            out.put("missQueryIds", missQueryIds);
            out.put("missInvolvedIds", missInvolvedIds);
            return out;
        }
    }

    /** {@code summary.duplicates}：两个计数（文本数与涉及的 ID 数，后者跨文本去重）。 */
    public record DuplicatesSummary(int texts, int ids) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("texts", texts);
            out.put("ids", ids);
            return out;
        }
    }

    /**
     * {@code summary.pairs}：{@code { ids: records.length, ...pairs.summary }} ⇒
     * <b>11 个键</b>，{@code ids} 在最前（前端 {@code PairsSummary} 的 11 键就在这里补齐）。
     */
    public record PairsBlock(int ids, VectorQaPairs.PairsSummary summary) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("ids", ids);
            out.setAll(summary.toJson());
            return out;
        }
    }

    /** {@code summary.outliers}：8 个键，其中三档计数的键序来自 {@link #SEVERITIES}。 */
    public record OutliersSummary(int count, int evaluated, Map<String, Integer> severities,
                                  double strongGap, double mediumGap, int inLooWrong) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("count", count);
            out.put("evaluated", evaluated);
            for (String severity : SEVERITIES) {
                out.put(severity, severities.getOrDefault(severity, 0).intValue());
            }
            out.set("strongGap", Json.jsNumber(strongGap));
            out.set("mediumGap", Json.jsNumber(mediumGap));
            out.put("inLooWrong", inLooWrong);
            return out;
        }
    }

    /** {@code runChecks} 的 {@code summary}：<b>八个键</b>，顺序就是前端的渲染顺序。 */
    public record Summary(Scale scale, Distribution distribution, List<NearestSummary> nearest,
                          DuplicatesSummary duplicates, List<LooColumn> looColumns,
                          PairsBlock pairs, OutliersSummary outliers,
                          VectorQaTextChecks.Summary text) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.set("scale", scale.toJson());
            out.set("distribution", distribution.toJson());
            ArrayNode nearestArray = Json.arr();
            nearest.forEach(entry -> nearestArray.add(entry.toJson()));
            out.set("nearest", nearestArray);
            out.set("duplicates", duplicates.toJson());
            ArrayNode columnArray = Json.arr();
            looColumns.forEach(column -> columnArray.add(column.toJson()));
            out.set("looColumns", columnArray);
            out.set("pairs", pairs.toJson());
            out.set("outliers", outliers.toJson());
            out.set("text", text.toJson());
            return out;
        }
    }

    /** {@code runChecks} 的 {@code details}：<b>十一张表</b>，顺序就是导出下拉的顺序。 */
    public record Details(List<NearestRow> nearest, List<DuplicateRow> duplicates,
                          List<VectorQaPairs.LooRow> loo, List<LooByIdRow> looById,
                          List<VectorQaPairs.PairRow> pairs,
                          List<VectorQaPairs.SharedText> sharedTexts, List<OutlierRow> outliers,
                          List<CoverageRow> coverage,
                          List<VectorQaTextChecks.MissingRow> fieldMissing,
                          List<VectorQaTextChecks.ThinRow> thinTexts,
                          List<VectorQaTextChecks.PlaceholderRow> placeholderTexts) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            ArrayNode nearestArray = Json.arr();
            nearest.forEach(row -> nearestArray.add(row.toJson()));
            out.set("nearest", nearestArray);
            ArrayNode duplicateArray = Json.arr();
            duplicates.forEach(row -> duplicateArray.add(row.toJson()));
            out.set("duplicates", duplicateArray);
            ArrayNode looArray = Json.arr();
            loo.forEach(row -> looArray.add(row.toJson()));
            out.set("loo", looArray);
            ArrayNode looByIdArray = Json.arr();
            looById.forEach(row -> looByIdArray.add(row.toJson()));
            out.set("looById", looByIdArray);
            ArrayNode pairArray = Json.arr();
            pairs.forEach(row -> pairArray.add(row.toJson()));
            out.set("pairs", pairArray);
            ArrayNode sharedArray = Json.arr();
            sharedTexts.forEach(row -> sharedArray.add(row.toJson()));
            out.set("sharedTexts", sharedArray);
            ArrayNode outlierArray = Json.arr();
            outliers.forEach(row -> outlierArray.add(row.toJson()));
            out.set("outliers", outlierArray);
            ArrayNode coverageArray = Json.arr();
            coverage.forEach(row -> coverageArray.add(row.toJson()));
            out.set("coverage", coverageArray);
            ArrayNode missingArray = Json.arr();
            fieldMissing.forEach(row -> missingArray.add(row.toJson()));
            out.set("fieldMissing", missingArray);
            ArrayNode thinArray = Json.arr();
            thinTexts.forEach(row -> thinArray.add(row.toJson()));
            out.set("thinTexts", thinArray);
            ArrayNode placeholderArray = Json.arr();
            placeholderTexts.forEach(row -> placeholderArray.add(row.toJson()));
            out.set("placeholderTexts", placeholderArray);
            return out;
        }
    }

    /** {@code runChecks} 的产物：{@code {summary, details}} 两个键。 */
    public record Result(Summary summary, Details details) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.set("summary", summary.toJson());
            out.set("details", details.toJson());
            return out;
        }
    }

    /**
     * {@code runChecks(ds, config, params)}：执行库内质检（{@code opts} 缺省）。
     *
     * @param dataset {@link VectorQaDataset#build} 的产物
     * @param config  {@link VectorQaConfig#normalize} 的产物（只读 {@code fields}）
     * @param params  {@link VectorQaRunParams#normalizeRunParams} 的产物
     */
    public static Result runChecks(VectorQaDataset dataset, VectorQaConfig config, RunParams params) {
        return runChecks(dataset, config, params, Opts.EMPTY);
    }

    /** {@code runChecks(ds, config, params, opts)}：阈值取 {@link VectorQaMaths#EXACT_PAIR_LIMIT}。 */
    public static Result runChecks(VectorQaDataset dataset, VectorQaConfig config, RunParams params,
                                   Opts opts) {
        return runChecks(dataset, config, params, opts, VectorQaMaths.EXACT_PAIR_LIMIT);
    }

    /**
     * {@code runChecks(ds, config, params, opts)}：库内质检的十项明细（:371–:668）。
     *
     * <p>七处必须逐字照抄的反直觉口径（golden 的 {@code checks} 段 27 例逐条钉）：
     * <ul>
     *   <li><b>{@code s > intraMedian} 里 {@code intraMedian} 可能是 {@code null}</b>
     *       （同 ID 内一条两两对都没有时 {@code describeSorted([])} 的 {@code median} 是 null）。
     *       JS 的关系运算把 {@code null} 折成 <b>0</b> ⇒ 那一支实际在比 {@code s > 0}，
     *       <b>不是</b>「跳过统计」。Java 侧显式折 0，见 {@code medianForCompare}。</li>
     *   <li><b>{@code kindOf.get(column) || column}</b>：列没配 {@code kind}、或 {@code kind}
     *       是<b>空串</b>时都退回列名（JS 的 {@code ||} 对空串也算假）。</li>
     *   <li><b>{@code rate} / {@code belowMin} 的分母与开关都是「JS 真值」</b>：
     *       {@code c.evaluated ? … : null}（0 是假 ⇒ null 而不是 NaN）、
     *       {@code params.minQueries ? counts.below_min : null}（null 与 <b>0</b> 都给 null）。</li>
     *   <li><b>离群的 {@code gap} 是 {@code round4} <u>之后</u>的值</b>：分级与排序都用它，
     *       所以 0.09996 会被算成 0.1 ⇒ 落进 strong 档（先比 strongGap、再比 mediumGap，都用
     *       {@code >=}；Node 就是这么写的，不能改成区间判断）。</li>
     *   <li><b>{@code looWrong} 是三态</b>：{@code (id, text)} 在留一法里评测过 ⇒ true / false，
     *       没评测过（{@code not_evaluable}）或压根不在任何查询列 ⇒ <b>null</b>；
     *       而 {@code summary.outliers.inLooWrong} 数的是<b>严格</b> {@code === true}。
     *       key 是 {@code id + '\u0000' + text}（NUL 分隔，避免 ID 与文本拼接撞车）。</li>
     *   <li><b>两处排序的比较器都可能返回 NaN</b>（{@code b.gap - a.gap} / {@code b.s - a.s}），
     *       {@code Array.prototype.sort} 把 NaN 当 <b>0</b> 且排序稳定 ⇒ 用 {@link #jsCompare}，
     *       不能写 {@code Double.compare}（它会给 NaN 一个确定的位置）。</li>
     *   <li><b>近似分支（红线 #18）</b>：{@code interCount > exactPairLimit} 时不收集
     *       {@code interVals}，改用 1e-4 宽度的 {@link VectorQaMaths.FineHistogram}；
     *       {@code method} 翻成 {@value #METHOD_HISTOGRAM}、{@code inter} 多一个
     *       {@code approximate: true}，而 {@code histIntra} / {@code histInter} /
     *       {@code interAboveIntraMedian} <b>两个分支都要算</b>。</li>
     * </ul>
     *
     * @param exactPairLimit {@code EXACT_PAIR_LIMIT}（30M）；单独开成入参只为让对拍能跑到
     *                       近似分支（真实语料造不出三千万对），生产调用方一律走两参重载
     * @throws UncheckedIOException 矩阵落盘失败（此时 tmp 已被 {@code abort} 清掉）
     */
    public static Result runChecks(VectorQaDataset dataset, VectorQaConfig config, RunParams params,
                                   Opts opts, long exactPairLimit) {
        List<Item> items = dataset.items();
        Map<String, String> names = dataset.names();
        List<VectorQaTexts.IdRecord> records = dataset.records();
        int total = items.size();
        List<String> kinds = new ArrayList<>();
        for (VectorQaConfig.Field field : config.fields()) {
            if (!kinds.contains(field.kind())) {
                kinds.add(field.kind());
            }
        }
        Set<String> librarySet = new LinkedHashSet<>(params.libraryFields());
        Set<String> querySet = new LinkedHashSet<>(params.queryFields());
        boolean[] isLibrary = new boolean[total];
        boolean[] isQuery = new boolean[total];
        for (int index = 0; index < total; index++) {
            List<String> fields = items.get(index).fields();
            isLibrary[index] = fields.stream().anyMatch(librarySet::contains);
            isQuery[index] = fields.stream().anyMatch(querySet::contains);
        }
        // 列内留一法：每个查询字段的查询与候选都是该列的文本
        Map<String, String> kindOf = new LinkedHashMap<>();
        for (VectorQaConfig.Field field : config.fields()) {
            kindOf.put(field.column(), field.kind());
        }
        List<QueryColumn> queryColumns = new ArrayList<>();
        for (String column : params.queryFields()) {
            List<Integer> idx = new ArrayList<>();
            for (int index = 0; index < total; index++) {
                if (items.get(index).fields().contains(column)) {
                    idx.add(index);
                }
            }
            String kind = kindOf.get(column);
            queryColumns.add(new QueryColumn(column, kind == null || kind.isEmpty() ? column : kind,
                    idx));
        }
        Map<String, Set<String>> eqIndex = VectorQaEquivalence.equivalenceIndex(
                params.useEquivalence() ? opts.equivalenceGroups() : List.of());
        String aggregate = params.aggregate();
        int aggregateK = params.aggregateK();
        int topK = params.topK();

        // ── 分布：先算同 ID 内两两（量小），得到中位数后主循环里直接计数跨 ID 高于它的对数 ──
        Map<String, List<Integer>> byId = new LinkedHashMap<>();
        for (int index = 0; index < total; index++) {
            byId.computeIfAbsent(items.get(index).id(), key -> new ArrayList<>()).add(index);
        }
        int intraCount = 0;
        for (List<Integer> idxs : byId.values()) {
            intraCount += idxs.size() * (idxs.size() - 1) / 2;
        }
        double[] intraVals = new double[intraCount];
        int intraN = 0;
        for (List<Integer> idxs : byId.values()) {
            for (int a = 0; a < idxs.size(); a++) {
                for (int b = a + 1; b < idxs.size(); b++) {
                    intraVals[intraN++] = VectorQaMaths.cosineOfRows(dataset,
                            items.get(idxs.get(a)).row(), items.get(idxs.get(b)).row());
                }
            }
        }
        double[] intraSorted = VectorQaMaths.sortValues(intraVals);
        VectorQaMaths.Stats intraStats = VectorQaMaths.describeSorted(intraSorted);
        // ⚠ JS 的 `s > null` 把 null 折成 0 ⇒ 没有同 ID 对时这一句在比 `s > 0`
        double medianForCompare = intraStats.median() == null ? 0d : intraStats.median().doubleValue();
        long interCount = (long) total * (total - 1) / 2 - intraSorted.length;
        boolean exact = interCount <= exactPairLimit;
        double[] interVals = exact ? new double[(int) interCount] : null;
        VectorQaMaths.FineHistogram interFine = exact ? null : VectorQaMaths.makeFineHistogram();
        int interN = 0;
        int interAboveIntraMedian = 0;
        int[] histIntra = new int[VectorQaMaths.HIST_BINS];
        int[] histInter = new int[VectorQaMaths.HIST_BINS];
        for (double value : intraSorted) {
            histIntra[(int) VectorQaMaths.histogramIndex(value)]++;
        }

        // ── 最近邻组合 ──
        List<ComboState> combos = new ArrayList<>();
        for (Combo combo : nearestCombos(kinds)) {
            combos.add(new ComboState(combo));
        }
        List<NearestRow> nearestRows = new ArrayList<>();
        List<OutlierDraft> outlierRows = new ArrayList<>();

        // ── 留一法 ──
        List<VectorQaPairs.LooRow> looRows = new ArrayList<>();

        VectorQaMatrixWriter matrix = opts.matrixFile() == null ? null
                : VectorQaMatrixWriter.open(opts.matrixFile(), items);
        double[] rowSims = new double[dataset.m()];
        double[] simItem = new double[total];
        try {
            for (int i = 0; i < total; i++) {
                Item it = items.get(i);
                VectorQaMaths.cosineToRows(dataset, dataset.u(), it.row() * dataset.dim(), rowSims);
                for (int j = 0; j < total; j++) {
                    simItem[j] = rowSims[items.get(j).row()];
                }
                if (matrix != null) {
                    matrix.row(it, simItem);
                }

                // 分布（只取 j > i，避免重复）
                for (int j = i + 1; j < total; j++) {
                    if (items.get(j).id().equals(it.id())) {
                        continue;
                    }
                    double s = simItem[j];
                    if (exact) {
                        interVals[interN++] = s;
                    } else {
                        interFine.add(s);
                        interN++;
                    }
                    if (s > medianForCompare) {
                        interAboveIntraMedian++;
                    }
                    histInter[(int) VectorQaMaths.histogramIndex(s)]++;
                }

                // 最近邻（排除自身与其他 ID 中的相同文本）
                List<ComboState> mine = new ArrayList<>();
                for (ComboState state : combos) {
                    if (state.combo.query() == null || it.kinds().contains(state.combo.query())) {
                        mine.add(state);
                    }
                }
                if (!mine.isEmpty()) {
                    double[] bestSame = new double[mine.size()];
                    int[] bestSameJ = new int[mine.size()];
                    double[] bestOther = new double[mine.size()];
                    int[] bestOtherJ = new int[mine.size()];
                    for (int c = 0; c < mine.size(); c++) {
                        bestSame[c] = Double.NEGATIVE_INFINITY;
                        bestSameJ[c] = -1;
                        bestOther[c] = Double.NEGATIVE_INFINITY;
                        bestOtherJ[c] = -1;
                    }
                    for (int j = 0; j < total; j++) {
                        if (j == i) {
                            continue;
                        }
                        Item other = items.get(j);
                        boolean sameId = other.id().equals(it.id());
                        if (!sameId && other.text().equals(it.text())) {
                            continue;
                        }
                        double s = simItem[j];
                        for (int c = 0; c < mine.size(); c++) {
                            String candidates = mine.get(c).combo.candidates();
                            if (candidates != null && !other.kinds().contains(candidates)) {
                                continue;
                            }
                            if (sameId) {
                                if (s > bestSame[c]) {
                                    bestSame[c] = s;
                                    bestSameJ[c] = j;
                                }
                            } else if (s > bestOther[c]) {
                                bestOther[c] = s;
                                bestOtherJ[c] = j;
                            }
                        }
                    }
                    for (int k = 0; k < mine.size(); k++) {
                        ComboState state = mine.get(k);
                        if (bestSameJ[k] < 0) {
                            continue; // 本 ID 没有其他候选：不参与统计
                        }
                        state.evaluated++;
                        if (bestOtherJ[k] < 0 || bestOther[k] < bestSame[k]) {
                            continue;
                        }
                        boolean tie = bestOther[k] == bestSame[k];
                        Item sameItem = items.get(bestSameJ[k]);
                        Item nnItem = items.get(bestOtherJ[k]);
                        if (tie) {
                            state.ties++;
                        } else {
                            state.misses++;
                            state.missQueryIds.add(it.id());
                            state.missInvolvedIds.add(it.id());
                            state.missInvolvedIds.add(nnItem.id());
                        }
                        Double bestSameScore = VectorQaMaths.round4(bestSame[k]);
                        Double nnScore = VectorQaMaths.round4(bestOther[k]);
                        Double gap = VectorQaMaths.round4(bestOther[k] - bestSame[k]);
                        nearestRows.add(new NearestRow(state.combo.key(), state.combo.label(),
                                tie ? NearestRow.STATUS_TIE : NearestRow.STATUS_MISS,
                                it.id(), it.name(), it.kind(), it.text(), sameItem.text(),
                                bestSameScore, nnItem.id(), nnItem.name(), nnItem.text(), nnScore,
                                gap));
                        if (COMBO_ALL.equals(state.combo.key()) && !tie) {
                            outlierRows.add(new OutlierDraft(it.id(), it.name(), it.kind(), it.text(),
                                    sameItem.text(), bestSameScore, nnItem.id(), nnItem.name(),
                                    nnItem.text(), nnScore,
                                    gap == null ? Double.NaN : gap.doubleValue()));
                        }
                    }
                }

                // 留一法（列内）：同一条文本出现在多个查询字段时，每列各算一次。
                // 等价 ID 中与查询完全相同的文本一并留出：否则查询会命中自己在等价 ID 中的副本
                // （余弦 1）而被判对，准确率虚高
                for (QueryColumn col : queryColumns) {
                    if (!it.fields().contains(col.column())) {
                        continue;
                    }
                    Set<String> group = VectorQaEquivalence.groupOf(eqIndex, it.id());
                    List<Scored> cands = new ArrayList<>();
                    int copies = 0;
                    for (int j : col.idx()) {
                        if (j == i) {
                            continue;
                        }
                        if (items.get(j).text().equals(it.text()) && group.contains(items.get(j).id())) {
                            copies++;
                            continue;
                        }
                        cands.add(new Scored(j, simItem[j]));
                    }
                    cands.sort((left, right) -> jsCompare(right.s() - left.s()));
                    List<Ranked> ranked = rankIds(cands, items, aggregate, aggregateK);
                    Verdict verdict = judge(ranked, group, aggregate);
                    Ranked correct = verdict.correct();
                    Ranked bestOther = verdict.bestOther();
                    looRows.add(new VectorQaPairs.LooRow(col.column(), it.id(), it.name(), col.kind(),
                            it.kinds(), it.text(), verdict.status(),
                            STATUS_LABELS.get(verdict.status()), verdict.rank(),
                            correct == null ? null : correct.id(),
                            correct == null ? null : VectorQaMaths.round4(correct.score()),
                            correct == null ? null : items.get(correct.maxJ()).text(),
                            correct == null ? null : items.get(correct.maxJ()).kinds(),
                            bestOther == null ? null : bestOther.id(),
                            bestOther == null ? null : orEmpty(names.get(bestOther.id())),
                            bestOther == null ? null : VectorQaMaths.round4(bestOther.score()),
                            bestOther == null ? null : items.get(bestOther.maxJ()).text(),
                            bestOther == null ? null : items.get(bestOther.maxJ()).kinds(),
                            VectorQaMaths.round4(verdict.margin()),
                            topList(ranked, topK, items, names), copies));
                }
                if (opts.onProgress() != null) {
                    opts.onProgress().onProgress(i + 1, total);
                }
            }
            if (matrix != null) {
                matrix.close();
            }
        } catch (RuntimeException e) {
            if (matrix != null) {
                matrix.abort();
            }
            throw e;
        }

        // ── 汇总：分布 ──
        VectorQaMaths.Stats interStats = exact
                ? VectorQaMaths.describeSorted(VectorQaMaths.sortValues(interVals))
                : interFine.describe();
        Distribution distribution = new Distribution(intraStats, interStats, interAboveIntraMedian,
                exact ? METHOD_EXACT : METHOD_HISTOGRAM,
                new Histogram(VectorQaMaths.HIST_BIN, -1, histIntra, histInter));

        // ── 汇总：最近邻 ──
        List<NearestSummary> nearest = new ArrayList<>();
        for (ComboState state : combos) {
            nearest.add(new NearestSummary(state.combo.key(), state.combo.label(), state.evaluated,
                    state.misses, state.ties,
                    state.evaluated == 0 ? null : Double.valueOf((double) state.misses / state.evaluated),
                    state.missQueryIds.size(), state.missInvolvedIds.size()));
        }
        outlierRows.sort((left, right) -> jsCompare(right.gap - left.gap));
        // 离群文本按差值分级，并标出以它为查询时留一法是否也判错
        // （不在任何查询列中，或留一法无法评测，为 null）
        Set<String> looQueried = new LinkedHashSet<>();
        Set<String> looMissed = new LinkedHashSet<>();
        for (VectorQaPairs.LooRow row : looRows) {
            if (STATUS_NOT_EVALUABLE.equals(row.status())) {
                continue;
            }
            String key = row.id() + '\u0000' + row.text();
            looQueried.add(key);
            if (STATUS_WRONG.equals(row.status()) || STATUS_INDISTINGUISHABLE.equals(row.status())) {
                looMissed.add(key);
            }
        }
        int inLooWrong = 0;
        for (OutlierDraft row : outlierRows) {
            row.severity = row.gap >= params.outlierStrongGap() ? SEVERITY_STRONG
                    : row.gap >= params.outlierMediumGap() ? SEVERITY_MEDIUM : SEVERITY_MILD;
            row.severityLabel = SEVERITY_LABELS.get(row.severity);
            String key = row.id + '\u0000' + row.text;
            row.looWrong = looQueried.contains(key) ? Boolean.valueOf(looMissed.contains(key)) : null;
        }
        List<OutlierRow> outliers = new ArrayList<>();
        for (OutlierDraft row : outlierRows) {
            outliers.add(row.toRow());
        }
        for (OutlierRow row : outliers) {
            if (Boolean.TRUE.equals(row.looWrong())) {
                inLooWrong++;
            }
        }

        // ── 重复文本 ──
        Map<String, List<String>> idsByText = new LinkedHashMap<>();
        Map<String, List<String>> kindsByText = new LinkedHashMap<>();
        for (Item it : items) {
            idsByText.computeIfAbsent(it.text(), key -> new ArrayList<>());
            kindsByText.computeIfAbsent(it.text(), key -> new ArrayList<>());
            List<String> ids = idsByText.get(it.text());
            if (!ids.contains(it.id())) {
                ids.add(it.id());
            }
            List<String> textKinds = kindsByText.get(it.text());
            for (String kind : it.kinds()) {
                if (!textKinds.contains(kind)) {
                    textKinds.add(kind);
                }
            }
        }
        List<DuplicateRow> duplicateRows = new ArrayList<>();
        Set<String> dupIds = new LinkedHashSet<>();
        for (Map.Entry<String, List<String>> entry : idsByText.entrySet()) {
            List<String> ids = entry.getValue();
            if (ids.size() < 2) {
                continue;
            }
            dupIds.addAll(ids);
            List<String> rowNames = new ArrayList<>();
            for (String id : ids) {
                rowNames.add(orEmpty(names.get(id)));
            }
            duplicateRows.add(new DuplicateRow(entry.getKey(), ids.size(),
                    Collections.unmodifiableList(new ArrayList<>(ids)), rowNames,
                    Collections.unmodifiableList(new ArrayList<>(kindsByText.get(entry.getKey())))));
        }
        duplicateRows.sort((left, right) -> jsCompare(right.idCount() - left.idCount()));

        // ── 留一法汇总（每个查询字段一份）/ 按 ID / 覆盖不足 ──
        // 覆盖按查询字段统计：本列 0 条 → 本列检索不到该 ID；1 条 → 无法做列内留一法
        List<LooByIdRow> looById = new ArrayList<>();
        List<CoverageRow> coverageRows = new ArrayList<>();
        List<LooColumn> looColumns = new ArrayList<>();
        for (QueryColumn col : queryColumns) {
            List<VectorQaPairs.LooRow> rows = new ArrayList<>();
            for (VectorQaPairs.LooRow row : looRows) {
                if (row.column().equals(col.column())) {
                    rows.add(row);
                }
            }
            VectorQaPairs.IdHealth health = VectorQaPairs.idHealth(rows, names,
                    params.idLowAccuracyPct());
            for (VectorQaPairs.IdHealthRow row : health.rows()) {
                looById.add(new LooByIdRow(col.column(), row));
            }
            Map<String, Integer> inColumn = new LinkedHashMap<>();
            for (int j : col.idx()) {
                inColumn.merge(items.get(j).id(), 1, Integer::sum);
            }
            Map<String, Integer> notEvalById = new LinkedHashMap<>();
            for (VectorQaPairs.LooRow row : rows) {
                if (STATUS_NOT_EVALUABLE.equals(row.status())) {
                    notEvalById.merge(row.id(), 1, Integer::sum);
                }
            }
            Map<String, Integer> counts = new LinkedHashMap<>();
            counts.put(CoverageRow.CATEGORY_NO_QUERY, 0);
            counts.put(CoverageRow.CATEGORY_SINGLE_QUERY, 0);
            counts.put(CoverageRow.CATEGORY_BELOW_MIN, 0);
            counts.put(CoverageRow.CATEGORY_OK, 0);
            for (VectorQaTexts.IdRecord rec : records) {
                List<Integer> own = byId.getOrDefault(rec.id(), List.of());
                int queryCount = inColumn.getOrDefault(rec.id(), 0);
                String category = CoverageRow.CATEGORY_OK;
                if (queryCount == 0) {
                    category = CoverageRow.CATEGORY_NO_QUERY;
                } else if (queryCount == 1) {
                    category = CoverageRow.CATEGORY_SINGLE_QUERY;
                } else if (isTruthy(params.minQueries()) && queryCount < params.minQueries().intValue()) {
                    category = CoverageRow.CATEGORY_BELOW_MIN;
                }
                counts.merge(category, 1, Integer::sum);
                int libraryCount = 0;
                for (int j : own) {
                    if (isLibrary[j]) {
                        libraryCount++;
                    }
                }
                coverageRows.add(new CoverageRow(col.column(), rec.id(), orEmpty(rec.name()),
                        own.size(), libraryCount, queryCount,
                        notEvalById.getOrDefault(rec.id(), 0), category));
            }
            int equivalentCopies = 0;
            for (VectorQaPairs.LooRow row : rows) {
                if (row.equivalentCopies() > 0) {
                    equivalentCopies++;
                }
            }
            looColumns.add(new LooColumn(col.column(), col.kind(),
                    VectorQaPairs.summarizeJudged(rows, topK), equivalentCopies, health.tiers(),
                    VectorQaPairs.wrongByRank(rows, topK),
                    new Coverage(records.size(), counts.get(CoverageRow.CATEGORY_NO_QUERY).intValue(),
                            counts.get(CoverageRow.CATEGORY_SINGLE_QUERY).intValue(),
                            isTruthy(params.minQueries())
                                    ? Integer.valueOf(counts.get(CoverageRow.CATEGORY_BELOW_MIN).intValue())
                                    : null,
                            params.minQueries(), notEvalById.size())));
        }

        // ── 易混淆 ID 对：留一法结果（各查询字段合并）+ 参与本次运行的文本中的跨 ID 相同文本 ──
        boolean[] participating = new boolean[total];
        for (int j = 0; j < total; j++) {
            participating[j] = isLibrary[j] || isQuery[j];
        }
        VectorQaPairs.Pairs pairs = VectorQaPairs.buildPairs(looRows, items, participating, eqIndex,
                names, params);

        // ── 可选文本检查（§6.4） ──
        VectorQaTextChecks.Result text = VectorQaTextChecks.textChecks(records, config, params);

        Set<Integer> uniqueRows = new LinkedHashSet<>();
        for (Item it : items) {
            uniqueRows.add(Integer.valueOf(it.row()));
        }
        Scale scale = new Scale(total, uniqueRows.size(), dataset.dim(), records.size(), byId.size(),
                countTrue(isLibrary), countTrue(isQuery));
        Map<String, Integer> severities = new LinkedHashMap<>();
        for (String severity : SEVERITIES) {
            int matched = 0;
            for (OutlierRow row : outliers) {
                if (severity.equals(row.severity())) {
                    matched++;
                }
            }
            severities.put(severity, Integer.valueOf(matched));
        }
        Summary summary = new Summary(scale, distribution, nearest,
                new DuplicatesSummary(duplicateRows.size(), dupIds.size()), looColumns,
                new PairsBlock(records.size(), pairs.summary()),
                new OutliersSummary(outliers.size(), combos.get(0).evaluated, severities,
                        params.outlierStrongGap(), params.outlierMediumGap(), inLooWrong),
                text.summary());
        List<VectorQaPairs.LooRow> looOrdered = new ArrayList<>();
        for (QueryColumn col : queryColumns) {
            for (VectorQaPairs.LooRow row : looRows) {
                if (row.column().equals(col.column())) {
                    looOrdered.add(row);
                }
            }
        }
        return new Result(summary, new Details(nearestRows, duplicateRows, looOrdered, looById,
                pairs.rows(), pairs.sharedRows(), outliers, coverageRows, text.fieldMissing(),
                text.thin(), text.placeholder()));
    }

    /**
     * JS 的比较器语义：差值为 {@code NaN} 时 {@code Array.prototype.sort} 当 <b>0</b> 处理
     * （且排序稳定）⇒ 不能用 {@code Double.compare}（它给 NaN 一个确定位置）。
     *
     * <p>⚠ <b>包内可见</b>：{@code evaluate.js:79} 的 {@code cands.sort((a, b) => b.s - a.s)}
     * 是同一处裸减法 ⇒ 批次 V4 的 {@link VectorQaEvaluate} 复用这一份，不抄第二份
     * （抄一份就会只改一边）。
     */
    static int jsCompare(double difference) {
        return difference > 0 ? 1 : difference < 0 ? -1 : 0;
    }

    /** JS 的真值判断：{@code null} 与 {@code 0} 都是假（{@code params.minQueries ? … : null}）。 */
    private static boolean isTruthy(Integer value) {
        return value != null && value.intValue() != 0;
    }

    /** {@code names.get(id) || ''}：缺失与空名产物相同。 */
    private static String orEmpty(String value) {
        return value == null || value.isEmpty() ? "" : value;
    }

    private static int countTrue(boolean[] flags) {
        int matched = 0;
        for (boolean flag : flags) {
            if (flag) {
                matched++;
            }
        }
        return matched;
    }

    private static ArrayNode stringArray(List<String> values) {
        ArrayNode array = Json.arr();
        values.forEach(array::add);
        return array;
    }

    private static ArrayNode intArray(int[] values) {
        ArrayNode array = Json.arr();
        for (int value : values) {
            array.add(value);
        }
        return array;
    }

    private static JsonNode nullableNumber(Double value) {
        return value == null ? NullNode.getInstance() : Json.jsNumber(value.doubleValue());
    }

    private static JsonNode booleanNode(boolean value) {
        return BooleanNode.valueOf(value);
    }

}
