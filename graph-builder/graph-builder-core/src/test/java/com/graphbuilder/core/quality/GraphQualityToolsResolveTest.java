package com.graphbuilder.core.quality;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static com.graphbuilder.core.quality.QualityToolsGolden.array;
import static com.graphbuilder.core.quality.QualityToolsGolden.bareNode;
import static com.graphbuilder.core.quality.QualityToolsGolden.doc;
import static com.graphbuilder.core.quality.QualityToolsGolden.edge;
import static com.graphbuilder.core.quality.QualityToolsGolden.node;
import static com.graphbuilder.core.quality.QualityToolsGolden.nodes;
import static com.graphbuilder.core.quality.QualityToolsGolden.props;
import static com.graphbuilder.core.quality.QualityToolsGolden.typedEdge;
import static com.graphbuilder.core.quality.QualityToolsGolden.value;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code resolveDuplicateNodes}（确定性实体消解，零模型调用）对拍：34 个场景全部取自
 * {@code parity/dump-qualitytools.js} G 段。
 *
 * <p>这是 {@code POST /resolve-entities} 的全部逻辑，四条口径错一条就会「静默合错节点」：
 * <ul>
 *   <li><b>保留谁</b>：{@code properties} 里非空键最多者胜，并列取<b>原索引更小</b>的
 *       （JS 的 sort 稳定 + 比较器已全序，Java 侧用同一个比较器即可复现）；</li>
 *   <li><b>谁不参与</b>：模板外类型只告警不合并——静默跳过会让 LLM 抽取的类型漂移
 *       （{@code LEAF_INTENT} vs {@code INTENT}）看起来像「没有重复」；{@code template} 为 null 时
 *       这项检查<b>完全不执行</b>；</li>
 *   <li><b>边怎么算</b>：{@code movedEdges} 在「丢弃判定」<b>之前</b>计数，所以一条边被重定向后
 *       又因自环/重复被丢弃时两个计数都加一；</li>
 *   <li><b>入参可变</b>：{@code nodes.slice()} 只复制数组不复制元素，合并会把属性<b>直接写到
 *       调用方的节点对象上</b>；{@code merges[].keptName} 也是合并<b>之后</b>才算的，于是三条重复时
 *       第二条记录的名字可能已被第一条改写。</li>
 * </ul>
 *
 * <p>{@code nullDocument} 按台账 #104 的手法<b>双向登记</b>：Node 踩 {@code document.edges} 抛
 * TypeError，golden 记下 V8 原文；Java 侧当空文档处理。
 */
@DisplayName("确定性实体消解：信息量排序 / 属性合并 / 边重定向与三类计数 / 模板外类型告警")
class GraphQualityToolsResolveTest {

    private static final String SECTION = "resolve";

    /** 与生成器的 {@code resolve(name, document, template)} 同构，含两条「引用与入参」断言。 */
    private static void matches(String name, JsonNode document, JsonNode template) {
        String before = Json.stringify(document);
        ObjectNode result = GraphQualityTools.resolveDuplicateNodes(document, template);
        ObjectNode record = Json.obj();
        record.set("document", result.get("document"));
        record.set("merges", result.get("merges"));
        record.set("stats", result.get("stats"));
        record.set("warnings", result.get("warnings"));
        record.put("sameDocumentReference", result.get("document") == document);
        record.put("inputUnchanged", Json.stringify(document).equals(before));
        QualityToolsGolden.assertSegment(SECTION, name, Json.stringify(record));
    }

    private static void matches(String name, JsonNode document) {
        matches(name, document, QualityToolsGolden.template());
    }

    private static ObjectNode zhangSan(String id) {
        return node(id, "INTENT", props("name", "张三"));
    }

    private static ObjectNode zhangSanWith(String id, String description) {
        return node(id, "INTENT", props("name", "张三", "description", description));
    }

    @AfterAll
    static void guardSection() {
        QualityToolsGolden.assertSectionSize(SECTION);
        QualityToolsGolden.assertSectionCovered(SECTION);
    }

    @Test
    @DisplayName("无合并时 document 是入参对象本身（引用相等），stats 全零")
    void noMergeKeepsReference() {
        matches("emptyDocument", doc(nodes()));
        matches("noDuplicates", doc(nodes(zhangSan("n1"), node("n2", "INTENT", props("name", "李四")))));
    }

    @Test
    @DisplayName("同类型同名才合并；不同类型即使同名也各留一份")
    void groupingKeyType() {
        matches("duplicateSameType", doc(nodes(zhangSan("n1"), zhangSanWith("n2", "说明"))));
        matches("duplicateKeepsFirstOnTie", doc(nodes(zhangSan("n1"), zhangSan("n2"))));
        matches("duplicateDifferentTypeNotMerged", doc(nodes(
                zhangSan("n1"), node("c1", "CAPABILITY", props("name", "张三")))));
    }

