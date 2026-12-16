package com.graphbuilder.core.quality;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static com.graphbuilder.core.quality.GraphAuditGolden.assertSegment;
import static com.graphbuilder.core.quality.GraphAuditGolden.leaf;
import static com.graphbuilder.core.quality.GraphAuditGolden.linesStartingWith;
import static com.graphbuilder.core.quality.GraphAuditGolden.makeDoc;
import static com.graphbuilder.core.quality.GraphAuditGolden.node;
import static com.graphbuilder.core.quality.GraphAuditGolden.nodes;
import static com.graphbuilder.core.quality.GraphAuditGolden.plainDoc;
import static com.graphbuilder.core.quality.GraphAuditGolden.promptRecord;
import static com.graphbuilder.core.quality.GraphAuditGolden.props;
import static com.graphbuilder.core.quality.GraphAuditGolden.template;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * I 段对拍：{@code buildPartitionAuditPrompt} 与 {@code buildGlobalAuditPrompt}（16 例）。
 *
 * <p>分批审查的 prompt 有两处<b>只有分治路径才有</b>的契约，错一处模型就会给出跨批的错误结论：
 * <ul>
 *   <li><b>批头必须自报家门</b>：「全图共 N 节点 / M 边…本提示是第 X/Y 批」，并显式声明
 *       「只需对本批负责、不许抽样、需要对照其它批的判断交给汇总层，不要猜测其它批内容」——
 *       生成器正是靠正则 {@code 本提示是第 (\d+)/(\d+) 批。} 从 prompt 里认批号的，
 *       这行文案一变，分治编排与 golden 对拍同时失效；</li>
 *   <li><b>跨批引用边是压缩列表</b>：列前 {@code externalEdgeCap=80} 条，超出追加
 *       「另有 K 条跨批边未列出」。{@code externalExactlyCap}（80 条不加尾注）与
 *       {@code externalOverCap}（83 条加尾注）成对钉住边界。</li>
 * </ul>
 *
 * <p>全局汇总 prompt 只排查三类跨批问题（{@code semantic_overlap} /
 * {@code naming_inconsistency} / {@code coverage_gap}），并显式声明局部问题不要重复；
 * 节点清单超过 {@code globalNodeListCap=3000} 时截断且<b>声明盲区</b>
 * （「命名一致性判断仅针对已列节点」）。类型分布那一行的键序走 V8 的整数键优先
 * （{@code globalNumericTypeOrder}：纯数字类型名被提到最前并按数值排序）。
 */
@DisplayName("分批与全局 prompt：批头自报家门 / 跨批边压缩列表 / 全局清单截断声明")
class AuditPromptPartitionTest {

    private static final String SECTION = "partitionPrompt";

    @AfterAll
    static void guardSection() {
        GraphAuditGolden.assertSectionSize(SECTION);
        GraphAuditGolden.assertSectionCovered(SECTION);
    }

    /** I 段共用的那份小图：两个有描述有说法的叶子，切出来只有一批。 */
    private static ObjectNode doc() {
        return makeDoc(
                leaf("01000401").title("财富全景").description("提供按账户维度的总资产视图")
                        .aliases("查下我的资产"),
                leaf("01000402").title("交易明细").description("展示近三个月的账户交易流水")
                        .aliases("查交易明细"));
    }

    private static List<String> preamble(ObjectNode document) {
        return AuditPrompt.auditPreambleLines(template(), GraphAuditGolden.assetRulesFull(),
                GraphAudit.deterministicAudit(document, template()));
    }

    private static AuditPrompt.BatchInfo info(ObjectNode document, int batchNo, int batchTotal,
                                              GraphAudit.ContentIndex index) {
        return new AuditPrompt.BatchInfo(batchNo, batchTotal, GraphAudit.nodesOf(document).size(),
                GraphAudit.edgesOf(document).size(), index);
    }

    private static String lines(List<String> values) {
        return Json.stringify(GraphAuditGolden.textArray(values));
    }

    /** 生成器的 {@code externalSection}：从「跨批引用边」标题行取到下一个空行为止（不含空行）。 */
    private static List<String> externalSection(String text) {
        List<String> all = GraphAuditGolden.splitLines(text);
        int start = -1;
        for (int index = 0; index < all.size(); index += 1) {
            if (all.get(index).startsWith("跨批引用边")) {
                start = index;
                break;
            }
        }
        List<String> picked = new ArrayList<>();
        if (start < 0) {
            return picked;
        }
        int end = start + 1;
        while (end < all.size() && !all.get(end).isEmpty()) {
            end += 1;
        }
        return all.subList(start, end);
    }

    /** {@code externalEdgeCap + 3} 条跨批边，形状与 {@code partitionGraph} 的产出一致。 */
    private static List<AuditPartition.ExternalEdge> manyExternal(int count) {
        List<AuditPartition.ExternalEdge> result = new ArrayList<>();
        for (int index = 0; index < count; index += 1) {
            result.add(new AuditPartition.ExternalEdge("x" + index, "has_child", "o" + index));
        }
        return result;
    }

    private static AuditPartition.Partition rebuilt(AuditPartition.Partition source,
                                                    List<JsonNode> internalEdges,
                                                    List<AuditPartition.ExternalEdge> external) {
        return new AuditPartition.Partition(0, source.nodes(), internalEdges, external);
    }

    private static AuditPartition.Partition emptyPartition(int index) {
        return new AuditPartition.Partition(index, List.of(), List.of(), List.of());
    }

    // ── 分批 prompt ──

