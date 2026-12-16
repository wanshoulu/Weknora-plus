package com.graphbuilder.core.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 顶点/边 ID 规则：改动会让已部署数据失配，因此这里把拼接格式钉死。
 * 期望值与 {@code tools/graph-backend/model.js} 一致。
 */
class GraphIdsTest {

    @Test
    @DisplayName("树节点 / 叶子 / 场景 / 场景文本 ID 拼接格式")
    void composesDeterministicIds() {
        assertThat(GraphIds.treeNodeId("org/custom/demo/org-graph-v3", "n1"))
                .isEqualTo("org/custom/demo/org-graph-v3:node:n1");
        assertThat(GraphIds.leafNodeId("g1", "F001")).isEqualTo("g1:leaf:F001");
        assertThat(GraphIds.sceneNodeId("g1", "F001", 2)).isEqualTo("g1:scene:F001:2");
        assertThat(GraphIds.sceneTextId("g1", "F001", 2, "positive", 1))
                .isEqualTo("g1:st:F001:2:positive:1");
    }

    @Test
    @DisplayName("索引名安全化：非 [0-9A-Za-z_] 一律替换为下划线")
    void safeGraphIdReplacesUnsafeChars() {
        assertThat(GraphIds.safeGraphId("org/custom/demo-v3")).isEqualTo("org_custom_demo_v3");
        assertThat(GraphIds.safeGraphId("plain_id")).isEqualTo("plain_id");
    }

    @Test
    @DisplayName("场景锚点键：func_id 优先，缺省回落到文档节点 id")
    void leafKeyPrefersFuncId() throws Exception {
        JsonNode withFuncId = Json.read("{\"id\":\"n1\",\"properties\":{\"func_id\":\"F001\"}}");
        JsonNode withoutFuncId = Json.read("{\"id\":\"n1\",\"properties\":{}}");
        JsonNode blankFuncId = Json.read("{\"id\":\"n1\",\"properties\":{\"func_id\":\"  \"}}");

        assertThat(GraphIds.leafKeyOf(withFuncId)).isEqualTo("F001");
        assertThat(GraphIds.leafKeyOf(withoutFuncId)).isEqualTo("n1");
        assertThat(GraphIds.leafKeyOf(blankFuncId)).isEqualTo("n1");
        assertThat(GraphIds.leafKeyOf(null)).isEmpty();
    }

    @Test
    @DisplayName("边标签常量与 Node 侧一致")
    void edgeLabelsAreStable() {
        assertThat(GraphIds.EDGE_HAS_CHILD).isEqualTo("HAS_CHILD");
        assertThat(GraphIds.EDGE_HAS_SCENE).isEqualTo("HAS_SCENE");
        assertThat(GraphIds.EDGE_HAS_TEXT).isEqualTo("HAS_TEXT");
    }
}