    @Test
    @DisplayName("三条重复：保留信息量最大的一条，其余按原序各产出一条 merge")
    void tripleDuplicate() {
        matches("tripleDuplicate", doc(nodes(
                zhangSan("n1"),
                zhangSanWith("n2", "d"),
                node("n3", "INTENT", props("name", "张三", "description", "d", "tags", "t")))));
    }

    @Test
    @DisplayName("属性合并只填空位：非空值不被覆盖，空白与 null 算空")
    void propertyMerge() {
        matches("propertyMergeOnlyFillsEmpty", doc(nodes(
                node("n1", "INTENT", props("name", "张三", "description", "", "tags", "原有")),
                node("n2", "INTENT", props("name", "张三", "description", "补上", "tags", "被忽略")))));
        matches("blankPropertyIsFilled", doc(nodes(
                node("n1", "INTENT", props("name", "张三", "description", "   ")),
                node("n2", "INTENT", props("name", "张三", "description", "补上")))));
        matches("nullPropertyIsFilled", doc(nodes(
                node("n1", "INTENT", props("name", "张三", "description", null)),
                node("n2", "INTENT", props("name", "张三", "description", "补上")))));
    }

    @Test
    @DisplayName("归一化后同名即同实体：全角折半、尾标点剥离")
    void normalizedNameMerges() {
        matches("fullwidthNameMerges", doc(nodes(
                node("n1", "INTENT", props("name", "ＡＢＣ")),
                node("n2", "INTENT", props("name", "abc")))));
        matches("trailingPunctMerges", doc(nodes(
                node("n1", "INTENT", props("name", "张三。")),
                zhangSan("n2"))));
    }

    @Test
    @DisplayName("keptName 是合并之后才算的：填上 name 之后标签就变了，第二条 merge 看到的是改后的名字")
    void keptNameComputedAfterMerge() {
        matches("keptNameChangesAfterMerge", doc(nodes(
                node("abc", "INTENT", props("name", "", "description", "d1", "tags", "t1")),
                node("n2", "INTENT", props("name", "ＡＢＣ。")))));
        matches("secondMergeSeesUpdatedKeptName", doc(nodes(
                node("abc", "INTENT", props("name", "", "description", "d1", "tags", "t1")),
                node("n2", "INTENT", props("name", "ＡＢＣ。")),
                node("n3", "INTENT", props("name", "abc")))));
    }

    @Test
    @DisplayName("合并会凭空给 kept 造出 properties（并可能写入空白值），入参对象因此被改动")
    void mergeMutatesInputNode() {
        matches("mergeCreatesPropertiesOnKept", doc(nodes(
                bareNode("张三", "INTENT"),
                node("张三。", "INTENT", props("description", "   ")))));
    }

    @Test
    @DisplayName("分组键来自 nodeLabelOf：properties.name 为空时回落到 id")
    void labelFallback() {
        matches("labelFallsBackToId", doc(nodes(
                node("张三", "INTENT", props()),
                node("n2", "INTENT", props("name", "张三", "description", "d")))));
    }

    @Test
    @DisplayName("不参与消解的三种节点：没有 id / 名字为空 / 名字全是标点")
    void skippedNodes() {
        matches("nodeWithoutIdSkipped", doc(nodes(
                props("type", "INTENT", "properties", props("name", "张三")),
                zhangSan("n2"))));
        matches("emptyNameSkipped", doc(nodes(
                node("n1", "INTENT", props("name", "")),
                node("n2", "INTENT", props("name", "")))));
        matches("punctuationOnlyNameSkipped", doc(nodes(
                node("n1", "INTENT", props("name", "。")),
                node("n2", "INTENT", props("name", "。")))));
    }

    @Test
    @DisplayName("假值 type 一律归到 '_' 组；模板外类型只告警不合并")
    void typeHandling() {
        matches("falsyTypeGroupsUnderUnderscore", doc(nodes(
                props("id", "n1", "properties", props("name", "张三")),
                props("id", "n2", "properties", props("name", "张三", "description", "d")))));
        matches("unknownTypeWarnsAndSkips", doc(nodes(
                zhangSan("n1"),
                node("x1", "LEAF_INTENT", props("name", "张三")),
                node("x2", "LEAF_INTENT", props("name", "张三")),
                node("x3", "GHOST", props("name", "李四")))));
        matches("unknownTypeWithoutMerges", doc(nodes(node("x1", "GHOST", props("name", "张三")))));
        matches("nullTemplateSkipsUnknownCheck", doc(nodes(
                node("x1", "GHOST", props("name", "张三")),
                node("x2", "GHOST", props("name", "张三", "description", "d")))), NullNode.getInstance());
    }

