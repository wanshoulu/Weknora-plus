package com.graphbuilder.core.quality;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.source.SourceModel;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static com.graphbuilder.core.quality.GraphAuditGolden.assertSegment;
import static com.graphbuilder.core.quality.GraphAuditGolden.edge;
import static com.graphbuilder.core.quality.GraphAuditGolden.leaf;
import static com.graphbuilder.core.quality.GraphAuditGolden.makeDoc;
import static com.graphbuilder.core.quality.GraphAuditGolden.node;
import static com.graphbuilder.core.quality.GraphAuditGolden.nodes;
import static com.graphbuilder.core.quality.GraphAuditGolden.plainDoc;
import static com.graphbuilder.core.quality.GraphAuditGolden.props;
import static com.graphbuilder.core.quality.GraphAuditGolden.template;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * D 段对拍：{@code deterministicAudit} 的 11 组规则（41 例）。
 *
 * <p>这一段是 {@code POST /audit} 里<b>唯一不发模型</b>的部分，因此也是唯一能确定性对拍的部分——
 * 规则一旦漂移，用户看到的「确定性问题」就会凭空多出或消失，而模型那一路的输出口径会跟着变
 * （确定性发现是 prompt 的第四节「已知问题」，模型被要求不要重复它们）。
 *
 * <p>钉得最紧的三件事：
 * <ul>
 *   <li><b>findings 的数组顺序即契约</b>：结构类 6 组在前、内容类 5 组在后，
 *       {@code allRulesOrder} 用一张「把所有能同时触发的规则都点着」的图逐条钉住；</li>
 *   <li><b>finding 形状恒 6 键</b>（{@code severity, category, node_ids, edge_ids, issue, suggestion}），
 *       {@code findingsShape} 钉键序，前端与合并去重都按这套字段读；</li>
 *   <li><b>阈值的方向</b>：近义描述是「2-gram 多重集 Jaccard <b>严格大于</b> 0.75」，
 *       {@code nearDuplicateAboveThreshold}（17/19≈0.895 触发）与
 *       {@code nearDuplicateBelowThreshold}（10/14≈0.714 不触发）成对钉住；枢纽是「度数 ≥ 45」，
 *       {@code hubNode} 与 {@code belowHubThreshold} 成对钉住。</li>
 * </ul>
 *
 * <p>另有两处「V8 对象键序会漏进用户可见文案」的用例（{@code numericAliasOwnerOrder} /
 * {@code numericDescOwnerOrder} / {@code monotoneNumericFirstWord}）：{@code issue} 里的举例取自
 * {@code Object.keys(ownerMap)}，说法或描述原文恰好是纯数字时 V8 会把它们提到最前，
 * 于是「如「12」、「查询余额的说法」」的先后顺序是<b>可观测</b>的。
 */
@DisplayName("确定性规则：11 组的顺序与阈值 / finding 六键形状 / 内容规则不硬绑类型名")
class GraphAuditDeterministicTest {

    private static final String SECTION = "deterministic";

    @AfterAll
    static void guardSection() {
        GraphAuditGolden.assertSectionSize(SECTION);
        GraphAuditGolden.assertSectionCovered(SECTION);
    }

    private static void matches(String name, JsonNode document) {
        matches(name, document, template());
    }

    private static void matches(String name, JsonNode document, JsonNode tpl) {
        assertSegment(SECTION, name, Json.stringify(GraphAudit.deterministicAudit(document, tpl, null)));
    }

    /** 生成器的 {@code det(name, doc, tpl, opts)} 带 opts 的那一支。 */
    private static void matches(String name, JsonNode document, JsonNode tpl, GraphAudit.AuditOptions options) {
        assertSegment(SECTION, name, Json.stringify(GraphAudit.deterministicAudit(document, tpl, options)));
    }

    private static List<String> keysOf(JsonNode node) {
        List<String> keys = new ArrayList<>();
        node.fieldNames().forEachRemaining(keys::add);
        return keys;
    }

    /** {@code findings.map(f => Object.keys(f))}：finding 的键序（恒 6 键）。 */
    private static String keyLists(ArrayNode findings) {
        ArrayNode result = Json.arr();
        findings.forEach(item -> result.add(GraphAuditGolden.textArray(keysOf(item))));
        return Json.stringify(result);
    }

