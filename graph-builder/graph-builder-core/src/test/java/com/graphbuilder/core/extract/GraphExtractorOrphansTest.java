package com.graphbuilder.core.extract;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * I 段：路径补边（15 例）——{@code _attachOrphansFromPaths}。
 *
 * <p>守卫链跑完后仍会剩一批<b>零关系实体</b>（典型来源是 H 段的文件名守卫刚释放出来的子节点）。
 * 表格的「菜单路径」列是权威层级证据，据此把它们挂回树上；父段没有实体就建 CATEGORY 占位并
 * 沿路径继续向上挂。这一步决定了「平铺到根的一堆叶子」能不能变回一棵树，
 * 直接影响质检的连通性得分与部署后的可导航性。
 *
 * <p>golden 钉住的几处口径：
 * <ul>
 *   <li><b>头道门禁是 schema</b>：模板没声明 {@code has_child} 就整条跳过
 *       （{@code noHasChildInSchemaNoOp}，由 {@code opts} 的 {@code @schema:none} 自描述）；</li>
 *   <li><b>「在树上」= 有 {@code has_child} 入边</b>：只有 {@code related_to} 等横切边的节点
 *       <b>不算</b>在树上，menu 路径在手仍按路径补挂（{@code crossCuttingEdgeDoesNotCountAsOnTree}）；</li>
 *   <li><b>候选命中两种形态</b>：精确归一名，或「上级-尾段」的<b>尾段</b>
 *       （{@code lastIndexOf('-')} 之后、长度 ≥2）；</li>
 *   <li><b>顶级菜单段</b>（路径第一段）只作为父出现、不进 {@code parentCount}，
 *       零关系且有 ROOT 实体时挂到 ROOT；ROOT 实体缺失 / 自己就是 ROOT / 端点组合非法都跳过；</li>
 *   <li><b>补边跑在端点守卫之后</b>，所以自身产出的边必须<b>一次合法</b>：
 *       {@code allowHasChild} 不通过就整条链中断（{@code illegalEndpointBreaksChain}）；</li>
 *   <li><b>并列父级取 {@code Object.keys} 序的第一个</b>（判定是严格 {@code >}），
 *       计数最大者胜（{@code mostFrequentParentWins}）；</li>
 *   <li><b>环守卫 {@code guardLoop++ < 8}</b>，父段已有实体时链就地闭合；</li>
 *   <li>⚠ 遍历的是 {@code entities.slice()}（<b>副本</b>）——循环里会往 {@code entities} push 占位节点，
 *       新 push 的<b>不再被访问</b>；</li>
 *   <li>⚠ 键序即契约：补出来的边是 {@code source,target,type,sourceDoc,confidence}
 *       （与 {@code _coerceRelation} 的 {@code source,type,target,…} <b>顺序不同</b>），
 *       占位实体是 {@code name,type,description,sourceDoc,confidence}（<b>无 {@code sourceChunk}</b>）；</li>
 *   <li>⚠ 返回的是<b>传入的同一个数组</b>（就地 push），无路径证据时原样返回。</li>
 * </ul>
 */
@DisplayName("GraphExtractor I 段：路径补边的 18 个用例")
class GraphExtractorOrphansTest {

    private static final String SECTION = "orphans";

    @AfterAll
    static void guard() {
        GraphExtractorGolden.assertSectionSize(SECTION);
        GraphExtractorGolden.assertSectionCovered(SECTION);
    }

    /**
     * 解释器：{@code out} 与后置状态里的 {@code relations} 在 Node 侧是<b>同一个数组对象</b>，
     * Java 侧同样返回传入的那个 {@code List} ⇒ 两份序列化结果必然相同，这条本身就是断言。
     *
     * <p>⚠ {@code placeholderEntityShape} 记的是<b>派生形状</b>：每条补出来的边的
     * {@code Object.keys}，以及每个 {@code sourceDoc === 'path-derived' && type === 'CATEGORY'}
     * 占位实体的 {@code Object.keys}——键序是这一步最容易漂的契约，单独拎出来红了才知道是键序而不是内容。
     */
    private void assertCase(String name) {
        ObjectNode args = GraphExtractorGolden.args(SECTION, name);
        GraphExtractorGolden.Run run = GraphExtractorGolden.run(SECTION, name);
        List<ObjectNode> entities = GraphExtractorGolden.entities(args);
        List<ObjectNode> relations = GraphExtractorGolden.relations(args);
        List<ObjectNode> attached = run.extractor()
                .attachOrphansFromPaths(entities, relations, GraphExtractorGolden.docs(args));
        ObjectNode state = "placeholderEntityShape".equals(name)
                ? placeholderShape(attached, entities)
                : GraphExtractorGolden.state(GraphExtractorGolden.arrayOf(attached), entities, relations);
        GraphExtractorGolden.assertCase(SECTION, name, state, run.logs());
    }

    private static ObjectNode placeholderShape(List<ObjectNode> attached, List<ObjectNode> entities) {
        ArrayNode edgeKeys = Json.arr();
        attached.forEach(relation -> edgeKeys.add(GraphExtractorGolden.keys(relation)));
        ArrayNode placeholderKeys = Json.arr();
        List<ObjectNode> placeholders = new ArrayList<>();
        for (ObjectNode entity : entities) {
            if (entity.path("sourceDoc").asText("").equals("path-derived")
                    && entity.path("type").asText("").equals("CATEGORY")) {
                placeholders.add(entity);
            }
        }
        placeholders.forEach(entity -> placeholderKeys.add(GraphExtractorGolden.keys(entity)));
        ObjectNode state = GraphExtractorGolden.state(edgeKeys);
        state.set("entities", placeholderKeys);
        return state;
    }

    @Test
    @DisplayName("基线：挂到已有父级、已在树上不动（即使路径另有父级）、横切边不算在树上、重复边不重加")
    void attachBaselines() {
        List.of("orphanAttachedToExistingParent", "alreadyOnTreeUntouched",
                "onTreeEntityNotReparented", "crossCuttingEdgeDoesNotCountAsOnTree",
                "duplicateEdgeNotReadded", "dashedTailSharesChildWithSibling",
                "noPathsReturnsSameArray").forEach(this::assertCase);
    }

    @Test
    @DisplayName("向上续挂：建 CATEGORY 占位、「上级-尾段」取尾段、计数最大父胜出、跨单元格链停在第 8 圈、键序契约")
    void attachChainAndPlaceholders() {
        List.of("orphanChainCreatesPlaceholderParents", "dashPrefixedOrphanUsesTail",
                "mostFrequentParentWins", "loopGuardStopsAtEight", "placeholderEntityShape")
                .forEach(this::assertCase);
    }

    @Test
    @DisplayName("顶级菜单段挂 ROOT：需要 ROOT 实体、自己不能是 ROOT、名字必须真是路径首段、端点组合必须合法")
    void attachTopSegmentToRoot() {
        List.of("topSegmentAttachedToRoot", "topSegmentWithoutRootEntitySkipped",
                "topSegmentIllegalEndpointSkipped", "nonTopSegmentOrphanNotAttachedToRoot")
                .forEach(this::assertCase);
    }

    @Test
    @DisplayName("两道门禁：schema 没声明 has_child 整条跳过；端点非法时整条链中断")
    void attachGates() {
        List.of("noHasChildInSchemaNoOp", "illegalEndpointBreaksChain").forEach(this::assertCase);
    }
}
