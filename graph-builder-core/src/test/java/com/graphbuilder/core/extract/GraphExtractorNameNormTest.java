package com.graphbuilder.core.extract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * A 段：名称归一与类型容错（42 例）——{@code _normalizeEntityName} / {@code _stripCommonSuffix} /
 * {@code _matchType}。
 *
 * <p>这三个方法是整条抽取管线的<b>连接组织</b>：实体消解按归一名建组、端点对齐按归一名找实体、
 * 路径补边按归一名认父子、{@code _matchType} 决定 LLM 给的类型串能不能落进 schema。
 * 归一口径漂一个字符，「同一个功能」在两个版本里就会变成两个节点，
 * 而这类分叉在最终图谱上表现为<b>重复节点 + 断链</b>，很难回溯到源头。
 *
 * <p>golden 钉住的几处 JS 怪癖：
 * <ul>
 *   <li><b>JS 的 {@code \s} 比 Java 宽</b>：NBSP / U+2028 / U+2029 / U+3000 都算空白
 *       （{@code normalizeCollapsesWideWhitespace} / {@code matchTypeNbspSeparator}）；</li>
 *   <li><b>尾标点正则跑在 {@code trim()} 之后</b>，而 Java 的 {@code $} 还认「末尾行终止符之前」
 *       （行终止符集<b>含</b> U+0085 NEL）⇒ 必须写 {@code \z}，否则 {@code '甲、\u0085'}
 *       会被误剥（{@code normalizeTrailingPunctBeforeNelNotStripped}）；</li>
 *   <li><b>括号后缀可半角 / 全角交叉配对</b>，且<b>未闭合的括号不剥</b>；</li>
 *   <li><b>{@code _matchType} 三级匹配</b>：原样 → 忽略大小写 → 去 {@code [\s\-_]} 后忽略大小写，
 *       并列时取 {@code Object.keys} 序的<b>第一个</b>（{@code matchTypeFirstKeyWinsOnTie}）；</li>
 *   <li><b>类型表用 {@code Object.prototype.hasOwnProperty} 口径</b>：{@code 'toString'}
 *       在原型链上但不是自有键 ⇒ 不算命中（{@code matchTypePrototypeKeyNotOwn}）；</li>
 *   <li><b>{@code null} / {@code undefined} 返回 {@code null}</b>，而 {@code _normalizeEntityName}
 *       对它们返回 {@code "null"} / {@code "undefined"} 归一后的结果——两者口径不同。</li>
 * </ul>
 */
@DisplayName("GraphExtractor A 段：名称归一与类型容错的 42 个用例")
class GraphExtractorNameNormTest {

    private static final String SECTION = "nameNorm";

    @AfterAll
    static void guard() {
        GraphExtractorGolden.assertSectionSize(SECTION);
        GraphExtractorGolden.assertSectionCovered(SECTION);
    }

    /**
     * 解释器：按 {@code args.op} 分派，按 {@code opts} 造实例，不手抄夹具。
     *
     * <p>⚠ {@code _matchType} 的第二个实参（类型表）由 {@code args.typeMap} 声明——
     * 15 条用例里<b>两种常量表混着用</b>（{@code Concept} / {@code Widget} 打实体表，
     * {@code relates-to} / {@code derive s_from} / {@code pre\u00a0cedes} 打关系表），
     * 不记进 args，Java 侧就只能按用例名猜表 ⇒ 猜错一条静默返回 {@code null}。
     */
    private void assertCase(String name) {
        ObjectNode args = GraphExtractorGolden.args(SECTION, name);
        GraphExtractorGolden.Run run = GraphExtractorGolden.run(SECTION, name);
        GraphExtractor extractor = run.extractor();
        JsonNode out;
        switch (args.path("op").asText()) {
            case "normalizeEntityName" ->
                    out = GraphExtractorGolden.text(extractor.normalizeEntityName(args.get("raw")));
            case "stripCommonSuffix" ->
                    out = GraphExtractorGolden.text(extractor.stripCommonSuffix(args.path("name").asText()));
            case "matchType" -> out = GraphExtractorGolden.text(
                    extractor.matchType(args.get("raw"), typeMap(args)));
            default -> throw new AssertionError("未知的 op: " + args.path("op").asText());
        }
        GraphExtractorGolden.assertCase(SECTION, name, GraphExtractorGolden.state(out), run.logs());
    }

