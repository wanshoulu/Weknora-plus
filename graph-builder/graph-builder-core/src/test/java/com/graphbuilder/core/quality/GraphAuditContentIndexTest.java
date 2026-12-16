package com.graphbuilder.core.quality;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.source.SourceModel;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static com.graphbuilder.core.quality.GraphAuditGolden.assertSegment;
import static com.graphbuilder.core.quality.GraphAuditGolden.indexRecord;
import static com.graphbuilder.core.quality.GraphAuditGolden.leaf;
import static com.graphbuilder.core.quality.GraphAuditGolden.makeDoc;
import static com.graphbuilder.core.quality.GraphAuditGolden.node;
import static com.graphbuilder.core.quality.GraphAuditGolden.nodes;
import static com.graphbuilder.core.quality.GraphAuditGolden.plainDoc;
import static com.graphbuilder.core.quality.GraphAuditGolden.props;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * C 段对拍：{@code buildContentIndex} 的<b>取数口径</b>（13 例）。
 *
 * <p>这一段钉的是「规则读的是哪份数据」，读错就整组规则静默空转：
 * <ul>
 *   <li><b>语义写在 {@code properties.scenes} 里</b>，不是节点上的扁平字段——投影器把
 *       {@code retrieval_profile.aliases} / {@code semantic_definition.description} 序列化进
 *       {@code scenes}，所以索引必须由 {@link SourceModel#fromGraphDocument} 反推源表再按
 *       {@code funcId} 对齐（{@code derivedFromScenes}）；</li>
 *   <li><b>{@code funcId} 推导必须与 {@code SourceModel} 逐字一致</b>，否则键对不上、
 *       {@code hasRow} 恒 false：{@code properties.func_id} → {@code provenance.funcId} →
 *       格式不合（{@code !!!}）或超长（33 字）时用 {@code generatedFuncId(nodeId)} 重算；</li>
 *   <li><b>{@code modelSource} 三态</b>：{@code request}（调用方给了源表）/ {@code derived}
 *       （从图谱反推）/ {@code none}（反推抛错，见 {@link #noneModelSourceIsUnreachableInJava}）；</li>
 *   <li><b>{@code contentNodeIds} 是插入序</b>，而 {@code funcIdOf} 是 {@code Object.create(null)}
 *       建的索引，纯数字节点 id 会被 V8 提到最前并按数值排序（{@code funcIdOfNumericNodeIds}）。</li>
 * </ul>
 *
 * <p>{@code nullDocument} 与 {@code deterministic.nullDocument} 相反：Node 的
 * {@code buildContentIndex} 用的是 {@code (document && document.nodes) || []}，null 文档只是空索引，
 * <b>不抛</b>——Java 侧同样回落空表。
 */
@DisplayName("内容索引：scenes 取数 / funcId 三条推导路径 / modelSource 三态 / V8 数字键序")
class GraphAuditContentIndexTest {

    private static final String SECTION = "contentIndex";

    @AfterAll
    static void guardSection() {
        GraphAuditGolden.assertSectionSize(SECTION);
        GraphAuditGolden.assertSectionCovered(SECTION);
    }

    /** C 段共用的那份「语义写在 scenes 里」的文档：一个有内容的叶子 + 一个空内容的叶子。 */
    private static ObjectNode leafDoc() {
        return makeDoc(
                leaf("01000001").title("财富全景").description("提供按账户维度的总资产视图")
                        .aliases("查下我的资产", "看看我有多少钱").negatives("查天气")
                        .keywords("资产").termSets("总资产"),
                leaf("01000002").title("空内容"));
    }

    private static final String[] LEAF_DOC_IDS = {"ROOT:r", "DOMAIN:d", "LEAF:01000001", "LEAF:01000002"};

    @Test
    @DisplayName("从 properties.scenes 反推源表：描述/说法/负例/关键词/词组全部落到 contentOf")
    void derivedFromScenes() {
        assertSegment(SECTION, "derivedFromScenes",
                indexRecord(GraphAudit.buildContentIndex(leafDoc()), LEAF_DOC_IDS));
        assertSegment(SECTION, "unknownNodeId",
                indexRecord(GraphAudit.buildContentIndex(leafDoc()), "nope"));
    }

    @Test
    @DisplayName("null 文档不抛：回落空索引（与 deterministicAudit 的 null 文档相反）")
    void nullDocument() {
        assertSegment(SECTION, "nullDocument", indexRecord(GraphAudit.buildContentIndex(null), "nope"));
        assertSegment(SECTION, "emptyDocument",
                indexRecord(GraphAudit.buildContentIndex(plainDoc(nodes()))));
    }

    @Test
    @DisplayName("调用方给了源表 → modelSource=request，且按 funcId 覆盖反推结果")
    void requestModel() {
        ObjectNode row = Json.obj();
        row.put("funcId", "01000001");
        row.put("parentId", "01000000");
        row.put("name", "显式名");
        row.put("description", "显式描述");
        row.set("aliases", GraphAuditGolden.textArray(java.util.List.of("显式说法")));
        row.put("path", "根>账户");
        ObjectNode request = Json.obj();
        request.set("rows", GraphAuditGolden.array(row));
        // Java 的第二个入参就是源表本身（Node 是 {model} 选项对象），语义同为「调用方已有源表」
        JsonNode model = SourceModel.normalize(request);
        assertSegment(SECTION, "requestModel",
                indexRecord(GraphAudit.buildContentIndex(leafDoc(), model), "LEAF:01000001"));
    }

    /**
     * {@code modelSource:'none'} 在 Java <b>不可达</b>：Node 只能靠
     * {@code Object.defineProperty(hostile, 'edges', {get(){ throw }})} 这种「访问就抛」的敌意对象
     * 让 {@code fromGraphDocument} 崩进 catch，Jackson 的 {@link JsonNode} 造不出等价输入。
     * 按台账 #104 双向登记：golden 钉住 Node 的 {@code none}，Java 侧对同一份文档<b>形状</b>
     * 断言走的是 {@code derived}，{@code buildContentIndex} 里的 {@code try/catch → none} 分支保留。
     */
    @Test
    @DisplayName("modelSource=none 只有敌意对象能触发，Java 侧同一形状走 derived（双向登记）")
    void noneModelSourceIsUnreachableInJava() {
        JsonNode golden = Json.read(GraphAuditGolden.segment(SECTION, "noneModelHostileEdges"));
        assertThat(golden.path("modelSource").asText())
                .as("Node 侧 hostile.edges 抛错 → fromGraphDocument 失败 → modelSource none")
                .isEqualTo("none");
        assertThat(golden.path("rowCount").asInt()).isZero();
        assertThat(golden.path("content").path("a").path("hasRow").booleanValue()).isFalse();

        ObjectNode sameShape = plainDoc(nodes(node("a", "T", props("name", "甲"))));
        assertThat(GraphAudit.buildContentIndex(sameShape).modelSource())
                .as("Java 侧同一份文档形状可正常反推源表")
                .isEqualTo("derived");
        GraphAuditGolden.markCovered(SECTION, "noneModelHostileEdges");
    }

    @Test
    @DisplayName("funcId 三条推导路径：properties.func_id / provenance.funcId / 生成")
    void funcIdDerivation() {
        assertSegment(SECTION, "funcIdFromProperties", indexRecord(GraphAudit.buildContentIndex(
                plainDoc(nodes(node("x1", "LEAF", props("func_id", "02000001"))))), "x1"));
        // Object.assign(node(...), {provenance}) → provenance 排在 properties 之后
        assertSegment(SECTION, "funcIdFromProvenance", indexRecord(GraphAudit.buildContentIndex(
                plainDoc(nodes(node("x2", "LEAF", Json.obj(),
                        "provenance", Json.obj().put("funcId", "02000002"))))), "x2"));
        assertSegment(SECTION, "funcIdBadFormatRegenerated", indexRecord(GraphAudit.buildContentIndex(
                plainDoc(nodes(node("x3", "LEAF", props("func_id", "!!!"))))), "x3"));
        assertSegment(SECTION, "funcIdMissingGenerated", indexRecord(GraphAudit.buildContentIndex(
                plainDoc(nodes(node("x4", "LEAF", Json.obj())))), "x4"));
        assertSegment(SECTION, "funcIdTooLongRegenerated", indexRecord(GraphAudit.buildContentIndex(
                plainDoc(nodes(node("x5", "LEAF", props("func_id", "a".repeat(33)))))), "x5"));
    }

    @Test
    @DisplayName("funcIdOf 是 Object.create(null) 索引：纯数字节点 id 被 V8 提前并按数值排序")
    void funcIdOfNumericNodeIds() {
        assertSegment(SECTION, "funcIdOfNumericNodeIds", indexRecord(GraphAudit.buildContentIndex(plainDoc(nodes(
                node("zz", "LEAF", Json.obj()), node("10", "LEAF", Json.obj()),
                node("2", "LEAF", Json.obj()), node("7", "LEAF", Json.obj())))), "zz", "10", "2", "7"));
    }

    @Test
    @DisplayName("contentNodeIds 只收「有描述或有说法」的节点，且保持文档里的插入序")
    void contentNodeIdsOrder() {
        assertSegment(SECTION, "contentNodeIdsOrder", indexRecord(GraphAudit.buildContentIndex(makeDoc(
                leaf("01000011").title("甲").description("有描述"),
                leaf("01000012").title("乙"),
                leaf("01000013").title("丙").aliases("只有说法"))),
                "LEAF:01000011", "LEAF:01000012", "LEAF:01000013"));
    }
}