    @Test
    @DisplayName("单批整段逐字一致；批头两行自报「第 X/Y 批」与本批规模")
    void smallBatch() {
        ObjectNode document = doc();
        GraphAudit.ContentIndex index = GraphAudit.buildContentIndex(document);
        List<AuditPartition.Partition> parts = AuditPartition.partitionGraph(document);
        List<String> preamble = preamble(document);
        List<String> focus = AuditPrompt.auditFocusLines();
        AuditPrompt.BatchInfo info = info(document, 1, parts.size(), index);

        String prompt = AuditPrompt.buildPartitionAuditPrompt(parts.get(0), preamble, focus, info);
        assertSegment(SECTION, "smallBatchFull", promptRecord(prompt));
        assertSegment(SECTION, "batchHeaderLines",
                linesStartingWith(prompt, "【分批审查】", "五、本批图谱内容"));
        assertSegment(SECTION, "noExternalEdges", lines(externalSection(prompt)));
    }

    @Test
    @DisplayName("跨批引用边：80 条整不加尾注，83 条追加「另有 K 条未列出」，1 条也照常成节")
    void externalEdgeCap() {
        ObjectNode document = doc();
        GraphAudit.ContentIndex index = GraphAudit.buildContentIndex(document);
        List<AuditPartition.Partition> parts = AuditPartition.partitionGraph(document);
        List<String> preamble = preamble(document);
        List<String> focus = AuditPrompt.auditFocusLines();
        AuditPrompt.BatchInfo info = info(document, 1, parts.size(), index);

        List<AuditPartition.ExternalEdge> over = manyExternal(GraphAudit.EXTERNAL_EDGE_CAP + 3);
        List<String> fatSection = externalSection(AuditPrompt.buildPartitionAuditPrompt(
                rebuilt(parts.get(0), parts.get(0).internalEdges(), over), preamble, focus, info));
        ArrayNode fatSample = Json.arr();
        fatSample.add(fatSection.get(0));
        fatSample.add(fatSection.get(1));
        fatSample.add(fatSection.get(fatSection.size() - 2));
        fatSample.add(fatSection.get(fatSection.size() - 1));
        assertSegment(SECTION, "externalOverCap", Json.stringify(fatSample));
        assertSegment(SECTION, "externalOverCapLength", Json.stringify(GraphAuditGolden.value(fatSection.size())));

        assertSegment(SECTION, "externalExactlyCap", Json.stringify(GraphAuditGolden.value(
                externalSection(AuditPrompt.buildPartitionAuditPrompt(
                        rebuilt(parts.get(0), List.of(), manyExternal(GraphAudit.EXTERNAL_EDGE_CAP)),
                        preamble, focus, info)).size())));
        assertSegment(SECTION, "externalOneEntry", lines(externalSection(AuditPrompt.buildPartitionAuditPrompt(
                rebuilt(parts.get(0), List.of(), manyExternal(1)), preamble, focus, info))));
    }

    @Test
    @DisplayName("空批 + 空 preamble/focus：批号仍按入参渲染，正文只剩骨架")
    void emptyPreambleAndFocus() {
        assertSegment(SECTION, "emptyPreambleAndFocus", promptRecord(AuditPrompt.buildPartitionAuditPrompt(
                emptyPartition(3), List.of(), List.of(),
                new AuditPrompt.BatchInfo(4, 9, 0, 0, null))));
    }

    // ── 全局汇总 prompt ──

    @Test
    @DisplayName("全局汇总：小图整段、自定义 globalNodeListCap、空节点图")
    void globalPrompt() {
        ObjectNode document = doc();
        assertSegment(SECTION, "globalSmall", promptRecord(AuditPrompt.buildGlobalAuditPrompt(document)));
        assertSegment(SECTION, "globalCustomLimits",
                promptRecord(AuditPrompt.buildGlobalAuditPrompt(document, 2)));
        assertSegment(SECTION, "globalEmptyNodes",
                promptRecord(AuditPrompt.buildGlobalAuditPrompt(plainDoc(nodes()))));
    }

    @Test
    @DisplayName("null 文档：Node 读 document.nodes 抛 TypeError，Java 同样抛（双向登记）")
    void globalNullDocument() {
        assertThatThrownBy(() -> AuditPrompt.buildGlobalAuditPrompt(null))
                .isInstanceOf(NullPointerException.class);
        assertThat(GraphAuditGolden.thrown(SECTION, "globalNullDocument").path("name").asText())
                .isEqualTo("TypeError");
    }

    @Test
    @DisplayName("类型分布的键是 node.type：纯数字类型名被 V8 提前并按数值排序")
    void globalNumericTypeOrder() {
        ObjectNode document = plainDoc(nodes(
                node("a", "zz", props("name", "甲")), node("b", "10", props("name", "乙")),
                node("c", "2", props("name", "丙")), node("d", "zz", Json.obj())));
        String prompt = AuditPrompt.buildGlobalAuditPrompt(document);
        assertSegment(SECTION, "globalNumericTypeOrder", promptRecord(prompt));
        assertSegment(SECTION, "globalTypeDistLine", linesStartingWith(prompt, "一、类型分布"));
    }

    @Test
    @DisplayName("节点清单超 3000 时截断，并显式声明「命名一致性判断仅针对已列节点」")
    void globalOverNodeListCap() {
        ArrayNode many = Json.arr();
        for (int index = 0; index < GraphAudit.GLOBAL_NODE_LIST_CAP + 1; index += 1) {
            many.add(node("n" + index, "LEAF", props("name", "节点" + index)));
        }
        String prompt = AuditPrompt.buildGlobalAuditPrompt(plainDoc(many));
        assertSegment(SECTION, "globalOverNodeListCap", promptRecord(prompt));
        assertSegment(SECTION, "globalOverNodeListCapNotice", linesStartingWith(prompt, "（节点超过"));
    }
}
