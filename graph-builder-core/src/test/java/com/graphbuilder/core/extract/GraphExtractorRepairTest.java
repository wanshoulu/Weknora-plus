package com.graphbuilder.core.extract;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * Q 段：LLM 孤儿修复 + ROOT 兜底（21 例）——{@code _repairOrphansAndGaps(entities, relations)}。
 *
 * <p>守卫链的最后一步、质检的前置：源数据「菜单路径」为空的行确定性无解，只能由 LLM 判断挂靠
 * 并补 {@code scope_in}。golden 钉住的口径：
 * <ul>
 *   <li><b>收集</b>：孤儿 = 零关系、缺口 = 有关系但 {@code fields.scope_in} 空，
 *       两者都<b>排除 ROOT</b>（根由 starter 提供）；度数统计<b>跳过 source/target 为假值的边</b>；</li>
 *   <li><b>候选父级</b> = {@code relationTypes.has_child.source_types} 去掉 ROOT，
 *       schema 没声明就回落 {@code ['CATEGORY','DOMAIN']}
 *       （{@code noHasChildInSchemaFallsBackToCategoryDomain}）；</li>
 *   <li><b>{@code skipLlmRepair = orphans > 0 && parents === 0}</b>：有孤儿要挂但无合法父级 ⇒
 *       整段 LLM 修复跳过（gaps 也无从标注），<b>但第 5 步 ROOT 兜底照跑</b>
 *       （{@code skipLlmRepairWhenNoParentsButRootFallbackRuns}）；</li>
 *   <li><b>两套索引口径</b>：{@code typeByNorm} 是 parents 先、entities 后且<b>首见优先</b>；
 *       {@code parentNorms} 只有 parents 且<b>末个覆盖</b>——别统一；</li>
 *   <li><b>挂靠要过三关</b>：父级在候选名单里（{@code parentOutsideCandidatesIgnored}）、
 *       {@code allowHasChild(pType, oType)} 合法（{@code illegalEndpointComboIgnored}）、
 *       实体确为孤儿（B 类即使输出了 parent 也不挂，{@code gapEntityWithParentNotAttached}）；
 *       名字匹配走归一（{@code parentMatchedAfterNormalization}）；</li>
 *   <li>⚠ <b>挂靠边的 {@code source} 是 {@code String(rp.parent)}——LLM 的原串</b>，
 *       不是归一后的候选父级名；键序 {@code source,target,type,sourceDoc,confidence}，
 *       {@code sourceDoc: 'llm-orphan-repair'}、{@code confidence: 0.75}；</li>
 *   <li><b>{@code scope_in} 只补空缺</b>（{@code existingScopeNotOverwritten}），A/B 通用，
 *       标签 {@code map(String(t).trim()).filter(Boolean).slice(0, 8)}
 *       （{@code scopeTagsTrimmedFilteredAndCapped}）；</li>
 *   <li><b>分批 30</b>（{@code secondBatchOfThirty}：31 个目标 ⇒ 两次调用）；
 *       单批失败非致命、记 {@code LLM 孤儿修复第 N 批失败（非致命，跳过）: <msg>}
 *       且<b>兜底照跑</b>（{@code batchFailureIsNonFatalAndFallbackRuns}）；</li>
 *   <li><b>第 5 步兜底</b>：修复后仍零关系的长尾实体挂 ROOT，{@code confidence: 0.5}；
 *       entities 里没有 ROOT 实体时<b>注入占位 ROOT</b>
 *       （键序 {@code name,type,description('模板预置根'),sourceDoc('root-fallback'),confidence(1)}，
 *       <b>无 {@code sourceChunk}</b>）；剩余 &gt; 10 保守不挂
 *       （{@code rootFallbackSkippedAboveTenRemaining}）；无 ROOT 实体又无 {@code rootTitle}
 *       整步跳过（{@code rootFallbackSkippedWithoutRootTitle}）；</li>
 *   <li><b>返回的就是传入的那个 relations 引用</b>（就地 push）；entities 也就地被 push 占位根。</li>
 * </ul>
 */
@DisplayName("GraphExtractor Q 段：_repairOrphansAndGaps 的 24 个用例")
class GraphExtractorRepairTest {

    private static final String SECTION = "repair";

    @AfterAll
    static void guard() {
        GraphExtractorGolden.assertSectionSize(SECTION);
        GraphExtractorGolden.assertSectionCovered(SECTION);
    }

    /** 解释器：{@code out} 与后置 {@code relations} 在 Node 侧是同一个数组对象，Java 侧同样返回入参那个 List。 */
    private void assertCase(String name) {
        ObjectNode args = GraphExtractorGolden.args(SECTION, name);
        ArrayNode calls = Json.arr();
        GraphExtractorGolden.AsyncRun run = GraphExtractorGolden.runAsync(SECTION, name,
                GraphExtractorNetwork.scripted(args, calls));
        List<ObjectNode> entities = GraphExtractorGolden.entities(args);
        List<ObjectNode> relations = GraphExtractorGolden.relations(args);
        List<ObjectNode> out = run.extractor().repairOrphansAndGaps(entities, relations);
        ObjectNode state = Json.obj();
        state.set("out", GraphExtractorGolden.arrayOf(out));
        state.set("calls", calls);
        state.set("entities", GraphExtractorGolden.arrayOf(entities));
        GraphExtractorGolden.assertAsyncResult(SECTION, name, state, run);
    }

    @Test
    @DisplayName("提前返回：路由没配、零孤儿零缺口、ROOT 永不算孤儿")
    void earlyReturns() {
        List.of("noApiKeyReturnsRelationsUnchanged", "noOrphansNoGapsReturnsEarly",
                "rootEntitiesNeverCountedAsOrphans").forEach(this::assertCase);
    }

    @Test
    @DisplayName("挂靠三关：候选名单、端点组合合法、必须是孤儿；名字匹配走归一")
    void attachGates() {
        List.of("attachOrphanToCandidateParent", "parentOutsideCandidatesIgnored",
                "illegalEndpointComboIgnored", "typeByNormPrefersParentTypeOverFirstEntity",
                "gapEntityWithParentNotAttached", "parentMatchedAfterNormalization",
                "noHasChildInSchemaFallsBackToCategoryDomain")
                .forEach(this::assertCase);
    }

    @Test
    @DisplayName("scope_in：只补空缺、trim + filter + 截 8")
    void scopeIn() {
        List.of("fillScopeInForGapEntity", "existingScopeNotOverwritten",
                "scopeTagsTrimmedFilteredAndCapped").forEach(this::assertCase);
    }

    @Test
    @DisplayName("ROOT 兜底：注入占位根、>10 不挂、无根名整步跳过、skipLlmRepair 时照跑")
    void rootFallback() {
        List.of("skipLlmRepairWhenNoParentsButRootFallbackRuns", "rootFallbackInjectsPlaceholderRoot",
                "rootFallbackSkippedAboveTenRemaining", "rootFallbackSkippedWithoutRootTitle")
                .forEach(this::assertCase);
    }

    @Test
    @DisplayName("分批与容错：30 一批、单批失败非致命且兜底照跑、围栏 / 单数键 / 非数组 / 解析不出")
    void batchingAndTolerance() {
        List.of("batchFailureIsNonFatalAndFallbackRuns", "secondBatchOfThirty",
                "secondBatchFailureLogsBatchOrdinal", "relationWithFalsyEndpointSkippedInDegree",
                "fencedRepairsWithSingularKey", "repairsNotAnArraySkipped",
                "unparseableRepairResponseSkipped").forEach(this::assertCase);
    }
}
