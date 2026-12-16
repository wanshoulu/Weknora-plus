package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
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
import static com.graphbuilder.core.vectorqa.VectorQaGolden.equivalenceEntries;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.equivalenceGroups;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.equivalenceText;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.knownIds;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * G0-① 段：{@code equivalence} 的 55 例 —— {@code tools/vector-qa/checks.js} 的等价 ID 四件套
 * （{@code equivalenceIndex} / {@code groupOf} / {@code parseEquivalenceText} /
 * {@code suggestEquivalenceByName}）。逐条口径见 {@link VectorQaEquivalence} 的类注释。
 *
 * <p>这一段的难点全在<b>「顺序」与「三态」</b>上，没有一处是数值：
 * <ul>
 *   <li>{@code equivalenceIndex} 的<b>成员序 ≠ 键序</b>：合并 {@code [["A","B"],["B","C"]]} 后
 *       成员是 {@code [B, C, A]}（先 {@code new Set(g)} 得 B、C，再并入 prev 的 A），
 *       而 Map 键序仍是首次出现序 {@code A, B, C}。两个序都在产物里，必须分开钉；</li>
 *   <li>{@code parseEquivalenceText} 的 {@code knownIds} 是<b>三态</b>：不传 / {@code null}
 *       都跳过未知检查，而<b>空集合是「传了」</b>（JS 里空 Set 是真值）⇒ 所有 ID 都算未知。
 *       {@code parseEquivalenceEmptyKnownIdsStillChecks} 与
 *       {@code parseEquivalenceNullKnownIdsSkipsCheck} 就是钉这个差别的；</li>
 *   <li>行分割 {@code /\r?\n/} 里<b>单独的 {@code \r} 不算换行</b>，但 {@code \r} 属 {@code \s}
 *       ⇒ {@code "A；B\rC；D"} 是一行四个 ID；而 JS 的 {@code split} <b>保留</b>尾部空串
 *       ⇒ Java 侧必须 {@code Pattern.split(text, -1)}，否则「第 N 行」的 N 会算错；</li>
 *   <li>{@code suggestEquivalenceByName} 的 {@code sameName} 数的是<b>组</b>不是 ID，
 *       且 {@code String(r.name || '').trim()} 让数字 {@code 12} 与字符串 {@code "12"} 并成一组、
 *       而 {@code 0} / {@code false} 是假值 ⇒ <b>整条记录被跳过</b>。</li>
 * </ul>
 *
 * <p>另含 {@value #JAVA_ONLY} 个 <b>Java-only 断言</b>：{@code Parsed.toJson()} /
 * {@code Suggestion.toJson()} 的 API 形状与键序、{@code groupOf} 返回的是<b>同一个</b>集合对象
 * （不是副本）、{@code equivalenceIndex} 的产物不随入参列表被改动而变、
 * 类型化入口与 {@code JsonNode} 入口产物逐字相同、
 * 以及手写分隔符扫描在 JS 宽空白集上与 {@code Character.isWhitespace} 的四字之差
 * （U+001C–U+001F 属后者不属前者）。
 */
@DisplayName("vector-qa 等价 ID G0-①：equivalenceIndex / groupOf / parseEquivalenceText / suggestEquivalenceByName"
        + "（55 例 + 6 个 Java-only 断言）")
class VectorQaEquivalenceTest {

    private static final String SECTION = "equivalence";

    private static final int JAVA_ONLY = 6;

    /** {@code equivalenceIndex} 的 13 条 result 用例（第 14 条是 throws）。 */
    private static final List<String> INDEX_CASES = List.of(
            "equivalenceIndexUndefinedGroups", "equivalenceIndexNullGroups", "equivalenceIndexEmptyGroups",
            "equivalenceIndexSingleGroup", "equivalenceIndexSingleIdGroup", "equivalenceIndexEmptyGroup",
            "equivalenceIndexTwoDisjointGroups", "equivalenceIndexMergesOnOverlap",
            "equivalenceIndexMergeOrderWithThreeGroups", "equivalenceIndexDuplicateIdsInGroup",
            "equivalenceIndexSelfMergeNoop", "equivalenceIndexEmptyStringId",
            "equivalenceIndexChainMergeKeepsFirstKeyOrder");

    /** {@code groupOf} 的 4 条 result 用例（第 5 条是 throws）。 */
    private static final List<String> GROUP_OF_CASES = List.of(
            "groupOfKnownId", "groupOfKnownIdSecondMember", "groupOfUnknownId", "groupOfEmptyIndex");

    /** {@code parseEquivalenceText} 的 24 条。 */
    private static final List<String> PARSE_CASES = List.of(
            "parseEquivalenceUndefinedText", "parseEquivalenceNullText", "parseEquivalenceZeroText",
            "parseEquivalenceFalseText", "parseEquivalenceEmptyString",
            "parseEquivalenceBasicFullWidthSemicolon", "parseEquivalenceEverySeparator",
            "parseEquivalenceDedupesWithinLine", "parseEquivalenceSingleIdWarns",
            "parseEquivalenceSingleIdWarnsLaterLine", "parseEquivalenceEmptyLinesNoWarning",
            "parseEquivalenceCrlfLines", "parseEquivalenceBareCrIsNotALineBreak",
            "parseEquivalenceTrimsPieces", "parseEquivalenceLeadingTrailingSeparators",
            "parseEquivalenceOnlySeparators", "parseEquivalenceThreeGroups",
            "parseEquivalenceUnknownIdsWarning", "parseEquivalenceUnknownOverTwentyTruncates",
            "parseEquivalenceUnknownExactlyTwentyNoEllipsis", "parseEquivalenceEmptyKnownIdsStillChecks",
            "parseEquivalenceNullKnownIdsSkipsCheck", "parseEquivalenceWarningOrder",
            "parseEquivalenceDuplicateUnknownCountedOnce");

    /** {@code suggestEquivalenceByName} 的 12 条。 */
    private static final List<String> SUGGEST_CASES = List.of(
            "suggestEquivalenceBasic", "suggestEquivalenceInsertionOrder", "suggestEquivalenceTrimsNames",
            "suggestEquivalenceSkipsEmptyNames", "suggestEquivalenceStringifiesName",
            "suggestEquivalenceExcludedDropsGroup", "suggestEquivalenceExcludedKeepsGroup",
            "suggestEquivalenceExcludedNull", "suggestEquivalenceExcludedEmpty",
            "suggestEquivalenceDuplicateIdSameName", "suggestEquivalenceSameNameCount",
            "suggestEquivalenceEmptyRecords");

    /** {@code suggestEquivalenceByName} 的类型化入口要用到的记录形状。 */
    private static final String TYPED_NAME = "开户";

    @AfterAll
    static void guard() {
        VectorQaGolden.assertSectionSize(SECTION);
        VectorQaGolden.assertSectionCovered(SECTION);
    }

    private static ObjectNode encodeIndex(Map<String, Set<String>> index) {
        ObjectNode out = Json.obj();
        out.put("size", index.size());
        ArrayNode entries = out.putArray("entries");
        index.forEach((id, members) -> {
            ArrayNode pair = entries.addArray();
            pair.add(id);
            ArrayNode memberArray = pair.addArray();
            members.forEach(memberArray::add);
        });
        return out;
    }

    private static ArrayNode encodeMembers(Set<String> members) {
        ArrayNode array = Json.arr();
        members.forEach(array::add);
        return array;
    }

    private static Set<String> excluded(JsonNode caseArgs) {
        JsonNode node = VectorQaGolden.revivedArg(caseArgs, "excludedIds");
        if (node.isNull() || node.isMissingNode()) {
            return null;
        }
        Set<String> ids = new LinkedHashSet<>();
        node.forEach(id -> ids.add(id.asText()));
        return ids;
    }

    private static ArrayNode excludedArray(Set<String> excluded) {
        if (excluded == null) {
            return null;
        }
        ArrayNode array = Json.arr();
        excluded.forEach(array::add);
        return array;
    }

    // ── equivalenceIndex ──

    @Test
    @DisplayName("equivalenceIndex：传递闭包靠「同组成员共享同一个 Set」，成员序与键序是两个不同的序")
    void equivalenceIndexBuildsSharedGroups() {
        for (String name : INDEX_CASES) {
            assertCase(SECTION, name, encodeIndex(VectorQaEquivalence.equivalenceIndex(
                    equivalenceGroups(args(SECTION, name)))));
        }
    }

    @Test
    @DisplayName("equivalenceIndex：组是字符串时抛（Node 是 TypeError: g.forEach is not a function）")
    void equivalenceIndexRejectsStringGroup() {
        String name = "equivalenceIndexStringGroupThrows";
        assertThrows(SECTION, name,
                () -> encodeIndex(VectorQaEquivalence.equivalenceIndex(equivalenceGroups(args(SECTION, name)))));
    }

    // ── groupOf ──

    @Test
    @DisplayName("groupOf：命中给那个共享集合，未命中给只含自己的单元素集合")
    void groupOfFallsBackToSingleton() {
        for (String name : GROUP_OF_CASES) {
            JsonNode caseArgs = args(SECTION, name);
            assertCase(SECTION, name, encodeMembers(VectorQaEquivalence.groupOf(
                    equivalenceEntries(caseArgs), caseArgs.path("id").asText())));
        }
    }

    @Test
    @DisplayName("groupOf：索引是 null 时抛（Node 是 TypeError，这里不加空值兜底）")
    void groupOfNullIndexThrows() {
        String name = "groupOfNullIndexThrows";
        JsonNode caseArgs = args(SECTION, name);
        assertThrows(SECTION, name, () -> VectorQaEquivalence.groupOf(
                equivalenceEntries(caseArgs), caseArgs.path("id").asText()));
    }

    // ── parseEquivalenceText ──

    @Test
    @DisplayName("parseEquivalenceText：行分割、九种分隔符、行内去重、行号从 1 起、未知 ID 汇总成一条")
    void parseEquivalenceTextGroupsAndWarns() {
        for (String name : PARSE_CASES) {
            JsonNode caseArgs = args(SECTION, name);
            assertCase(SECTION, name, VectorQaEquivalence
                    .parseEquivalenceText(equivalenceText(caseArgs), knownIds(caseArgs))
                    .toJson());
        }
    }

    // ── suggestEquivalenceByName ──

    @Test
    @DisplayName("suggestEquivalenceByName：同名成组（组序 = 名字首次出现序）、排除项、三个计数各数什么")
    void suggestEquivalenceByNameGroupsByTrimmedName() {
        for (String name : SUGGEST_CASES) {
            JsonNode caseArgs = args(SECTION, name);
            assertCase(SECTION, name, VectorQaEquivalence
                    .suggestEquivalenceByName(caseArgs.get("records"), excludedArray(excluded(caseArgs)))
                    .toJson());
        }
    }

    // ── Java-only ──

    @Test
    @DisplayName("Java-only：Parsed.toJson() 是 API 形状——两个数组键、键序 groups → warnings")
    void parsedJsonShape() {
        VectorQaEquivalence.Parsed parsed = VectorQaEquivalence.parseEquivalenceText(
                TextNode.valueOf("LONELY\nA；B"), null);
        ObjectNode json = parsed.toJson();
        assertThat(Json.write(VectorQaGolden.keyOrder(json))).isEqualTo("[\"groups\",\"warnings\"]");
        assertThat(json.path("groups").isArray()).isTrue();
        assertThat(json.path("warnings").isArray()).isTrue();
        assertThat(Json.write(json))
                .isEqualTo("{\"groups\":[[\"A\",\"B\"]],\"warnings\":[\"第 1 行只有 1 个 ID，已忽略\"]}");
        assertThat(parsed.groups()).containsExactly(List.of("A", "B"));
    }

    @Test
    @DisplayName("Java-only：Suggestion.toJson() 键序 groups → sameName → skipped → droppedIds，组内 name → ids")
    void suggestionJsonShape() {
        ArrayNode records = Json.arr();
        records.addObject().put("id", "A").put("name", TYPED_NAME);
        records.addObject().put("id", "B").put("name", TYPED_NAME);
        ObjectNode json = VectorQaEquivalence.suggestEquivalenceByName(records, null).toJson();
        assertThat(Json.write(VectorQaGolden.keyOrder(json)))
                .isEqualTo("[\"groups\",\"sameName\",\"skipped\",\"droppedIds\"]");
        assertThat(Json.write(VectorQaGolden.keyOrder(json.path("groups").path(0))))
                .isEqualTo("[\"name\",\"ids\"]");
        assertThat(Json.write(json)).isEqualTo(
                "{\"groups\":[{\"name\":\"开户\",\"ids\":[\"A\",\"B\"]}],\"sameName\":1,\"skipped\":0,\"droppedIds\":0}");
    }

    @Test
    @DisplayName("Java-only：groupOf 返回的是索引里那个集合对象本身（不是副本）⇒ 组内成员看到的完全一致")
    void groupOfReturnsSharedSet() {
        Map<String, Set<String>> index = VectorQaEquivalence.equivalenceIndex(
                List.of(List.of("A", "B"), List.of("B", "C")));
        Set<String> fromA = VectorQaEquivalence.groupOf(index, "A");
        Set<String> fromC = VectorQaEquivalence.groupOf(index, "C");
        assertThat(fromA).as("A 与 C 拿到的是同一个对象").isSameAs(fromC);
        assertThat(fromA).isSameAs(index.get("B"));
        Set<String> singleton = VectorQaEquivalence.groupOf(index, "ZZZ");
        assertThat(singleton).containsExactly("ZZZ");
        assertThat(singleton).as("未命中的单元素集合是新对象，不在索引里").isNotSameAs(fromA);
    }

    @Test
    @DisplayName("Java-only：equivalenceIndex 不复用入参的内层列表 ⇒ 改动入参不影响已建好的索引")
    void equivalenceIndexCopiesGroupMembers() {
        List<String> first = new ArrayList<>(List.of("A", "B"));
        List<List<String>> groups = new ArrayList<>();
        groups.add(first);
        Map<String, Set<String>> index = VectorQaEquivalence.equivalenceIndex(groups);
        first.add("SURPRISE");
        groups.add(List.of("X", "Y"));
        assertThat(index.get("A")).as("入参列表后续被改动，索引不受影响").containsExactly("A", "B");
        assertThat(index).as("入参清单后续被追加，索引不受影响").hasSize(2);
    }

    @Test
    @DisplayName("Java-only：类型化入口与 JsonNode 入口产物逐字相同（IdRecord 的 name 已 trim ⇒ 两个入口同果）")
    void typedEntryMatchesJsonEntry() {
        List<VectorQaTexts.IdRecord> records = List.of(
                idRecord("A", TYPED_NAME), idRecord("B", TYPED_NAME), idRecord("C", "销户"));
        VectorQaEquivalence.Suggestion typed =
                VectorQaEquivalence.suggestEquivalenceByName(records, List.of("C"));
        ArrayNode raw = Json.arr();
        raw.addObject().put("id", "A").put("name", TYPED_NAME);
        raw.addObject().put("id", "B").put("name", TYPED_NAME);
        raw.addObject().put("id", "C").put("name", "销户");
        ArrayNode excluded = Json.arr();
        excluded.add("C");
        assertThat(Json.write(typed.toJson()))
                .isEqualTo(Json.write(VectorQaEquivalence.suggestEquivalenceByName(raw, excluded).toJson()));
        assertThat(typed.sameName()).as("单名的「销户」不计入 sameName").isEqualTo(1);
        assertThat(typed.groups()).containsExactly(new VectorQaEquivalence.Group(TYPED_NAME, List.of("A", "B")));
    }

    private static VectorQaTexts.IdRecord idRecord(String id, String name) {
        return new VectorQaTexts.IdRecord(id, name, 0, List.of(), new LinkedHashMap<>(), List.of());
    }

    @Test
    @DisplayName("Java-only：分隔符扫描走 JS 宽空白集——U+00A0/U+3000/U+FEFF/U+2028 能切开，U+001C–U+001F 不能")
    void separatorScanUsesJsWhitespace() {
        for (String space : List.of("\t", "\u000b", "\r", " ", "\u00a0", "\u1680", "\u2000", "\u200a",
                "\u2028", "\u2029", "\u202f", "\u205f", "\u3000", "\ufeff")) {
            assertThat(VectorQaEquivalence.parseEquivalenceText(TextNode.valueOf("A" + space + "B"), null).groups())
                    .as("U+%04X 属 JS 的 \\s ⇒ 应切成两个 ID", (int) space.charAt(0))
                    .containsExactly(List.of("A", "B"));
        }
        // ⚠ U+001C–U+001F 属 Character.isWhitespace 但**不**属 JS 的 \s（台账 #148 那套口径差）
        for (char control = '\u001c'; control <= '\u001f'; control += 1) {
            assertThat(Character.isWhitespace(control)).as("U+%04X 在 Java 里算空白", (int) control).isTrue();
            assertThat(VectorQaEquivalence.parseEquivalenceText(
                    TextNode.valueOf("A" + control + "B；C"), null).groups())
                    .as("U+%04X 不属 JS 的 \\s ⇒ 不是分隔符", (int) control)
                    .containsExactly(List.of("A" + control + "B", "C"));
        }
    }
}