    @Test
    @DisplayName("边重定向：端点指向被合并节点时改指保留节点，movedEdges 计一")
    void edgeRedirect() {
        matches("edgeRedirected", doc(nodes(
                zhangSan("n1"), zhangSanWith("n2", "d"), node("n3", "INTENT", props("name", "李四"))),
                nodes(edge("e1", "n1", "n3"))));
        matches("untouchedEdgeNotCountedAsMoved", doc(nodes(
                zhangSan("n1"), zhangSanWith("n2", "d"),
                node("n3", "INTENT", props("name", "李四")),
                node("n4", "INTENT", props("name", "王五"))),
                nodes(edge("e1", "n3", "n4"), edge("e2", "n1", "n3"))));
    }

    @Test
    @DisplayName("三类边计数：自环丢弃、重复丢弃、以及「先移动后丢弃」两个计数都加一")
    void edgeCounters() {
        matches("selfLoopDropped", doc(nodes(zhangSan("n1"), zhangSanWith("n2", "d")),
                nodes(edge("e1", "n1", "n2"))));
        matches("duplicateEdgesDropped", doc(nodes(
                zhangSan("n1"), zhangSanWith("n2", "d"), node("n3", "INTENT", props("name", "李四"))),
                nodes(edge("e1", "n1", "n3"), edge("e2", "n2", "n3"), edge("e3", "n1", "n3"))));
        matches("movedAndDroppedBothCounted", doc(nodes(zhangSan("n1"), zhangSanWith("n2", "d")),
                nodes(edge("e1", "n1", "n2"), edge("e2", "n1", "n2"))));
    }

    @Test
    @DisplayName("去重键含边类型：同端点不同类型的两条边都留下")
    void edgeTypeInDedupKey() {
        matches("edgeTypeDifferentiates", doc(nodes(
                zhangSan("n1"), zhangSanWith("n2", "d"), node("n3", "INTENT", props("name", "李四"))),
                nodes(typedEdge("e1", "n1", "n3", "has_child"), typedEdge("e2", "n2", "n3", "same_as"))));
    }

    @Test
    @DisplayName("坏形状的 edges：null 元素跳过，edges 不是数组当空处理")
    void malformedEdges() {
        matches("nullEdgeSkipped", doc(nodes(
                zhangSan("n1"), zhangSanWith("n2", "d"), node("n3", "INTENT", props("name", "李四"))),
                nodes(NullNode.getInstance(), edge("e1", "n1", "n3"))));
        matches("edgesNotArray", props("nodes", nodes(zhangSan("n1"), zhangSanWith("n2", "d")),
                "edges", null));
    }

    @Test
    @DisplayName("形状保真：边的多余键与键序原样保留（source/target 原位覆盖），文档多余键不动")
    void shapeFidelity() {
        matches("edgeKeepsExtraKeysAndKeyOrder", doc(nodes(
                zhangSan("n1"), zhangSanWith("n2", "d"), node("n3", "INTENT", props("name", "李四"))),
                nodes(edge("e1", "n1", "n3", "properties", props("w", 1), "label", "边"))));
        matches("documentExtraKeysPreserved", doc(nodes(zhangSan("n1"), zhangSanWith("n2", "d")),
                Json.arr(), "metadata", props("status", "draft")));
        matches("nodeWithoutPropertiesGetsThem", doc(nodes(
                bareNode("n1", "INTENT"),
                node("n2", "INTENT", props("name", "n1", "description", "d")))));
    }

    @Test
    @DisplayName("document 为 null：Node 抛 TypeError（golden 记下原文），Java 当空文档")
    void nullDocumentTolerated() {
        JsonNode thrown = QualityToolsGolden.thrown(SECTION, "nullDocument");
        assertThat(thrown.path("name").asText()).as("golden 记下的 Node 错误类型").isEqualTo("TypeError");
        assertThat(thrown.path("message").asText()).as("golden 记下的 V8 原文")
                .isEqualTo("Cannot read properties of null (reading 'edges')");

        ObjectNode result = GraphQualityTools.resolveDuplicateNodes(
                NullNode.getInstance(), QualityToolsGolden.template());
        assertThat(result.get("merges")).as("Java 当空文档处理，没有任何合并").isEmpty();
        assertThat(Json.stringify(result.get("stats")))
                .as("stats 四键全零")
                .isEqualTo("{\"groups\":0,\"mergedNodes\":0,\"movedEdges\":0,\"droppedEdges\":0}");
        assertThat(value(result.get("warnings"))).as("没有告警").isEqualTo(array());
    }
}
