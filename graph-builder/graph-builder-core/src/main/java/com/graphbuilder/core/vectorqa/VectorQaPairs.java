package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.text.JsNumbers;
import com.graphbuilder.core.vectorqa.VectorQaChecks.TopEntry;
import com.graphbuilder.core.vectorqa.VectorQaDataset.Item;
import com.graphbuilder.core.vectorqa.VectorQaMaths.Stats;
import com.graphbuilder.core.vectorqa.VectorQaRunParams.RunParams;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * <b>易混淆 ID 对与判定汇总</b>，对应 Node {@code tools/vector-qa/checks.js} 的
 * {@code buildPairs}（:669–:806）与 {@code summarizeJudged} / {@code byIdAccuracy} /
 * {@code idTierOf} / {@code idTierLabel} / {@code idHealth} / {@code wrongByRank}
 * （:809–:897），加九个常量组（:29–:47）。
 *
 * <p>七个函数分两层：
 * <ul>
 *   <li>{@link #buildPairs} 把「列内留一法的判定行」与「跨 ID 相同文本」汇总成<b>不区分方向</b>的
 *       ID 对，分 must / suggest / optional 三级，每对附诊断、冲突列与最多
 *       {@value #MAX_EVIDENCE} 条证据；</li>
 *   <li>其余六个是判定行的<b>四种汇总</b>，留一法与库外评测（{@code evaluate.js}）<b>共用</b>
 *       ⇒ 入参一律收成 {@link Judged} / {@link Identified} 这两个最小接口，
 *       对应 JS 的鸭子类型（Node 侧只看 {@code status} / {@code rank} / {@code margin}
 *       三个键，`idHealth` 另看 {@code id} / {@code bestOtherId}）。</li>
 * </ul>
 *
 * <p><b>本批不需要 {@link com.graphbuilder.core.json.JsObjectKeys}</b>（与
 * {@code docs/05} §4.2 的预期不同）：H 段所有「键来自用户数据」的容器在 Node 侧都是
 * {@code Map}（{@code textIds} / {@code pairMap} / {@code evaluatedOf} / {@code conflictMap} /
 * {@code confused} / {@code pairCount}），而 {@code Map} <b>恒按插入序</b>迭代、
 * 与键是不是整数样<b>无关</b>。唯一一个 {@code Object.fromEntries} 建的普通对象是
 * {@code idHealth().tiers}，它的键来自常量 {@link #ID_TIERS} ⇒ 也是插入序。
 * 于是全部用 {@link LinkedHashMap} 就够，不需要 JS 的 own-property 序算法。
 *
 * <p>二十条必须逐字照抄的反直觉口径（golden 的 {@code pairs} 段 95 例逐条钉）：
 * <ol>
 *   <li><b>{@code SHARED_TEXT_MIN_IDS} 的门槛是 {@code >=}</b>：文本被 <b>3</b> 个以上 ID 共用才
 *       单独列进 {@code sharedRows}；恰好 <b>2</b> 个走 {@code identical} 支、<b>照样展开成 ID 对</b>
 *       （{@code identical.forEach} 会调 {@code pairOf}）。</li>
 *   <li><b>等价组的排除判据是 {@code every}</b>：{@code ids} 里<b>全部</b> ID 都在
 *       {@code groupOf(eqIndex, ids[0])} 里才跳过；只要有一个不在就照常成对。
 *       且等价组<b>不影响</b> shared / identical 的分流。</li>
 *   <li><b>{@code textIds} 对同一个 (text, id) 是后写胜</b>：{@code set(it.id, it.kinds)}
 *       直接覆盖 ⇒ 同一 ID 下同一文本出现两次时，留下的是<b>最后一次</b>的 kinds。</li>
 *   <li><b>sharedRows 的 kinds 是按 ID 插入序逐个去重合并</b>（{@code if (!kinds.includes(k)) push}），
 *       既不是排序、也不是各 ID 的 kinds 内部序拼接。</li>
 *   <li><b>{@code sharedTexts} 里的文本会让留一法行整条跳过</b>（连 {@code dir} 计数都不加），
 *       而 {@code evaluatedOf} 是在跳过<b>之前</b>建的 ⇒ 被跳过那行<b>照样计入</b> evaluated，
 *       于是 rate 的分母比「证据条数」大。</li>
 *   <li><b>{@code !r.bestOtherId} 是真值判断</b> ⇒ {@code null} 与<b>空串</b>都跳过；
 *       而 {@link #idHealth} 写的是 {@code r.bestOtherId === null}（<b>严格</b> null 判断）
 *       ⇒ 空串<b>照样计入</b> {@code confusedWith}。同一份数据、两个函数、两种判据。</li>
 *   <li><b>{@code r.text === r.bestOtherText} 的提前返回在 {@code dir} 计数之后</b> ⇒
 *       计数照加、只是不产证据 ⇒ 会出现 {@code evidenceTotal} 0 而 {@code ab.wrong} 1 的行。</li>
 *   <li><b>{@code lowMarginMax} 的判据是闭区间</b>：{@code r.margin <= lowMarginMax}。
 *       单样本时 {@code quantile} 恒等于样本本身 ⇒ 那条行<b>必然</b>落 lowMargin；
 *       {@code pairLowMarginPct} 传 0 时 {@code lowMarginMax} 是 {@code null}，整条通道关闭。</li>
 *   <li><b>{@code heavier} 是四级 {@code ||}</b>：rate → problems → lowRate → lowMargin 条数，
 *       取<b>第一个真值</b>（{@code 0} / {@code -0} / {@code NaN} 都是假值 ⇒ 继续往下）；
 *       而外层的判据是 {@code > 0} 而<b>不是</b>真值判断 ⇒ 完全对称时<b>不对调</b>，
 *       {@code aId} 仍是 {@code p.ids} 升序里的那个。</li>
 *   <li><b>{@code p.ids} 恒按 ID 升序</b>（{@code x < y ? [x,y] : [y,x]}，UTF-16 码元序）⇒
 *       {@code aId} 与 {@code bId} 的归属完全由 {@code heavier} 决定，翻面时三条证据的
 *       {@code from} 全部跟着翻。</li>
 *   <li><b>diagnosis 是五级短路链</b>：identical → indistinguishable → mutual → oneWay → lowMargin，
 *       与 tier <b>各自独立</b>（tier 看的是 rate 与 problems，diagnosis 看的是证据种类）。</li>
 *   <li><b>tier 的 must 判据里 {@code x.problems &&} 是真值前置</b>。⚠ 实测发现它在归一化后的
 *       params 下<b>可证明冗余</b>：problems 为 0 时 rate 必为 0，而 {@code pairWrongRatePct}
 *       的下界是 1 ⇒ {@code 0 >= 0.01} 本来就为假（见反向验证的 ⓒ 条目）。</li>
 *   <li><b>证据排序三级</b>：{@code EVIDENCE_TYPES.indexOf(type)} → margin（{@code null} 折成
 *       {@code -Infinity}）→ text。⚠ 两条 identical 证据的 margin 都是 null ⇒
 *       {@code -Infinity - -Infinity} 是 <b>NaN</b>（假值）⇒ 必须<b>落到第三级</b>，
 *       Java 侧不能直接 {@code Double.compare}。</li>
 *   <li><b>{@code typeLabel} 是最后一步 {@code .map} 追加的</b> ⇒ 它排在 12 个键的<b>最后</b>，
 *       不在原来的字面量里；identical 证据的 {@code column} 是 {@code null}、
 *       {@code otherScore} 是<b>硬编码的 1</b>。</li>
 *   <li><b>{@code evidence} 截断到 {@value #MAX_EVIDENCE} 条而 {@code evidenceTotal} 不截</b>，
 *       {@code ab.wrong} 也不截 ⇒ 三个数字可以互不相等。</li>
 *   <li><b>{@code conflict} 优先只数问题证据</b>（{@code type !== "lowMargin"}），
 *       一条都没有时<b>退回用全部证据</b>；kinds 用 {@code /} 连接；
 *       {@code [ka, kb]} 的取法跟着 {@code from} 翻面 ⇒ {@code a} 恒是 A 侧的类型；
 *       排序 {@code y.count - x.count} 同分时<b>保插入序</b>。</li>
 *   <li><b>行有 18 个键，{@code _sort} 被 {@code delete} 掉了</b>；{@code aPairs} / {@code bPairs}
 *       在字面量里先写成 0、排序后再赋值 ⇒ 因为是<b>已存在的键</b>，赋值<b>不改变键的位置</b>。
 *       {@code ab} / {@code ba} 只有 4 个键，内部的 7 键 {@code d[k]} 里
 *       {@code problems} / {@code rate} / {@code lowRate} <b>不进产物</b>。</li>
 *   <li><b>{@code rows.sort} 用 {@code _sort[k] !== _sort[k]}（严格不等）</b> ⇒
 *       {@code -0 !== 0} 为<b>假</b>，Java 侧必须用 {@code !=} 而<b>不是</b>
 *       {@code Double.compare}（后者认为 {@code -0.0 < 0.0}）。</li>
 *   <li><b>{@code summarizeJudged} 的 accuracy / indistinguishableRate / topkRecall 是裸除法</b>
 *       （全精度，不过 round4），而 <b>{@code byIdAccuracy} 的 accuracy 过 round4</b> ⇒
 *       同名字段两种精度。{@code margin.mean} 同理不过 round4（累加序可观测），
 *       而 {@code meanMargin} 过 round4（累加序<b>不</b>可观测）。</li>
 *   <li><b>{@code topK} 的真值判断只在 {@code byIdAccuracy} 里</b>：那边写
 *       {@code if (topK && …)} 且用 {@code ...(topK ? {topkHits} : {})} 条件展开 ⇒
 *       {@code topK} 为 0 时 {@code topkHits} 键<b>整个缺席</b>；
 *       而 {@code summarizeJudged} <b>没有</b>这个前置 ⇒ {@code topK} 0 时照样计入
 *       {@code rank <= 0} 的行。更要紧的是 {@link #idHealth} 调 {@code byIdAccuracy} 时
 *       <b>压根没传第四个参数</b>（JS 里是 {@code undefined}）⇒ 它的行<b>永远没有</b>
 *       {@code topkHits} 键，而 {@code evaluate.js} 直接调时<b>有</b>。</li>
 *   <li><b>{@code byIdAccuracy} 的状态兜底支是 indistinguishable</b>：任何没听过的状态
 *       （含 {@code evaluate.js} 的 {@code negative}）都算「无法区分」，且<b>照样计入 evaluated</b>。
 *       {@code idsOf(row)} 可以返回多个 ID ⇒ 同一行给每个 ID 各记一次，
 *       于是「各 ID 的 queries 之和」<b>大于</b>行数。</li>
 * </ol>
 *
 * <p>⚠ <b>一处前置条件</b>：{@code buildPairs} 的 conflict 段会直接对 {@code kinds} /
 * {@code otherKinds} 调 {@code join("/")} ⇒ 留一法行的 {@code bestOtherId} 非空时
 * {@code bestOtherKinds} 必须非 null。真实数据里不会出现（{@code runChecks} 的
 * {@code v.bestOther ? items[…].kinds : null} 保证同生同灭），但 {@code buildPairs} 是导出的、
 * 谁都能调 ⇒ Node 抛 {@code TypeError}，Java 侧<b>同样抛</b>（{@link NullPointerException}），
 * 不折成空串、也不跳过那一条。
 *
 * <p>⚠ {@code idTierOf} / {@code idTierLabel} 在 Node 侧<b>没有</b>进 {@code module.exports}
 * （严格说是模块私有）。Java 没有模块作用域，这里取 {@code public}：一是让 golden 能直接对拍
 * 五个分支与文案模板，二是 V3b-4 的 {@code runChecks} 之外，宿主要自己按 ID 分级时也用得上。
 * 生成器通过 {@code __private} 补丁访问 Node 侧的这两个函数。
 *
 * @see VectorQaMaths#quantile(double[], double)
 * @see VectorQaMaths#round4(Double)
 * @see VectorQaEquivalence#groupOf(Map, String)
 */
public final class VectorQaPairs {

    /** ID 对的三级。⚠ <b>顺序就是 {@code _sort[0]}</b>（{@code TIERS.indexOf(tier)}），换序会改掉排序。 */
    public static final List<String> TIERS = List.of("must", "suggest", "optional");

    public static final String TIER_MUST = "must";
    public static final String TIER_SUGGEST = "suggest";
    public static final String TIER_OPTIONAL = "optional";

    /** 三级的中文文案，键序 = {@link #TIERS}。 */
    public static final Map<String, String> TIER_LABELS;

    /** 诊断的五级，⚠ <b>键序即优先级</b>（Node 注释：每对只取第一个命中的）。 */
    public static final Map<String, Diagnosis> DIAGNOSES;

    public static final String DIAGNOSIS_IDENTICAL = "identical";
    public static final String DIAGNOSIS_INDISTINGUISHABLE = "indistinguishable";
    public static final String DIAGNOSIS_MUTUAL = "mutual";
    public static final String DIAGNOSIS_ONE_WAY = "oneWay";
    public static final String DIAGNOSIS_LOW_MARGIN = "lowMargin";

    /** 证据的展示顺序（{@code evidence.sort} 的第一关键字用 {@code indexOf}）。 */
    public static final List<String> EVIDENCE_TYPES =
            List.of(DIAGNOSIS_IDENTICAL, DIAGNOSIS_INDISTINGUISHABLE,
                    VectorQaChecks.STATUS_WRONG, DIAGNOSIS_LOW_MARGIN);

    public static final Map<String, String> EVIDENCE_LABELS;

    /** {@code evidence} 数组的截断长度（{@code evidenceTotal} 不截）。 */
    public static final int MAX_EVIDENCE = 10;

    /** 被这么多个 ID 共用的文本单独列出、不展开成 ID 对。⚠ 门槛是 {@code >=}。 */
    public static final int SHARED_TEXT_MIN_IDS = 3;

    /** 留一法按 ID 体检的五级。⚠ 与 {@link #TIERS} 是两套完全不同的分级，值一个都不重合。 */
    public static final List<String> ID_TIERS = List.of("zero", "low", "partial", "full", "none");

    public static final String ID_TIER_ZERO = "zero";
    public static final String ID_TIER_LOW = "low";
    public static final String ID_TIER_PARTIAL = "partial";
    public static final String ID_TIER_FULL = "full";
    public static final String ID_TIER_NONE = "none";

    /** 「主要被认成」的截断长度。 */
    public static final int MAX_CONFUSED_WITH = 3;

    /** {@code idTierLabel} 的模板串：{@code `准确率低于 ${lowPct}%`}。 */
    public static final String TIER_LABEL_LOW_PREFIX = "准确率低于 ";
    public static final String TIER_LABEL_LOW_SUFFIX = "%";

    private static final String FROM_A = "A";
    private static final String FROM_B = "B";

    /** {@code _sort} 的长度（五个位置）。 */
    private static final int SORT_KEYS = 5;

    static {
        Map<String, String> tierLabels = new LinkedHashMap<>();
        tierLabels.put(TIER_MUST, "必须处理");
        tierLabels.put(TIER_SUGGEST, "建议处理");
        tierLabels.put(TIER_OPTIONAL, "酌情处理");
        TIER_LABELS = Collections.unmodifiableMap(tierLabels);

        Map<String, Diagnosis> diagnoses = new LinkedHashMap<>();
        diagnoses.put(DIAGNOSIS_IDENTICAL,
                new Diagnosis("完全相同文本", "只保留在一个 ID 下或改写"));
        diagnoses.put(DIAGNOSIS_INDISTINGUISHABLE,
                new Diagnosis("无法区分", "两边得分相同：检查是否为几乎相同的说法，只保留在一个 ID 下或改写"));
        diagnoses.put(DIAGNOSIS_MUTUAL,
                new Diagnosis("双向混淆", "核对两个 ID 是否同义，同义则合并"));
        diagnoses.put(DIAGNOSIS_ONE_WAY,
                new Diagnosis("单向混淆", "查看被误判的文本：可能挂错 ID，或对方文本过宽"));
        diagnoses.put(DIAGNOSIS_LOW_MARGIN,
                new Diagnosis("区分度偏低", "补充有区分度的说法"));
        DIAGNOSES = Collections.unmodifiableMap(diagnoses);

        Map<String, String> evidenceLabels = new LinkedHashMap<>();
        evidenceLabels.put(DIAGNOSIS_IDENTICAL, "完全相同");
        evidenceLabels.put(DIAGNOSIS_INDISTINGUISHABLE, "无法区分");
        evidenceLabels.put(VectorQaChecks.STATUS_WRONG, "误判");
        evidenceLabels.put(DIAGNOSIS_LOW_MARGIN, "领先幅度偏低");
        EVIDENCE_LABELS = Collections.unmodifiableMap(evidenceLabels);
    }

    private VectorQaPairs() {
    }

    // ── 判定行的最小接口（对应 JS 的鸭子类型）──

    /**
     * 判定行的最小面：{@code summarizeJudged} / {@code byIdAccuracy} / {@code wrongByRank}
     * 只读这三个键。留一法行（{@link LooRow}）与库外评测行（{@code evaluate.js} 的
     * {@code positives}）都满足它 ⇒ 三个汇总函数在两侧<b>共用</b>。
     *
     * @return {@code rank} / {@code margin} 可以是 {@code null}（Node 侧就是 {@code null}）
     */
    public interface Judged {

        String status();

        Integer rank();

        Double margin();
    }

    /** {@link #idHealth} 另需要的两个键。 */
    public interface Identified extends Judged {

        String id();

        /** ⚠ {@link #idHealth} 用<b>严格</b> null 判断，{@link #buildPairs} 用<b>真值</b>判断。 */
        String bestOtherId();
    }

    /**
     * 列内留一法的一行，对应 {@code checks.js:496–:513} 那个 21 键对象字面量。
     *
     * <p>⚠ 键序即字面量序，{@link #toJson()} 逐字对应 {@code JSON.stringify}。
     * V3b-4 的 {@code runChecks} 直接产这个类型并把它塞进 {@code details.loo}。
     *
     * @param topk              {@code topList(ranked, topK, items, names)} 的产物
     * @param equivalentCopies  等价 ID 中与查询完全相同、被一并留出的文本条数
     */
    public record LooRow(String column, String id, String name, String kind, List<String> kinds,
                         String text, String status, String statusLabel, Integer rank,
                         String correctId, Double correctScore, String correctText,
                         List<String> correctKinds, String bestOtherId, String bestOtherName,
                         Double bestOtherScore, String bestOtherText, List<String> bestOtherKinds,
                         Double margin, List<TopEntry> topk, int equivalentCopies)
            implements Identified {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("column", column);
            out.put("id", id);
            out.put("name", name);
            out.put("kind", kind);
            out.set("kinds", stringArray(kinds));
            out.put("text", text);
            out.put("status", status);
            out.put("statusLabel", statusLabel);
            putInt(out, "rank", rank);
            out.put("correctId", correctId);
            putDouble(out, "correctScore", correctScore);
            out.put("correctText", correctText);
            out.set("correctKinds", stringArray(correctKinds));
            out.put("bestOtherId", bestOtherId);
            out.put("bestOtherName", bestOtherName);
            putDouble(out, "bestOtherScore", bestOtherScore);
            out.put("bestOtherText", bestOtherText);
            out.set("bestOtherKinds", stringArray(bestOtherKinds));
            putDouble(out, "margin", margin);
            out.set("topk", topkArray(topk));
            out.put("equivalentCopies", equivalentCopies);
            return out;
        }
    }

    private static JsonNode topkArray(List<TopEntry> entries) {
        if (entries == null) {
            return NullNode.getInstance();
        }
        ArrayNode array = Json.arr();
        entries.forEach(entry -> array.add(entry.toJson()));
        return array;
    }

    /** {@code DIAGNOSES} 的值：{@code {label, action}} 两段中文都由前端直接渲染。 */
    public record Diagnosis(String label, String action) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("label", label);
            out.put("action", action);
            return out;
        }
    }

    // ── buildPairs ──

    /** 被 {@value #SHARED_TEXT_MIN_IDS} 个以上 ID 共用的文本。 */
    public record SharedText(String text, int idCount, List<String> ids, List<String> names,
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

    /**
     * 一条证据。⚠ 12 个键里 {@code typeLabel} 是最后一步 {@code .map} 追加的，
     * 排在<b>最后</b>；identical 那条的 {@code column} 是 {@code null}、
     * {@code ownText} / {@code ownScore} / {@code margin} 都是 {@code null}、
     * {@code otherScore} 是<b>硬编码的 1</b>。
     */
    public record Evidence(String type, String column, String from, String text, List<String> kinds,
                           String ownText, Double ownScore, String otherText,
                           List<String> otherKinds, Double otherScore, Double margin,
                           String typeLabel) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("type", type);
            out.put("column", column);
            out.put("from", from);
            out.put("text", text);
            out.set("kinds", stringArray(kinds));
            out.put("ownText", ownText);
            putDouble(out, "ownScore", ownScore);
            out.put("otherText", otherText);
            out.set("otherKinds", stringArray(otherKinds));
            putDouble(out, "otherScore", otherScore);
            putDouble(out, "margin", margin);
            out.put("typeLabel", typeLabel);
            return out;
        }
    }

    /** 冲突列的一项：A 侧类型 ↔ B 侧类型的组合（kinds 用 {@code /} 连接）。 */
    public record Conflict(String a, String b, int count) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("a", a);
            out.put("b", b);
            out.put("count", count);
            return out;
        }
    }

    /**
     * 一个方向上的计数。⚠ 只有 4 个键进产物，内部的 {@code problems} / {@code rate} /
     * {@code lowRate} <b>不进</b>（只有 {@code maxRate} 以另一个键名单独出现）。
     */
    public record PairSide(int evaluated, int wrong, int indistinguishable, int lowMargin) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("evaluated", evaluated);
            out.put("wrong", wrong);
            out.put("indistinguishable", indistinguishable);
            out.put("lowMargin", lowMargin);
            return out;
        }
    }

    /**
     * 一行 ID 对。⚠ <b>18 个键</b>：Node 侧字面量里还有第 19 个 {@code _sort}，
     * 排序之后被 {@code delete} 掉 ⇒ 不在产物里；{@code aPairs} / {@code bPairs}
     * 在字面量里先写成 0、排序后再赋值 ⇒ 因为是<b>已存在的键</b>，位置不变。
     */
    public record PairRow(String tier, String tierLabel, String diagnosis, String diagnosisLabel,
                          String action, String aId, String aName, int aPairs, String bId,
                          String bName, int bPairs, PairSide ab, PairSide ba, int identical,
                          Double maxRate, List<Conflict> conflict, int evidenceTotal,
                          List<Evidence> evidence) {

        PairRow withPairs(int newAPairs, int newBPairs) {
            return new PairRow(tier, tierLabel, diagnosis, diagnosisLabel, action, aId, aName,
                    newAPairs, bId, bName, newBPairs, ab, ba, identical, maxRate, conflict,
                    evidenceTotal, evidence);
        }

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("tier", tier);
            out.put("tierLabel", tierLabel);
            out.put("diagnosis", diagnosis);
            out.put("diagnosisLabel", diagnosisLabel);
            out.put("action", action);
            out.put("aId", aId);
            out.put("aName", aName);
            out.put("aPairs", aPairs);
            out.put("bId", bId);
            out.put("bName", bName);
            out.put("bPairs", bPairs);
            out.set("ab", ab.toJson());
            out.set("ba", ba.toJson());
            out.put("identical", identical);
            putDouble(out, "maxRate", maxRate);
            ArrayNode conflictArray = Json.arr();
            conflict.forEach(entry -> conflictArray.add(entry.toJson()));
            out.set("conflict", conflictArray);
            out.put("evidenceTotal", evidenceTotal);
            ArrayNode evidenceArray = Json.arr();
            evidence.forEach(entry -> evidenceArray.add(entry.toJson()));
            out.set("evidence", evidenceArray);
            return out;
        }
    }

    /**
     * {@code buildPairs} 的汇总。⚠ {@code wrongRatePct} / {@code lowMarginPct}
     * <b>原样回显 params</b>（不做 round4），只有 {@code lowMarginMax} 过 round4。
     */
    public record PairsSummary(int total, int must, int suggest, int optional, int involvedIds,
                               int sharedTexts, int sharedTextIds, double wrongRatePct,
                               double lowMarginPct, Double lowMarginMax) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("total", total);
            out.put("must", must);
            out.put("suggest", suggest);
            out.put("optional", optional);
            out.put("involvedIds", involvedIds);
            out.put("sharedTexts", sharedTexts);
            out.put("sharedTextIds", sharedTextIds);
            putDouble(out, "wrongRatePct", wrongRatePct);
            putDouble(out, "lowMarginPct", lowMarginPct);
            putDouble(out, "lowMarginMax", lowMarginMax);
            return out;
        }
    }

    /** {@link #buildPairs} 的产物（{@code details.pairs} 直接就是它）。 */
    public record Pairs(List<PairRow> rows, List<SharedText> sharedRows, PairsSummary summary) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            ArrayNode rowArray = Json.arr();
            rows.forEach(row -> rowArray.add(row.toJson()));
            out.set("rows", rowArray);
            ArrayNode sharedArray = Json.arr();
            sharedRows.forEach(row -> sharedArray.add(row.toJson()));
            out.set("sharedRows", sharedArray);
            out.set("summary", summary.toJson());
            return out;
        }
    }

    /** {@code dir} 的三个计数下标（Node 侧是 {@code {wrong, indistinguishable, lowMargin}} 三个键）。 */
    private static final int DIR_WRONG = 0;
    private static final int DIR_INDISTINGUISHABLE = 1;
    private static final int DIR_LOW_MARGIN = 2;

    /** 一个 ID 对的累加状态。⚠ 刻意不是 record：它有可变计数，与 Node 那个对象字面量一一对应。 */
    private static final class PairState {

        private final List<String> ids;
        private final int[][] dir = new int[2][3];
        private final List<IdenticalEntry> identical = new ArrayList<>();
        private final List<RawEvidence> evidence = new ArrayList<>();

        private PairState(List<String> ids) {
            this.ids = ids;
        }

        /** Node 的 {@code p.dir[p.ids[0] === r.id ? 0 : 1][type]++}。 */
        private void add(int index, String type) {
            dir[index][slotOf(type)]++;
        }

        private static int slotOf(String type) {
            return switch (type) {
                case VectorQaChecks.STATUS_WRONG -> DIR_WRONG;
                case VectorQaChecks.STATUS_INDISTINGUISHABLE -> DIR_INDISTINGUISHABLE;
                default -> DIR_LOW_MARGIN;
            };
        }
    }

    /** 恰好 2 个 ID 共用的文本（会展开成 ID 对的 identical 证据）。 */
    private record IdenticalEntry(String text, List<String> ids, List<List<String>> kinds) {
    }

    /** 尚未翻面（{@code from} 还是 ID）的证据。 */
    private record RawEvidence(String type, String column, String fromId, String text,
                               List<String> kinds, String ownText, Double ownScore,
                               String otherText, List<String> otherKinds, Double otherScore,
                               Double margin) {
    }

    /** 一侧的 7 个统计量（只有 4 个进产物）。 */
    private record SideStats(int evaluated, int wrong, int indistinguishable, int lowMargin,
                             int problems, double rate, double lowRate) {
    }

    /** 排序期间的 (行, {@code _sort}) 二元组；{@code _sort} 排完就丢。 */
    private record Sortable(PairRow row, double[] sort) {
    }

    /**
     * {@code conflictMap} 的可变计数。
     *
     * <p>⚠ {@code count} 必须从 <b>0</b> 起：Node 是
     * {@code const c = conflictMap.get(key) || {…, count: 0}; c.count++}
     * ⇒ 新建与命中走的是<b>同一条</b>自增。若在构造器里写成 1、循环里再无条件自增，
     * 每种组合的计数就会<b>整体多 1</b>（H 段 {@code buildPairsIdenticalTwoIds} 钉的就是这一条）。
     */
    private static final class ConflictTally {

        private final String a;
        private final String b;
        private int count;

        private ConflictTally(String a, String b) {
            this.a = a;
            this.b = b;
            this.count = 0;
        }
    }

    /**
     * 易混淆 ID 对（不区分方向）与多 ID 共用文本。对应 {@code buildPairs}（:669–:806）。
     *
     * <p>三级规则（Node 的函数注释原文）：
     * <ul>
     *   <li><b>必须处理</b>：两 ID 有完全相同的文本 / 有查询无法区分 / 双向误判 /
     *       一方 ≥ {@code pairWrongRatePct}% 的查询被认成对方；</li>
     *   <li><b>建议处理</b>：其余有误判的；</li>
     *   <li><b>酌情处理</b>：没有误判，但有判对的查询第二名是对方，且领先幅度落在
     *       全部判对查询的最低 {@code pairLowMarginPct}%。</li>
     * </ul>
     *
     * @param looRows       各查询字段的留一法结果<b>合并成一张表</b>（{@code runChecks} 就是这么调的）
     * @param items         {@code ds.items}，只读 {@code id} / {@code text} / {@code kinds} 三个键
     * @param participating 与 {@code items} 等长；Node 侧是 {@code isLibrary[j] || isQuery[j]}
     * @param eqIndex       {@link VectorQaEquivalence#equivalenceIndex} 的产物
     * @param names         ID → 功能名（缺失或空串一律折成空串）
     * @param params        只读 {@code pairWrongRatePct} / {@code pairLowMarginPct} 两个键
     */
    public static Pairs buildPairs(List<LooRow> looRows, List<Item> items, boolean[] participating,
                                   Map<String, Set<String>> eqIndex, Map<String, String> names,
                                   RunParams params) {
        // 跨 ID 相同文本：text → (id → 该 ID 下这条文本所在的类型)
        Map<String, Map<String, List<String>>> textIds = new LinkedHashMap<>();
        for (int j = 0; j < items.size(); j++) {
            if (!participating[j]) {
                continue;
            }
            Item item = items.get(j);
            // ⚠ put 而不是 putIfAbsent：同一个 (text, id) 是**后写胜**
            textIds.computeIfAbsent(item.text(), key -> new LinkedHashMap<>())
                    .put(item.id(), item.kinds());
        }

        List<SharedText> sharedRows = new ArrayList<>();
        Set<String> sharedTexts = new LinkedHashSet<>();
        List<IdenticalEntry> identical = new ArrayList<>();
        for (Map.Entry<String, Map<String, List<String>>> entry : textIds.entrySet()) {
            Map<String, List<String>> kindsById = entry.getValue();
            List<String> ids = List.copyOf(kindsById.keySet());
            if (ids.size() < 2) {
                continue;
            }
            // ⚠ every：**全部** ID 都在 ids[0] 的等价组里才跳过
            Set<String> group = VectorQaEquivalence.groupOf(eqIndex, ids.get(0));
            boolean allEquivalent = true;
            for (String id : ids) {
                if (!group.contains(id)) {
                    allEquivalent = false;
                    break;
                }
            }
            if (allEquivalent) {
                continue;
            }
            if (ids.size() >= SHARED_TEXT_MIN_IDS) {
                sharedTexts.add(entry.getKey());
                List<String> kinds = new ArrayList<>();
                for (List<String> perId : kindsById.values()) {
                    for (String kind : perId) {
                        if (!kinds.contains(kind)) {
                            kinds.add(kind);
                        }
                    }
                }
                List<String> rowNames = new ArrayList<>();
                ids.forEach(id -> rowNames.add(orEmpty(names.get(id))));
                sharedRows.add(new SharedText(entry.getKey(), ids.size(), ids, rowNames, kinds));
            } else {
                List<List<String>> kindsPerId = new ArrayList<>();
                ids.forEach(id -> kindsPerId.add(kindsById.get(id)));
                identical.add(new IdenticalEntry(entry.getKey(), ids, kindsPerId));
            }
        }
        sharedRows.sort((left, right) -> {
            int byCount = jsNumCompare(right.idCount() - left.idCount());
            return byCount != 0 ? byCount : jsTextCompare(left.text(), right.text());
        });

        // 领先幅度阈值：全部判对查询（有其他 ID 候选）的领先幅度的低分位
        List<Double> margins = new ArrayList<>();
        for (LooRow row : looRows) {
            if (VectorQaChecks.STATUS_CORRECT.equals(row.status()) && row.margin() != null) {
                margins.add(row.margin());
            }
        }
        double[] correctMargins = new double[margins.size()];
        for (int i = 0; i < margins.size(); i++) {
            correctMargins[i] = margins.get(i).doubleValue();
        }
        Double lowMarginMax = params.pairLowMarginPct() > 0
                ? VectorQaMaths.quantile(VectorQaMaths.sortValues(correctMargins),
                        params.pairLowMarginPct() / 100)
                : null;

        // ⚠ evaluatedOf 在「共用文本行整条跳过」**之前**建 ⇒ 被跳过的行照样计入
        Map<String, Integer> evaluatedOf = new LinkedHashMap<>();
        for (LooRow row : looRows) {
            if (!VectorQaChecks.STATUS_NOT_EVALUABLE.equals(row.status())) {
                evaluatedOf.merge(row.id(), 1, Integer::sum);
            }
        }

        Map<List<String>, PairState> pairMap = new LinkedHashMap<>();
        for (IdenticalEntry entry : identical) {
            pairOf(pairMap, entry.ids().get(0), entry.ids().get(1)).identical.add(entry);
        }
        for (LooRow row : looRows) {
            // ⚠ 真值判断：null 与空串都跳过（与 idHealth 的 `=== null` 相反）
            if (!isTruthy(row.bestOtherId()) || sharedTexts.contains(row.text())) {
                continue;
            }
            String type = null;
            if (VectorQaChecks.STATUS_WRONG.equals(row.status())
                    || VectorQaChecks.STATUS_INDISTINGUISHABLE.equals(row.status())) {
                type = row.status();
            } else if (VectorQaChecks.STATUS_CORRECT.equals(row.status()) && lowMarginMax != null
                    && row.margin() != null && row.margin() <= lowMarginMax.doubleValue()) {
                type = DIAGNOSIS_LOW_MARGIN;
            }
            if (type == null) {
                continue;
            }
            PairState pair = pairOf(pairMap, row.id(), row.bestOtherId());
            pair.add(pair.ids.get(0).equals(row.id()) ? 0 : 1, type);
            // ⚠ 位置在计数**之后** ⇒ 计数照加、只是不产证据
            if (row.text().equals(row.bestOtherText())) {
                continue;
            }
            pair.evidence.add(new RawEvidence(type, row.column(), row.id(), row.text(), row.kinds(),
                    row.correctText(), row.correctScore(), row.bestOtherText(), row.bestOtherKinds(),
                    row.bestOtherScore(), row.margin()));
        }

        double wrongRate = params.pairWrongRatePct() / 100;
        List<Sortable> pending = new ArrayList<>();
        for (PairState pair : pairMap.values()) {
            SideStats[] stats = new SideStats[2];
            for (int k = 0; k < 2; k++) {
                int evaluated = evaluatedOf.getOrDefault(pair.ids.get(k), 0);
                int wrong = pair.dir[k][DIR_WRONG];
                int indistinguishable = pair.dir[k][DIR_INDISTINGUISHABLE];
                int lowMargin = pair.dir[k][DIR_LOW_MARGIN];
                int problems = wrong + indistinguishable;
                stats[k] = new SideStats(evaluated, wrong, indistinguishable, lowMargin, problems,
                        evaluated != 0 ? (double) problems / evaluated : 0,
                        evaluated != 0 ? (double) lowMargin / evaluated : 0);
            }
            // A 为问题更重的一方：问题比例、问题条数、领先幅度偏低的比例、条数依次比较
            double heavier = jsOr(stats[1].rate() - stats[0].rate(),
                    jsOr(stats[1].problems() - stats[0].problems(),
                            jsOr(stats[1].lowRate() - stats[0].lowRate(),
                                    stats[1].lowMargin() - stats[0].lowMargin())));
            // ⚠ 判据是 `> 0` 而不是真值判断 ⇒ 完全对称（含 -0 与 NaN）时**不对调**
            int ia = heavier > 0 ? 1 : 0;
            SideStats da = stats[ia];
            SideStats db = stats[1 - ia];
            String aId = pair.ids.get(ia);
            String bId = pair.ids.get(1 - ia);

            int indistinguishable = da.indistinguishable() + db.indistinguishable();
            boolean mutual = da.wrong() > 0 && db.wrong() > 0;
            int wrong = da.wrong() + db.wrong();
            String diagnosis = !pair.identical.isEmpty() ? DIAGNOSIS_IDENTICAL
                    : indistinguishable != 0 ? DIAGNOSIS_INDISTINGUISHABLE
                    : mutual ? DIAGNOSIS_MUTUAL
                    : wrong != 0 ? DIAGNOSIS_ONE_WAY
                    : DIAGNOSIS_LOW_MARGIN;
            String tier = TIER_OPTIONAL;
            boolean rateHit = false;
            for (SideStats side : new SideStats[] {da, db}) {
                // ⚠ `x.problems &&` 是真值前置（实测在归一化 params 下可证明冗余）
                if (side.problems() != 0 && side.rate() >= wrongRate) {
                    rateHit = true;
                    break;
                }
            }
            if (!pair.identical.isEmpty() || indistinguishable != 0 || mutual || rateHit) {
                tier = TIER_MUST;
            } else if (wrong != 0) {
                tier = TIER_SUGGEST;
            }

            // 证据统一成「A / B」视角；完全相同的文本一律从 A 侧列出，不属于某个查询列（column 为 null）
            List<Evidence> evidence = new ArrayList<>();
            for (IdenticalEntry entry : pair.identical) {
                evidence.add(new Evidence(DIAGNOSIS_IDENTICAL, null, FROM_A, entry.text(),
                        entry.kinds().get(entry.ids().indexOf(aId)), null, null, entry.text(),
                        entry.kinds().get(entry.ids().indexOf(bId)), 1d, null,
                        EVIDENCE_LABELS.get(DIAGNOSIS_IDENTICAL)));
            }
            for (RawEvidence raw : pair.evidence) {
                evidence.add(new Evidence(raw.type(), raw.column(),
                        aId.equals(raw.fromId()) ? FROM_A : FROM_B, raw.text(), raw.kinds(),
                        raw.ownText(), raw.ownScore(), raw.otherText(), raw.otherKinds(),
                        raw.otherScore(), raw.margin(), EVIDENCE_LABELS.get(raw.type())));
            }
            evidence.sort(EVIDENCE_ORDER);

            // 冲突列：有问题的证据（相同 / 无法区分 / 误判）中 A 侧类型 ↔ B 侧类型的组合，没有时看领先幅度偏低的
            List<Evidence> problemEvidence = new ArrayList<>();
            for (Evidence item : evidence) {
                if (!DIAGNOSIS_LOW_MARGIN.equals(item.type())) {
                    problemEvidence.add(item);
                }
            }
            Map<List<String>, ConflictTally> conflictMap = new LinkedHashMap<>();
            for (Evidence item : problemEvidence.isEmpty() ? evidence : problemEvidence) {
                boolean fromA = FROM_A.equals(item.from());
                // ⚠ kinds 为 null 时这里抛 NPE，对应 Node 的 TypeError（见类注释的前置条件）
                String ka = String.join("/", fromA ? item.kinds() : item.otherKinds());
                String kb = String.join("/", fromA ? item.otherKinds() : item.kinds());
                ConflictTally tally = conflictMap.computeIfAbsent(List.of(ka, kb),
                        key -> new ConflictTally(ka, kb));
                tally.count++;
            }
            List<Conflict> conflict = new ArrayList<>();
            for (ConflictTally tally : conflictMap.values()) {
                conflict.add(new Conflict(tally.a, tally.b, tally.count));
            }
            conflict.sort((left, right) -> Integer.compare(right.count(), left.count()));

            PairRow row = new PairRow(tier, TIER_LABELS.get(tier), diagnosis,
                    DIAGNOSES.get(diagnosis).label(), DIAGNOSES.get(diagnosis).action(),
                    aId, orEmpty(names.get(aId)), 0, bId, orEmpty(names.get(bId)), 0,
                    new PairSide(da.evaluated(), da.wrong(), da.indistinguishable(), da.lowMargin()),
                    new PairSide(db.evaluated(), db.wrong(), db.indistinguishable(), db.lowMargin()),
                    pair.identical.size(), VectorQaMaths.round4(da.rate()), conflict,
                    evidence.size(),
                    List.copyOf(evidence.subList(0, Math.min(MAX_EVIDENCE, evidence.size()))));
            pending.add(new Sortable(row, new double[] {
                    TIERS.indexOf(tier),
                    -da.rate(),
                    -(double) (pair.identical.size() + da.problems() + db.problems()),
                    -da.lowRate(),
                    -(double) (da.lowMargin() + db.lowMargin()),
            }));
        }
        pending.sort(ROW_ORDER);

        List<PairRow> rows = new ArrayList<>();
        pending.forEach(entry -> rows.add(entry.row()));
        Map<String, Integer> pairCount = new LinkedHashMap<>();
        for (PairRow row : rows) {
            pairCount.merge(row.aId(), 1, Integer::sum);
            pairCount.merge(row.bId(), 1, Integer::sum);
        }
        List<PairRow> filled = new ArrayList<>();
        for (PairRow row : rows) {
            filled.add(row.withPairs(pairCount.get(row.aId()), pairCount.get(row.bId())));
        }

        Set<String> sharedIds = new LinkedHashSet<>();
        sharedRows.forEach(row -> sharedIds.addAll(row.ids()));
        Set<String> involved = new LinkedHashSet<>(pairCount.keySet());
        involved.addAll(sharedIds);
        int must = 0;
        int suggest = 0;
        int optional = 0;
        for (PairRow row : filled) {
            if (TIER_MUST.equals(row.tier())) {
                must++;
            } else if (TIER_SUGGEST.equals(row.tier())) {
                suggest++;
            } else if (TIER_OPTIONAL.equals(row.tier())) {
                optional++;
            }
        }
        return new Pairs(filled, sharedRows, new PairsSummary(filled.size(), must, suggest, optional,
                involved.size(), sharedRows.size(), sharedIds.size(), params.pairWrongRatePct(),
                params.pairLowMarginPct(), VectorQaMaths.round4(lowMarginMax)));
    }

    /**
     * {@code pairOf(x, y)}：key 是<b>升序</b>的 ID 二元组。
     *
     * <p>Node 用 {@code JSON.stringify([x, y])} 当 key；Java 用 {@code List.of(x, y)}——
     * 两者对「两个字符串」都是<b>单射</b>，于是分组结果逐条相同，而不必真的去序列化。
     * {@code x < y} 是 UTF-16 码元序 ⇒ 对应 {@link String#compareTo}（与 V3b-1 的
     * 「ID 平票兜底用码元序」同一口径）。
     */
    private static PairState pairOf(Map<List<String>, PairState> pairMap, String x, String y) {
        List<String> ids = x.compareTo(y) < 0 ? List.of(x, y) : List.of(y, x);
        return pairMap.computeIfAbsent(ids, PairState::new);
    }

    /** 证据排序：类型序 → margin（null 折成 -Infinity）→ text。 */
    private static final Comparator<Evidence> EVIDENCE_ORDER = (left, right) -> {
        int byType = jsNumCompare(EVIDENCE_TYPES.indexOf(left.type())
                - EVIDENCE_TYPES.indexOf(right.type()));
        if (byType != 0) {
            return byType;
        }
        double x = left.margin() == null ? Double.NEGATIVE_INFINITY : left.margin();
        double y = right.margin() == null ? Double.NEGATIVE_INFINITY : right.margin();
        int byMargin = jsNumCompare(x - y);
        return byMargin != 0 ? byMargin : jsTextCompare(left.text(), right.text());
    };

    /**
     * 行排序：{@code _sort} 的五个位置 → aId → bId。
     *
     * <p>⚠ Node 写的是 {@code if (x._sort[k] !== y._sort[k]) return x._sort[k] - y._sort[k];}——
     * 用<b>严格不等</b>做门槛、返回<b>裸差值</b>。于是 {@code -0 !== 0} 为<b>假</b>（当相等处理），
     * 而 {@code NaN !== NaN} 为<b>真</b>（会返回 NaN，V8 当 0 处理并<b>立即返回</b>、不再看后面的位置）。
     * Java 侧必须用 {@code !=} 而不是 {@link Double#compare}（后者认为 {@code -0.0 < 0.0}）。
     */
    private static final Comparator<Sortable> ROW_ORDER = (left, right) -> {
        for (int k = 0; k < SORT_KEYS; k++) {
            if (left.sort()[k] != right.sort()[k]) {
                double diff = left.sort()[k] - right.sort()[k];
                if (Double.isNaN(diff)) {
                    return 0;
                }
                return diff < 0 ? -1 : 1;
            }
        }
        int byA = jsTextCompare(left.row().aId(), right.row().aId());
        return byA != 0 ? byA : jsTextCompare(left.row().bId(), right.row().bId());
    };

    // ── summarizeJudged / wrongByRank / byIdAccuracy ──

    /**
     * {@code summarizeJudged(rows, topK)} 的产物（11 个键）。
     *
     * <p>⚠ {@code accuracy} / {@code indistinguishableRate} / {@code topkRecall} 是<b>裸除法</b>、
     * <b>不过 round4</b>（与 {@link IdAccuracy#accuracy()} 正好相反）；
     * {@code margin} 是 {@link VectorQaMaths#describeValues} 的原生产物，
     * 它的 {@code mean} 同样不过 round4 ⇒ 累加序<b>可观测</b>。
     */
    public record JudgedSummary(int queries, int evaluated, int notEvaluable, int correct,
                                int wrong, int indistinguishable, Double accuracy,
                                Double indistinguishableRate, int topK, Double topkRecall,
                                Stats margin) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("queries", queries);
            out.put("evaluated", evaluated);
            out.put("notEvaluable", notEvaluable);
            out.put("correct", correct);
            out.put("wrong", wrong);
            out.put("indistinguishable", indistinguishable);
            putDouble(out, "accuracy", accuracy);
            putDouble(out, "indistinguishableRate", indistinguishableRate);
            out.put("topK", topK);
            putDouble(out, "topkRecall", topkRecall);
            out.set("margin", margin.toJson());
            return out;
        }
    }

    /**
     * 判定结果汇总（留一法与库外评测共用）。对应 {@code summarizeJudged}（:809–:829）。
     *
     * @param topK ⚠ 这里的命中判据是 {@code rank !== null && rank <= topK}，<b>没有</b>
     *             {@code topK &&} 前置 ⇒ {@code topK} 为 0 时 {@code rank <= 0} 的行照样计入
     *             （与 {@link #byIdAccuracy} 相反）
     */
    public static JudgedSummary summarizeJudged(List<? extends Judged> rows, int topK) {
        int evaluated = 0;
        int notEvaluable = 0;
        int correct = 0;
        int wrong = 0;
        int indistinguishable = 0;
        int topkHits = 0;
        List<Double> margins = new ArrayList<>();
        for (Judged row : rows) {
            String status = row.status();
            if (VectorQaChecks.STATUS_NOT_EVALUABLE.equals(status)) {
                notEvaluable++;
                continue;
            }
            evaluated++;
            if (VectorQaChecks.STATUS_CORRECT.equals(status)) {
                correct++;
            } else if (VectorQaChecks.STATUS_WRONG.equals(status)) {
                wrong++;
            } else if (VectorQaChecks.STATUS_INDISTINGUISHABLE.equals(status)) {
                indistinguishable++;
            }
            if (row.margin() != null) {
                margins.add(row.margin());
            }
            if (row.rank() != null && row.rank() <= topK) {
                topkHits++;
            }
        }
        double[] marginArray = new double[margins.size()];
        for (int i = 0; i < margins.size(); i++) {
            marginArray[i] = margins.get(i).doubleValue();
        }
        return new JudgedSummary(rows.size(), evaluated, notEvaluable, correct, wrong,
                indistinguishable,
                evaluated != 0 ? (double) correct / evaluated : null,
                evaluated != 0 ? (double) indistinguishable / evaluated : null,
                topK,
                evaluated != 0 ? (double) topkHits / evaluated : null,
                VectorQaMaths.describeValues(marginArray));
    }

    /**
     * 误判的正确 ID 排第几：第 2 名 / 第 3～k 名 / k 名以外。对应 {@code wrongByRank}（:890–:897）。
     *
     * <p>⚠ {@code beyondTopK} 的门槛是 {@code rank > Math.max(2, topK)} ⇒ {@code topK} 为 1 时
     * 仍是 {@code > 2}，而 {@code withinTopK} 要求 {@code rank >= 3 && rank <= topK} ⇒ 恒为 0。
     * 三个桶在 {@code topK >= 2} 时不重不漏（rank 1 的误判三个桶都不进）。
     */
    public static WrongByRank wrongByRank(List<? extends Judged> rows, int topK) {
        int second = 0;
        int withinTopK = 0;
        int beyondTopK = 0;
        int floor = Math.max(2, topK);
        for (Judged row : rows) {
            if (!VectorQaChecks.STATUS_WRONG.equals(row.status()) || row.rank() == null) {
                continue;
            }
            int rank = row.rank().intValue();
            if (rank == 2) {
                second++;
            }
            if (rank >= 3 && rank <= topK) {
                withinTopK++;
            }
            if (rank > floor) {
                beyondTopK++;
            }
        }
        return new WrongByRank(second, withinTopK, beyondTopK);
    }

    /** {@link #wrongByRank} 的产物（三个键）。 */
    public record WrongByRank(int second, int withinTopK, int beyondTopK) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("second", second);
            out.put("withinTopK", withinTopK);
            out.put("beyondTopK", beyondTopK);
            return out;
        }
    }

    /**
     * 按 ID 准确率的一行（10 或 11 个键）。
     *
     * <p>⚠ {@code topkHits} 用 {@code null} 表示<b>键缺席</b>（Node 侧是
     * {@code ...(topK ? { topkHits } : {})} 条件展开），而它在键序里<b>夹在中间</b>
     * （accuracy 之后、meanMargin 之前），不是追加在最后。
     *
     * <p>⚠ {@code accuracy} 与 {@code meanMargin} 都过 {@link VectorQaMaths#round4}
     * （与 {@link JudgedSummary#accuracy()} 的全精度<b>不一样</b>）。
     */
    public record IdAccuracy(String id, String name, int queries, int evaluated, int correct,
                             int wrong, int indistinguishable, int notEvaluable, Double accuracy,
                             Integer topkHits, Double meanMargin) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("id", id);
            out.put("name", name);
            out.put("queries", queries);
            out.put("evaluated", evaluated);
            out.put("correct", correct);
            out.put("wrong", wrong);
            out.put("indistinguishable", indistinguishable);
            out.put("notEvaluable", notEvaluable);
            putDouble(out, "accuracy", accuracy);
            if (topkHits != null) {
                out.put("topkHits", topkHits.intValue());
            }
            putDouble(out, "meanMargin", meanMargin);
            return out;
        }
    }

    /** {@link #byIdAccuracy} 的累加器。 */
    private static final class Tally {

        private final String id;
        private final String name;
        private int queries;
        private int evaluated;
        private int correct;
        private int wrong;
        private int indistinguishable;
        private int notEvaluable;
        private int topkHits;
        private double marginSum;
        private int marginN;

        private Tally(String id, String name) {
            this.id = id;
            this.name = name;
        }
    }

    /**
     * 按 ID 准确率。对应 {@code byIdAccuracy}（:831–:851）。
     *
     * @param idsOf 给出该行归属的 ID（库外评测可能有多个期望 ID ⇒ 同一行给每个 ID 各记一次，
     *              于是「各 ID 的 queries 之和」<b>大于</b>行数）
     * @param topK  ⚠ <b>真值判断</b>：为 0 时 {@code topkHits} 键整个缺席、也不再累加
     *              （{@link #summarizeJudged} 没有这个前置）
     */
    public static <T extends Judged> List<IdAccuracy> byIdAccuracy(List<T> rows,
                                                                   Map<String, String> names,
                                                                   Function<T, List<String>> idsOf,
                                                                   int topK) {
        Map<String, Tally> map = new LinkedHashMap<>();
        for (T row : rows) {
            for (String id : idsOf.apply(row)) {
                Tally tally = map.computeIfAbsent(id,
                        key -> new Tally(key, orEmpty(names.get(key))));
                tally.queries++;
                if (VectorQaChecks.STATUS_NOT_EVALUABLE.equals(row.status())) {
                    // ⚠ Node 的 `return` 在 forEach 回调里 ⇒ 只跳过**这一个 ID** 的剩余累加
                    tally.notEvaluable++;
                    continue;
                }
                tally.evaluated++;
                if (VectorQaChecks.STATUS_CORRECT.equals(row.status())) {
                    tally.correct++;
                } else if (VectorQaChecks.STATUS_WRONG.equals(row.status())) {
                    tally.wrong++;
                } else {
                    // ⚠ 兜底支：任何没听过的状态（含 evaluate 的 `negative`）都算无法区分
                    tally.indistinguishable++;
                }
                if (topK != 0 && row.rank() != null && row.rank() <= topK) {
                    tally.topkHits++;
                }
                if (row.margin() != null) {
                    tally.marginSum += row.margin().doubleValue();
                    tally.marginN++;
                }
            }
        }
        List<IdAccuracy> out = new ArrayList<>();
        for (Tally tally : map.values()) {
            out.add(new IdAccuracy(tally.id, tally.name, tally.queries, tally.evaluated,
                    tally.correct, tally.wrong, tally.indistinguishable, tally.notEvaluable,
                    tally.evaluated != 0
                            ? VectorQaMaths.round4((double) tally.correct / tally.evaluated) : null,
                    topK != 0 ? tally.topkHits : null,
                    tally.marginN != 0 ? VectorQaMaths.round4(tally.marginSum / tally.marginN)
                            : null));
        }
        out.sort(BY_ID_ORDER);
        return out;
    }

    /**
     * 排序三级：null 的 accuracy 排最后（<b>布尔相减</b>）→ accuracy 升序 → ID 升序。
     *
     * <p>⚠ 两个 accuracy 都是 null 时 {@code null - null} 在 JS 里是 <b>0</b>（不是 NaN）⇒
     * 落到 ID 比较；而 ID 比较<b>永不返回 0</b>（{@code a.id < b.id ? -1 : 1}）。
     */
    private static final Comparator<IdAccuracy> BY_ID_ORDER = (left, right) -> {
        int byNull = boolToInt(left.accuracy() == null) - boolToInt(right.accuracy() == null);
        if (byNull != 0) {
            return byNull;
        }
        int byAccuracy = jsNumCompare(orZero(left.accuracy()) - orZero(right.accuracy()));
        return byAccuracy != 0 ? byAccuracy
                : left.id().compareTo(right.id()) < 0 ? -1 : 1;
    };

    // ── idTierOf / idTierLabel / idHealth ──

    /**
     * 留一法按 ID 体检的分级：<b>按计数判断，不用四舍五入后的准确率</b>（Node 注释原文）。
     * 对应 {@code idTierOf}（:853–:858）。
     *
     * <p>⚠ 四个判据的<b>先后顺序</b>是契约：先看 {@code evaluated}（0 → none）、
     * 再看 {@code correct}（0 → zero）、再看是否全对（→ full），最后才比比例
     * （<b>严格</b> {@code <}，恰好等于阈值落 partial）。
     *
     * <p>⚠ Node 侧<b>没有</b>把这两个函数放进 {@code module.exports}；Java 取 public 的理由见类注释。
     */
    public static String idTierOf(IdAccuracy row, double lowPct) {
        if (row.evaluated() == 0) {
            return ID_TIER_NONE;
        }
        if (row.correct() == 0) {
            return ID_TIER_ZERO;
        }
        if (row.correct() == row.evaluated()) {
            return ID_TIER_FULL;
        }
        return (double) row.correct() / row.evaluated() < lowPct / 100 ? ID_TIER_LOW : ID_TIER_PARTIAL;
    }

    /**
     * 分级的中文文案。对应 {@code idTierLabel}（:860–:862）。
     *
     * <p>⚠ {@code low} 是<b>模板串</b> {@code `准确率低于 ${lowPct}%`}，内插走 <b>JS 的数字转字符串</b>
     * （{@code 50.0} → {@code "50"}、{@code 12.5} → {@code "12.5"}、{@code 1e21} → {@code "1e+21"}）
     * ⇒ 必须用 {@link JsNumbers#toString}，不能用 {@link Double#toString}。
     *
     * @return 五个合法 tier 之外的值返回 {@code null}（Node 侧是对象取不到的键 ⇒ {@code undefined}，
     *         {@code JSON.stringify} 会把它整键丢掉；本函数不会走到那一支）
     */
    public static String idTierLabel(String tier, double lowPct) {
        return switch (tier) {
            case ID_TIER_ZERO -> "全错";
            case ID_TIER_LOW -> TIER_LABEL_LOW_PREFIX + JsNumbers.toString(lowPct) + TIER_LABEL_LOW_SUFFIX;
            case ID_TIER_PARTIAL -> "部分错";
            case ID_TIER_FULL -> "全对";
            default -> ID_TIER_NONE.equals(tier) ? "无法评测" : null;
        };
    }

    /** 「主要被认成」的一项。 */
    public record ConfusedWith(String id, String name, int count) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("id", id);
            out.put("name", name);
            out.put("count", count);
            return out;
        }
    }

    /**
     * 一个 ID 的体检行：{@code {...r, tier, tierLabel, confusedWith}} ⇒
     * {@link IdAccuracy} 的 10 个键（<b>无</b> {@code topkHits}）+ tier 三件套追加在最后。
     */
    public record IdHealthRow(IdAccuracy base, String tier, String tierLabel,
                              List<ConfusedWith> confusedWith) {

        public String id() {
            return base.id();
        }

        public Double accuracy() {
            return base.accuracy();
        }

        public Double meanMargin() {
            return base.meanMargin();
        }

        public ObjectNode toJson() {
            ObjectNode out = base.toJson();
            out.put("tier", tier);
            out.put("tierLabel", tierLabel);
            ArrayNode array = Json.arr();
            confusedWith.forEach(entry -> array.add(entry.toJson()));
            out.set("confusedWith", array);
            return out;
        }
    }

    /**
     * {@code idHealth().tiers}：五个计数 + {@code lowAccuracyPct}。
     *
     * <p>⚠ 键序是 {@link #ID_TIERS} 的顺序（Node 侧是
     * {@code Object.fromEntries(ID_TIERS.map(...))}）而<b>不是</b>「出现顺序」，
     * {@code lowAccuracyPct} 由 {@code {...tiers, lowAccuracyPct}} 追加在<b>最后</b>。
     */
    public record IdTiers(Map<String, Integer> counts, double lowAccuracyPct) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            for (String tier : ID_TIERS) {
                out.put(tier, counts.getOrDefault(tier, 0).intValue());
            }
            out.set("lowAccuracyPct", Json.jsNumber(lowAccuracyPct));
            return out;
        }
    }

    /** {@link #idHealth} 的产物（两个键：rows / tiers）。 */
    public record IdHealth(List<IdHealthRow> rows, IdTiers tiers) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            ArrayNode array = Json.arr();
            rows.forEach(row -> array.add(row.toJson()));
            out.set("rows", array);
            out.set("tiers", tiers.toJson());
            return out;
        }
    }

    /**
     * 一个查询列的留一法按 ID 体检：在 {@link #byIdAccuracy} 基础上加分级与
     * 「主要被认成」（误判 / 无法区分时排第一的其他 ID，取前 {@value #MAX_CONFUSED_WITH} 个），
     * 按准确率、平均领先幅度从低到高排列（问题最重的在前）。对应 {@code idHealth}（:868–:887）。
     *
     * <p>⚠ 调 {@link #byIdAccuracy} 时<b>不传 topK</b>（Node 侧就是少一个实参 ⇒
     * {@code undefined}）⇒ 产物里<b>永远没有</b> {@code topkHits} 键，
     * 而 {@code evaluate.js} 直接调 {@code byIdAccuracy} 时<b>有</b>。Java 侧用 {@code 0}
     * 表示这个「假值 topK」。
     *
     * @param lowPct {@code params.idLowAccuracyPct}
     */
    public static IdHealth idHealth(List<? extends Identified> rows, Map<String, String> names,
                                    double lowPct) {
        Map<String, Map<String, Integer>> confused = new LinkedHashMap<>();
        for (Identified row : rows) {
            // ⚠ `bestOtherId === null` 是**严格** null 判断：空串照样计入（与 buildPairs 相反）
            boolean problematic = VectorQaChecks.STATUS_WRONG.equals(row.status())
                    || VectorQaChecks.STATUS_INDISTINGUISHABLE.equals(row.status());
            if (!problematic || row.bestOtherId() == null) {
                continue;
            }
            confused.computeIfAbsent(row.id(), key -> new LinkedHashMap<>())
                    .merge(row.bestOtherId(), 1, Integer::sum);
        }
        List<Identified> identified = new ArrayList<>(rows);
        List<IdHealthRow> out = new ArrayList<>();
        for (IdAccuracy row : byIdAccuracy(identified, names, row -> List.of(row.id()), 0)) {
            String tier = idTierOf(row, lowPct);
            List<Map.Entry<String, Integer>> entries =
                    new ArrayList<>(confused.getOrDefault(row.id(), Map.of()).entrySet());
            entries.sort((left, right) -> {
                int byCount = jsNumCompare(right.getValue() - left.getValue());
                // ⚠ 平票的兜底是 ID 升序，且**永不返回 0**
                return byCount != 0 ? byCount : left.getKey().compareTo(right.getKey()) < 0 ? -1 : 1;
            });
            List<ConfusedWith> confusedWith = new ArrayList<>();
            for (Map.Entry<String, Integer> entry : entries.subList(0,
                    Math.min(MAX_CONFUSED_WITH, entries.size()))) {
                confusedWith.add(new ConfusedWith(entry.getKey(),
                        orEmpty(names.get(entry.getKey())), entry.getValue().intValue()));
            }
            out.add(new IdHealthRow(row, tier, idTierLabel(tier, lowPct), confusedWith));
        }
        out.sort(HEALTH_ORDER);
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String tier : ID_TIERS) {
            int total = 0;
            for (IdHealthRow row : out) {
                if (tier.equals(row.tier())) {
                    total++;
                }
            }
            counts.put(tier, total);
        }
        return new IdHealth(out, new IdTiers(counts, lowPct));
    }

    /**
     * 排序三级：{@code nullLast(accuracy)} → {@code nullLast(meanMargin)} → ID 升序。
     *
     * <p>⚠ {@code nullLast(a, b) = (a === null) - (b === null) || (a === null ? 0 : a - b)}：
     * 两个都 null 时返回 <b>0</b>（不是 NaN）⇒ 落到下一级。
     */
    private static final Comparator<IdHealthRow> HEALTH_ORDER = (left, right) -> {
        int byAccuracy = nullLast(left.accuracy(), right.accuracy());
        if (byAccuracy != 0) {
            return byAccuracy;
        }
        int byMargin = nullLast(left.meanMargin(), right.meanMargin());
        return byMargin != 0 ? byMargin : left.id().compareTo(right.id()) < 0 ? -1 : 1;
    };

    // ── JS 语义缝 ──

    /** {@code (a === null) - (b === null) || (a === null ? 0 : a - b)}。 */
    private static int nullLast(Double a, Double b) {
        int byNull = boolToInt(a == null) - boolToInt(b == null);
        if (byNull != 0) {
            return byNull;
        }
        return a == null ? 0 : jsNumCompare(a.doubleValue() - b.doubleValue());
    }

    /**
     * JS 的 {@code a || b}（数值版）：{@code a} 是<b>真值</b>就返回它，否则返回 {@code b}。
     * 数值的假值是 {@code +0} / {@code -0} / {@code NaN} 三个。
     */
    private static double jsOr(double a, double b) {
        return isTruthy(a) ? a : b;
    }

    /** JS 的数值真值判断：{@code NaN} 与 {@code ±0} 都是假值。 */
    private static boolean isTruthy(double value) {
        return !Double.isNaN(value) && value != 0.0d;
    }

    /**
     * JS 里「返回一个数值给比较器」的口径：取<b>符号</b>，而 {@code NaN} 与 {@code ±0} 都当 0。
     *
     * <p>⚠ 不能用 {@link Double#compare}：它认为 {@code -0.0 < 0.0}，而 JS 的
     * {@code -0 - 0} 是 {@code 0}；它对两个 {@code -Infinity} 返回 0 是对的，
     * 但对 {@code -Infinity - -Infinity} JS 得到的是 {@code NaN}（假值 ⇒ 落到下一级），
     * 这里的 {@code NaN} 判断就是为这一处。
     */
    private static int jsNumCompare(double diff) {
        if (Double.isNaN(diff) || diff == 0.0d) {
            return 0;
        }
        return diff < 0 ? -1 : 1;
    }

    /** {@code a < b ? -1 : a > b ? 1 : 0}（UTF-16 码元序）。 */
    private static int jsTextCompare(String a, String b) {
        int compared = a.compareTo(b);
        return compared < 0 ? -1 : compared > 0 ? 1 : 0;
    }

    /** {@code names.get(id) || ''}：{@code null} 与空串都折成空串。 */
    private static String orEmpty(String value) {
        return value == null || value.isEmpty() ? "" : value;
    }

    /** {@code !str}：{@code null} 与空串都是假值。 */
    private static boolean isTruthy(String value) {
        return value != null && !value.isEmpty();
    }

    private static int boolToInt(boolean value) {
        return value ? 1 : 0;
    }

    private static double orZero(Double value) {
        return value == null ? 0.0d : value.doubleValue();
    }

    private static void putDouble(ObjectNode target, String field, Double value) {
        target.set(field, value == null ? NullNode.getInstance() : Json.jsNumber(value.doubleValue()));
    }

    private static void putDouble(ObjectNode target, String field, double value) {
        target.set(field, Json.jsNumber(value));
    }

    private static void putInt(ObjectNode target, String field, Integer value) {
        if (value == null) {
            target.set(field, NullNode.getInstance());
        } else {
            target.put(field, value.intValue());
        }
    }

    /**
     * 字符串数组 → JSON。⚠ {@code null} 写成 {@code null} 而<b>不是</b>空数组：
     * {@code correctKinds} / {@code bestOtherKinds} 在「没有那一侧」时 Node 侧就是 {@code null}，
     * {@code JSON.stringify} 原样写出。
     */
    private static JsonNode stringArray(List<String> values) {
        if (values == null) {
            return NullNode.getInstance();
        }
        ArrayNode array = Json.arr();
        values.forEach(array::add);
        return array;
    }
}
