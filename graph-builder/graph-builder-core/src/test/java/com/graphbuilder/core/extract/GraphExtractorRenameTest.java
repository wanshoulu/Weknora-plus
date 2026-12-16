package com.graphbuilder.core.extract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * F 段：改名与三条类型 / 唯一性守卫（31 例）——{@code _normalizeMergedNames} /
 * {@code _repairMojibakeNames} / {@code _promotePathParents} / {@code _promoteTopLevelDomains} /
 * {@code _enforceRootUniqueness}。
 *
 * <p>这一段全是「返回 relations、就地改 entities」的形态，所以 golden 记的是<b>整个后置状态</b>
 * （返回值 + 调用后的 entities + relations），只比返回值会漏掉一半契约。
 *
 * <p>golden 钉住的几处口径：
 * <ul>
 *   <li><b>{@code _normalizeMergedNames} 的分组键含类型</b>：同名不同类型不并；
 *       分隔符集是 {@code [\s/、,，;；·．.|｜]}（宽空白）；
 *       规范名取<b>字段最全</b>的那个（{@code fieldScore}），并列取首个；
 *       改完名还要<b>回写关系两端</b>；无分组时返回传入的同一个数组；</li>
 *   <li><b>{@code _repairMojibakeNames}</b> 三条恢复路径：①{@code menu} 尾段——
 *       ⚠ 这里的 {@code split('>')} <b>不做</b> {@code filter(Boolean)}（与其它三处不同）；
 *       ②通配否定类 {@code [^\s\n,>，。；;、|]{n}} 逐长度试探（1→6），
 *       <b>唯一命中且不含 U+FFFD</b> 才恢复，构造正则抛
 *       {@code PatternSyntaxException} 时 {@code break}；③改完名同样回写关系两端；</li>
 *   <li><b>{@code _promotePathParents}</b>：名字出现在任何 {@code menu} 的<b>非末段</b> ⇒ LEAF 升 CATEGORY
 *       （路径证据优先于类型摇摆）；</li>
 *   <li><b>{@code _promoteTopLevelDomains}</b>：两道门禁（{@code entityTypes.DOMAIN} 存在、
 *       路径首段必须是根名、第 2 段不含 U+FFFD），且 Node 这个方法<b>没有返回值</b>
 *       ⇒ golden 记 {@code "__undefined__"}；</li>
 *   <li><b>{@code _enforceRootUniqueness}</b>：只保留出边最多的一个 ROOT，其余降 CATEGORY。
 *       ⚠ 排序必须<b>稳定</b>（并列保留 {@code roots} 里的第一个），
 *       比较用 {@code e !== keep}（<b>引用</b>不等）⇒ 同名 ROOT 是两个对象时保留的那个不会被降级。</li>
 * </ul>
 */
@DisplayName("GraphExtractor F 段：改名与三条类型 / 唯一性守卫的 34 个用例")
class GraphExtractorRenameTest {

    private static final String SECTION = "rename";

    @AfterAll
    static void guard() {
        GraphExtractorGolden.assertSectionSize(SECTION);
        GraphExtractorGolden.assertSectionCovered(SECTION);
    }

