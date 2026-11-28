package com.graphbuilder.core.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.graphbuilder.core.json.JsonValues;

import java.util.regex.Pattern;

/**
 * 图数据模型共享定义：边标签与确定性 ID 规则。
 *
 * <p>移植自 {@code tools/graph-backend/model.js}。Neo4j 与 HugeGraph 两个后端共用同一套 ID，
 * 保证同一 graph_id 在不同库里可对齐，也为 Milvus 的 pk 提供唯一来源。
 * <strong>任何改动都会让已部署数据失配，必须配合全量重建。</strong>
 */
public final class GraphIds {

    public static final String EDGE_HAS_CHILD = "HAS_CHILD";
    public static final String EDGE_HAS_SCENE = "HAS_SCENE";
    public static final String EDGE_HAS_TEXT = "HAS_TEXT";

    private static final Pattern UNSAFE_INDEX_CHARS = Pattern.compile("[^0-9A-Za-z_]");

    private GraphIds() {
    }

    /** 索引名安全化（Neo4j 索引名不允许任意符号）。 */
    public static String safeGraphId(String graphId) {
        return UNSAFE_INDEX_CHARS.matcher(String.valueOf(graphId)).replaceAll("_");
    }

    public static String treeNodeId(String graphId, String docNodeId) {
        return graphId + ":node:" + docNodeId;
    }

    public static String leafNodeId(String graphId, String leafKey) {
        return graphId + ":leaf:" + leafKey;
    }

    public static String sceneNodeId(String graphId, String leafKey, Object sceneIndex) {
        return graphId + ":scene:" + leafKey + ":" + sceneIndex;
    }

    public static String sceneTextId(String graphId, String leafKey, Object sceneIndex, String kind, Object seq) {
        return graphId + ":st:" + leafKey + ":" + sceneIndex + ":" + kind + ":" + seq;
    }

    /** 场景锚点键：功能号优先，缺省用文档节点 id（与 scene-text-exporter 保持一致）。 */
    public static String leafKeyOf(JsonNode node) {
        if (node == null) {
            return "";
        }
        String funcId = JsonValues.trimmedField(node.path("properties"), "func_id");
        return funcId.isEmpty() ? JsonValues.asText(node.get("id")) : funcId;
    }
}
