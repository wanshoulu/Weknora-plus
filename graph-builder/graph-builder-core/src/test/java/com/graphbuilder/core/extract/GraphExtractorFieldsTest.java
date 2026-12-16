package com.graphbuilder.core.extract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * H 段：路径字段填充与文件名实体守卫（27 例）——{@code _fillFieldsFromPaths} /
 * {@code _dropFilenameEntities}。
 *
 * <p>这两步是「表格形态的源文档」特有的确定性修复：前一步从「菜单路径」列反推
 * {@code fields.scope_in} / {@code fields.menu}，后一步把 LLM 从提示词里看到的<b>文件名</b>
 * 误抽成的伪枢纽实体（度数可达上百）整颗摘掉。摘掉的子节点随后由路径补边重新挂回真实父级
 * ——所以这两个方法与 I 段的 {@code _attachOrphansFromPaths} 是一条链，
 * 任何一处口径漂移都会让「同一张表」建出不同的树。
 *
 * <p>golden 钉住的几处口径：
 * <ul>
 *   <li><b>路径单元格正则的尾部是先行断言</b>
 *       {@code (?=[\n,])} ⇒ 文档<b>最后一行没有换行时那条路径根本不参与索引</b>
 *       （{@code fillLastLineWithoutTrailingNewlineNotMatched}），
 *       单元格超过 120 字符也整条跳过；</li>
 *   <li><b>四张索引各管一种命中形态</b>：归一段名（取<b>祖先链最深</b>的那次出现）、
 *       后缀连写、前缀连写、末段→路径（供权威覆盖用）；</li>
 *   <li><b>字段只填空缺不覆盖</b>：{@code e.fields.scope_in} 已是非空数组的实体整条跳过；
 *       唯一例外是「源路径权威覆盖」，而它也<b>只修明确坏值</b>——
 *       {@code menu} 含 U+FFFD 或首段不是根名，覆盖时 {@code menu} 与 {@code scope_in} <b>同源重建</b>；</li>
 *   <li><b>{@code scope_in} 截 8 段、{@code menu} 截 120 字符</b>；顶级段的 {@code scope_in}
 *       用 <b>ROOT 名</b>填（LLM 常不抽 ROOT，回落 {@code rootTitle}），没有根名就整条跳过；</li>
 *   <li><b>键序</b>：{@code e.fields} 新建时 {@code scope_in} 先落、{@code menu} 后落；
 *       已存在时两键<b>各留原位</b>只换值；</li>
 *   <li><b>文件名守卫只认第一个 {@code #chunkN} 的 doc</b>（多文件合并抽取以首文件名为准），
 *       归一后长度 &lt; 4 直接放弃，包含判定加了 {@code n.length >= target.length * 0.6}
 *       的门槛防止真实体被长文件名吸收；</li>
 *   <li><b>{@code _fillFieldsFromPaths} 返回 {@code filled}</b>，而 {@code overridden}
 *       <b>只在日志里</b> ⇒ golden 把 {@code logs} 也当断言。</li>
 * </ul>
 */
@DisplayName("GraphExtractor H 段：路径字段填充与文件名守卫的 29 个用例")
class GraphExtractorFieldsTest {

    private static final String SECTION = "fields";

    @AfterAll
    static void guard() {
        GraphExtractorGolden.assertSectionSize(SECTION);
        GraphExtractorGolden.assertSectionCovered(SECTION);
    }

    /**
     * 解释器：两个 op 的后置状态形状相同（{@code {out, entities, relations}}），
     * 只是 {@code out} 一个是<b>数字</b>（{@code filled}）、一个是<b>三键对象</b>
     * （{@code {entities, relations, dropped}}）。
     *
     * <p>⚠ {@code fillFieldsFromPaths} 的用例<b>不带 relations</b>，生成器 {@code a.relations || []}
     * 回落空表 ⇒ 后置状态里 {@code relations} 恒为 {@code []}，这条也是断言。
     */
    private void assertCase(String name) {
        ObjectNode args = GraphExtractorGolden.args(SECTION, name);
        GraphExtractorGolden.Run run = GraphExtractorGolden.run(SECTION, name);
        List<ObjectNode> entities = GraphExtractorGolden.entities(args);
        List<ObjectNode> relations = GraphExtractorGolden.relations(args);
        List<JsonNode> docs = GraphExtractorGolden.docs(args);
        ObjectNode state;
        if ("fillFieldsFromPaths".equals(args.path("op").asText())) {
            int filled = run.extractor().fillFieldsFromPaths(entities, docs);
            state = GraphExtractorGolden.state(GraphExtractorGolden.integer(filled), entities, relations);
        } else if ("dropFilenameEntities".equals(args.path("op").asText())) {
            ObjectNode dropped = run.extractor().dropFilenameEntities(entities, relations, docs);
            state = GraphExtractorGolden.state(dropped, entities, relations);
        } else {
            throw new AssertionError("未知的 op: " + args.path("op").asText());
        }
        GraphExtractorGolden.assertCase(SECTION, name, state, run.logs());
    }

    @Test
    @DisplayName("精确段命中：只填空缺、最深祖先链胜出、只缺 menu 时只补 menu")
    void fillFromExactSegment() {
        List.of("fillFromExactSegment", "fillSkipsExistingScopeIn", "fillDeepestAncestorChainWins",
                "fillMenuMissingOnlyMenuFilled").forEach(this::assertCase);
    }

    @Test
    @DisplayName("顶级段：scope_in 用 ROOT 名填（实体优先、回落 rootTitle），无根名整条跳过")
    void fillTopSegment() {
        List.of("fillTopSegmentUsesRootName", "fillTopSegmentWithoutRootTitleSkipped",
                "fillTopSegmentUsesRootEntity").forEach(this::assertCase);
    }

    @Test
    @DisplayName("连写形态：后缀连写、前缀连写、「上级-尾段」取尾段、名字里的 > 先被归一剥掉")
    void fillJoinForms() {
        List.of("fillSuffixJoinAcrossSegments", "fillPrefixJoinForm", "fillDashPrefixedNameUsesTail",
                "fillStripsGreaterThanInName").forEach(this::assertCase);
    }

    @Test
    @DisplayName("截断上限：scope_in 只取前 8 段")
    void fillScopeInCap() {
        List.of("fillScopeInCappedAt8").forEach(this::assertCase);
    }

    @Test
    @DisplayName("源路径权威覆盖：只修乱码 menu 与幻觉根名，合法 menu 与歧义末段都不动")
    void fillAuthoritativeOverride() {
        List.of("fillAuthoritativeOverrideOnMojibakeMenu", "fillAuthoritativeOverrideOnHallucinatedRoot",
                "fillLegalMenuNotOverridden", "fillAmbiguousEndPathNotOverridden").forEach(this::assertCase);
    }

    @Test
    @DisplayName("单元格边界：尾先行断言、超长单元格、缺尾边界一律不进索引；无路径返回 0")
    void fillPathCellBoundary() {
        List.of("fillLastLineWithoutTrailingNewlineNotMatched", "fillNoPathsReturnsZero",
                "fillOverlongPathCellIgnored", "fillPathNeedsTrailingBoundary").forEach(this::assertCase);
    }

    @Test
    @DisplayName("文件名守卫：只认第一个 #chunkN、基名 <4 放弃、0.6 长度比门槛、连带丢弃 touching 关系")
    void dropFilenameEntities() {
        List.of("dropFilenameEntityExact", "dropFilenameEntityContained", "dropFilenameShortRealEntityKept",
                "dropFilenameLengthRatioBand", "dropFilenameNoChunkIdNoOp", "dropFilenameShortBaseIgnored",
                "dropFilenameShorterBaseIgnored", "dropFilenameSecondChunkIdIgnored",
                "dropFilenameDropsRelationsTouchingDropped").forEach(this::assertCase);
    }
}
