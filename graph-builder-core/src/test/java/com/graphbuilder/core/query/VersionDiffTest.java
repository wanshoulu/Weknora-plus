package com.graphbuilder.core.query;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 版本对比：{@code GET /assets/:id/diff} 的纯函数部分。
 *
 * <p>golden 是 Node 版路由在 {@code fixtures/content.v1.json} / {@code content.v2.json}
 * 上的实跑输出。夹具覆盖四条易错口径：纯拖拽（只动 x/y）不算变更、重复 id 后者覆盖前者、
 * summary 的 from/to 是去重前的原始条数、边**不剥**布局态字段。
 */
@DisplayName("版本 diff：布局态剥离 / 增删改归类 / 摘要口径")
class VersionDiffTest {

    private static final String ASSET = "asset-c";
    private static final String V1 = "org-graph-v1";
    private static final String V2 = "org-graph-v2";

    /** Node: GET /assets/asset-c/diff?from=org-graph-v1&to=org-graph-v2 */
    private static final String DIFF_V1_V2 = "{\"assetId\":\"asset-c\",\"from\":\"org-graph-v1\","
            + "\"to\":\"org-graph-v2\",\"summary\":{\"nodes\":{\"from\":7,\"to\":7,\"added\":1,\"removed\":1,"
            + "\"changed\":1},\"edges\":{\"from\":4,\"to\":5,\"added\":1,\"removed\":0,\"changed\":1}},"
            + "\"nodes\":{\"added\":[{\"id\":\"LEAF:ggg777\",\"type\":\"LEAF\",\"name\":\"新增节点\"}],"
            + "\"removed\":[{\"id\":\"LEAF:ccc333\",\"type\":\"LEAF\",\"name\":\"转账\"}],"
            + "\"changed\":[{\"id\":\"LEAF:bbb222\",\"type\":\"LEAF\",\"name\":\"查询余额 API v2\"}]},"
            + "\"edges\":{\"added\":[{\"id\":\"e6\",\"type\":\"confusable_with\",\"source\":\"LEAF:ggg777\","
            + "\"target\":\"LEAF:eee555\"}],\"removed\":[],\"changed\":[{\"id\":\"e2\",\"type\":\"related_to\","
            + "\"source\":\"LEAF:bbb222\",\"target\":\"LEAF:ggg777\"}]}}";

    /** Node: 同一版本自比，六个计数全 0，三个数组全空。 */
    private static final String DIFF_SAME = "{\"assetId\":\"asset-c\",\"from\":\"org-graph-v2\","
            + "\"to\":\"org-graph-v2\",\"summary\":{\"nodes\":{\"from\":7,\"to\":7,\"added\":0,\"removed\":0,"
            + "\"changed\":0},\"edges\":{\"from\":5,\"to\":5,\"added\":0,\"removed\":0,\"changed\":0}},"
            + "\"nodes\":{\"added\":[],\"removed\":[],\"changed\":[]},\"edges\":{\"added\":[],\"removed\":[],"
            + "\"changed\":[]}}";

    @Test
    @DisplayName("v1 → v2 与 Node 逐字节一致：拖拽不算变更，摘要的 name 走 name → title → '' 回落")
    void diffMatchesNodeGolden() throws IOException {
        ObjectNode result = VersionDiff.diff(ASSET, V1, V2, document("content.v1.json"), document("content.v2.json"));

        assertThat(Json.write(result)).isEqualTo(DIFF_V1_V2);
        // ROOT:aaa111 的 x/y 从 (10,20) 拖到 (99,77)，布局态剥离后不在 changed 里
        assertThat(Json.write(result.path("nodes").path("changed"))).doesNotContain("ROOT:aaa111");
        // 被删的 LEAF:ccc333 没有 properties.name，摘要取 title
        assertThat(Json.write(result.path("nodes").path("removed"))).contains("\"name\":\"转账\"");
    }

    @Test
    @DisplayName("同版本自比：计数全 0、数组全空（键序与 Node 一致）")
    void diffSameVersionIsEmpty() throws IOException {
        JsonNode document = document("content.v2.json");

        assertThat(Json.write(VersionDiff.diff(ASSET, V2, V2, document, document))).isEqualTo(DIFF_SAME);
    }