    private static ObjectNode typeMap(ObjectNode args) {
        return switch (args.path("typeMap").asText()) {
            case GraphExtractorGolden.ENTITY_TABLE_SENTINEL -> GraphExtractor.ENTITY_TYPES;
            case GraphExtractorGolden.RELATION_TABLE_SENTINEL -> GraphExtractor.RELATION_TYPES;
            case GraphExtractorGolden.SCHEMA_SENTINEL -> GraphExtractorGolden.v4EntityTypes();
            default -> throw new AssertionError("未知的 typeMap 哨兵: " + args.path("typeMap").asText());
        };
    }

    @Test
    @DisplayName("golden 自身守卫：十段计数、顶层全局量、常量表与 AssetRules 派生表逐字对齐")
    void goldenGuardsAndConstants() {
        GraphExtractorGolden.assertTotal();
        GraphExtractorGolden.assertConstants();
    }

    @Test
    @DisplayName("归一基线：ASCII 小写化、全角折半角、U+3000 变空格、空白折叠")
    void normalizeBasics() {
        List.of("normalizeAscii", "normalizeFullWidth", "normalizeIdeographicSpaceBecomesAscii",
                "normalizeCollapsesWhitespace", "normalizeCollapsesWideWhitespace",
                "normalizeLowercasesAscii").forEach(this::assertCase);
    }

    @Test
    @DisplayName("括号后缀：半角 / 全角可交叉配对，未闭合的不剥")
    void normalizeParenSuffix() {
        List.of("normalizeStripsParenSuffixHalf", "normalizeStripsParenSuffixFull",
                "normalizeMixedParenPair", "normalizeUnclosedParenKept").forEach(this::assertCase);
    }

    @Test
    @DisplayName("尾标点剥离跑在 trim 之后，且必须用 \\z（Java 的 $ 会认 NEL 之前的位置）")
    void normalizeTrailingPunctuation() {
        List.of("normalizeStripsTrailingPunct", "normalizeTrailingNewlineTrimmedBeforePunctStrip",
                "normalizeTrailingPunctBeforeNelNotStripped", "normalizeNelNotStripped")
                .forEach(this::assertCase);
    }

    @Test
    @DisplayName("非字符串入参：null / 数字 / 对象 / 数组一律走 String(v) 再归一")
    void normalizeNonStringRaw() {
        List.of("normalizeNullAndUndefined", "normalizeNumber", "normalizeObject", "normalizeArray")
                .forEach(this::assertCase);
    }

    @Test
    @DisplayName("去通用后缀：app / application 的交替优先序、中文后缀、只剥一次、先 trim")
    void stripCommonSuffix() {
        List.of("stripSuffixApp", "stripSuffixAppUpper", "stripSuffixApplication",
                "stripSuffixSystemChinese", "stripSuffixPlatform", "stripSuffixModule",
                "stripSuffixNoMatch", "stripSuffixOnlyOnce", "stripSuffixTrailingSpaceTrimmed")
                .forEach(this::assertCase);
    }

    @Test
    @DisplayName("类型匹配第一 / 二级：原样命中、忽略大小写命中")
    void matchTypeExactAndCaseInsensitive() {
        List.of("matchTypeExact", "matchTypeCaseInsensitive", "matchTypeUpper").forEach(this::assertCase);
    }

    @Test
    @DisplayName("类型匹配第三级：去 [\\s\\-_] 后忽略大小写（NBSP 与 U+3000 也算分隔符）")
    void matchTypeSeparatorInsensitive() {
        List.of("matchTypeCompactSeparator", "matchTypeCompactDashUnderscore",
                "matchTypeCompactWideSpace", "matchTypeNbspSeparator").forEach(this::assertCase);
    }

    @Test
    @DisplayName("类型匹配的负例：未知名 / null / undefined / 数字 / 原型链键 / 纯空白")
    void matchTypeNegative() {
        List.of("matchTypeUnknown", "matchTypeNullReturnsNull", "matchTypeUndefinedReturnsNull",
                "matchTypeNumber", "matchTypePrototypeKeyNotOwn", "matchTypeEmptyString")
                .forEach(this::assertCase);
    }

    @Test
    @DisplayName("v4 派生表：模板声明的类型照样命中，并列时取 Object.keys 序的第一个")
    void matchTypeAgainstDerivedSchema() {
        List.of("matchTypeV4Leaf", "matchTypeFirstKeyWinsOnTie").forEach(this::assertCase);
    }
}