    /** {@code findings.map(f => f.category)}：规则的出现顺序即契约。 */
    private static String categories(ArrayNode findings) {
        List<String> values = new ArrayList<>();
        findings.forEach(item -> values.add(item.get("category").asText()));
        return Json.stringify(GraphAuditGolden.textArray(values));
    }

    private static ObjectNode leafNode(String id, String name) {
        return node(id, "LEAF", props("name", name));
    }

    // ── 空输入与模板缺失 ──

    @Test
    @DisplayName("空文档只剩「模板声明但无实例的类型」；null 文档两侧都崩（双向登记）")
    void emptyAndNullDocument() {
        matches("emptyDocument", plainDoc(nodes()));
        assertThatThrownBy(() -> GraphAudit.deterministicAudit(null, template(), null))
                .as("Node 踩 document.nodes 抛 TypeError，Java 同样抛")
                .isInstanceOf(NullPointerException.class);
        assertThat(GraphAuditGolden.thrown(SECTION, "nullDocument").path("name").asText())
                .isEqualTo("TypeError");
    }

    @Test
    @DisplayName("template 为 null 时 schema 类规则整组跳过，内容规则照跑")
    void noTemplate() {
        matches("noTemplate", plainDoc(nodes(leafNode("a", "甲"), leafNode("b", "乙"))), null);
    }

    // ── 结构类：1 孤立 / 2 同名 / 3 占位名 / 4 枢纽 / 5 空类型 / 6 边 ──

    @Test
    @DisplayName("孤立节点：无任何入边出边的节点单独成条")
    void orphanNode() {
        matches("orphanNode", plainDoc(
                nodes(leafNode("a", "甲"), leafNode("b", "乙"), leafNode("c", "丙")),
                GraphAuditGolden.array(edge("e1", "a", "b"))));
    }

    @Test
    @DisplayName("同名判定分两路：同父 → duplicate_nodes，跨分支 → same_name_cross_branch")
    void duplicateNames() {
        matches("duplicateNodesSameParent", plainDoc(nodes(
                        node("p", "DOMAIN", props("name", "域")), leafNode("a", "首页"), leafNode("b", "首页")),
                GraphAuditGolden.array(edge("e1", "p", "a"), edge("e2", "p", "b"))));
        matches("sameNameCrossBranch", plainDoc(nodes(
                        node("p1", "DOMAIN", props("name", "域一")), node("p2", "DOMAIN", props("name", "域二")),
                        leafNode("a", "首页"), leafNode("b", "首页")),
                GraphAuditGolden.array(edge("e1", "p1", "a"), edge("e2", "p2", "b"))));
        matches("duplicateAndCrossMixed", plainDoc(nodes(
                        node("p1", "DOMAIN", props("name", "域一")), node("p2", "DOMAIN", props("name", "域二")),
                        node("p3", "DOMAIN", props("name", "域三")),
                        leafNode("a", "首页"), leafNode("b", "首页"), leafNode("c", "首页"), leafNode("d", "首页")),
                GraphAuditGolden.array(edge("e1", "p1", "a"), edge("e2", "p1", "b"),
                        edge("e3", "p2", "c"), edge("e4", "p3", "d"))));
        // 无父也算同一父：两个都没有 has_child 入边的同名节点落进 '(root)' 桶
        matches("sameNameNoParentBucket", plainDoc(nodes(leafNode("a", "首页"), leafNode("b", "首页"))));
    }

    @Test
    @DisplayName("占位名称大小写不敏感，name 与 title 两个来源都要查")
    void placeholderName() {
        matches("placeholderName", plainDoc(nodes(
                node("a", "LEAF", props("name", "未命名")),
                node("b", "LEAF", props("title", "EXAMPLE")),
                node("c", "LEAF", props("name", "None")),
                node("d", "LEAF", props("name", "正常名")))));
    }

