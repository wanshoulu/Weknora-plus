package com.graphbuilder.core.projection;

import com.fasterxml.jackson.databind.JsonNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 语义投影与语义摘要。期望值由 Node 侧 {@code tools/graph-projector.js} 实测产出：
 * <pre>
 * node -e 'console.log(require("./tools/graph-projector").semanticDigest(doc))'
 * </pre>
 *
 * <p>{@code semanticDigest} 会写进质检报告并参与增量扫描的缓存判定，**必须与 Node 版逐字节一致**，
 * 否则两个版本交替运行时缓存永久失效（`00-migration-plan.md` §5.3 把「摘要对拍失败率 &gt; 0」
 * 列为回滚触发条件）。摘要口径由两件事决定：键排序 + 元素排序，本类两者都钉死。
 */
class GraphProjectorTest {

    /** 真实数据形态：大写类型前缀与小写 id 混排（{@code data/graphs/} 里确实同时存在）。 */
    private static final String DOCUMENT = """
            {
              "nodes": [
                {"id":"ROOT:6934105ad5","type":"ROOT","properties":{"func_id":"01000000","title":"根"}},
                {"id":"n-leaf","type":"LEAF","properties":{"func_id":"03000001","title":"余额查询"}},
                {"id":"CATEGORY:8a91c656d3","type":"CATEGORY","properties":{"func_id":"02000001","title":"账户"}},
                {"id":"root.yk1fl5","type":"ROOT","properties":{"func_id":"01000000"}},
                {"id":"LEAF:b1b16491e4","type":"LEAF","properties":{"func_id":"03000002","title":"转账"}}
              ],
              "edges": [
                {"id":"edge:has_child:z9","type":"has_child","source":"ROOT:6934105ad5","target":"CATEGORY:8a91c656d3","properties":{}},
                {"id":"e1","type":"has_child","source":"CATEGORY:8a91c656d3","target":"n-leaf","properties":{}}
              ]
            }
            """;

    @Test
    @DisplayName("semanticPayload：节点/边按 id 的 localeCompare 序，而非码位序")
    void semanticPayloadSortsByLocaleCollation() {
        JsonNode payload = GraphProjector.semanticPayload(Json.read(DOCUMENT));

        assertThat(ids(payload.path("nodes"))).containsExactly(
                "CATEGORY:8a91c656d3", "LEAF:b1b16491e4", "n-leaf", "ROOT:6934105ad5", "root.yk1fl5");
        assertThat(ids(payload.path("edges"))).containsExactly("e1", "edge:has_child:z9");
        // 码位序会把 ROOT:6934105ad5 排到 n-leaf 前面；这里显式断言不是那个顺序
        assertThat(ids(payload.path("nodes")))
                .isNotEqualTo(List.of("CATEGORY:8a91c656d3", "LEAF:b1b16491e4",
                        "ROOT:6934105ad5", "n-leaf", "root.yk1fl5"));
    }

    @Test
    @DisplayName("semanticPayload：只保留 id/type/(source/target)/properties，其余字段不进摘要")
    void semanticPayloadKeepsOnlySemanticFields() {
        JsonNode document = Json.read("""
                {"nodes":[{"id":"n1","type":"LEAF","properties":{"title":"x"},
                            "position":{"x":1,"y":2},"review_status":"approved",
                            "provenance":{"generatedAt":"2026-01-01T00:00:00.000Z"}}],
                 "edges":[]}
                """);

        assertThat(Json.write(GraphProjector.semanticPayload(document)))
                .isEqualTo("{\"nodes\":[{\"id\":\"n1\",\"type\":\"LEAF\",\"properties\":{\"title\":\"x\"}}],\"edges\":[]}");
    }

    @Test
    @DisplayName("stableStringify：递归键排序，与 JSON.stringify(stableValue(v)) 逐字节一致")
    void stableStringifySortsKeysRecursively() {
        JsonNode payload = GraphProjector.semanticPayload(Json.read(DOCUMENT));

        assertThat(GraphProjector.stableStringify(payload)).isEqualTo("""
                {"edges":[{"id":"e1","properties":{},"source":"CATEGORY:8a91c656d3","target":"n-leaf","type":"has_child"},{"id":"edge:has_child:z9","properties":{},"source":"ROOT:6934105ad5","target":"CATEGORY:8a91c656d3","type":"has_child"}],"nodes":[{"id":"CATEGORY:8a91c656d3","properties":{"func_id":"02000001","title":"账户"},"type":"CATEGORY"},{"id":"LEAF:b1b16491e4","properties":{"func_id":"03000002","title":"转账"},"type":"LEAF"},{"id":"n-leaf","properties":{"func_id":"03000001","title":"余额查询"},"type":"LEAF"},{"id":"ROOT:6934105ad5","properties":{"func_id":"01000000","title":"根"},"type":"ROOT"},{"id":"root.yk1fl5","properties":{"func_id":"01000000"},"type":"ROOT"}]}""");
    }

    @Test
    @DisplayName("semanticDigest：golden 值取自 Node 侧同一份文档")
    void semanticDigestMatchesNodeGolden() {
        assertThat(GraphProjector.semanticDigest(Json.read(DOCUMENT)))
                .isEqualTo("sha256:aa9c2abc23c87559d6b6b979a4fea4f7554ca78d107fdd97c1ad13bb62be32e4");
    }

    @Test
    @DisplayName("semanticDigest：中文不转义、空文档与 null 同摘要（对应 Node 的 document && ...）")
    void semanticDigestHandlesEmptyAndUnicode() {
        // 摘要串里含中文原文，说明序列化没有走 \\uXXXX 转义（转义会让摘要与 Node 版不同）
        assertThat(GraphProjector.stableStringify(GraphProjector.semanticPayload(Json.read(DOCUMENT))))
                .contains("\"title\":\"余额查询\"")
                .doesNotContain("\\u");
        assertThat(GraphProjector.semanticDigest(Json.obj()))
                .isEqualTo(GraphProjector.semanticDigest(null))
                .isEqualTo("sha256:57501e5c6808b3e14852a4ea21dc7873abf9409032a06f9b740c973e83f62cf7");
    }

    @Test
    @DisplayName("semanticDigest：properties 缺失时按空对象处理")
    void semanticDigestToleratesMissingProperties() {
        JsonNode document = Json.read("{\"nodes\":[{\"id\":\"n1\",\"type\":\"LEAF\"}],\"edges\":[]}");

        assertThat(GraphProjector.stableStringify(GraphProjector.semanticPayload(document)))
                .isEqualTo("{\"edges\":[],\"nodes\":[{\"id\":\"n1\",\"properties\":{},\"type\":\"LEAF\"}]}");
    }

    private static List<String> ids(JsonNode array) {
        List<String> values = new ArrayList<>();
        array.forEach(item -> values.add(item.path("id").asText()));
        return values;
    }
}