    /**
     * 解释器：五个 op 共用「{@code entities} / {@code relations} / {@code docs} 就地改写」的形状。
     *
     * <p>⚠ {@code promotePathParents} / {@code promoteTopLevelDomains} 的用例<b>不带 relations</b>，
     * 生成器 {@code a.relations || []} 回落成空表 ⇒ Java 侧同样回落，
     * 于是后置状态里的 {@code relations} 恒为 {@code []}（这条也是断言）。
     */
    private void assertCase(String name) {
        ObjectNode args = GraphExtractorGolden.args(SECTION, name);
        GraphExtractorGolden.Run run = GraphExtractorGolden.run(SECTION, name);
        GraphExtractor extractor = run.extractor();
        List<ObjectNode> entities = GraphExtractorGolden.entities(args);
        List<ObjectNode> relations = GraphExtractorGolden.relations(args);
        JsonNode out;
        switch (args.path("op").asText()) {
            case "normalizeMergedNames" ->
                    out = GraphExtractorGolden.arrayOf(extractor.normalizeMergedNames(entities, relations));
            case "repairMojibakeNames" -> out = GraphExtractorGolden.arrayOf(
                    extractor.repairMojibakeNames(entities, relations, GraphExtractorGolden.docs(args)));
            case "promotePathParents" ->
                    out = GraphExtractorGolden.arrayOf(extractor.promotePathParents(entities));
            case "promoteTopLevelDomains" -> {
                extractor.promoteTopLevelDomains(entities);
                out = GraphExtractorGolden.UNDEFINED;
            }
            case "enforceRootUniqueness" ->
                    out = GraphExtractorGolden.arrayOf(extractor.enforceRootUniqueness(entities, relations));
            default -> throw new AssertionError("未知的 op: " + args.path("op").asText());
        }
        GraphExtractorGolden.assertCase(SECTION, name,
                GraphExtractorGolden.state(out, entities, relations), run.logs());
    }

    @Test
    @DisplayName("合并名归一：分组键含类型、规范名取字段最全者（并列取首个）、宽空白也算分隔符")
    void normalizeMergedNames() {
        List.of("mergedNamesSlashSeparator", "mergedNamesPicksRichestFields",
                "mergedNamesTieKeepsFirstCanon", "mergedNamesDifferentTypesNotGrouped",
                "mergedNamesNoGroupReturnsSameArray", "mergedNamesRewritesRelationEndpoints",
                "mergedNamesWideSeparators", "mergedNamesWideSpaceSeparator",
                "mergedNamesNullEntitySkipped").forEach(this::assertCase);
    }

    @Test
    @DisplayName("乱码恢复：menu 尾段、通配长度阶梯 1→6（唯一命中才恢复）、正则元字符转义、无 docs 不修")
    void repairMojibakeNames() {
        List.of("mojibakeRepairedFromMenuTail", "mojibakeMenuTailAlsoMojibakeKept",
                "mojibakeWildcardUniqueHit", "mojibakeWildcardAmbiguousKept",
                "mojibakeWildcardLengthLadder", "mojibakeWildcardLadderReachesSix",
                "mojibakeWildcardSkipsSeparators",
                "mojibakeNoDocsNoRepair", "mojibakeCleanNamesUntouched",
                "mojibakeRewritesBothEndpoints", "mojibakeRegexSpecialsEscaped").forEach(this::assertCase);
    }

    @Test
    @DisplayName("路径父级升级：menu 非末段的 LEAF 一律升 CATEGORY，ROOT 不升、非字符串 menu 忽略")
    void promotePathParents() {
        List.of("promotePathParentsLeafToCategory", "promotePathParentsRootNotPromoted",
                "promotePathParentsUntrimmedSegment", "promotePathParentsNonStringMenuIgnored")
                .forEach(this::assertCase);
    }

    @Test
    @DisplayName("顶级段升级：需要 DOMAIN 类型 + 根名门禁 + 乱码段不算证据，且 Node 无返回值")
    void promoteTopLevelDomains() {
        List.of("promoteTopLevelDomainsRequiresDomainType", "promoteTopLevelDomainsSkippedWithoutDomain",
                "promoteTopLevelDomainsRootGateRejectsHallucinatedPath",
                "promoteTopLevelDomainsRootEntityAsGate", "promoteTopLevelDomainsMojibakeSegmentRejected",
                "promoteTopLevelDomainsLeafNotPromoted").forEach(this::assertCase);
    }

    @Test
    @DisplayName("ROOT 唯一守卫：出边最多者留、并列留首个（稳定排序）、单根与无根不动")
    void enforceRootUniqueness() {
        List.of("rootUniquenessKeepsHighestOutDegree", "rootUniquenessTieKeepsFirst",
                "rootUniquenessSingleRootUntouched", "rootUniquenessNoRoot").forEach(this::assertCase);
    }
}