    @Test
    @DisplayName("枢纽阈值是「度数 ≥ 45」：45 触发、44 不触发")
    void hubNode() {
        ArrayNode hubNodes = Json.arr();
        ArrayNode hubEdges = Json.arr();
        hubNodes.add(node("hub", "ROOT", props("name", "枢纽")));
        for (int index = 0; index < 45; index += 1) {
            hubNodes.add(leafNode("l" + index, "叶子" + index));
            hubEdges.add(edge("e" + index, "hub", "l" + index));
        }
        matches("hubNode", plainDoc(hubNodes, hubEdges));
        // 生成器在同一个数组上 pop 一次：45 节点 / 44 边 → 枢纽度数 44，不触发
        ArrayNode fewerNodes = hubNodes.deepCopy();
        fewerNodes.remove(fewerNodes.size() - 1);
        ArrayNode fewerEdges = hubEdges.deepCopy();
        fewerEdges.remove(fewerEdges.size() - 1);
        matches("belowHubThreshold", plainDoc(fewerNodes, fewerEdges));
    }

    @Test
    @DisplayName("模板声明但无实例的类型 → unused_type（node_ids 恒为空）")
    void unusedType() {
        matches("unusedType", plainDoc(
                nodes(node("a", "ROOT", props("name", "根")), node("b", "LEAF", props("name", "叶"))),
                GraphAuditGolden.array(edge("e1", "a", "b"))));
    }

    @Test
    @DisplayName("边端点违背 source/target_types：issue 只列前 5 条再补「等」")
    void invalidEdgeEndpoint() {
        ArrayNode slotNodes = Json.arr();
        ArrayNode slotEdges = Json.arr();
        slotNodes.add(node("r", "ROOT", props("name", "根")));
        for (int index = 0; index < 6; index += 1) {
            slotNodes.add(node("s" + index, "SLOT", props("name", "槽" + index)));
            slotEdges.add(edge("bad" + index, "r", "s" + index));
        }
        matches("invalidEdgeEndpointOverFive", plainDoc(slotNodes, slotEdges));
        // 生成器用 slice(0, 6) / slice(0, 5)：少一个槽位、少一条违规边
        ArrayNode fiveNodes = slotNodes.deepCopy();
        fiveNodes.remove(6);
        ArrayNode fiveEdges = slotEdges.deepCopy();
        fiveEdges.remove(5);
        matches("invalidEdgeEndpointExactlyFive", plainDoc(fiveNodes, fiveEdges));
    }

    @Test
    @DisplayName("未声明的边类型：issue 只列前 5 个类型名")
    void undeclaredEdgeType() {
        matches("undeclaredEdgeType", plainDoc(
                nodes(node("a", "ROOT", props("name", "根")), node("b", "DOMAIN", props("name", "域"))),
                GraphAuditGolden.array(
                        edge("u1", "a", "b", "unknown_a"), edge("u2", "a", "b", "unknown_b"),
                        edge("u3", "a", "b", "unknown_c"), edge("u4", "a", "b", "unknown_d"),
                        edge("u5", "a", "b", "unknown_e"), edge("u6", "a", "b", "unknown_f"))));
    }

    @Test
    @DisplayName("source_types / target_types 是空数组时视为「不限制」，不算违规")
    void edgeConstraintEmptyArraysAllowAll() {
        ObjectNode freeType = Json.obj();
        freeType.put("type", "free");
        freeType.set("source_types", Json.arr());
        freeType.set("target_types", Json.arr());
        ObjectNode tpl = Json.obj();
        tpl.set("node_types", Json.arr());
        tpl.set("edge_types", GraphAuditGolden.array(freeType));
        matches("edgeConstraintEmptyArraysAllowAll", plainDoc(
                nodes(node("a", "SLOT", props("name", "甲")), node("b", "SLOT", props("name", "乙"))),
                GraphAuditGolden.array(edge("e1", "a", "b", "free"))), tpl);
    }

    // ── 内容类：7 跨意图说法 / 8 描述重复 / 8b 近义 / 9 说法 / 9b 句式 / 9c 不一致 / 10 别名 / 11 父级 ──

    /** 两个叶子共享同一段描述与部分说法：一次点着内容类的多条规则。 */
    private static ObjectNode dupContent() {
        return makeDoc(
                leaf("01000021").title("甲").description("查询账户余额与交易明细")
                        .aliases("我要查余额", "看看余额"),
                leaf("01000022").title("乙").description("查询账户余额与交易明细")
                        .aliases("我要查余额", "余额查询"));
    }

