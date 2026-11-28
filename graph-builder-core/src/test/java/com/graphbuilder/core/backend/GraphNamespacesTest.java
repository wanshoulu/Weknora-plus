package com.graphbuilder.core.backend;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** {@link GraphNamespaces} 的纯函数口径：命名稳定、字符集合法、空值有回落。 */
class GraphNamespacesTest {

    private static final String GRAPH = "ccb-mobilebank-intent-graph-full-1";

    @Test
    @DisplayName("graphId / kind 归一：非法字符转下划线，kind 大写，空值有回落")
    void normalizesKeys() {
        assertEquals("ccb_mobilebank_intent_graph_full_1", GraphNamespaces.graphKey(GRAPH));
        assertEquals("graph", GraphNamespaces.graphKey(""));
        assertEquals("graph", GraphNamespaces.graphKey(null));
        assertEquals("TITLE_DESCRIPTION", GraphNamespaces.kindKey("title_description"));
        assertEquals("UNKNOWN", GraphNamespaces.kindKey(null));
    }

    @Test
    @DisplayName("作用域标签 / kind 标签 / 索引名 / 登记键：命名规则固定")
    void buildsStableNames() {
        assertEquals("SceneText_ccb_mobilebank_intent_graph_full_1",
                GraphNamespaces.scopeLabel("SceneText", GRAPH));
        assertEquals("SceneText_ccb_mobilebank_intent_graph_full_1__ALIAS",
                GraphNamespaces.kindLabel(GRAPH, "alias"));
        assertEquals("g_scene_text_id_ccb_mobilebank_intent_graph_full_1",
                GraphNamespaces.idIndex("scene_text", GRAPH));
        assertEquals("g_scene_text_vec_ccb_mobilebank_intent_graph_full_1__ALIAS",
                GraphNamespaces.vectorIndex(GRAPH, "alias"));
        assertEquals("ccb_mobilebank_intent_graph_full_1::ALIAS",
                GraphNamespaces.vectorNamespace(GRAPH, "alias"));
    }

    @Test
    @DisplayName("拼进 Cypher 前必须过白名单：带引号/空格的标识符直接拒绝")
    void rejectsUnsafeIdentifiers() {
        assertThrows(IllegalArgumentException.class, () -> GraphNamespaces.requireSafe("bad-label"));
        assertThrows(IllegalArgumentException.class, () -> GraphNamespaces.requireSafe("a b"));
        assertThrows(IllegalArgumentException.class, () -> GraphNamespaces.requireSafe("`x`"));
        GraphNamespaces.requireSafe(GraphNamespaces.scopeLabel("SceneText", GRAPH));
    }
}
