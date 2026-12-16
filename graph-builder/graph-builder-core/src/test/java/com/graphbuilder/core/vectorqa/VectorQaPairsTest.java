package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.vectorqa.VectorQaDataset.Item;
import com.graphbuilder.core.vectorqa.VectorQaPairs.Conflict;
import com.graphbuilder.core.vectorqa.VectorQaPairs.Diagnosis;
import com.graphbuilder.core.vectorqa.VectorQaPairs.Evidence;
import com.graphbuilder.core.vectorqa.VectorQaPairs.IdAccuracy;
import com.graphbuilder.core.vectorqa.VectorQaPairs.IdHealth;
import com.graphbuilder.core.vectorqa.VectorQaPairs.IdHealthRow;
import com.graphbuilder.core.vectorqa.VectorQaPairs.IdTiers;
import com.graphbuilder.core.vectorqa.VectorQaPairs.Identified;
import com.graphbuilder.core.vectorqa.VectorQaPairs.Judged;
import com.graphbuilder.core.vectorqa.VectorQaPairs.JudgedSummary;
import com.graphbuilder.core.vectorqa.VectorQaPairs.LooRow;
import com.graphbuilder.core.vectorqa.VectorQaPairs.PairRow;
import com.graphbuilder.core.vectorqa.VectorQaPairs.PairSide;
import com.graphbuilder.core.vectorqa.VectorQaPairs.Pairs;
import com.graphbuilder.core.vectorqa.VectorQaPairs.PairsSummary;
import com.graphbuilder.core.vectorqa.VectorQaPairs.SharedText;
import com.graphbuilder.core.vectorqa.VectorQaPairs.WrongByRank;
import com.graphbuilder.core.vectorqa.VectorQaRunParams.RunParams;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.graphbuilder.core.vectorqa.VectorQaGolden.args;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.assertCase;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.assertThrows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * H 段：{@code pairs} 的 95 例 —— {@code tools/vector-qa/checks.js} 的七个函数
 * （{@code buildPairs} :669–:806、{@code summarizeJudged} :809、{@code byIdAccuracy} :831、
 * {@code idTierOf} :853、{@code idTierLabel} :860、{@code idHealth} :868、{@code wrongByRank} :890）
 * 与九个常量组（:29–:47）。逐条口径见 {@link VectorQaPairs} 的类注释。
 *
 * <p>这一段是 §6.5「易混淆 ID 对」面板与「留一法按 ID 体检」两块的全部数据源，
 * 也是<b>唯一一个产物会原样进 API 响应</b>的段（V3b-4 的 {@code runChecks} 直接把它塞进
 * {@code details.pairs} / {@code details.looColumns[].idTiers}）⇒ 产物<b>一律不编码</b>，
 * 直接把 {@code toJson()} 交给 {@link VectorQaGolden#assertCase} 逐字比。这与 F 段把统计量
 * 编成字符串、I 段折成投影的做法都不同：这里「值」与「键序」是同一件事，分开测反而会漏。
 *
 * <p><b>入参还原缝</b>：{@code buildPairs} 只读留一法行的 <b>12</b> 个键、只读 items 的
 * <b>3</b> 个键（{@code id} / {@code text} / {@code kinds}）⇒ golden 只记这些，
 * 其余键由本类的 {@link #looRows} / {@link #items} 补齐（与 I 段同一手法，
 * 缝<b>留在测试类本地</b>、不进 {@link VectorQaGolden}）。三种判定行（{@code jr} / {@code br} /
 * {@code hr}）在 golden 里是元组，这里各还原成本地的 {@link JudgedRow} / {@link ByIdRow} /
 * {@link HealthRow}。
 *
 * <p><b>params 口径</b>：{@code buildPairs} 的 41 例记的是<b>原始</b> {@code config} 与 {@code raw}，
 * 两侧各自现场归一（{@link VectorQaConfig#normalize} 与
 * {@link VectorQaRunParams#normalizeRunParams}，分别由 D 段 68 例与 G0-② 56 例钉死）⇒
 * 「{@code pairWrongRatePct} 缺省 50」「{@code pairLowMarginPct} 缺省 5」这两条是<b>顺带</b>被钉住的。
 *
 * <p><b>一处已登记的差异</b>（台账 #249）：{@code buildPairs} 有<b>隐式前置条件</b>——
 * conflict 段的 {@code ka.join("/")}（{@code checks.js:765}）要求留一法行的 {@code bestOtherId}
 * 非空时 {@code bestOtherKinds} 必须非 {@code null}，否则 Node 抛
 * {@code TypeError: Cannot read properties of null}。真实数据不会出现（{@code checks.js:509}
 * 的三元式保证同生同灭），但 {@code buildPairs} 是<b>导出</b>的 ⇒
 * {@link #PAIRS_THROWS_CASES} 两例专门钉住「Java 侧必须同样抛（NPE）」，
 * 不能折成空串或跳过那一条。
 *
 * <p><b>没用 {@link com.graphbuilder.core.json.JsObjectKeys}</b>（{@code docs/05} §4.2 曾预期复用）：
 * 本段所有「键来自用户数据」的容器在 Node 侧都是 {@code Map}（恒插入序），唯一的普通对象
 * {@code idHealth().tiers} 的键来自常量 {@code ID_TIERS} ⇒ 全用 {@link LinkedHashMap} 就够，
 * 没有整数样键被 JS 提前重排的机会。
 *
 * <p>另含 {@value #JAVA_ONLY} 个 <b>Java-only 断言</b>：{@code LooRow} 的 21 键序与
 * 「{@code null} 的 {@code kinds} / {@code topk} 是 JSON {@code null} 而不是空数组」、
 * {@code PairRow} 恰好 18 键且<b>没有</b> {@code _sort}、{@code PairSide} 只有 4 键
 * （内部的 {@code problems} / {@code rate} / {@code lowRate} 不进产物）、
 * {@code Evidence} 的 {@code typeLabel} 追加在最后、{@code IdAccuracy} 的 {@code topkHits}
 * 是<b>夹在中间</b>的条件键、{@code IdTiers} 的键序是 {@code ID_TIERS} 而不是出现顺序、
 * 三张文案表不可变、{@link VectorQaMaths#sortValues} 是纯函数、
 * {@code idTierLabel} 对五个合法 tier 之外的值返回 {@code null}、
 * 空集 margin 产物没有 {@code approximate} 键、以及 {@code byIdAccuracy} 对同一行重复出现的 ID
 * 各记一次。
 */
@DisplayName("vector-qa 易混淆 ID 对 H 段：buildPairs / 四种判定汇总 / 九个常量组"
        + "（95 例 + 11 个 Java-only 断言）")
class VectorQaPairsTest {

    private static final String SECTION = "pairs";

    private static final int JAVA_ONLY = 11;

    /** H1 常量面：4 条。 */
    private static final List<String> CONSTANT_CASES = List.of(
            "tiersConstant", "diagnosesConstant", "evidenceConstant", "idTiersConstant");

    /** H2 summarizeJudged：8 条。 */
    private static final List<String> SUMMARIZE_CASES = List.of(
            "summarizeEmptyRows", "summarizeAllNotEvaluable", "summarizeMixedStatuses",
            "summarizeNullMarginsExcluded", "summarizeTopkRecallBoundary",
            "summarizeTopKZeroHasNoTruthyGuard", "summarizeAccuracyIsNotRounded",
            "summarizeMarginStatsKeyOrder");

    /** H3 wrongByRank：4 条。 */
    private static final List<String> WRONG_BY_RANK_CASES = List.of(
            "wrongByRankEmpty", "wrongByRankAllBuckets", "wrongByRankTopKOneUsesMaxTwo",
            "wrongByRankIgnoresNullRankAndOtherStatuses");

    /** H4 byIdAccuracy：11 条。 */
    private static final List<String> BY_ID_CASES = List.of(
            "byIdAccuracyEmpty", "byIdAccuracyKeyOrderWithTopK", "byIdAccuracyKeyOrderWithoutTopK",
            "byIdAccuracyMultipleIdsPerRow", "byIdAccuracyUnknownStatusFallsToIndistinguishable",
            "byIdAccuracyNotEvaluableShortCircuits", "byIdAccuracyZeroEvaluatedGivesNullAccuracy",
            "byIdAccuracySortNullAccuracyLast", "byIdAccuracyMeanMarginIsRound4",
            "byIdAccuracyNameFallbackEmpty", "byIdAccuracyAccuracyIsRound4");

    /** H5 idTierOf：3 条。 */
    private static final List<String> ID_TIER_OF_CASES = List.of(
            "idTierOfFiveBranches", "idTierOfBoundaryIsStrictLessThan", "idTierOfLowPctHundred");

    /** H6 idTierLabel：3 条。 */
    private static final List<String> ID_TIER_LABEL_CASES = List.of(
            "idTierLabelAllFive", "idTierLabelFractionalLowPct", "idTierLabelIntegerLikeLowPct");

    /** H7 idHealth：13 条（最后一条由反向验证 H05 补入）。 */
    private static final List<String> ID_HEALTH_CASES = List.of(
            "idHealthEmpty", "idHealthTiersKeyOrder", "idHealthRowsHaveNoTopkHitsKey",
            "idHealthRowKeyOrder", "idHealthConfusedWithOrderAndCap", "idHealthConfusedWithSkips",
            "idHealthConfusedWithEmptyStringBestOtherId", "idHealthSortThreeLevels",
            "idHealthTierUsesCountsNotRoundedAccuracy", "idHealthTierBoundaryThirtyThreePointFour",
            "idHealthTierBoundaryThirtyThreePointThree", "idHealthConfusedWithTieByIdAscending",
            "idHealthRealisticCorpus");

    /** H8 buildPairs 的 47 条 result 用例（最后 8 条由反向验证 P08/P20/P26/P32/P40/P45/P46/P51 补入）。 */
    private static final List<String> PAIRS_CASES = List.of(
            "buildPairsEmpty", "buildPairsIdenticalTwoIds", "buildPairsSharedTextThreeIds",
            "buildPairsSharedTextExactlyTwoIsIdentical", "buildPairsSharedRowsSortByIdCountThenText",
            "buildPairsSharedTextKindsDedupedAcrossIds", "buildPairsTextIdsLastWriteWins",
            "buildPairsParticipatingFiltersItems", "buildPairsEquivalenceGroupSkipped",
            "buildPairsEquivalencePartialNotSkipped", "buildPairsEvidenceKeyOrder",
            "buildPairsMustByWrongRate", "buildPairsSuggestWhenRateBelowThreshold",
            "buildPairsOptionalTierWhenOnlyLowMargin", "buildPairsMutualWrong",
            "buildPairsIndistinguishableBeatsMutual", "buildPairsIdenticalBeatsEverything",
            "buildPairsLowMarginThreshold", "buildPairsLowMarginPctZeroDisables",
            "buildPairsLowMarginClosedBoundary", "buildPairsBestOtherIdFalsySkips",
            "buildPairsSharedTextSuppressesEvidence", "buildPairsSameTextAsBestOtherSkipsEvidenceOnly",
            "buildPairsHeavierSideBecomesA", "buildPairsHeavierTieKeepsSortedOrder",
            "buildPairsHeavierFallsThroughToFourthLevel", "buildPairsEvidenceSortThreeLevels",
            "buildPairsEvidenceNullMarginFallsToText", "buildPairsEvidenceCappedButTotalKept",
            "buildPairsConflictFromProblemEvidence", "buildPairsConflictFallsBackToAllEvidence",
            "buildPairsConflictDirectionFollowsFrom", "buildPairsConflictSortByCountStable",
            "buildPairsRowKeyOrderAndAPairs", "buildPairsAbKeyOrder",
            "buildPairsSummaryKeyOrderAndInvolved", "buildPairsRowsSortBySortThenIds",
            "buildPairsNamesFallbackEmpty", "buildPairsSharedRowsTextTieBreak",
            "buildPairsMutualWithoutRateHit", "buildPairsHeavierRateVersusProblems",
            "buildPairsEvidenceNullMarginSortsFirst", "buildPairsConflictMultiKindJoinedWithSlash",
            "buildPairsSortIdenticalCountBreaksTie", "buildPairsSortOtherSideLowMarginBreaksTie",
            "buildPairsLowMarginMaxIsRound4", "buildPairsRealisticCorpus");

    /** H8 buildPairs 的 2 条 throws 用例（台账 #249）。 */
    private static final List<String> PAIRS_THROWS_CASES = List.of(
            "buildPairsNullBestOtherKindsThrows", "buildPairsNullKindsThrows");

    @AfterAll
    static void guard() {
        VectorQaGolden.assertSectionSize(SECTION);
        VectorQaGolden.assertSectionCovered(SECTION);
    }

    // ── 入参还原：三种判定行 ──

    /** 生成器的 {@code jr(status, rank, margin)} 三元组。 */
    private record JudgedRow(String status, Integer rank, Double margin) implements Judged {
    }

    /** 生成器的 {@code br(status, rank, margin, ids)} 四元组，{@code ids} 就是 {@code idsOf(row)}。 */
    private record ByIdRow(String status, Integer rank, Double margin, List<String> ids)
            implements Judged {
    }

    /** 生成器的 {@code hr(id, status, rank, margin, bestOtherId)} 五元组。 */
    private record HealthRow(String id, String status, Integer rank, Double margin, String bestOtherId)
            implements Identified {
    }

    private static Integer nullableInt(JsonNode node) {
        return node == null || node.isNull() ? null : node.intValue();
    }

    private static Double nullableDouble(JsonNode node) {
        return node == null || node.isNull() ? null : node.doubleValue();
    }

    private static String nullableText(JsonNode node) {
        return node == null || node.isNull() ? null : node.asText();
    }

    private static List<String> nullableStrings(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        List<String> out = new ArrayList<>();
        node.forEach(item -> out.add(item.asText()));
        return out;
    }

    private static List<JudgedRow> judgedRows(JsonNode caseArgs) {
        List<JudgedRow> rows = new ArrayList<>();
        for (JsonNode entry : caseArgs.path("rows")) {
            rows.add(new JudgedRow(entry.path(0).asText(), nullableInt(entry.get(1)),
                    nullableDouble(entry.get(2))));
        }
        return rows;
    }

    private static List<ByIdRow> byIdRows(JsonNode caseArgs) {
        List<ByIdRow> rows = new ArrayList<>();
        for (JsonNode entry : caseArgs.path("rows")) {
            List<String> ids = new ArrayList<>();
            entry.path(3).forEach(id -> ids.add(id.asText()));
            rows.add(new ByIdRow(entry.path(0).asText(), nullableInt(entry.get(1)),
                    nullableDouble(entry.get(2)), ids));
        }
        return rows;
    }

    private static List<HealthRow> healthRows(JsonNode caseArgs) {
        List<HealthRow> rows = new ArrayList<>();
        for (JsonNode entry : caseArgs.path("rows")) {
            rows.add(new HealthRow(entry.path(0).asText(), entry.path(1).asText(),
                    nullableInt(entry.get(2)), nullableDouble(entry.get(3)),
                    nullableText(entry.get(4))));
        }
        return rows;
    }

    private static int topK(JsonNode caseArgs) {
        return caseArgs.path("topK").asInt();
    }

    private static double lowPct(JsonNode caseArgs) {
        return caseArgs.path("lowPct").doubleValue();
    }

    /** {@code idTierOf} 只读两个计数 ⇒ 其余九个键给中性值。 */
    private static IdAccuracy minimalAccuracy(int evaluated, int correct) {
        return new IdAccuracy("", "", 0, evaluated, correct, 0, 0, 0, null, null, null);
    }

    // ── 入参还原：buildPairs 的六个入参 ──

    /**
     * golden 只记 {@code buildPairs} 真会读的 12 个键 ⇒ 其余 9 个在这里补齐。
     *
     * <p>⚠ 补的三个 {@code null}（{@code rank} / {@code correctId} / {@code correctKinds} /
     * {@code topk}）与两个空串（{@code name} / {@code statusLabel}）都<b>不会</b>被
     * {@code buildPairs} 读到；但 {@code kinds} / {@code bestOtherKinds} 是<b>原样保留</b>
     * {@code null} 的——台账 #249 那两例钉的就是「{@code null} 时必须抛」。
     */
    private static List<LooRow> looRows(JsonNode caseArgs) {
        List<LooRow> rows = new ArrayList<>();
        for (JsonNode entry : caseArgs.path("loo")) {
            List<String> kinds = nullableStrings(entry.get("kinds"));
            rows.add(new LooRow(
                    entry.path("column").asText(),
                    entry.path("id").asText(),
                    "",
                    kinds == null || kinds.isEmpty() ? "" : kinds.get(0),
                    kinds,
                    entry.path("text").asText(),
                    entry.path("status").asText(),
                    "",
                    null,
                    null,
                    nullableDouble(entry.get("correctScore")),
                    nullableText(entry.get("correctText")),
                    null,
                    nullableText(entry.get("bestOtherId")),
                    "",
                    nullableDouble(entry.get("bestOtherScore")),
                    nullableText(entry.get("bestOtherText")),
                    nullableStrings(entry.get("bestOtherKinds")),
                    nullableDouble(entry.get("margin")),
                    null,
                    0));
        }
        return rows;
    }

    /** items 三元组 {@code [id, text, kinds]} → {@code buildDataset} 那个形状的条目。 */
    private static List<Item> items(JsonNode caseArgs) {
        List<Item> items = new ArrayList<>();
        int idx = 0;
        for (JsonNode entry : caseArgs.path("items")) {
            List<String> kinds = new ArrayList<>();
            entry.path(2).forEach(kind -> kinds.add(kind.asText()));
            items.add(new Item(idx, entry.path(0).asText(), "", entry.path(1).asText(),
                    kinds.get(0), kinds, List.of("问题"), idx));
            idx++;
        }
        return items;
    }

    /** {@code participating} 是 0/1 数组（{@code JSON.stringify} 装不下裸布尔的语义差别）。 */
    private static boolean[] participating(JsonNode caseArgs) {
        JsonNode node = caseArgs.path("participating");
        boolean[] flags = new boolean[node.size()];
        for (int i = 0; i < node.size(); i++) {
            flags[i] = node.get(i).asInt() != 0;
        }
        return flags;
    }

    /** {@code eqGroups} 走真的 {@link VectorQaEquivalence#equivalenceIndex}（E 段 55 例钉死）。 */
    private static Map<String, Set<String>> eqIndex(JsonNode caseArgs) {
        List<List<String>> groups = new ArrayList<>();
        for (JsonNode group : caseArgs.path("eqGroups")) {
            List<String> ids = new ArrayList<>();
            group.forEach(id -> ids.add(id.asText()));
            groups.add(ids);
        }
        return VectorQaEquivalence.equivalenceIndex(groups);
    }

    private static RunParams paramsOf(JsonNode caseArgs) {
        return VectorQaRunParams
                .normalizeRunParams(VectorQaGolden.revivedArg(caseArgs, "raw"),
                        VectorQaGolden.runParamsConfig(caseArgs), "check")
                .params();
    }

    private static Pairs runPairs(String name) {
        JsonNode caseArgs = args(SECTION, name);
        return VectorQaPairs.buildPairs(looRows(caseArgs), items(caseArgs), participating(caseArgs),
                eqIndex(caseArgs), VectorQaGolden.nameMap(caseArgs), paramsOf(caseArgs));
    }

    // ── H1 常量面：四个用例的产物在测试侧手工拼 ──

    private static ArrayNode stringArray(Iterable<String> values) {
        ArrayNode array = Json.arr();
        for (String value : values) {
            array.add(value);
        }
        return array;
    }

    private static ObjectNode tiersConstant() {
        ObjectNode out = Json.obj();
        out.set("tiers", stringArray(VectorQaPairs.TIERS));
        out.set("tierLabelKeys", stringArray(VectorQaPairs.TIER_LABELS.keySet()));
        List<String> labels = new ArrayList<>();
        for (String tier : VectorQaPairs.TIERS) {
            labels.add(VectorQaPairs.TIER_LABELS.get(tier));
        }
        out.set("tierLabels", stringArray(labels));
        return out;
    }

    private static ObjectNode diagnosesConstant() {
        ObjectNode out = Json.obj();
        out.set("keys", stringArray(VectorQaPairs.DIAGNOSES.keySet()));
        List<String> labels = new ArrayList<>();
        List<String> actions = new ArrayList<>();
        ArrayNode valueKeys = Json.arr();
        for (Diagnosis diagnosis : VectorQaPairs.DIAGNOSES.values()) {
            labels.add(diagnosis.label());
            actions.add(diagnosis.action());
            ArrayNode keys = valueKeys.addArray();
            diagnosis.toJson().fieldNames().forEachRemaining(key -> keys.add(key));
        }
        out.set("labels", stringArray(labels));
        out.set("actions", stringArray(actions));
        out.set("valueKeys", valueKeys);
        return out;
    }

    private static ObjectNode evidenceConstant() {
        ObjectNode out = Json.obj();
        out.set("types", stringArray(VectorQaPairs.EVIDENCE_TYPES));
        out.set("labelKeys", stringArray(VectorQaPairs.EVIDENCE_LABELS.keySet()));
        List<String> labels = new ArrayList<>();
        for (String type : VectorQaPairs.EVIDENCE_TYPES) {
            labels.add(VectorQaPairs.EVIDENCE_LABELS.get(type));
        }
        out.set("labels", stringArray(labels));
        out.put("maxEvidence", VectorQaPairs.MAX_EVIDENCE);
        out.put("sharedTextMinIds", VectorQaPairs.SHARED_TEXT_MIN_IDS);
        return out;
    }

    private static ObjectNode idTiersConstant() {
        ObjectNode out = Json.obj();
        out.set("idTiers", stringArray(VectorQaPairs.ID_TIERS));
        out.put("maxConfusedWith", VectorQaPairs.MAX_CONFUSED_WITH);
        return out;
    }

    private static JsonNode constantProduct(String name) {
        return switch (name) {
            case "tiersConstant" -> tiersConstant();
            case "diagnosesConstant" -> diagnosesConstant();
            case "evidenceConstant" -> evidenceConstant();
            default -> idTiersConstant();
        };
    }

    // ── H1 常量面 ──

    @Test
    @DisplayName("H1 常量面：TIERS 的顺序就是 _sort[0]、DIAGNOSES 的键序即优先级、"
            + "四段中文文案由前端直接渲染")
    void constantsAreTheContract() {
        for (String name : CONSTANT_CASES) {
            assertCase(SECTION, name, constantProduct(name));
        }
    }

    // ── H2 summarizeJudged ──

    @Test
    @DisplayName("H2 summarizeJudged：三个比率是裸除法不过 round4、零行给 null、"
            + "margin 走 describeValues（空集没有 approximate 键）")
    void summarizeJudgedMatchesGolden() {
        for (String name : SUMMARIZE_CASES) {
            JsonNode caseArgs = args(SECTION, name);
            JudgedSummary summary =
                    VectorQaPairs.summarizeJudged(judgedRows(caseArgs), topK(caseArgs));
            assertCase(SECTION, name, summary.toJson());
        }
    }

    // ── H3 wrongByRank ──

    @Test
    @DisplayName("H3 wrongByRank：beyondTopK 的门槛是 max(2, topK) ⇒ topK 为 1 时 withinTopK 恒 0、"
            + "rank 为 null 与非 wrong 状态一律不进桶")
    void wrongByRankMatchesGolden() {
        for (String name : WRONG_BY_RANK_CASES) {
            JsonNode caseArgs = args(SECTION, name);
            WrongByRank buckets = VectorQaPairs.wrongByRank(judgedRows(caseArgs), topK(caseArgs));
            assertCase(SECTION, name, buckets.toJson());
        }
    }

    // ── H4 byIdAccuracy ──

    @Test
    @DisplayName("H4 byIdAccuracy：topkHits 是夹在中间的条件键、accuracy 与 meanMargin 过 round4、"
            + "没听过的状态兜底算无法区分、排序 null 落最后")
    void byIdAccuracyMatchesGolden() {
        for (String name : BY_ID_CASES) {
            JsonNode caseArgs = args(SECTION, name);
            List<IdAccuracy> rows = VectorQaPairs.byIdAccuracy(byIdRows(caseArgs),
                    VectorQaGolden.nameMap(caseArgs), ByIdRow::ids, topK(caseArgs));
            ArrayNode array = Json.arr();
            rows.forEach(row -> array.add(row.toJson()));
            assertCase(SECTION, name, array);
        }
    }

    // ── H5 idTierOf ──

    @Test
    @DisplayName("H5 idTierOf：四个判据的先后顺序是契约（evaluated → correct → 全对 → 比例），"
            + "比例比较用严格小于 ⇒ 恰好等于阈值落 partial")
    void idTierOfMatchesGolden() {
        for (String name : ID_TIER_OF_CASES) {
            JsonNode caseArgs = args(SECTION, name);
            ArrayNode array = Json.arr();
            for (JsonNode entry : caseArgs.path("rows")) {
                array.add(VectorQaPairs.idTierOf(
                        minimalAccuracy(entry.path(0).asInt(), entry.path(1).asInt()),
                        lowPct(caseArgs)));
            }
            assertCase(SECTION, name, array);
        }
    }

    // ── H6 idTierLabel ──

    @Test
    @DisplayName("H6 idTierLabel：low 是模板串「准确率低于 N%」，内插走 JS 的数字转字符串"
            + "（50.0 → 50、12.5 → 12.5）")
    void idTierLabelMatchesGolden() {
        for (String name : ID_TIER_LABEL_CASES) {
            JsonNode caseArgs = args(SECTION, name);
            ArrayNode array = Json.arr();
            for (JsonNode tier : caseArgs.path("tiers")) {
                array.add(VectorQaPairs.idTierLabel(tier.asText(), lowPct(caseArgs)));
            }
            assertCase(SECTION, name, array);
        }
    }

    // ── H7 idHealth ──

    @Test
    @DisplayName("H7 idHealth：tiers 的键序是 ID_TIERS 而不是出现顺序、confusedWith 取前三且"
            + "同分按 ID 升序、排序三级（accuracy → meanMargin → id）、行里永远没有 topkHits")
    void idHealthMatchesGolden() {
        for (String name : ID_HEALTH_CASES) {
            JsonNode caseArgs = args(SECTION, name);
            IdHealth health = VectorQaPairs.idHealth(healthRows(caseArgs),
                    VectorQaGolden.nameMap(caseArgs), lowPct(caseArgs));
            assertCase(SECTION, name, health.toJson());
        }
    }

    // ── H8 buildPairs ──

    @Test
    @DisplayName("H8 buildPairs：三级判定（identical 压过 mutual 压过 oneWay）、证据截断但"
            + "evidenceTotal 不截、A/B 按重的一边翻面、行序五位 _sort、conflict 用 / 连接 kinds")
    void buildPairsMatchesGolden() {
        for (String name : PAIRS_CASES) {
            assertCase(SECTION, name, runPairs(name).toJson());
        }
    }

    @Test
    @DisplayName("H8 buildPairs（台账 #249）：kinds / bestOtherKinds 为 null 时两侧都必须抛——"
            + "Node 是 ka.join 的 TypeError，Java 是 String.join 的 NPE")
    void buildPairsRejectsNullKinds() {
        for (String name : PAIRS_THROWS_CASES) {
            assertThrows(SECTION, name, () -> runPairs(name));
        }
    }

    // ── Java-only ──

    private static List<String> keysOf(ObjectNode node) {
        List<String> keys = new ArrayList<>();
        node.fieldNames().forEachRemaining(keys::add);
        return keys;
    }

    @Test
    @DisplayName("Java-only：LooRow 的 21 键序就是 checks.js:496 那个字面量的序；"
            + "kinds / topk 为 null 时是 JSON null 而不是空数组")
    void looRowShapeIsFrozen() {
        LooRow row = new LooRow("问题", "A", "甲", "query", List.of("query"), "a1", "wrong",
                "误判", 2, "A", 0.9d, "a1", List.of("query"), "B", "乙", 0.95d, "b1",
                List.of("query"), -0.05d, List.of(), 1);
        assertThat(keysOf(row.toJson())).containsExactly(
                "column", "id", "name", "kind", "kinds", "text", "status", "statusLabel",
                "rank", "correctId", "correctScore", "correctText", "correctKinds",
                "bestOtherId", "bestOtherName", "bestOtherScore", "bestOtherText",
                "bestOtherKinds", "margin", "topk", "equivalentCopies");

        LooRow sparse = new LooRow("问题", "A", "", "query", null, "", "correct", "", null, null,
                null, null, null, null, "", null, null, null, null, null, 0);
        ObjectNode json = sparse.toJson();
        assertThat(json.get("kinds").isNull()).isTrue();
        assertThat(json.get("topk").isNull()).isTrue();
        assertThat(json.get("correctKinds").isNull()).isTrue();
        assertThat(json.get("bestOtherKinds").isNull()).isTrue();
        assertThat(json.get("rank").isNull()).isTrue();
        assertThat(json.get("margin").isNull()).isTrue();
        assertThat(keysOf(json)).hasSize(21);
    }

    @Test
    @DisplayName("Java-only：PairRow 恰好 18 键且没有 _sort（Node 侧排序后 delete 掉了）；"
            + "ab / ba 只有 4 键——内部的 problems / rate / lowRate 不进产物")
    void pairRowHidesSortKey() {
        PairSide side = new PairSide(3, 1, 1, 1);
        assertThat(keysOf(side.toJson())).containsExactly(
                "evaluated", "wrong", "indistinguishable", "lowMargin");

        PairRow row = new PairRow("must", "必须处理", "oneWay", "单向混淆", "动作",
                "A", "甲", 2, "B", "乙", 1, side, new PairSide(0, 0, 0, 0), 0, 1.0d,
                List.of(new Conflict("query", "query", 1)), 1, List.of());
        List<String> keys = keysOf(row.toJson());
        assertThat(keys).containsExactly(
                "tier", "tierLabel", "diagnosis", "diagnosisLabel", "action", "aId", "aName",
                "aPairs", "bId", "bName", "bPairs", "ab", "ba", "identical", "maxRate",
                "conflict", "evidenceTotal", "evidence");
        assertThat(keys).doesNotContain("_sort");
        assertThat(keysOf((ObjectNode) row.toJson().get("conflict").get(0)))
                .containsExactly("a", "b", "count");

        SharedText shared = new SharedText("同一句", 3, List.of("A", "B", "C"),
                List.of("甲", "乙", "丙"), List.of("query"));
        assertThat(keysOf(shared.toJson())).containsExactly("text", "idCount", "ids", "names", "kinds");

        Pairs pairs = new Pairs(List.of(row), List.of(shared),
                new PairsSummary(1, 1, 0, 0, 2, 1, 3, 50d, 5d, null));
        assertThat(keysOf(pairs.toJson())).containsExactly("rows", "sharedRows", "summary");
        assertThat(keysOf((ObjectNode) pairs.toJson().get("summary"))).containsExactly(
                "total", "must", "suggest", "optional", "involvedIds", "sharedTexts",
                "sharedTextIds", "wrongRatePct", "lowMarginPct", "lowMarginMax");
    }

    @Test
    @DisplayName("Java-only：Evidence 的 typeLabel 是最后一步 map 追加的 ⇒ 排在 12 个键的最后")
    void evidenceKeyOrderIsFrozen() {
        Evidence evidence = new Evidence("wrong", "问题", "A", "a1", List.of("query"), "a1", 0.9d,
                "b1", List.of("query"), 0.95d, -0.05d, "误判");
        List<String> keys = keysOf(evidence.toJson());
        assertThat(keys).containsExactly("type", "column", "from", "text", "kinds", "ownText",
                "ownScore", "otherText", "otherKinds", "otherScore", "margin", "typeLabel");
        assertThat(keys).hasSize(12);

        Evidence identical = new Evidence("identical", null, "A", "同一句", List.of("query"),
                null, null, "同一句", List.of("query"), 1.0d, null, "完全相同");
        ObjectNode json = identical.toJson();
        assertThat(json.get("column").isNull()).isTrue();
        assertThat(json.get("ownText").isNull()).isTrue();
        assertThat(json.get("ownScore").isNull()).isTrue();
        assertThat(json.get("margin").isNull()).isTrue();
        assertThat(json.get("otherScore").doubleValue()).isEqualTo(1.0d);
    }

    @Test
    @DisplayName("Java-only：IdAccuracy 的 topkHits 是条件键且夹在 accuracy 与 meanMargin 之间；"
            + "IdHealthRow 在 base 之上追加 tier / tierLabel / confusedWith 三个键")
    void topkHitsIsConditionalKey() {
        IdAccuracy withTopK = new IdAccuracy("A", "甲", 4, 4, 2, 1, 1, 0, 0.5d, 3, 0.25d);
        assertThat(keysOf(withTopK.toJson())).containsExactly("id", "name", "queries", "evaluated",
                "correct", "wrong", "indistinguishable", "notEvaluable", "accuracy", "topkHits",
                "meanMargin");

        IdAccuracy withoutTopK = new IdAccuracy("A", "甲", 4, 4, 2, 1, 1, 0, 0.5d, null, 0.25d);
        assertThat(keysOf(withoutTopK.toJson())).containsExactly("id", "name", "queries", "evaluated",
                "correct", "wrong", "indistinguishable", "notEvaluable", "accuracy", "meanMargin");

        IdHealthRow healthRow = new IdHealthRow(withoutTopK, "partial", "部分错",
                List.of(new VectorQaPairs.ConfusedWith("B", "乙", 1)));
        List<String> keys = keysOf(healthRow.toJson());
        assertThat(keys).hasSize(13);
        assertThat(keys.subList(10, 13)).containsExactly("tier", "tierLabel", "confusedWith");
        assertThat(keys).doesNotContain("topkHits");
        assertThat(keysOf((ObjectNode) healthRow.toJson().get("confusedWith").get(0)))
                .containsExactly("id", "name", "count");
    }

    @Test
    @DisplayName("Java-only：IdTiers 的键序是 ID_TIERS 而不是出现顺序，缺席的分级补 0，"
            + "lowAccuracyPct 由展开语法追加在最后")
    void idTiersKeyOrderIsFrozen() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        counts.put("partial", 2);
        counts.put("zero", 1);
        IdTiers tiers = new IdTiers(counts, 33.4d);
        ObjectNode json = tiers.toJson();
        assertThat(keysOf(json)).containsExactly("zero", "low", "partial", "full", "none",
                "lowAccuracyPct");
        assertThat(json.get("zero").asInt()).isEqualTo(1);
        assertThat(json.get("low").asInt()).isZero();
        assertThat(json.get("full").asInt()).isZero();
        assertThat(json.get("none").asInt()).isZero();
        assertThat(json.get("partial").asInt()).isEqualTo(2);
        assertThat(json.get("lowAccuracyPct").doubleValue()).isEqualTo(33.4d);
    }

    @Test
    @DisplayName("Java-only：三张文案表不可变（LinkedHashMap 包 unmodifiable），"
            + "DIAGNOSES 的键序即优先级、EVIDENCE_TYPES 复用 wrong 这个状态串")
    void constantTablesAreImmutable() {
        assertThatThrownBy(() -> VectorQaPairs.TIER_LABELS.put("must", "别的"))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> VectorQaPairs.DIAGNOSES.put("oneWay",
                new Diagnosis("x", "y"))).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> VectorQaPairs.EVIDENCE_LABELS.put("wrong", "别的"))
                .isInstanceOf(UnsupportedOperationException.class);

        assertThat(VectorQaPairs.DIAGNOSES.keySet()).containsExactly("identical",
                "indistinguishable", "mutual", "oneWay", "lowMargin");
        assertThat(VectorQaPairs.EVIDENCE_TYPES).containsExactly("identical", "indistinguishable",
                VectorQaChecks.STATUS_WRONG, "lowMargin");
        assertThat(VectorQaPairs.TIER_LABELS.keySet())
                .containsExactlyElementsOf(VectorQaPairs.TIERS);
        assertThat(VectorQaPairs.EVIDENCE_LABELS.keySet())
                .containsExactlyElementsOf(VectorQaPairs.EVIDENCE_TYPES);
        assertThat(VectorQaPairs.TIERS).containsExactly("must", "suggest", "optional");
        assertThat(VectorQaPairs.ID_TIERS).containsExactly("zero", "low", "partial", "full", "none");
        assertThat(VectorQaPairs.MAX_EVIDENCE).isEqualTo(10);
        assertThat(VectorQaPairs.SHARED_TEXT_MIN_IDS).isEqualTo(3);
        assertThat(VectorQaPairs.MAX_CONFUSED_WITH).isEqualTo(3);
    }

    @Test
    @DisplayName("Java-only：sortValues 是纯函数——返回新数组、不改入参（buildPairs 的 "
            + "correctMargins 与 runChecks 的 interVals 共用它）")
    void sortValuesIsPure() {
        double[] input = {0.5d, -0.25d, 0.125d};
        double[] sorted = VectorQaMaths.sortValues(input);
        assertThat(sorted).isNotSameAs(input);
        assertThat(sorted).containsExactly(-0.25d, 0.125d, 0.5d);
        assertThat(input).containsExactly(0.5d, -0.25d, 0.125d);

        double[] empty = VectorQaMaths.sortValues(new double[0]);
        assertThat(empty).isEmpty();
    }

    @Test
    @DisplayName("Java-only：idTierLabel 对五个合法 tier 之外的值返回 null（Node 侧是 undefined，"
            + "JSON.stringify 会把整键丢掉）；low 的内插是 JS 数字串而不是 Double.toString")
    void idTierLabelFallsBackToNull() {
        assertThat(VectorQaPairs.idTierLabel("nope", 50d)).isNull();
        assertThat(VectorQaPairs.idTierLabel("", 50d)).isNull();
        assertThat(VectorQaPairs.idTierLabel("ZERO", 50d)).isNull();

        assertThat(VectorQaPairs.idTierLabel("low", 50d)).isEqualTo("准确率低于 50%");
        assertThat(VectorQaPairs.idTierLabel("low", 12.5d)).isEqualTo("准确率低于 12.5%");
        assertThat(VectorQaPairs.idTierLabel("low", 1e21d)).isEqualTo("准确率低于 1e+21%");
        assertThat(VectorQaPairs.idTierLabel("low", 0.1d + 0.2d))
                .isEqualTo("准确率低于 0.30000000000000004%");
        assertThat(VectorQaPairs.idTierLabel("zero", 50d)).isEqualTo("全错");
        assertThat(VectorQaPairs.idTierLabel("partial", 50d)).isEqualTo("部分错");
        assertThat(VectorQaPairs.idTierLabel("full", 50d)).isEqualTo("全对");
        assertThat(VectorQaPairs.idTierLabel("none", 50d)).isEqualTo("无法评测");
    }

    @Test
    @DisplayName("Java-only：空集的 margin 产物是 count 0 + 七个 null 且没有 approximate 键；"
            + "summarizeJudged 的 queries 就是行数（含 not_evaluable 的行）")
    void emptyMarginHasNoApproximateKey() {
        ObjectNode stats = VectorQaMaths.Stats.empty().toJson();
        assertThat(keysOf(stats)).containsExactly("count", "min", "p5", "p10", "median", "p95",
                "max", "mean");
        assertThat(stats.get("count").asInt()).isZero();

        List<JudgedRow> rows = List.of(new JudgedRow("not_evaluable", null, null),
                new JudgedRow("correct", 1, 0.5d));
        JudgedSummary summary = VectorQaPairs.summarizeJudged(rows, 5);
        assertThat(summary.queries()).isEqualTo(2);
        assertThat(summary.evaluated()).isEqualTo(1);
        assertThat(summary.notEvaluable()).isEqualTo(1);
        assertThat(summary.margin().count()).isEqualTo(1);
        assertThat(summary.topkRecall()).isEqualTo(1.0d);
    }

    @Test
    @DisplayName("Java-only：byIdAccuracy 对同一行里重复出现的 ID 各记一次 ⇒ "
            + "各 ID 的 queries 之和可以大于行数（库外评测一行多个期望 ID）")
    void byIdAccuracyCountsDuplicateIds() {
        List<ByIdRow> rows = List.of(new ByIdRow("correct", 1, 0.5d, List.of("A", "A")));
        List<IdAccuracy> out = VectorQaPairs.byIdAccuracy(rows, Map.of(), ByIdRow::ids, 5);
        assertThat(out).hasSize(1);
        IdAccuracy accuracy = out.get(0);
        assertThat(accuracy.queries()).isEqualTo(2);
        assertThat(accuracy.correct()).isEqualTo(2);
        assertThat(accuracy.evaluated()).isEqualTo(2);
        assertThat(accuracy.topkHits()).isEqualTo(2);
        assertThat(accuracy.accuracy()).isEqualTo(1.0d);
        assertThat(accuracy.meanMargin()).isEqualTo(0.5d);
        assertThat(accuracy.name()).isEmpty();
    }
}