    @Test
    @DisplayName("内容类规则作用于「有内容的节点」，不硬绑 INTENT 类型名")
    void contentRules() {
        matches("contentRulesAcrossTypes", dupContent());
        matches("skipContentRules", dupContent(), template(), GraphAudit.AuditOptions.structuralOnly());
        matches("contentScopeNotTypeBound", makeDoc(
                leaf("01000141").title("甲").description("同一段描述文案").aliases("说法").type("CUSTOM_THING"),
                leaf("01000142").title("乙").description("同一段描述文案").aliases("说法").type("CUSTOM_THING")));
    }

    @Test
    @DisplayName("跨意图共享说法 / 描述完全相同 / 近义描述三档")
    void crossIntentAndDuplicateDescription() {
        matches("crossIntentUtterance", makeDoc(
                leaf("01000031").title("甲").aliases("我要查余额", "看看余额"),
                leaf("01000032").title("乙").aliases("我要查余额", "余额查询")));
        matches("duplicateDescription", makeDoc(
                leaf("01000041").title("甲").description("同一段共享的模板文案内容"),
                leaf("01000042").title("乙").description("同一段共享的模板文案内容")));
        // 2-gram 多重集 Jaccard 的门槛是**严格大于** 0.75：19 字只差末字 → 17/19≈0.895 触发
        matches("nearDuplicateAboveThreshold", makeDoc(
                leaf("01000051").title("甲").description("查询账户余额与交易明细信息的完整视图甲"),
                leaf("01000052").title("乙").description("查询账户余额与交易明细信息的完整视图乙")));
        // 13 字只差末两字 → 10/14≈0.714 不触发；两例一起钉住阈值方向
        matches("nearDuplicateBelowThreshold", makeDoc(
                leaf("01000053").title("甲").description("查询账户余额与交易明细信息"),
                leaf("01000054").title("乙").description("查询账户余额与交易明细详情")));
        matches("nearDuplicateMultiplePairs", makeDoc(
                leaf("01000055").title("甲一").description("查询账户余额与交易明细信息的完整视图甲"),
                leaf("01000056").title("甲二").description("查询账户余额与交易明细信息的完整视图乙"),
                leaf("01000057").title("乙一").description("办理信用卡开户与额度调整业务的说明甲"),
                leaf("01000058").title("乙二").description("办理信用卡开户与额度调整业务的说明乙"),
                leaf("01000059").title("丙一").description("转账汇款到他人账户的操作指引说明甲"),
                leaf("01000060").title("丙二").description("转账汇款到他人账户的操作指引说明乙")));
        matches("nearDuplicateShortDescSkipped", makeDoc(
                leaf("01000061").title("甲").description("短描述甲"),
                leaf("01000062").title("乙").description("短描述乙")));
    }

    @Test
    @DisplayName("说法条数、四维度覆盖、句式单一（首字集中度 ≥ 0.7）")
    void utteranceRules() {
        matches("insufficientUtterances", makeDoc(
                leaf("01000071").title("甲").description("这是一段足够长的独立描述甲").aliases("查余额")));
        matches("utteranceDimensionGap", makeDoc(leaf("01000081").title("甲")
                .description("这是一段足够长的独立描述乙")
                .aliases("查余额", "看余额", "搜余额", "找余额", "要余额", "查看余额")));
        matches("utteranceDimensionPartialGap", makeDoc(leaf("01000082").title("甲")
                .description("这是一段足够长的独立描述丙")
                .aliases("查余额", "还剩多少", "怎么查", "在哪里看", "工资到账没", "看看余额")));
        matches("utterancePatternMonotone", makeDoc(leaf("01000091").title("甲")
                .description("这是一段足够长的独立描述丁")
                .aliases("查余额", "查交易", "查资产", "查明细")));
        // firstWords 的键是单个字符，数字字符会被 V8 提前；并列时严格 > 取先遍历到的
        matches("monotoneNumericFirstWord", makeDoc(leaf("01000092").title("甲")
                .description("这是一段足够长的独立描述戊")
                .aliases("查余额", "1万元", "1千元", "1百元", "1元", "1角", "1分")));
    }

