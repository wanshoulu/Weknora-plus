package com.graphbuilder.core.quality;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 评分口径：{@code Q_rule = min(cap, per × count)}、维度加权、等级阈值、阻断封顶 D。
 * 期望值全部按 {@code tools/quality-score.js} 的公式手算，任何口径调整都必须同步改这里。
 */
class QualityScoreTest {

    /** 2 节点 2 边（互指）：largestRatio=1、edgeNodeRatio=1、orphanRatio=0 → 连通性满分。 */
    private static final String BALANCED_DOCUMENT = """
            {"nodes":[{"id":"n1","properties":{}},{"id":"n2","properties":{}}],
             "edges":[{"id":"e1","source":"n1","target":"n2"},{"id":"e2","source":"n2","target":"n1"}]}
            """;

    private static ConnectivityMetrics balancedMetrics() {
        return QualityScore.connectivityMetrics(Json.read(BALANCED_DOCUMENT));
    }

    private static QualityFinding finding(String ruleId, String origin) {
        return new QualityFinding("qf-test-" + ruleId + "-" + origin, QualityRules.ruleForId(ruleId), origin,
                "标题", "描述", "建议", QualityFinding.target("row"), null, null);
    }

    private static List<QualityFinding> findings(String ruleId, int count) {
        List<QualityFinding> list = new ArrayList<>();
        for (int index = 0; index < count; index += 1) {
            list.add(finding(ruleId, "deterministic"));
        }
        return list;
    }

    private static QualityScore.Result score(List<QualityFinding> findings, ConnectivityMetrics metrics,
                                             boolean sourceSkipped) {
        return QualityScore.score(new QualityScore.Input(findings, QualityRules.RULES, metrics,
                sourceSkipped, false));
    }

    @Test
    @DisplayName("连通性指标：2 节点 2 边 → 单连通分量、比率全为 1、无孤立点")
    void connectivityMetricsAreComputed() {
        ConnectivityMetrics metrics = balancedMetrics();

        assertThat(metrics.nodeCount()).isEqualTo(2);
        assertThat(metrics.edgeCount()).isEqualTo(2);
        assertThat(metrics.components()).isEqualTo(1);
        assertThat(metrics.largestRatio()).isEqualTo(1.0d);
        assertThat(metrics.edgeNodeRatio()).isEqualTo(1.0d);
        assertThat(metrics.orphanRatio()).isEqualTo(0.0d);
    }

    @Test
    @DisplayName("空文档 → nodeCount 0，评分返回 null（不可评分）")
    void emptyDocumentIsNotScoreable() {
        ConnectivityMetrics metrics = QualityScore.connectivityMetrics(Json.read("{\"nodes\":[],\"edges\":[]}"));

        assertThat(metrics.nodeCount()).isZero();
        assertThat(score(List.of(), metrics, false)).isNull();
        assertThat(score(List.of(), null, false)).isNull();
    }

    @Test
    @DisplayName("连通性扣分：边节点比 <0.3 扣 20、<0.6 扣 10、>4.0 扣 10、孤立比 >0.3 扣 10")
    void connectivityScoreAppliesPenalties() {
        // 最大连通分量占满、边节点比 1.0 → 满分
        assertThat(QualityScore.connectivityScore(new ConnectivityMetrics(2, 2, 1, 1.0d, 1.0d, 0.0d)))
                .isEqualTo(100);
        // 边节点比 0.5 → 扣 10
        assertThat(QualityScore.connectivityScore(new ConnectivityMetrics(2, 1, 1, 1.0d, 0.5d, 0.0d)))
                .isEqualTo(90);
        // 边节点比 0.2 → 扣 20
        assertThat(QualityScore.connectivityScore(new ConnectivityMetrics(5, 1, 1, 1.0d, 0.2d, 0.0d)))
                .isEqualTo(80);
        // 边节点比 5.0 → 扣 10
        assertThat(QualityScore.connectivityScore(new ConnectivityMetrics(2, 10, 1, 1.0d, 5.0d, 0.0d)))
                .isEqualTo(90);
        // 孤立比 0.5 且边节点比 1.0 → 扣 10
        assertThat(QualityScore.connectivityScore(new ConnectivityMetrics(2, 2, 1, 1.0d, 1.0d, 0.5d)))
                .isEqualTo(90);
        // 节点数为 0 → null
        assertThat(QualityScore.connectivityScore(ConnectivityMetrics.empty(0))).isNull();
    }

    @Test
    @DisplayName("无问题时四维满分，总分 100、等级 A")
    void perfectGraphScoresHundred() {
        QualityScore.Result result = score(List.of(), balancedMetrics(), false);

        assertThat(result.overall()).isEqualTo(100);
        assertThat(result.grade()).isEqualTo("A");
        assertThat(result.blocking()).isFalse();
    }

    @Test
    @DisplayName("按 Q_rule=min(cap, per×count) 扣分：3 条 R02（recall，per=3）→ 维度 10 分、总分 82、等级 B")
    void recallFindingsLowerScoreByFormula() {
        QualityScore.Result result = score(findings("R02", 3), balancedMetrics(), false);
        ObjectNode recall = (ObjectNode) result.json().path("dimensions").get(1);

        assertThat(recall.get("key").asText()).isEqualTo("recall");
        assertThat(recall.get("score").asInt()).isEqualTo(10);
        assertThat(recall.get("issues").asInt()).isEqualTo(3);
        assertThat(result.overall()).isEqualTo(82);
        assertThat(result.grade()).isEqualTo("B");
    }

