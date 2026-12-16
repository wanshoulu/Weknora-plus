package com.graphbuilder.core.extract;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * J 段：跳级边去冗余（16 例）——{@code _dropRedundantAncestorEdges}。
 *
 * <p>LLM 常给同一个子节点同时挂「祖父边」和「父边」（跳级），或多块抽取各出一条同父重复边。
 * {@code fields.menu} 是权威路径证据，据此把入边收敛到<b>唯一正确父级</b>。
 * 四条规则按序判定、命中即返回，所以<b>规则顺序本身就是契约</b>：
 * 规则 0（无路径证据的 ROOT 直挂门禁）→ 规则 1（顶级段唯一父级是 ROOT）
 * → 规则 2（menu 倒数第二段 = 路径声明的父级）→ 规则 3（父级实体不存在时按祖先深度去冗余）。
 *
 * <p>golden 钉住的几处口径：
 * <ul>
 *   <li><b>{@code topSegs} 的门禁与 {@code _promoteTopLevelDomains} 同源</b>：路径首段必须是根名
 *       （{@code rootTitle} 或某个 ROOT 实体），否则幻觉路径「账户服务&gt;银行卡&gt;余额」
 *       会把「银行卡」误判成顶级段而被规则 1 误挂 ROOT
 *       （{@code hallucinatedTopSegmentNotPromotedToRoot}）；含 U+FFFD 的段同样不算证据；</li>
 *   <li><b>规则 0 的三个条件缺一不可</b>：无 menu、非顶级段、{@code has_child} 入边<b>全部</b>来自 ROOT，
 *       且该 target 还有<b>其它类型的边</b>维持连接才撤（仅剩 ROOT 边的真孤儿不动，
 *       多父并存无证据判定谁对也不动）；</li>
 *   <li><b>规则 2 的唯一前缀模糊匹配</b>：父级实体缺失时在 {@code Object.keys(nodeByName)} 里找
 *       {@code n.length >= 2 && parentName.indexOf(n) === 0}，<b>恰好 1 个</b>才用
 *       （{@code ambiguousFuzzyPrefixNotApplied}）；</li>
 *   <li><b>规则 1 / 2 的「无正确父级边」支路是改写不是丢弃</b>：把首条入边的 {@code source}
 *       <b>就地改值</b>（键位不动），其余丢弃；</li>
 *   <li><b>规则 3 的祖先深度三级判定</b>：source 名 == menu 倒数第二段 ⇒ {@code len-1}（<b>名字匹配优先</b>）；
 *       source 的 menu 是 target menu 的<b>真前缀</b> ⇒ 前缀段数；无 menu 但名字 == menu 首段 ⇒ 1；
 *       否则 -1（横向多父合法不动）。只留最深的一条 + 同深去重，{@code maxD < 1} 整条不动；</li>
 *   <li>⚠ 三处遍历序都是契约（{@code Object.keys(menuOf)} 建 {@code topSegs}、
 *       {@code Object.keys(inEdges)} 主循环、{@code Object.keys(nodeByName)} 模糊匹配）
 *       ⇒ Java 侧一律走 {@code jsKeys}（JS 的数组索引键会<b>数值升序前置</b>）；</li>
 *   <li>⚠ 有改动时返回<b>过滤后的新列表</b>，无改动时返回传入的同一个列表；
 *       入边改写作用在<b>原列表</b>上，所以后置状态里的 {@code relations} 长度不变、只是 {@code source} 换了值。</li>
 * </ul>
 */
@DisplayName("GraphExtractor J 段：跳级边去冗余的 21 个用例")
class GraphExtractorAncestorTest {

    private static final String SECTION = "ancestor";

    @AfterAll
    static void guard() {
        GraphExtractorGolden.assertSectionSize(SECTION);
        GraphExtractorGolden.assertSectionCovered(SECTION);
    }

    private void assertCase(String name) {
        ObjectNode args = GraphExtractorGolden.args(SECTION, name);
        GraphExtractorGolden.Run run = GraphExtractorGolden.run(SECTION, name);
        List<ObjectNode> entities = GraphExtractorGolden.entities(args);
        List<ObjectNode> relations = GraphExtractorGolden.relations(args);
        List<ObjectNode> kept = run.extractor().dropRedundantAncestorEdges(entities, relations);
        GraphExtractorGolden.assertCase(SECTION, name,
                GraphExtractorGolden.state(GraphExtractorGolden.arrayOf(kept), entities, relations),
                run.logs());
    }

    @Test
    @DisplayName("规则 1：顶级段收敛到 ROOT，已有 ROOT 边只留首条、没有则改写首条入边")
    void rule1TopSegmentConvergesToRoot() {
        List.of("topSegmentConvergesToRoot", "topSegmentWithoutRootEdgeRedirected",
                "duplicateRootEdgesDeduped", "hallucinatedTopSegmentNotPromotedToRoot")
                .forEach(this::assertCase);
    }

    @Test
    @DisplayName("规则 2：menu 倒数第二段是权威父级，父级缺失时做「唯一前缀」模糊匹配，父级名比较用原始名")
    void rule2DeclaredParent() {
        List.of("skipEdgeDroppedKeepsNearestParent", "declaredParentFuzzyPrefixMatch",
                "ambiguousFuzzyPrefixNotApplied", "rule2UsesRawParentNameNotNormalized")
                .forEach(this::assertCase);
    }

    @Test
    @DisplayName("规则 0：无路径证据的空壳 ROOT 分支撤销，真孤儿与多父并存都不动")
    void rule0RootShellGate() {
        List.of("rule0RootShellBranchRevoked", "rule0TrueOrphanRootEdgeKept",
                "rule0MultipleParentsUntouched", "rule0SkippedWhenTargetIsTopSegment")
                .forEach(this::assertCase);
    }

    @Test
    @DisplayName("规则 3：祖先深度只留最深一条、同深去重（含 maxD=1）、ROOT 跳级算深度 1、横向多父不动")
    void rule3AncestorDepth() {
        List.of("ancestorDepthRuleNoDeclaredParent", "horizontalMultiParentUntouched",
                "sameDepthDuplicatesDeduped", "rootSkipEdgeDepthOne", "depthPrefixVersusRootSkipTie",
                "duplicateRootSkipEdgesDeduped", "sameNameEntitiesLastMenuWins")
                .forEach(this::assertCase);
    }

    @Test
    @DisplayName("无改动支路：非 has_child 边不进索引、零边原样返回同一个列表")
    void noChangeReturnsSameArray() {
        List.of("nonHasChildEdgesIgnored", "noChangesReturnsSameArray").forEach(this::assertCase);
    }
}