    @Test
    @DisplayName("summary 的 from/to 是去重前的原始条数，added/removed/changed 按 id 去重后统计")
    void summaryCountsRawLengths() throws IOException {
        ObjectNode result = VersionDiff.diff(ASSET, V1, V2, document("content.v1.json"), document("content.v2.json"));

        // 夹具里 ROOT:aaa111 出现两次：summary.from 记 7，实际参与比对的唯一 id 只有 6 个
        assertThat(result.path("summary").path("nodes").get("from").asInt()).isEqualTo(7);
        assertThat(result.path("summary").path("nodes").get("to").asInt()).isEqualTo(7);
        int classified = result.path("nodes").path("added").size()
                + result.path("nodes").path("removed").size()
                + result.path("nodes").path("changed").size();
        assertThat(classified).isEqualTo(3);
        assertThat(fieldOrder(result.path("summary").path("nodes")))
                .containsExactly("from", "to", "added", "removed", "changed");
        assertThat(fieldOrder(result)).containsExactly("assetId", "from", "to", "summary", "nodes", "edges");
    }

    @Test
    @DisplayName("重复 id：后者覆盖前者的值参与比对，键位仍是首次出现的位置")
    void duplicateIdLastWins() {
        JsonNode from = Json.read("""
                {"nodes":[{"id":"n","type":"A","properties":{"name":"首"}},
                          {"id":"n","type":"A","properties":{"name":"末"}}],"edges":[]}""");
        JsonNode to = Json.read("""
                {"nodes":[{"id":"n","type":"A","properties":{"name":"末"}},
                          {"id":"n","type":"A","properties":{"name":"末"}}],"edges":[]}""");

        ObjectNode result = VersionDiff.diff(ASSET, V1, V2, from, to);

        // from 侧留下的是「末」，与 to 相同 → 无变更；若按首条比对会误报 changed
        assertThat(result.path("summary").path("nodes").get("changed").asInt()).isZero();
        assertThat(result.path("summary").path("nodes").get("from").asInt()).isEqualTo(2);
    }

    @Test
    @DisplayName("边不剥布局态：同样的 x/y 变化在节点上被忽略、在边上算变更")
    void edgesKeepVolatileKeys() {
        JsonNode from = Json.read("""
                {"nodes":[{"id":"n","type":"A","x":1,"y":2}],"edges":[{"id":"e","type":"t","x":1}]}""");
        JsonNode to = Json.read("""
                {"nodes":[{"id":"n","type":"A","x":9,"y":8}],"edges":[{"id":"e","type":"t","x":9}]}""");

        ObjectNode result = VersionDiff.diff(ASSET, V1, V2, from, to);

        assertThat(result.path("summary").path("nodes").get("changed").asInt()).isZero();
        assertThat(result.path("summary").path("edges").get("changed").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("整值的 1 与 1.0 视为相同（JS 的 number 不分整浮，canonicalize 才对得上）")
    void integerValuedDoublesCompareEqual() {
        JsonNode from = Json.read("""
                {"nodes":[{"id":"n","type":"A","properties":{"priority":1,"score":0.5}}],"edges":[]}""");
        JsonNode to = Json.read("""
                {"nodes":[{"id":"n","type":"A","properties":{"priority":1.0,"score":0.5}}],"edges":[]}""");

        ObjectNode result = VersionDiff.diff(ASSET, V1, V2, from, to);

        assertThat(result.path("summary").path("nodes").get("changed").asInt()).isZero();
    }

    @Test
    @DisplayName("摘要只带存在的键：缺 type 的节点不写 type，缺 source 的边不写 source")
    void summariesOmitMissingKeys() {
        JsonNode from = Json.read("""
                {"nodes":[{"id":"gone"}],"edges":[{"id":"eg"}]}""");
        JsonNode to = Json.read("{\"nodes\":[],\"edges\":[]}");

        ObjectNode result = VersionDiff.diff(ASSET, V1, V2, from, to);

        assertThat(Json.write(result.path("nodes").path("removed").get(0)))
                .isEqualTo("{\"id\":\"gone\",\"name\":\"\"}");
        assertThat(Json.write(result.path("edges").path("removed").get(0))).isEqualTo("{\"id\":\"eg\"}");
    }

    @Test
    @DisplayName("properties 不是对象时按空对象处理，name 落到 ''")
    void nonObjectPropertiesFallBackToEmptyName() {
        JsonNode from = Json.read("{\"nodes\":[],\"edges\":[]}");
        JsonNode to = Json.read("""
                {"nodes":[{"id":"n","type":"A","properties":"不是对象"}],"edges":[]}""");

        ObjectNode result = VersionDiff.diff(ASSET, V1, V2, from, to);

        assertThat(Json.write(result.path("nodes").path("added").get(0)))
                .isEqualTo("{\"id\":\"n\",\"type\":\"A\",\"name\":\"\"}");
    }

    private static java.util.List<String> fieldOrder(JsonNode node) {
        java.util.List<String> names = new java.util.ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static JsonNode document(String resource) throws IOException {
        try (InputStream stream = VersionDiffTest.class.getResourceAsStream("/fixtures/" + resource)) {
            assertThat(stream).as("夹具 %s 应在测试 classpath 上", resource).isNotNull();
            return Json.read(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
        }
    }
}
