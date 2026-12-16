package com.graphbuilder.core.extract;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * P 段：跨块关系发现（15 例）——{@code _discoverCrossChunkRelations(entities, relations, docs)}。
 *
 * <p>分块抽取后，跨块的实体间关系大概率漏抽（每块只看得见自己那 4000 字），
 * 这一步对<b>已消解</b>的实体做一次全局补抽。golden 钉住的口径：
 * <ul>
 *   <li><b>三道提前返回</b>：实体少于 2 个、路由没配（{@code llmRoute.apiKey} 缺失）、
 *       按 {@code sourceDoc} 分组后不足 2 组——都<b>不发调用、不记日志</b>；</li>
 *   <li><b>{@code sourceDoc} 可以是逗号拼接的多块</b>（{@code _mergeEntity} 合并同名实体的产物），
 *       此时该实体<b>同时进多个分组</b>（{@code commaSeparatedSourceDocJoinsBothGroups}）；</li>
 *   <li><b>去重键是 {@code src.toLowerCase() + '::' + type + '::' + tgt.toLowerCase()}</b>——
 *       ⚠ 与 {@code _detectAndResolveConflicts} 的 {@code src::tgt::type} <b>不是同一套</b>
 *       （台账 #189）：{@code dedupKeyIsSourceTypeTarget} 用「同端点换 type」钉住
 *       这条键把 type 算进去、把顺序算进去；</li>
 *   <li><b>端点校验是 {@code e.name === r.source} 严格相等</b>，不归一、不 trim
 *       （{@code endpointCheckIsStrictEquality}：模型把「账户 」写成「账户」就整条丢掉）；
 *       自环 {@code source === target} 也丢（{@code selfRelationDropped}）；</li>
 *   <li><b>prompt 的两处上限</b>：每块最多 30 个实体、已有关系摘要最多 40 条
 *       （{@code entityCapPerDocIsThirty} / {@code relationSummaryCapIsForty}）；
 *       段落标题取 {@code docs.find(d => d.id === did).title || did}
 *       （{@code unknownDocIdFallsBackToIdAsTitle}）；</li>
 *   <li><b>回包先抠 {@code obj.relations || obj.relation || []}</b>，再拼成
 *       {@code '{"entities":[],"relations":' + … + '}'} 交给 {@code _parseExtractionResult(…, [])}
 *       ⇒ 空 batch 让新边的 {@code sourceDoc} 落成 {@code ''}
 *       （{@code singularRelationKeyAlsoAccepted} / {@code fencedResponseWithProseIsUnwrapped}）；</li>
 *   <li><b>整段非致命</b>：解析不出（{@code unparseableResponseYieldsEmpty}）与调用抛错
 *       （{@code callFailureIsNonFatal}）都只返回空表；后者记一行
 *       {@code 跨块关系发现失败（非致命，跳过）: <msg>}，前者<b>不记</b>——
 *       因为内层 IIFE 自己把解析失败折成了 {@code []}。</li>
 * </ul>
 */
@DisplayName("GraphExtractor P 段：_discoverCrossChunkRelations 的 16 个用例")
class GraphExtractorCrossChunkTest {

    private static final String SECTION = "crossChunk";

    @AfterAll
    static void guard() {
        GraphExtractorGolden.assertSectionSize(SECTION);
        GraphExtractorGolden.assertSectionCovered(SECTION);
    }

    /**
     * 解释器：{@code out} 与后置状态里的 {@code entities} / {@code relations} 一起比——
     * 本方法<b>不改</b>入参（只读），所以后置状态等于入参这件事本身就是断言。
     */
    private void assertCase(String name) {
        ObjectNode args = GraphExtractorGolden.args(SECTION, name);
        ArrayNode calls = Json.arr();
        GraphExtractorGolden.AsyncRun run = GraphExtractorGolden.runAsync(SECTION, name,
                GraphExtractorNetwork.scripted(args, calls));
        List<ObjectNode> entities = GraphExtractorGolden.entities(args);
        List<ObjectNode> relations = GraphExtractorGolden.relations(args);
        List<ObjectNode> out = run.extractor()
                .discoverCrossChunkRelations(entities, relations, GraphExtractorGolden.docs(args));
        ObjectNode state = Json.obj();
        state.set("out", GraphExtractorGolden.arrayOf(out));
        state.set("calls", calls);
        state.set("entities", GraphExtractorGolden.arrayOf(entities));
        state.set("relations", GraphExtractorGolden.arrayOf(relations));
        GraphExtractorGolden.assertAsyncResult(SECTION, name, state, run);
    }

    @Test
    @DisplayName("三道提前返回：单块、实体不足 2、路由没配——都不发调用")
    void earlyReturns() {
        List.of("singleDocReturnsEmptyWithoutCall", "fewerThanTwoEntitiesReturnsEmpty",
                "noApiKeyReturnsEmpty").forEach(this::assertCase);
    }

    @Test
    @DisplayName("prompt 组装：按 sourceDoc 分组、段落标题回落、逗号拼接进多组、30/40 两处上限")
    void promptShape() {
        List.of("promptGroupsByDocWithTitleAndCaps", "unknownDocIdFallsBackToIdAsTitle",
                "commaSeparatedSourceDocJoinsBothGroups", "entityCapPerDocIsThirty",
                "relationSummaryCapIsForty").forEach(this::assertCase);
    }

    @Test
    @DisplayName("过滤口径：去重键 src::type::tgt、端点严格相等、自环丢弃")
    void filters() {
        List.of("dedupKeyIsSourceTypeTarget", "dedupKeyDoesNotLowerCaseType",
                "endpointCheckIsStrictEquality", "selfRelationDropped")
                .forEach(this::assertCase);
    }

    @Test
    @DisplayName("回包容错：围栏剥壳、单数 relation 键、解析不出与调用抛错都非致命")
    void tolerance() {
        List.of("fencedResponseWithProseIsUnwrapped", "singularRelationKeyAlsoAccepted",
                "unparseableResponseYieldsEmpty", "callFailureIsNonFatal").forEach(this::assertCase);
    }
}
