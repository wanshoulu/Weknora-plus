package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.graphbuilder.core.vectorqa.VectorQaGolden.args;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.assertCase;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.assertThrows;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.group;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.isNegativeZero;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.jsNum;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.keyOrder;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.maybeNum;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.nameMap;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.rankItems;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.ranked;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.scored;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * G0-③ 段：{@code ranking} 的 48 例 —— {@code tools/vector-qa/checks.js} 的排序与判定那一半：
 * 两个常量（{@code AGGREGATES} / {@code STATUS_LABELS}）、{@code nearestCombos}、
 * {@code rankIds}、{@code compareFor}（Node 侧<b>模块私有</b>，只能经 {@code rankIds} 与
 * {@code judge} 间接拍）、{@code judge}、{@code topList}。逐条口径见 {@link VectorQaChecks} 的类注释。
 *
 * <p>这一段是整个 vector-qa 里<b>最反直觉</b>的一段，五处「照抄才对、修正就错」的地方：
 * <ul>
 *   <li><b>{@code max} / {@code maxJ} 冻在条目创建那一刻</b>：Node 只在 {@code if (!e)} 里写一次，
 *       之后只动 {@code sum / n / votes}。它们等于「最高分」<b>全靠调用方保证 {@code sorted} 已降序</b>
 *       ⇒ {@code rankIdsMaxFrozenAtFirstOccurrence} 故意喂未降序的输入，
 *       Java 侧「顺手改成跑动最大值」立刻分叉；</li>
 *   <li><b>{@code compareFor('vote')} 的 {@code ||} 对 0、-0、NaN 都短路</b>：
 *       Java 写成 {@code byScore != 0 ? … : …} 是<b>错的</b>（{@code NaN != 0} 为真，
 *       会把 NaN 直接返回而不落到 {@code max} 之差）；</li>
 *   <li><b>ID 平票的兜底是 UTF-16 码元序</b>（{@code 乙} U+4E59 排在 {@code 甲} U+7532 之前），
 *       不是 {@code localeCompare} 也不是 {@link java.text.Collator}；它还<b>压过</b>
 *       Map 的插入序 ⇒ 插入序在产物里压根不可观察，但兜底本身必须保留；</li>
 *   <li><b>{@code Array.prototype.sort} 把 NaN 比较结果当 {@code +0}</b> 且排序稳定
 *       ⇒ {@code aggregateK = 0} 配 {@code topkMean} 时 score 全 NaN，顺序保持插入序；</li>
 *   <li><b>{@code judge} 的三分支靠 {@code c > 0} / {@code c === 0}</b>：{@code -0 === 0} 为真
 *       ⇒ 差值是 {@code -0} 判「无法区分」；NaN 两个比较都假 ⇒ 落到 <b>「误判」</b>。
 *       另加 {@code topList} 的 {@code slice(0, -1)} 是「去掉末尾一条」而不是空表。</li>
 * </ul>
 *
 * <p>另含 {@value #JAVA_ONLY} 个 <b>Java-only 断言</b>：{@code Ranked.toJson()} /
 * {@code Verdict.toJson()} / {@code Combo.toJson()} / {@code TopEntry.toJson()} 的 API 形状与键序、
 * {@code STATUS_LABELS} 是不可变的且四个状态常量与键集一致、{@code judge} 的 {@code rank}
 * 只数组外条目、{@code topList} 不改入参、以及 {@code rankIds} 对超大 {@code aggregateK}
 * 与重复 ID 的行为。
 */
@DisplayName("vector-qa 排序判定 G0-③：nearestCombos / rankIds / compareFor / judge / topList"
        + "（48 例 + 6 个 Java-only 断言）")
class VectorQaRankingTest {

    private static final String SECTION = "ranking";

    private static final int JAVA_ONLY = 6;

    /** 两条 {@code fn: "constants"} 用例。 */
    private static final List<String> CONSTANT_CASES = List.of("aggregatesConstant", "statusLabelsConstant");

    /** {@code nearestCombos} 的 6 条。 */
    private static final List<String> COMBO_CASES = List.of(
            "nearestCombosNoKinds", "nearestCombosOneKind", "nearestCombosTwoKinds",
            "nearestCombosThreeKinds", "nearestCombosDuplicateKinds", "nearestCombosKeyAndLabelShape");

    /** {@code rankIds} 的 14 条 result 用例（第 15 条 {@code rankIdsIdTieBreak} 是 throws）。 */
    private static final List<String> RANK_IDS_CASES = List.of(
            "rankIdsAggregateMax", "rankIdsAggregateTopkMean", "rankIdsAggregateTopkMeanFewerThanK",
            "rankIdsAggregateVote", "rankIdsVoteTieBrokenByMax", "rankIdsIdTieBreakNonAscii",
            "rankIdsIdTieBreakOverridesInsertionOrder", "rankIdsMaxFrozenAtFirstOccurrence",
            "rankIdsEmptySorted", "rankIdsAggregateKZero", "rankIdsNegativeScore",
            "rankIdsNegativeZeroScore", "rankIdsUnknownAggregateFallsToScore", "rankIdsVotesDividedByK");

    /** {@code judge} 的 16 条。 */
    private static final List<String> JUDGE_CASES = List.of(
            "judgeCorrectWithMargin", "judgeWrong", "judgeIndistinguishable",
            "judgeIndistinguishableNegativeZeroMargin", "judgeNotEvaluable", "judgeNotEvaluableEmptyRanked",
            "judgeNoBestOther", "judgeRankCountsOnlyOutsideGroup", "judgeGroupIsEquivalenceSet",
            "judgeVoteModeComparator", "judgeMaxModeSameScoreIsIndistinguishable",
            "judgeVoteModeNaNScoreFallsToMax",
            "judgeNaNScoreIsWrong", "judgeNaNBothSides", "judgeCorrectFoundFirstInGroup",
            "judgeRankSkipsInGroupEvenWhenUnsorted");

    /** {@code topList} 的 9 条。 */
    private static final List<String> TOP_LIST_CASES = List.of(
            "topListBasic", "topListKExceedsLength", "topListKZero", "topListKNegative",
            "topListMissingNameFallsBackToEmpty", "topListEmptyNameStaysEmpty",
            "topListTextFromMaxJ", "topListScoreRounded", "topListEmptyRanked");

    /** Java-only 断言用的固定三条 ranked（与生成器的 {@code RANKED} 逐字相同）。 */
    private static final List<VectorQaChecks.Ranked> THREE = List.of(
            new VectorQaChecks.Ranked("A", 0.9d, 0.9d, 0),
            new VectorQaChecks.Ranked("B", 0.85d, 0.85d, 1),
            new VectorQaChecks.Ranked("C", 0.8d, 0.8d, 3));

    @AfterAll
    static void guard() {
        VectorQaGolden.assertSectionSize(SECTION);
        VectorQaGolden.assertSectionCovered(SECTION);
    }

    private static ArrayNode encodeRanked(List<VectorQaChecks.Ranked> list) {
        ArrayNode array = Json.arr();
        for (VectorQaChecks.Ranked entry : list) {
            array.add(rankedNode(entry));
        }
        return array;
    }

    private static ObjectNode rankedNode(VectorQaChecks.Ranked entry) {
        ObjectNode node = Json.obj();
        node.put("id", entry.id());
        node.put("score", jsNum(entry.score()));
        node.put("max", jsNum(entry.max()));
        node.put("maxJ", entry.maxJ());
        return node;
    }

    private static ObjectNode encodeVerdict(VectorQaChecks.Verdict verdict) {
        ObjectNode out = Json.obj();
        out.put("status", verdict.status());
        out.set("rank", verdict.rank() == null ? com.fasterxml.jackson.databind.node.NullNode.getInstance()
                : Json.jsNumber(verdict.rank().doubleValue()));
        out.set("correct", verdict.correct() == null
                ? com.fasterxml.jackson.databind.node.NullNode.getInstance() : rankedNode(verdict.correct()));
        out.set("bestOther", verdict.bestOther() == null
                ? com.fasterxml.jackson.databind.node.NullNode.getInstance() : rankedNode(verdict.bestOther()));
        out.set("margin", maybeNum(verdict.margin()));
        return out;
    }

    private static ArrayNode encodeTopList(List<VectorQaChecks.TopEntry> list) {
        ArrayNode array = Json.arr();
        for (VectorQaChecks.TopEntry entry : list) {
            ObjectNode node = array.addObject();
            node.put("id", entry.id());
            node.put("name", entry.name());
            node.set("score", maybeNum(entry.score()));
            node.put("text", entry.text());
        }
        return array;
    }

    private static List<String> kinds(JsonNode caseArgs) {
        List<String> out = new ArrayList<>();
        caseArgs.path("kinds").forEach(kind -> out.add(kind.asText()));
        return out;
    }

    // ── 两个常量 ──

    @Test
    @DisplayName("AGGREGATES 的三个值与顺序、STATUS_LABELS 的四个键序与中文文案，都是契约")
    void constantsAreTheContract() {
        for (String name : CONSTANT_CASES) {
            ObjectNode out = Json.obj();
            if ("aggregatesConstant".equals(name)) {
                ArrayNode aggregates = out.putArray("aggregates");
                VectorQaChecks.AGGREGATES.forEach(aggregates::add);
            } else {
                ArrayNode keys = out.putArray("keys");
                ArrayNode labels = out.putArray("labels");
                VectorQaChecks.STATUS_LABELS.forEach((key, label) -> {
                    keys.add(key);
                    labels.add(label);
                });
            }
            assertCase(SECTION, name, out);
        }
    }

    // ── nearestCombos ──

    @Test
    @DisplayName("nearestCombos：1 + N + (N > 1 ? N : 0) 条，key/label 的字面拼法与不去重")
    void nearestCombosExpandsKinds() {
        for (String name : COMBO_CASES) {
            ArrayNode out = Json.arr();
            for (VectorQaChecks.Combo combo : VectorQaChecks.nearestCombos(kinds(args(SECTION, name)))) {
                out.add(combo.toJson());
            }
            assertCase(SECTION, name, out);
        }
    }

    // ── rankIds ──

    @Test
    @DisplayName("rankIds：三种汇总 + 不认识的汇总落到 votes/K、max 冻在首次出现、NaN 与 -0、两种平票兜底")
    void rankIdsAggregatesAndSorts() {
        for (String name : RANK_IDS_CASES) {
            JsonNode caseArgs = args(SECTION, name);
            assertCase(SECTION, name, encodeRanked(VectorQaChecks.rankIds(scored(caseArgs),
                    rankItems(caseArgs), caseArgs.path("aggregate").asText(),
                    caseArgs.path("aggregateK").asInt())));
        }
    }

    @Test
    @DisplayName("rankIds：items 下标越界时抛（Node 是 TypeError: Cannot read properties of undefined）")
    void rankIdsRejectsOutOfRangeItemIndex() {
        String name = "rankIdsIdTieBreak";
        JsonNode caseArgs = args(SECTION, name);
        assertThrows(SECTION, name, () -> encodeRanked(VectorQaChecks.rankIds(scored(caseArgs),
                rankItems(caseArgs), caseArgs.path("aggregate").asText(),
                caseArgs.path("aggregateK").asInt())));
    }

    // ── judge ──

    @Test
    @DisplayName("judge：四种状态、rank 只数组外条目、-0 判「无法区分」而 NaN 落「误判」、find 取组内第一个")
    void judgeVerdicts() {
        for (String name : JUDGE_CASES) {
            JsonNode caseArgs = args(SECTION, name);
            assertCase(SECTION, name, encodeVerdict(VectorQaChecks.judge(ranked(caseArgs),
                    group(caseArgs), caseArgs.path("aggregate").asText())));
        }
    }

    // ── topList ──

    @Test
    @DisplayName("topList：slice 的负 k / 越界 k、name 的 || '' 回落、text 取 items[maxJ]、score 过 round4")
    void topListSlicesAndDecorates() {
        for (String name : TOP_LIST_CASES) {
            JsonNode caseArgs = args(SECTION, name);
            assertCase(SECTION, name, encodeTopList(VectorQaChecks.topList(ranked(caseArgs),
                    caseArgs.path("k").asInt(), rankItems(caseArgs), nameMap(caseArgs))));
        }
    }

    // ── Java-only ──

    @Test
    @DisplayName("Java-only：Ranked/Verdict/Combo/TopEntry 的 toJson 是 API 形状——数字而非串、-0.0 写 0")
    void jsonShapesAreApiShapes() {
        ObjectNode rankedJson = new VectorQaChecks.Ranked("A", -0.0d, Double.NaN, 2).toJson();
        assertThat(Json.write(keyOrder(rankedJson))).isEqualTo("[\"id\",\"score\",\"max\",\"maxJ\"]");
        assertThat(rankedJson.path("score").isNumber()).as("API 侧是数字，不是 jsnum 串").isTrue();
        assertThat(rankedJson.path("score").asDouble()).as("-0.0 折成 0").isEqualTo(0.0d);
        assertThat(rankedJson.path("max").isNull()).as("NaN 折成 null").isTrue();

        ObjectNode verdictJson = new VectorQaChecks.Verdict(VectorQaChecks.STATUS_NOT_EVALUABLE,
                null, null, THREE.get(0), null).toJson();
        assertThat(Json.write(keyOrder(verdictJson)))
                .isEqualTo("[\"status\",\"rank\",\"correct\",\"bestOther\",\"margin\"]");
        assertThat(verdictJson.path("rank").isNull()).isTrue();
        assertThat(verdictJson.path("correct").isNull()).isTrue();
        assertThat(verdictJson.path("bestOther").path("id").asText()).as("bestOther 照样给").isEqualTo("A");

        ObjectNode comboJson = new VectorQaChecks.Combo("all>all", "全部 → 全部", null, null).toJson();
        assertThat(Json.write(keyOrder(comboJson))).isEqualTo("[\"key\",\"label\",\"query\",\"candidates\"]");
        assertThat(comboJson.path("query").isNull()).as("null = 不限类型").isTrue();

        ObjectNode topJson = new VectorQaChecks.TopEntry("A", "甲", 0.9d, "甲一").toJson();
        assertThat(Json.write(keyOrder(topJson))).isEqualTo("[\"id\",\"name\",\"score\",\"text\"]");
        assertThat(topJson.path("score").isNumber()).isTrue();
    }

    @Test
    @DisplayName("Java-only：STATUS_LABELS 不可变，且四个状态常量与它的键集逐条相同")
    void statusLabelsAreFrozen() {
        assertThat(VectorQaChecks.STATUS_LABELS).containsOnlyKeys(
                VectorQaChecks.STATUS_CORRECT, VectorQaChecks.STATUS_WRONG,
                VectorQaChecks.STATUS_INDISTINGUISHABLE, VectorQaChecks.STATUS_NOT_EVALUABLE);
        assertThat(VectorQaChecks.STATUS_LABELS).as("四个状态各有文案，没有空值")
                .doesNotContainValue("");
        assertThat(java.util.Collections.unmodifiableMap(VectorQaChecks.STATUS_LABELS))
                .isEqualTo(VectorQaChecks.STATUS_LABELS);
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> VectorQaChecks.STATUS_LABELS.put("correct", "对"))
                .as("不可变 ⇒ 改不动").isInstanceOf(UnsupportedOperationException.class);
        assertThat(VectorQaChecks.AGGREGATES).as("AGGREGATES 同样不可变")
                .isEqualTo(List.of("max", "topkMean", "vote"));
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> VectorQaChecks.AGGREGATES.set(0, "median"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    @DisplayName("Java-only：judge 的 rank 只数组外且严格领先的条目，组内条目再多也不加名次")
    void rankCountsOnlyOutsideGroup() {
        List<VectorQaChecks.Ranked> ranked = List.of(
                new VectorQaChecks.Ranked("A", 0.9d, 0.9d, 0),
                new VectorQaChecks.Ranked("B", 0.8d, 0.8d, 1),
                new VectorQaChecks.Ranked("C", 0.7d, 0.7d, 2),
                new VectorQaChecks.Ranked("D", 0.6d, 0.6d, 3));
        Set<String> group = new LinkedHashSet<>(List.of("B", "C"));
        VectorQaChecks.Verdict verdict = VectorQaChecks.judge(ranked, group, "max");
        assertThat(verdict.correct().id()).as("find 取 ranked 里第一个属于组的").isEqualTo("B");
        assertThat(verdict.rank()).as("只有 A 在组外且领先 B").isEqualTo(2);
        assertThat(verdict.status()).isEqualTo(VectorQaChecks.STATUS_WRONG);
        assertThat(verdict.margin()).isEqualTo(0.8d - 0.9d);
        assertThat(VectorQaChecks.judge(ranked, Set.of(), "max").status())
                .as("空组是合法的 ⇒ 恒 not_evaluable").isEqualTo(VectorQaChecks.STATUS_NOT_EVALUABLE);
        assertThat(VectorQaChecks.judge(List.of(), Set.of("A"), "max").status())
                .isEqualTo(VectorQaChecks.STATUS_NOT_EVALUABLE);
    }

    @Test
    @DisplayName("Java-only：topList 不改入参，且 k 为负/越界时既不抛也不补")
    void topListDoesNotMutateInput() {
        List<VectorQaChecks.Ranked> ranked = new ArrayList<>(THREE);
        Map<String, String> names = new LinkedHashMap<>();
        names.put("A", "甲");
        List<VectorQaDataset.Item> items = new ArrayList<>();
        for (int index = 0; index < 4; index += 1) {
            items.add(new VectorQaDataset.Item(index, "X" + index, "", "文本" + index,
                    "", List.of(), List.of(), 0));
        }
        String before = Json.write(encodeRanked(ranked));
        assertThat(VectorQaChecks.topList(ranked, -10, items, names)).as("k 远小于 -size ⇒ 空表").isEmpty();
        assertThat(VectorQaChecks.topList(ranked, 99, items, names)).as("k 越界 ⇒ 全给，不补").hasSize(3);
        assertThat(VectorQaChecks.topList(ranked, 0, items, names)).isEmpty();
        assertThat(Json.write(encodeRanked(ranked))).as("入参 ranked 不被改动").isEqualTo(before);
        assertThat(ranked).hasSize(3);
    }

    @Test
    @DisplayName("Java-only：rankIds 对重复 ID 只留一条，aggregateK 远大于候选数时不越界")
    void rankIdsCollapsesDuplicateIds() {
        List<VectorQaDataset.Item> items = List.of(
                new VectorQaDataset.Item(0, "A", "", "甲一", "", List.of(), List.of(), 0),
                new VectorQaDataset.Item(1, "A", "", "甲二", "", List.of(), List.of(), 0),
                new VectorQaDataset.Item(2, "B", "", "乙一", "", List.of(), List.of(), 0));
        List<VectorQaChecks.Scored> sorted = List.of(
                new VectorQaChecks.Scored(0, 0.9d), new VectorQaChecks.Scored(1, 0.8d),
                new VectorQaChecks.Scored(2, 0.7d));
        List<VectorQaChecks.Ranked> maxed = VectorQaChecks.rankIds(sorted, items, "max", 50);
        assertThat(maxed).hasSize(2);
        assertThat(maxed.get(0).id()).isEqualTo("A");
        assertThat(maxed.get(0).score()).isEqualTo(0.9d);
        List<VectorQaChecks.Ranked> means = VectorQaChecks.rankIds(sorted, items, "topkMean", 50);
        // ⚠ 0.9 + 0.8 在 double 里是 1.7000000000000002 ⇒ 均值不是 0.85，不许抹平
        assertThat(means.get(0).score()).as("A 的两条都进均值 ⇒ (0.9 + 0.8) / 2")
                .isEqualTo((0.9d + 0.8d) / 2);
        assertThat(jsNum(means.get(0).score())).isEqualTo("0.8500000000000001");
        List<VectorQaChecks.Ranked> votes = VectorQaChecks.rankIds(sorted, items, "vote", 2);
        assertThat(votes.get(0).id()).as("前 2 名里 A 占 2 票 ⇒ 2/2 = 1").isEqualTo("A");
        assertThat(votes.get(0).score()).isEqualTo(1.0d);
        assertThat(votes.get(1).score()).as("B 一票都没进前 2 ⇒ 0/2 = 0").isEqualTo(0.0d);
    }

    @Test
    @DisplayName("Java-only：rankIds 保住 -0 的位模式，且未降序输入下 max 冻在首次出现（不是最高分）")
    void rankIdsKeepsNegativeZeroAndFrozenMax() {
        List<VectorQaDataset.Item> items = List.of(
                new VectorQaDataset.Item(0, "A", "", "甲一", "", List.of(), List.of(), 0),
                new VectorQaDataset.Item(1, "B", "", "乙一", "", List.of(), List.of(), 0),
                new VectorQaDataset.Item(2, "A", "", "甲二", "", List.of(), List.of(), 0));
        List<VectorQaChecks.Ranked> negative = VectorQaChecks.rankIds(
                List.of(new VectorQaChecks.Scored(0, -0.0d), new VectorQaChecks.Scored(1, 0.0d)),
                items, "max", 3);
        assertThat(isNegativeZero(negative.get(0).score())).as("A 的分数是 -0，位模式要保住").isTrue();
        assertThat(isNegativeZero(negative.get(0).max())).isTrue();
        assertThat(jsNum(negative.get(0).score())).isEqualTo("-0");
        List<VectorQaChecks.Ranked> frozen = VectorQaChecks.rankIds(
                List.of(new VectorQaChecks.Scored(2, 0.7d), new VectorQaChecks.Scored(0, 0.9d)),
                items, "max", 3);
        assertThat(frozen).hasSize(1);
        assertThat(frozen.get(0).max()).as("max 冻在首次出现的 0.7，不是真正的最高分 0.9").isEqualTo(0.7d);
        assertThat(frozen.get(0).maxJ()).isEqualTo(2);
    }
}
