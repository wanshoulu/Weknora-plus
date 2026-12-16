package com.graphbuilder.core.quality;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.graphbuilder.core.quality.GraphAuditGolden.assertSegment;
import static com.graphbuilder.core.quality.GraphAuditGolden.chain;
import static com.graphbuilder.core.quality.GraphAuditGolden.concatQuirkDoc;
import static com.graphbuilder.core.quality.GraphAuditGolden.edge;
import static com.graphbuilder.core.quality.GraphAuditGolden.invariants;
import static com.graphbuilder.core.quality.GraphAuditGolden.node;
import static com.graphbuilder.core.quality.GraphAuditGolden.nodes;
import static com.graphbuilder.core.quality.GraphAuditGolden.partitionFull;
import static com.graphbuilder.core.quality.GraphAuditGolden.partitionSummary;
import static com.graphbuilder.core.quality.GraphAuditGolden.plainDoc;
import static com.graphbuilder.core.quality.GraphAuditGolden.template;
import static com.graphbuilder.core.quality.GraphAuditGolden.wideDoc;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * H 段对拍：{@code needsPartitionedAudit} / {@code partitionGraph} / {@code splitComponent}（32 例）。
 *
 * <p>分批是「大图不采样」的代价，切错就是钱和覆盖率的双重损失：Node 侧的实测回归是
 * 2237 节点的单连通图被切成 <b>1038 批（其中 809 个单节点批）</b>，放大成 1039 次模型调用；
 * 修法是让 BFS 前沿<b>跨批延续</b>（收满 cap 时队列里已认领未展开的节点不能丢），
 * 于是收敛到 {@code ceil(V/cap)} 批。{@code chain700Summary}（3 批 300/300/100）、
 * {@code chain2237NoSingles}（0 个单节点批）与 {@code ringCustomCap}（环状片两端同时扩展）
 * 钉的就是这条回归线。
 *
 * <p>三类不变量由 {@link GraphAuditGolden#invariants} 独立复核：节点不重不漏、
 * 边守恒（批内边 + 跨批边/2 === 总边数）——跨批边在两侧各记一条，所以除以 2。
 *
 * <p><b>照抄的一个 Node 真实缺陷</b>：{@code partitionGraph} 边分派处那句
 * 「悬挂端点由 schema 校验器负责 → return」在大多数输入下是<b>死代码</b>——连通片 BFS 会先一步
 * 对 {@code adj[ghost]} 解引用而崩（{@code danglingEdgeThrows}），路由层因此对这种输入返回
 * 500 {@code ORG_GRAPH_ERROR}。Java 侧 {@code adj.get(id)} 返回 null 自然抛 NPE，
 * 由 {@code GlobalExceptionHandler} 映射成同一状态码与错误码
 * （golden 的 {@code routes.auditPartitionedDanglingEdge} 钉住）。
 * 唯一让那句 return 真正走到的输入是「节点数组里混进一个没有 id 的对象」，见
 * {@link GraphAuditGolden#concatQuirkDoc}。
 */
@DisplayName("大图分批：分治门槛 / 连通片切批与前沿延续 / 三类不变量 / 悬挂边缺陷")
class AuditPartitionTest {

    private static final String SECTION = "partition";

    @AfterAll
    static void guardSection() {
        GraphAuditGolden.assertSectionSize(SECTION);
        GraphAuditGolden.assertSectionCovered(SECTION);
    }

    private static String flag(boolean value) {
        return Json.stringify(GraphAuditGolden.value(value));
    }

    private static String chunks(List<List<String>> result) {
        ArrayNode outer = Json.arr();
        result.forEach(chunk -> outer.add(GraphAuditGolden.textArray(chunk)));
        return Json.stringify(outer);
    }

    private static String categories(ArrayNode findings) {
        List<String> values = new ArrayList<>();
        findings.forEach(item -> values.add(item.get("category").asText()));
        return Json.stringify(GraphAuditGolden.textArray(values));
    }

    /** {@code split700.map(p => p.externalEdges.slice(0, 2))}：跨批边在两侧各记一条。 */
    private static String externalSample(List<AuditPartition.Partition> partitions) {
        ArrayNode outer = Json.arr();
        for (AuditPartition.Partition partition : partitions) {
            ArrayNode sample = Json.arr();
            partition.externalEdges().stream().limit(2).forEach(item -> sample.add(item.toJson()));
            outer.add(sample);
        }
        return Json.stringify(outer);
    }

    private static ObjectNode isolatedNodes(int count) {
        ArrayNode items = Json.arr();
        for (int index = 0; index < count; index += 1) {
            items.add(node("s" + index, "LEAF", Json.obj()));
        }
        return plainDoc(items);
    }

    // ── needsPartitionedAudit ──

    @Test
    @DisplayName("分治门槛是 nodes>1000 || edges>1000：恰好压线不分治，缺数组键回落空表")
    void needsPartitioned() {
        assertSegment(SECTION, "needsSmall", flag(GraphAudit.needsPartitionedAudit(chain(100))));

        ArrayNode capNodes = Json.arr();
        ArrayNode capEdges = Json.arr();
        for (int index = 0; index < GraphAudit.NODE_CAP; index += 1) {
            capNodes.add(node("n" + index, "LEAF", Json.obj()));
            capEdges.add(edge("e" + index, "n0", "n1"));
        }
        assertSegment(SECTION, "needsExactCaps", flag(GraphAudit.needsPartitionedAudit(plainDoc(capNodes, capEdges))));
        assertSegment(SECTION, "needsNodesOver",
                flag(GraphAudit.needsPartitionedAudit(chain(GraphAudit.NODE_CAP + 1))));
        assertSegment(SECTION, "needsEdgesOver",
                flag(GraphAudit.needsPartitionedAudit(wideDoc(GraphAudit.EDGE_CAP + 1))));
        assertSegment(SECTION, "needsMissingArrays", flag(GraphAudit.needsPartitionedAudit(Json.obj())));
    }

    @Test
    @DisplayName("null 文档：needsPartitionedAudit 与 partitionGraph 两侧都崩（双向登记）")
    void nullDocument() {
        assertThatThrownBy(() -> GraphAudit.needsPartitionedAudit(null)).isInstanceOf(NullPointerException.class);
        assertThat(GraphAuditGolden.thrown(SECTION, "needsNullDocument").path("name").asText())
                .isEqualTo("TypeError");
        assertThatThrownBy(() -> AuditPartition.partitionGraph(null)).isInstanceOf(NullPointerException.class);
        assertThat(GraphAuditGolden.thrown(SECTION, "nullDocument").path("name").asText())
                .isEqualTo("TypeError");
    }

    // ── partitionGraph ──

    @Test
    @DisplayName("空文档切出零批；Node 的 {partitions} 包装只有这一个键")
    void emptyDocumentAndResultKeys() {
        assertSegment(SECTION, "emptyDocument", partitionFull(AuditPartition.partitionGraph(plainDoc(nodes()))));
        // Node 返回 { partitions }，Java 直接返回 List<Partition>：包装对象只有这一个键，无信息量
        assertThat(Json.read(GraphAuditGolden.segment(SECTION, "resultKeys")))
                .as("golden 记的是 Node 的返回值键名")
                .isEqualTo(GraphAuditGolden.textArray(List.of("partitions")));
        assertThat(AuditPartition.partitionGraph(plainDoc(nodes()))).isEmpty();
        GraphAuditGolden.markCovered(SECTION, "resultKeys");
    }

    @Test
    @DisplayName("两个中等连通片各成一批；节点数组里混进无 id 对象时悬挂边跳过分支才真正走到")
    void twoMediumComponents() {
        assertSegment(SECTION, "twoMediumComponents",
                partitionFull(AuditPartition.partitionGraph(concatQuirkDoc(20, 15, "m"))));
    }

    @Test
    @DisplayName("小连通片（≤8）并入杂批；杂批自身按 partitionNodeCap 再切")
    void smallPool() {
        ObjectNode islands = plainDoc(
                nodes(node("i1", "LEAF", Json.obj()), node("i2", "LEAF", Json.obj()),
                        node("i3", "LEAF", Json.obj()), node("mid1", "LEAF", Json.obj())),
                GraphAuditGolden.array(edge("ie1", "i1", "i2"), edge("ie2", "i2", "i3")));
        assertSegment(SECTION, "smallPoolMerged", partitionFull(AuditPartition.partitionGraph(islands)));
        assertSegment(SECTION, "smallPoolSplitsAtCap",
                partitionSummary(AuditPartition.partitionGraph(
                        isolatedNodes(GraphAudit.PARTITION_NODE_CAP + 5))));
    }

    @Test
    @DisplayName("9 节点片独立成批（> smallComponentMax），8 节点片进杂批")
    void mediumComponentOwnBatch() {
        assertSegment(SECTION, "mediumComponentOwnBatch",
                partitionFull(AuditPartition.partitionGraph(chain(9))));
        assertSegment(SECTION, "eightNodeComponentGoesToPool",
                partitionFull(AuditPartition.partitionGraph(chain(8))));
    }

    @Test
    @DisplayName("悬挂边：partitionGraph 崩（Node 同源缺陷），deterministicAudit 照样给出发现")
    void danglingEdge() {
        ObjectNode dangling = plainDoc(
                nodes(node("a", "LEAF", Json.obj()), node("b", "LEAF", Json.obj())),
                GraphAuditGolden.array(edge("e1", "a", "b"), edge("e2", "a", "ghost"), edge("e3", "ghost", "b")));
        assertThatThrownBy(() -> AuditPartition.partitionGraph(dangling))
                .as("连通片 BFS 对 adj['ghost'] 解引用 → NPE，Node 是 TypeError")
                .isInstanceOf(NullPointerException.class);
        assertThat(GraphAuditGolden.thrown(SECTION, "danglingEdgeThrows").path("name").asText())
                .isEqualTo("TypeError");
        assertSegment(SECTION, "danglingEdgeDeterministicSurvives",
                categories(GraphAudit.deterministicAudit(dangling, template())));
    }

    @Test
    @DisplayName("长链切批：前沿跨批延续，700→3 批、900→3 批、2237→零单节点批")
    void longChains() {
        ObjectNode chain700 = chain(700);
        List<AuditPartition.Partition> split700 = AuditPartition.partitionGraph(chain700);
        assertSegment(SECTION, "chain700Summary", partitionSummary(split700));
        assertSegment(SECTION, "chain700Invariants", invariants(chain700, split700));
        assertSegment(SECTION, "chain700ExternalSample", externalSample(split700));
        assertSegment(SECTION, "chain900ThreeBatches",
                partitionSummary(AuditPartition.partitionGraph(chain(900))));
        assertSegment(SECTION, "chain2237NoSingles",
                partitionSummary(AuditPartition.partitionGraph(chain(2237))));
    }

    @Test
    @DisplayName("长链 + 孤岛：孤岛进杂批，不额外增加批次数之外的形状变化")
    void chainWithIslands() {
        ObjectNode document = chain(700);
        ((ArrayNode) document.get("nodes")).add(node("iso1", "LEAF", Json.obj()));
        ((ArrayNode) document.get("nodes")).add(node("iso2", "LEAF", Json.obj()));
        ((ArrayNode) document.get("edges")).add(edge("ie", "iso1", "iso2"));
        assertSegment(SECTION, "chain700WithIslands",
                partitionSummary(AuditPartition.partitionGraph(document)));
    }

    @Test
    @DisplayName("自定义 limits：环状片两端同时扩展仍收满；cap=5 时 700 长链切成 140 批")
    void customLimits() {
        int size = 300;
        ArrayNode ringNodes = Json.arr();
        ArrayNode ringEdges = Json.arr();
        for (int index = 0; index < size; index += 1) {
            ringNodes.add(node("n" + index, "LEAF", Json.obj()));
        }
        for (int index = 0; index < size; index += 1) {
            ringEdges.add(edge("e" + index, "n" + index, "n" + ((index + 1) % size)));
        }
        ObjectNode ring = plainDoc(ringNodes, ringEdges);
        AuditPartition.Limits ringLimits = new AuditPartition.Limits(100, 8);
        assertSegment(SECTION, "ringCustomCap",
                partitionSummary(AuditPartition.partitionGraph(ring, ringLimits)));
        assertSegment(SECTION, "ringCustomCapInvariants",
                invariants(ring, AuditPartition.partitionGraph(ring, ringLimits)));
        assertSegment(SECTION, "chain700CustomCap", partitionSummary(
                AuditPartition.partitionGraph(chain(700), new AuditPartition.Limits(5, 2))));
    }

    @Test
    @DisplayName("节点 id 是纯数字串：adj / partitionOf 只当查找表用，切分结果必须一致")
    void numericNodeIds() {
        assertSegment(SECTION, "numericNodeIds", partitionFull(AuditPartition.partitionGraph(plainDoc(
                nodes(node("10", "LEAF", Json.obj()), node("2", "LEAF", Json.obj()),
                        node("7", "LEAF", Json.obj()), node("zz", "LEAF", Json.obj())),
                GraphAuditGolden.array(edge("e1", "10", "2"), edge("e2", "2", "7"), edge("e3", "7", "zz"))))));
    }

    // ── splitComponent ──

    /** 三个互不相连的点对：才会走到「前沿耗尽 → 选剩余邻居最多者重启」这条分支。 */
    private static ObjectNode pairsDoc() {
        return plainDoc(
                nodes(typed("a"), typed("b"), typed("c"), typed("d"), typed("e"), typed("f")),
                GraphAuditGolden.array(edge("e0", "a", "b"), edge("e1", "c", "d"), edge("e2", "e", "f")));
    }

    /** p-q 一条边，r-s-t 一个三角：剩余度数不同，钉种子选择的严格 {@code >} 比较。 */
    private static ObjectNode degreesDoc() {
        return plainDoc(
                nodes(typed("p"), typed("q"), typed("r"), typed("s"), typed("t")),
                GraphAuditGolden.array(edge("e0", "p", "q"), edge("e1", "r", "s"),
                        edge("e2", "r", "t"), edge("e3", "s", "t")));
    }

    private static ObjectNode typed(String id) {
        return node(id, "L", Json.obj());
    }

    @Test
    @DisplayName("splitComponent：断连重启、种子取剩余邻居最多者、并列取先遍历到的")
    void splitComponent() {
        AuditPartition.Adjacency pairs = AuditPartition.adjacency(pairsDoc());
        assertSegment(SECTION, "splitComponentRestartSeedCapOne", chunks(AuditPartition.splitComponent(
                List.of("a", "b", "c", "d", "e", "f"), 1, pairs.adj(), pairs.edgeById())));

        AuditPartition.Adjacency degrees = AuditPartition.adjacency(degreesDoc());
        assertSegment(SECTION, "splitComponentSeedPicksMaxRemDeg", chunks(AuditPartition.splitComponent(
                List.of("p", "q", "r", "s", "t"), 3, degrees.adj(), degrees.edgeById())));
        // remaining 是插入序集合，并列时严格 > 取先遍历到的
        assertSegment(SECTION, "splitComponentSeedTieTakesFirst", chunks(AuditPartition.splitComponent(
                List.of("t", "s", "r", "q", "p"), 3, degrees.adj(), degrees.edgeById())));
        assertSegment(SECTION, "splitComponentCapLargerThanComponent", chunks(AuditPartition.splitComponent(
                List.of("p", "q", "r", "s", "t"), 50, degrees.adj(), degrees.edgeById())));

        AuditPartition.Adjacency loop = AuditPartition.adjacency(plainDoc(
                nodes(typed("x"), typed("y")),
                GraphAuditGolden.array(edge("e0", "x", "x"), edge("e1", "x", "y"))));
        assertSegment(SECTION, "splitComponentSelfLoop", chunks(AuditPartition.splitComponent(
                List.of("x", "y"), 1, loop.adj(), loop.edgeById())));
        assertSegment(SECTION, "splitComponentEmpty",
                chunks(AuditPartition.splitComponent(List.of(), 5, Map.of(), Map.of())));
    }
}