    @Test
    @DisplayName("说法/描述原文是纯数字时，V8 键序会改变 issue 里的举例顺序")
    void numericOwnerOrder() {
        matches("numericAliasOwnerOrder", makeDoc(
                leaf("01000093").title("甲").aliases("查询余额的说法", "12"),
                leaf("01000094").title("乙").aliases("查询余额的说法", "12")));
        matches("numericDescOwnerOrder", makeDoc(
                leaf("01000095").title("甲").description("12345678"),
                leaf("01000096").title("乙").description("12345678"),
                leaf("01000097").title("丙").description("甲乙丙丁戊己庚辛"),
                leaf("01000098").title("丁").description("甲乙丙丁戊己庚辛")));
    }

    @Test
    @DisplayName("描述与说法分属不同动词族 → description_utterance_mismatch")
    void descriptionUtteranceMismatch() {
        matches("descriptionUtteranceMismatch", makeDoc(leaf("01000101").title("甲")
                .description("查询账户余额与交易明细")
                .aliases("办理信用卡", "开通网银业务", "注销账户")));
    }

    @Test
    @DisplayName("别名长度 2–24 与「连续 3 位以上数字」两条低危规则")
    void aliasRules() {
        matches("aliasLength", makeDoc(leaf("01000111").title("甲")
                .description("这是一段足够长的独立描述己")
                .aliases("我", "这是一个远远超过二十四个字符上限的很长很长的召回说法字符串")));
        matches("aliasDigits", makeDoc(leaf("01000121").title("甲")
                .description("这是一段足够长的独立描述庚")
                .aliases("卡号1234567", "正常说法一条")));
    }

    @Test
    @DisplayName("orphan_parent 只有传显式源表才可能触发（从图谱反推的 parentId 必然存在）")
    void orphanParent() {
        ObjectNode document = makeDoc(
                leaf("01000131").title("甲").aliases("说法甲"),
                leaf("01000132").title("乙").aliases("说法乙"));
        ObjectNode request = Json.obj();
        request.set("rows", GraphAuditGolden.array(
                row("01000131", "01000000", "甲", "说法甲"),
                row("01000132", "01999999", "乙", "说法乙")));
        JsonNode model = SourceModel.normalize(request);
        matches("orphanParent", document, template(), GraphAudit.AuditOptions.withContentIndex(
                GraphAudit.buildContentIndex(document, model)));
    }

    private static ObjectNode row(String funcId, String parentId, String name, String alias) {
        ObjectNode row = Json.obj();
        row.put("funcId", funcId);
        row.put("parentId", parentId);
        row.put("name", name);
        row.set("aliases", GraphAuditGolden.textArray(List.of(alias)));
        return row;
    }

    // ── 顺序与形状 ──

    /** 一张把所有能同时触发的规则都点着的图：钉 findings 的**数组顺序**。 */
    private static ObjectNode allRulesDoc() {
        ObjectNode document = makeDoc(
                leaf("01000151").title("未命名").description("查询账户余额与交易明细")
                        .aliases("我要查余额", "12"),
                leaf("01000152").title("未命名").description("查询账户余额与交易明细")
                        .aliases("我要查余额", "12"),
                leaf("01000153").title("示例").description("卡号1234567的描述").aliases("我"));
        ((ArrayNode) document.get("nodes")).add(node("ghost", "LEAF", props("name", "游离节点")));
        ((ArrayNode) document.get("edges")).add(edge("bad-edge", "ghost", "ghost", "unknown_type"));
        return document;
    }

    @Test
    @DisplayName("11 组规则的数组顺序、finding 的 6 键形状与 category 清单")
    void orderAndShape() {
        matches("allRulesOrder", allRulesDoc());
        ArrayNode findings = GraphAudit.deterministicAudit(allRulesDoc(), template());
        assertSegment(SECTION, "findingsShape", keyLists(findings));
        assertSegment(SECTION, "findingsCategories", categories(findings));
    }

