package com.graphbuilder.core.extract;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * M 段：公共抽取管线（7 例）——{@code _runExtraction(docs, options)}，<b>18 步</b>。
 *
 * <p>这一段钉的不是任何单个守卫的行为（A–J 段已经逐个钉过了），而是<b>顺序</b>：
 * 守卫链的排列本身就是契约，任何一次「顺手整理」都会让产物分叉。
 * <ul>
 *   <li><b>gleaning 的触发条件是「该 doc 的实体数 &lt; 3」</b>，按
 *       {@code e.sourceDoc === d.id} 严格相等计数（{@code gleaningTriggeredBelowThreeEntities}），
 *       {@code opts.gleaning === false} 才关（{@code gleaningDisabledByOption}，严格比较：
 *       {@code null} / {@code 0} 都算开）；</li>
 *   <li><b>gleaning 的合并去重是两套键</b>：实体按 {@code name::type}（首见优先），
 *       关系按 {@code source::type::target}——⚠ 已有边那侧是 {@code x.source + '::' + …}
 *       （{@code String} 强制，undefined 会变成字面量 {@code "undefined"}），新边那侧是
 *       {@code (r.source || '')}（{@code gleaningMergeDedupsByNameTypeAndRelationKey}）；</li>
 *   <li><b>跨块补抽的关系要 concat 进来</b>（{@code crossChunkRelationsConcatenated}：
 *       {@code batchSize: 1} 才真有两块；默认 5 会把两块合成一批，
 *       所有实体共用 {@code batch[0].id} ⇒ 跨块发现的 {@code docIds.length < 2} 门禁恒成立）；</li>
 *   <li><b>{@code _enforceRelationEndpoints} 跑两次</b>（对齐前后各一次）：
 *       对齐会把端点重写成不同 type 的实体，组合可能重新变非法
 *       （{@code guardChainRunsTwiceAfterAlign}）；</li>
 *   <li><b>某一批全挂时守卫链照跑</b>（{@code batchFailureStillRunsGuardChain}）：
 *       0 实体也要走完 18 步，因为 ROOT 兜底与占位根注入就在这条链的末端；</li>
 *   <li><b>返回 {@code rawEntities}（消解前全量）</b>：{@code stats.entitiesExtracted} 用它，
 *       与 {@code entities}（消解后）是两个数。</li>
 * </ul>
 */
@DisplayName("GraphExtractor M 段：_runExtraction 的 12 个用例")
class GraphExtractorPipelineTest {

    private static final String SECTION = "pipeline";

    @AfterAll
    static void guard() {
        GraphExtractorGolden.assertSectionSize(SECTION);
        GraphExtractorGolden.assertSectionCovered(SECTION);
    }

    private void assertCase(String name) {
        ObjectNode args = GraphExtractorGolden.args(SECTION, name);
        ArrayNode calls = Json.arr();
        GraphExtractorGolden.AsyncRun run = GraphExtractorGolden.runAsync(SECTION, name,
                GraphExtractorNetwork.scripted(args, calls));
        ObjectNode out = run.extractor().runExtraction(GraphExtractorGolden.docs(args), args.get("callOptions"));
        ObjectNode state = Json.obj();
        state.set("out", out);
        state.set("calls", calls);
        GraphExtractorGolden.assertAsyncResult(SECTION, name, state, run);
    }

    @Test
    @DisplayName("gleaning：触发阈值、可关闭、合并去重两套键")
    void gleaning() {
        List.of("singleDocNoGleaningNoCrossChunk", "gleaningTriggeredBelowThreeEntities",
                "threeEntitiesSkipGleaning", "gleaningDisabledByOption",
                "gleaningMergeDedupsByNameTypeAndRelationKey",
                "gleaningRelationKeyOrderIsSourceTypeTarget", "mergedNamesUnifiedBeforeResolve")
                .forEach(this::assertCase);
    }

    @Test
    @DisplayName("守卫链：跨块补抽要 concat、端点守卫跑两次、某批全挂也照跑")
    void guardChain() {
        List.of("crossChunkRelationsConcatenated", "guardChainRunsTwiceAfterAlign",
                "secondEnforceSwapsAfterAlignRewrite", "attachCreatedEdgeRedirectedByAncestorGuard",
                "batchFailureStillRunsGuardChain").forEach(this::assertCase);
    }
}
