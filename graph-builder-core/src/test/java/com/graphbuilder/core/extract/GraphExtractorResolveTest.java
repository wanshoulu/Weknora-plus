package com.graphbuilder.core.extract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * E 段：实体消解与冲突归约（22 例）——{@code _resolveEntities}（含 {@code _mergeEntity}）/
 * {@code _detectAndResolveConflicts}。
 *
 * <p>分块抽取必然产出跨块重复实体，这两步决定「谁活下来、活下来的长什么样」。
 * 它们同时是 {@code /extract} 产物<b>可复现性</b>的关键：合并规则里任何一处
 * 「取后者」变成「取前者」，同一份文档跑两遍就会得到不同的 {@code description} 与
 * {@code sourceDoc} 串，进而 {@code pendingDigest} 变、{@code review-apply} 误判 {@code sourceChanged}。
 *
 * <p>golden 钉住的几处 JS 怪癖：
 * <ul>
 *   <li><b>{@code e.name.length > existE.name} 是「数字 &gt; 字符串」</b>：右侧
 *       {@code ToNumber('账户管理')} = NaN ⇒ 比较<b>恒为假</b> ⇒ 注释里「保留更长的名称作为规范名」
 *       这条意图<b>从没生效过</b>。照抄不修（台账 #186），golden 的
 *       {@code fuzzyMergeKeepsShorterExistingName} 钉住它；唯一能让它为真的形状是
 *       既有实体的<b>原始名是纯数字</b>（{@code numericExistingNameEnablesLengthCompare}）；</li>
 *   <li><b>低置信度不覆盖 {@code description}</b>，但 {@code sourceDoc} 照样追加；</li>
 *   <li><b>{@code sourceDoc} 去重用子串判定</b>（{@code indexOf >= 0}），
 *       于是 {@code 'd1, d2'} 已含 {@code 'd1'} ⇒ 不重复追加；</li>
 *   <li><b>{@code fields} 只并进空值</b>：目标键已有非空值就整键跳过；</li>
 *   <li><b>模糊合并的门槛</b>：基名（去后缀 + 归一）≥ 4 字符、且<b>类型相同</b>；</li>
 *   <li><b>返回的数组装的是入参里的同一批对象引用</b>（不是拷贝）⇒ Java 侧必须是
 *       {@code List<ObjectNode>} 且不做 deepCopy；</li>
 *   <li><b>关系去重的键是 {@code src::tgt::rtype}</b>，而 {@code _discoverCrossChunkRelations}
 *       用的是 {@code src::rtype::tgt} ⇒ 两套口径（golden 的
 *       {@code conflictRelationDedupKeyTypeSwapped} 钉住前者对「甲→乙 / 乙→甲」判定为<b>不同</b>）；</li>
 *   <li><b>缺 {@code source} / {@code target} 时回落空串</b>，于是两条都缺 source 的边会互相去重。</li>
 * </ul>
 */
@DisplayName("GraphExtractor E 段：实体消解与冲突归约的 24 个用例")
class GraphExtractorResolveTest {

    private static final String SECTION = "resolve";

    @AfterAll
    static void guard() {
        GraphExtractorGolden.assertSectionSize(SECTION);
        GraphExtractorGolden.assertSectionCovered(SECTION);
    }

    private void assertCase(String name) {
        ObjectNode args = GraphExtractorGolden.args(SECTION, name);
        GraphExtractorGolden.Run run = GraphExtractorGolden.run(SECTION, name);
        List<ObjectNode> entities = GraphExtractorGolden.entities(args);
        JsonNode out;
        ObjectNode state;
        if ("resolveEntities".equals(args.path("op").asText())) {
            List<ObjectNode> resolved = run.extractor().resolveEntities(entities);
            out = GraphExtractorGolden.arrayOf(resolved);
            state = GraphExtractorGolden.state(out, entities);
        } else if ("detectAndResolveConflicts".equals(args.path("op").asText())) {
            List<ObjectNode> relations = GraphExtractorGolden.relations(args);
            ObjectNode resolved = run.extractor().detectAndResolveConflicts(entities, relations);
            state = GraphExtractorGolden.state(resolved, entities, relations);
        } else {
            throw new AssertionError("未知的 op: " + args.path("op").asText());
        }
        GraphExtractorGolden.assertCase(SECTION, name, state, run.logs());
    }

    @Test
    @DisplayName("精确归一去重：同名合并、高置信度胜出、低 / 等置信度都不覆盖 description")
    void resolveExactDuplicates() {
        List.of("distinctNamesKept", "exactNormalizedDuplicateMerged", "higherConfidenceWins",
                "lowerConfidenceDoesNotOverwriteDescription", "equalConfidenceKeepsExistingDescription")
                .forEach(this::assertCase);
    }

    @Test
    @DisplayName("模糊合并：基名 ≥4 且同类型才并，「保留更长名」因数字 > 字符串恒假而从未生效（#186）")
    void resolveFuzzyMerge() {
        List.of("fuzzyMergeOnStrippedBaseName", "fuzzyMergeKeepsShorterExistingName",
                "numericExistingNameEnablesLengthCompare", "fuzzyMatchRequiresFourCharBase",
                "fuzzyMatchStripsSuffixOnlyOnce",
                "fuzzyMatchDifferentTypesNotMerged", "differentBaseNamesNotMerged")
                .forEach(this::assertCase);
    }

    @Test
    @DisplayName("sourceDoc 子串去重与 fields 只并进空值")
    void resolveSourceDocAndFields() {
        List.of("sourceDocAppendedWhenAbsent", "sourceDocNotDuplicatedOnSubstring",
                "fieldsMergedOnlyIntoEmpty").forEach(this::assertCase);
    }

    @Test
    @DisplayName("边界：空名自成一组、空输入得空数组")
    void resolveEdgeCases() {
        List.of("emptyNameGroup", "emptyInput").forEach(this::assertCase);
    }

    @Test
    @DisplayName("冲突归约：同名异型留最高置信度、并列留首个、缺 confidence 当 0、关系按 src::tgt::type 去重")
    void detectAndResolveConflicts() {
        List.of("conflictSameNameDifferentTypeKeepsHighest", "conflictTieKeepsFirst",
                "conflictMissingConfidenceTreatedAsZero", "conflictRelationDedupCaseInsensitive",
                "conflictRelationDedupKeyTypeSwapped", "conflictMissingSourceBecomesEmpty",
                "conflictKeepsDistinctEntities").forEach(this::assertCase);
    }
}