    /**
     * {@code deterministicAudit} 的入参守卫：Node 原文是 {@code (document.nodes || []).forEach(...)}，
     * 于是「真值但不是数组」在 V8 里是崩的（{@code TypeError: nodes.forEach is not a function}），
     * 而「假值」被 {@code || []} 兜住。批次 3E-2 的 golden 用例 {@code edgesNotArrayStillAudits}
     * 把这条照了出来：此前 Java 一律折成空表，于是 Node 那边 {@code /audit} 500、
     * {@code audit-stream} 断流，Java 却返回 200 + 一份看起来正常的审查结果。
     *
     * <p>与 {@link GraphAudit#needsPartitionedAudit} 的口径<b>刻意相反</b>：那边 Node 只读
     * {@code .length}（{@code 'nope'.length === 4}），不抛，所以 Java 也不能抛。
     */
    @Test
    @DisplayName("nodes/edges 是真值非数组 ⇒ deterministicAudit 抛错（nodes 先于 edges），needsPartitionedAudit 不抛")
    void truthyNonArrayFieldsThrowOnlyInDeterministicAudit() {
        ObjectNode edgesNotArray = Json.obj();
        ArrayNode nodes = Json.arr();
        nodes.add(node("LEAF:01000001", "LEAF", props("title", "甲")));
        edgesNotArray.set("nodes", nodes);
        edgesNotArray.put("edges", "nope");

        assertThatThrownBy(() -> GraphAudit.deterministicAudit(edgesNotArray, template()))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessage("edges.forEach is not a function");
        assertThat(GraphAudit.needsPartitionedAudit(edgesNotArray))
                .as("needsPartitionedAudit 只读 .length，Node 那边不抛")
                .isFalse();

        ObjectNode nodesNotArray = Json.obj();
        nodesNotArray.put("nodes", 7);
        nodesNotArray.set("edges", Json.arr());
        assertThatThrownBy(() -> GraphAudit.deterministicAudit(nodesNotArray, template()))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessage("nodes.forEach is not a function");

        ObjectNode bothNotArray = Json.obj();
        bothNotArray.put("nodes", "nope");
        bothNotArray.put("edges", "nope");
        assertThatThrownBy(() -> GraphAudit.deterministicAudit(bothNotArray, template()))
                .as("Node 的 forEach 是 nodes 在前、edges 在后")
                .hasMessage("nodes.forEach is not a function");

        ObjectNode falsy = Json.obj();
        falsy.putNull("nodes");
        falsy.put("edges", "");
        assertThat(GraphAudit.iterableOf(falsy, "nodes")).isEmpty();
        assertThat(GraphAudit.iterableOf(falsy, "edges")).isEmpty();
        assertThat(GraphAudit.iterableOf(Json.obj(), "nodes")).as("缺键同样是假值").isEmpty();
        assertThat(GraphAudit.iterableOf(edgesNotArray, "nodes")).hasSize(1);
        assertThatThrownBy(() -> GraphAudit.iterableOf(null, "nodes"))
                .as("Node 崩在读 document.nodes 上（台账 #104）")
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    @DisplayName("近义描述的分桶路径：allDescs > 800 时按首 8 字分桶且受 NEAR_DUP_PAIR_CAP 限制")
    void nearDuplicateBucketed() {
        List<GraphAuditGolden.Leaf> leaves = new ArrayList<>();
        for (int index = 0; index < 806; index += 1) {
            leaves.add(leaf("02" + String.format("%06d", index)).title("功能" + index)
                    .description("第" + String.format("%04d", index) + "号功能的独立描述文案内容"));
        }
        leaves.add(leaf("02999998").title("近义甲").description("共享开头八个字符的近义描述甲文案"));
        leaves.add(leaf("02999999").title("近义乙").description("共享开头八个字符的近义描述乙文案"));
        ObjectNode document = makeDoc(leaves.toArray(new GraphAuditGolden.Leaf[0]));
        matches("nearDuplicateBucketedPath", document);

        ObjectNode scale = Json.obj();
        scale.put("nodes", GraphAudit.nodesOf(document).size());
        scale.put("edges", GraphAudit.edgesOf(document).size());
        ArrayNode findings = GraphAudit.deterministicAudit(document, template());
        scale.set("findings", Json.read(categories(findings)));
        assertSegment(SECTION, "nearDuplicateBucketedScale", Json.stringify(scale));
    }
}
