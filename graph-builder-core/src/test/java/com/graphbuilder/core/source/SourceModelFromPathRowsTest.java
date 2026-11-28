package com.graphbuilder.core.source;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B 段：路径前缀建源模型 {@code SourceModel.fromPathRows}（36 例）——「只有菜单路径、没有上级功能ID」
 * 的表格 → 按路径前缀<b>合成中间节点</b> + 给合成节点派生稳定 {@code funcId}，从而让下游
 * 统一走 ID 树投影。
 *
 * <p>这是 {@code POST /extract} 的<b>降级通道</b>（批次 3D-3）：客户的源表常常只有一列
 * 「功能菜单路径」，没有外键。少了这一跳，那张表就完全建不出树。
 *
 * <p>golden 钉住的几处 JS 怪癖：
 * <ul>
 *   <li><b>合成行的 {@code rowNumber} 恒为 2</b>——Node 传的是
 *       {@code normalizeRow({rowNumber: null, …}, 0)}，而 {@code Number.isFinite(null)} 为 false
 *       ⇒ 回落 {@code index + 2 = 2}。<b>不是 null，也不是每个合成节点各自不同</b>（台账 #180）；</li>
 *   <li><b>orphan 行一律 {@code concat} 在所有节点之后</b>：路径为空 / 路径重复的行不参与建树，
 *       但也不丢——它们追加在产物 {@code rows} 的末尾，于是「行序 ≠ 输入行序」；</li>
 *   <li><b>{@code rowStatus} 词表比 {@code fromRows} 多三个值</b>：
 *       {@code synthesized} / {@code missing_path} / {@code duplicate_path}。
 *       其中 {@code synthesized} 在 {@code RENDERABLE_STATUS} 里 ⇒ 会被渲染成节点，
 *       另两个不在 ⇒ 只在源表里可见；</li>
 *   <li><b>重复 funcId 的处理与 {@code fromRows} 相反</b>：{@code fromRows} 判
 *       {@code duplicate_id} 并<b>保留</b>原 ID（交给 {@code validate} 报错），
 *       这里判 {@code generated_id} 并<b>覆盖</b>成 {@code __sm_<sha1(segments.join('>'))>}
 *       ——因为路径树的节点身份由路径决定，ID 只是锚点，冲突时宁可换掉也不能让两个节点撞 ID；</li>
 *   <li><b>{@code origin} 默认是 {@code 'path-tree'}</b>，不是 {@code 'import'}。</li>
 * </ul>
 *
 * <p>Node 那个 {@code else if (record.funcId && ID_FORMAT.test(…) && !usedIds[…])} 分支是
 * <b>死代码</b>（{@code rowStatus !== 'valid'} 且 ID 合法，只可能是 {@code usedIds[rawId]} 已为真），
 * Java 照抄并加注释；{@link #deadBranchIsUnreachable} 钉住它的可观察后果。
 */
@DisplayName("路径前缀建源模型：fromPathRows 的 36 个用例")
class SourceModelFromPathRowsTest {

    private static final String SECTION = "fromPathRows";

    @AfterAll
    static void guard() {
        SourceBuildGolden.assertSectionSize(SECTION);
        SourceBuildGolden.assertSectionCovered(SECTION);
    }

    private void assertCase(String name) {
        SourceBuildGolden.assertCase(SECTION, name,
                SourceModel.fromPathRows(SourceBuildGolden.args(SECTION, name)));
    }

    private JsonNode rows(String name) {
        return SourceModel.fromPathRows(SourceBuildGolden.args(SECTION, name)).get("rows");
    }

    @Test
    @DisplayName("基线与入参回落：options 缺省 / rows 为空 / columns 为 null 都不抛，得到空模型")
    void baselineAndFalsyOptions() {
        List.of("basicThreeLevel", "optionsUndefined", "rowsEmpty", "headersFromFirstRow", "columnsNull")
                .forEach(this::assertCase);
    }

    @Test
    @DisplayName("路径前缀合成：中间节点只建一次、行序是路径首次出现的深度优先序")
    void synthesizesIntermediateNodes() {
        List.of("synthesizesIntermediateNodes", "synthesizedRowNumberIsTwo", "sharedPrefixBuiltOnce",
                "nodeOrderIsDepthFirst").forEach(this::assertCase);
        // ⚠ 台账 #180 的正面断言：所有 synthesized 行的 rowNumber 都是 2（同一个值，不是各自递增）
        JsonNode synthesized = rows("synthesizedRowNumberIsTwo");
        List<Integer> numbers = new ArrayList<>();
        for (JsonNode row : synthesized) {
            if ("synthesized".equals(row.path("rowStatus").asText())) {
                numbers.add(row.get("rowNumber").asInt());
            }
        }
        assertThat(numbers).as("synthesized 行的 rowNumber").isNotEmpty()
                .containsOnly(2);
    }

    @Test
    @DisplayName("路径切段：半角 > 与全角 ＞ 都算分隔符，段两侧 trim、空段丢弃")
    void pathSeparators() {
        List.of("fullWidthSeparator", "segmentsTrimmedAndEmptyFiltered", "mixedSeparators")
                .forEach(this::assertCase);
        // "  手机银行 >  > 账户 " 里的空段被丢掉、两侧空白被 trim ⇒ path 重写成 "手机银行>账户"，
        // 与直接写 "手机银行>账户" 的行落到同一个节点上（rows[0] 是合成出来的 "手机银行" 前缀）
        JsonNode trimmed = rows("segmentsTrimmedAndEmptyFiltered");
        assertThat(trimmed).as("一行输入拆成「合成前缀 + 本行」两行").hasSize(2);
        assertThat(trimmed.get(0).get("path").asText()).isEqualTo("手机银行");
        assertThat(trimmed.get(1).get("path").asText()).as("归一后的 path").isEqualTo("手机银行>账户");
        // 半角 / 全角 / 混用三种写法切出来的段数一致（都是三级）
        assertThat(rows("fullWidthSeparator")).as("全角 ＞").hasSize(3);
        assertThat(rows("mixedSeparators")).as("半角与全角混用").hasSize(3);
    }

    @Test
    @DisplayName("orphan 行：路径为空 / 路径重复 ⇒ 不建树，但 concat 在所有节点之后")
    void orphanRowsGoLast() {
        List.of("emptyPathBecomesOrphan", "orphanSeparatorOnly", "duplicatePathBecomesOrphan",
                "duplicatePathKeepsFirstRecord").forEach(this::assertCase);
        JsonNode all = rows("emptyPathBecomesOrphan");
        int firstOrphan = -1;
        int lastNode = -1;
        for (int index = 0; index < all.size(); index += 1) {
            String status = all.get(index).path("rowStatus").asText();
            if ("missing_path".equals(status) || "duplicate_path".equals(status)) {
                if (firstOrphan < 0) {
                    firstOrphan = index;
                }
            } else {
                lastNode = index;
            }
        }
        assertThat(firstOrphan).as("存在 orphan 行").isNotNegative();
        assertThat(lastNode).as("orphan 必须排在所有节点之后").isLessThan(firstOrphan);
    }

    @Test
    @DisplayName("funcId 三态：缺失 / 非法 / 重复都判 generated_id，随后被 __sm_<sha1(segments.join('>'))> 覆盖")
    void funcIdGeneration() {
        List.of("funcIdGeneratedWhenMissing", "funcIdGeneratedWhenInvalid", "funcIdGeneratedWhenDuplicate",
                "generatedFuncIdSeedIsSegmentsJoin", "funcIdKeptWhenValid", "synthesizedParentGetsGeneratedId")
                .forEach(this::assertCase);
        assertThat(SourceModel.generatedFuncId("手机银行>账户"))
                .as("生成 ID 的种子是 segments.join('>')，与 golden 的 generatedFuncIdOfSegmentsJoin 同源")
                .startsWith("__sm_");
    }

    @Test
    @DisplayName("Node 那个 else if 分支是死代码：重复 ID 的那一行必然落到生成 ID")
    void deadBranchIsUnreachable() {
        // rowStatus !== 'valid' 且 ID 合法 ⇒ 只可能是 usedIds[rawId] 已为真 ⇒ !usedIds[…] 恒假。
        // 可观察后果：两行同一个合法 ID，产物里第一行保留原 ID、第二行换成 __sm_ 生成 ID。
        // 输入是两行同一个合法 ID "DUP"（甲>乙 与 丙>丁），各自还有一个合成前缀节点
        JsonNode all = rows("funcIdGeneratedWhenDuplicate");
        List<String> ids = new ArrayList<>();
        List<String> statuses = new ArrayList<>();
        for (JsonNode row : all) {
            ids.add(row.get("funcId").asText());
            statuses.add(row.get("rowStatus").asText());
        }
        assertThat(statuses).as("四行的 rowStatus（两个合成前缀 + 首次出现 + 重复出现）")
                .containsExactly("synthesized", "valid", "synthesized", "generated_id");
        assertThat(ids.get(1)).as("首次出现的那行保留原 ID").isEqualTo("DUP");
        assertThat(ids.get(3)).as("重复出现的那行被覆盖成生成 ID").startsWith("__sm_");
        assertThat(ids).as("四个节点的 ID 互不相同").doesNotHaveDuplicates();
        // rowStatus 停在 generated_id，但 funcId 已被覆盖 ⇒ 「状态」与「最终 ID」是两件事
        assertThat(all.get(3).get("rowNumber").asInt()).as("有记录的行仍用自己的 index + 2").isEqualTo(3);
    }

    @Test
    @DisplayName("名称与路径：name 缺省回落最后一段，path 一律重写成 segments.join('>')，根节点 parentId 为空")
    void nameAndPathRewrite() {
        List.of("nameFallsBackToLastSegment", "nameFromRecordOverridesSegment", "pathRewrittenToSegmentsJoin",
                "rootParentIdEmpty").forEach(this::assertCase);
        assertThat(rows("rootParentIdEmpty").get(0).get("parentId").asText())
                .as("根节点的 parentId").isEmpty();
    }

    @Test
    @DisplayName("模型头：origin 默认 path-tree、意图列缺省时 intentFlag 为 null、derived 透传")
    void modelHeader() {
        List.of("fullFieldRow", "intentFlagColumnMissing", "originDefaultPathTree", "originCustom",
                "derivedPassthrough").forEach(this::assertCase);
        // ⚠ 逐字比（不归一时钟）：importedAt 是显式传入的，必须原值透传
        SourceBuildGolden.assertCaseRaw(SECTION, "importedAtExplicit",
                SourceModel.fromPathRows(SourceBuildGolden.args(SECTION, "importedAtExplicit")));
        assertThat(SourceModel.fromPathRows(SourceBuildGolden.args(SECTION, "originDefaultPathTree"))
                .get("origin").asText())
                .as("origin 默认值")
                .isEqualTo("path-tree");
    }

    @Test
    @DisplayName("raw 留档与列映射：合成节点的 raw 是空对象，orphan 行的 raw 保留未知列，最小列集也能跑")
    void rawAndColumns() {
        List.of("digestDiffersFromFromRows", "rawOfSynthesizedIsEmptyObject",
                "rawOfOrphanKeepsUnknownColumns", "minColumns").forEach(this::assertCase);
        // 同一份 rows + headers + columns，走 fromPathRows 与走 fromRows 的 canonicalDigest 必须不同
        JsonNode args = SourceBuildGolden.args(SECTION, "digestDiffersFromFromRows");
        ObjectNode pathModel = SourceModel.fromPathRows(args);
        ObjectNode idModel = SourceModel.fromRows(args);
        assertThat(pathModel.get("canonicalDigest").asText())
                .as("两个构建口径产物不同 ⇒ 摘要不同")
                .isNotEqualTo(idModel.get("canonicalDigest").asText());
        assertThat(pathModel.get("rows").size())
                .as("路径前缀会合成中间节点 ⇒ 行数不少于 ID 树口径")
                .isGreaterThanOrEqualTo(idModel.get("rows").size());
    }

    @Test
    @DisplayName("rowStatus 词表：fromPathRows 会产出 fromRows 不会产出的三个状态值")
    void rowStatusVocabulary() {
        List<String> seen = new ArrayList<>();
        for (String name : SourceBuildGolden.names(SECTION)) {
            for (JsonNode row : rows(name)) {
                String status = row.path("rowStatus").asText();
                if (!seen.contains(status)) {
                    seen.add(status);
                }
            }
        }
        assertThat(seen).as("B 段里实际出现的 rowStatus：fromRows 的 valid + 路径树独有的四个")
                .containsExactlyInAnyOrder("valid", "synthesized", "generated_id",
                        "missing_path", "duplicate_path");
        assertThat(seen).as("fromRows 独有的三个状态在路径树里永不出现（ID 问题一律判 generated_id）")
                .doesNotContain("missing_id", "invalid_id", "duplicate_id");
        assertThat(SourceModel.RENDERABLE_STATUS)
                .as("只有 synthesized 在可渲染集合里，两个 orphan 状态不在")
                .contains("valid", "synthesized", "generated_id")
                .doesNotContain("missing_path", "duplicate_path");
    }
}