    @Test
    @DisplayName("cap 生效：G01（per=10, cap=10）1 条与 2 条的结构维度分相同")
    void perRuleScoreIsCapped() {
        ObjectNode one = score(findings("G01", 1), balancedMetrics(), false).json();
        ObjectNode two = score(findings("G01", 2), balancedMetrics(), false).json();

        assertThat(one.path("dimensions").get(0).get("score").asInt()).isZero();
        assertThat(two.path("dimensions").get(0).get("score").asInt()).isZero();
        assertThat(one.path("dimensions").get(0).get("issues").asInt()).isEqualTo(1);
        assertThat(two.path("dimensions").get(0).get("issues").asInt()).isEqualTo(2);
    }

    @Test
    @DisplayName("存在阻断项时等级封顶 D（即使总分够 A）")
    void blockingFindingCapsGradeAtD() {
        QualityScore.Result result = score(findings("G01", 1), balancedMetrics(), false);

        assertThat(result.blocking()).isTrue();
        // 结构维度被扣到 0：weighted = 0×35 + 100×20 + 100×20 + 100×25 = 6500，/100 = 65 → C，阻断封顶 D
        assertThat(result.overall()).isEqualTo(65);
        assertThat(result.grade()).isEqualTo("D");
    }

    @Test
    @DisplayName("graded=false 的纯 LLM 规则（R01）与 origin=semantic 的追加项都不计分")
    void ungradedAndSemanticFindingsDoNotAffectScore() {
        assertThat(score(findings("R01", 5), balancedMetrics(), false).overall()).isEqualTo(100);
        assertThat(score(List.of(finding("R02", "semantic")), balancedMetrics(), false).overall())
                .isEqualTo(100);
    }

    @Test
    @DisplayName("源表层跳过时 recall/semantic 标记 skipped 且按剩余权重归一化")
    void skippedSourceLayerRenormalizesWeights() {
        QualityScore.Result result = score(List.of(), balancedMetrics(), true);

        assertThat(result.json().path("skipped")).hasSize(1);
        assertThat(result.json().path("skipped").get(0).asText()).isEqualTo("source");
        assertThat(result.json().path("dimensions").get(1).get("skipped").booleanValue()).isTrue();
        assertThat(result.json().path("dimensions").get(1).get("score").isNull()).isTrue();
        assertThat(result.overall()).isEqualTo(100);
    }

    @Test
    @DisplayName("等级阈值：90 A / 75 B / 60 C / 40 D / 其余 F；null 总分无等级")
    void gradeThresholdsMatchNode() {
        assertThat(QualityScore.gradeOf(100)).isEqualTo("A");
        assertThat(QualityScore.gradeOf(90)).isEqualTo("A");
        assertThat(QualityScore.gradeOf(89)).isEqualTo("B");
        assertThat(QualityScore.gradeOf(75)).isEqualTo("B");
        assertThat(QualityScore.gradeOf(74)).isEqualTo("C");
        assertThat(QualityScore.gradeOf(60)).isEqualTo("C");
        assertThat(QualityScore.gradeOf(59)).isEqualTo("D");
        assertThat(QualityScore.gradeOf(40)).isEqualTo("D");
        assertThat(QualityScore.gradeOf(39)).isEqualTo("F");
        assertThat(QualityScore.gradeOf(null)).isNull();
    }

    @Test
    @DisplayName("报告体键序与 Node 一致：overall/grade/blocking/rulesVersion/dimensions/metrics/advice/skipped")
    void scoreJsonKeepsContractKeyOrder() {
        ObjectNode json = score(List.of(), balancedMetrics(), false).json();

        assertThat(Json.write(json)).startsWith(
                "{\"overall\":100,\"grade\":\"A\",\"blocking\":false,\"rulesVersion\":\""
                        + QualityRules.SCORE_VERSION + "\",\"dimensions\":[");
        assertThat(json.path("dimensions")).hasSize(4);
        assertThat(Json.write(json.path("dimensions").get(0)))
                .isEqualTo("{\"key\":\"structure\",\"name\":\"结构完整性\",\"score\":100,\"weight\":35,"
                        + "\"issues\":0,\"skipped\":false}");
    }

    @Test
    @DisplayName("metrics 走 Json.putNumber：整值比率输出 1 而不是 1.0")
    void metricsJsonSerializesIntegralRatiosAsIntegers() {
        assertThat(Json.write(QualityScore.metricsJson(balancedMetrics())))
                .isEqualTo("{\"nodeCount\":2,\"edgeCount\":2,\"components\":1,"
                        + "\"largestRatio\":1,\"edgeNodeRatio\":1,\"orphanRatio\":0}");
    }

    @Test
    @DisplayName("孤立节点比例参与连通性指标")
    void orphanNodesAreCounted() {
        ConnectivityMetrics metrics = QualityScore.connectivityMetrics(Json.read("""
                {"nodes":[{"id":"n1"},{"id":"n2"},{"id":"lonely"}],
                 "edges":[{"id":"e1","source":"n1","target":"n2"}]}
                """));

        assertThat(metrics.components()).isEqualTo(2);
        assertThat(metrics.orphanRatio()).isCloseTo(1 / 3.0d, org.assertj.core.data.Offset.offset(1e-9));
        // 100×(2/3)=66.67；边节点比 1/3 落在 <0.6 区间 −10；孤立比 1/3 >0.3 再 −10 → 46.67 → 47
        assertThat(QualityScore.connectivityScore(metrics)).isEqualTo(47);
    }
}
