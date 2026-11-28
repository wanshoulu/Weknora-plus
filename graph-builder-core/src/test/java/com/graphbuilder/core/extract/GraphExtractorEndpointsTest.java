package com.graphbuilder.core.extract;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * G 段：端点守卫与对齐（14 例）——{@code _enforceRelationEndpoints} / {@code _alignRelationEndpoints}。
 *
 * <p>这两步是「LLM 的自由边」与「模板的强 schema」之间的收口：
 * 前者按端点类型约束做<b>换向 → 改型 → 丢弃</b>三级修复，
 * 后者把边端点<b>对齐到实际存在的实体</b>（原样名优先，其次归一名），对不上就丢。
 * 顺序是先对齐再守卫（守卫要按名字查实体类型），跑反了会把一批本该换向修复的边直接丢掉。
 *
 * <p>golden 钉住的几处口径：
 * <ul>
 *   <li><b>自环守卫跑在最前面且单独一条日志</b>，判定用
 *       {@code String(r.source) !== String(r.target)}——两端<b>都缺</b>时是
 *       {@code "undefined" !== "undefined"} ⇒ 假 ⇒ 照样被丢弃；</li>
 *   <li><b>换向是原地交换值</b>（{@code r.source} / {@code r.target} 的<b>键位不动</b>），
 *       改型是原地改 {@code r.type}；改型优先 {@code related_to}，
 *       否则取<b>首个</b>允许该端点组合的类型；</li>
 *   <li><b>没有 {@code source_types} / {@code target_types} 声明就整条透传</b>
 *       （常量 {@code RELATION_TYPES} 没有这两个键 ⇒ 知识图谱口径不受影响）；</li>
 *   <li><b>端点实体查不到时放行</b>（无证据不判非法）；</li>
 *   <li><b>类型查表按归一名的首个命中</b>：{@code 账户（App）} 与 {@code 账户} 归一后同名时，
 *       取 {@code entities} 里<b>靠前</b>的那个的类型；</li>
 *   <li><b>{@code _alignRelationEndpoints} 原样名优先于归一名</b>，且 {@code null} 边、
 *       缺 {@code source} / {@code target} 的边一律计入 dropped。</li>
 * </ul>
 */
@DisplayName("GraphExtractor G 段：端点守卫与对齐的 14 个用例")
class GraphExtractorEndpointsTest {

    private static final String SECTION = "endpoints";

    @AfterAll
    static void guard() {
        GraphExtractorGolden.assertSectionSize(SECTION);
        GraphExtractorGolden.assertSectionCovered(SECTION);
    }

    /**
     * 解释器：两个 op 都是「{@code (entities, relations) → 过滤后的新列表 + 就地改写}」。
     *
     * <p>⚠ {@code hasChildOnlySchemaStillGuards} 的 {@code args.relationTypes} 是<b>惰性标记</b>：
     * 生成器的 {@code endpointCase} 只读 {@code a.options}，于是它实际拿到的是<b>完整 v4 表</b>——
     * 这条已由 {@code opts} 自描述地记下来（{@code {"entityTypes":"@schema:v4","relationTypes":"@schema:v4"}}），
     * Java 侧照 {@code opts} 造实例即可复现，不需要知道那个惰性标记的存在。
     */
    private void assertCase(String name) {
        ObjectNode args = GraphExtractorGolden.args(SECTION, name);
        GraphExtractorGolden.Run run = GraphExtractorGolden.run(SECTION, name);
        List<ObjectNode> entities = GraphExtractorGolden.entities(args);
        List<ObjectNode> relations = GraphExtractorGolden.relations(args);
        List<ObjectNode> out = "enforceRelationEndpoints".equals(args.path("op").asText())
                ? run.extractor().enforceRelationEndpoints(entities, relations)
                : run.extractor().alignRelationEndpoints(entities, relations);
        GraphExtractorGolden.assertCase(SECTION, name,
                GraphExtractorGolden.state(GraphExtractorGolden.arrayOf(out), entities, relations),
                run.logs());
    }

    @Test
    @DisplayName("放行支路：合法端点、无约束声明、端点实体查不到，一律原样透传；自环单独一条日志")
    void enforcePassThrough() {
        List.of("legalEndpointKept", "selfLoopDropped", "missingEndpointEntityPassesThrough",
                "noConstraintDeclarationPassesThrough").forEach(this::assertCase);
    }

    @Test
    @DisplayName("三级修复：换向（键位不动只换值）→ 改型（优先 related_to）→ 丢弃，类型查表取归一名首个命中")
    void enforceRepairLadder() {
        List.of("illegalEndpointsSwapped", "illegalEndpointsRetypedToRelatedTo", "illegalEndpointsDropped",
                "typeLookupPrefersFirstNormalizedHit", "hasChildOnlySchemaStillGuards")
                .forEach(this::assertCase);
    }

    @Test
    @DisplayName("端点对齐：原样名优先于归一名，未知端点 / null 边 / 缺端点一律计入 dropped")
    void alignRelationEndpoints() {
        List.of("alignRewritesNormalizedEndpoint", "alignDropsUnknownEndpoint",
                "alignDropsMissingSourceOrTarget", "alignPrefersRawNameOverNormalized",
                "alignEmptyRelations").forEach(this::assertCase);
    }
}
