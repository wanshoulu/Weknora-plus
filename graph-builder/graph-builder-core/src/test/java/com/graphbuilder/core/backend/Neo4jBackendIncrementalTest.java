package com.graphbuilder.core.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.JsonValues;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 增量同步的数据一致性回归（对应 Node 的 {@code tests/graph-deploy-incremental.test.js}）。
 *
 * <p>线上故障复盘：增量部署只按 diff 过滤写入行，于是三类数据在「顶点 id 漂移 / 层级重构」
 * 之后永久残留或永久缺失——旧边删不掉、孤儿 Scene / SceneText 留在库里、
 * 未重写的 SceneText 还指向已删除的锚点。修复口径是「小表全量重写 + 差分清理」，
 * 本类钉住清理与校准语句本身，写入序列的 golden 见 {@link Neo4jBackendDeployTest}。
 */
@DisplayName("Neo4j 后端：增量清理陈旧 Scene/SceneText、删除陈旧边、校准文本引用")
class Neo4jBackendIncrementalTest {

    @Test
    @DisplayName("pruneStaleNodes：只删目标期望集合之外的 Scene/SceneText")
    void prunesOnlyNodesOutsideExpectedSet() {
        List<String> existing = List.of("g:scene:F001:0", "g:scene:F002:0", "g:scene:F003:0", "g:scene:F004:0");
        RecordingSession session = new RecordingSession(existing);

        Set<String> expected = new LinkedHashSet<>(List.of("g:scene:F001:0", "g:scene:F003:0"));
        ObjectNode result = backend().pruneStaleNodes(session, "SceneText", "g", expected,
                new Neo4jBackend.PruneOptions(2d, 1d, null));

        assertThat(JsonValues.jsNumber(result.get("scanned"))).isEqualTo(4d);
        assertThat(JsonValues.jsNumber(result.get("stale"))).isEqualTo(2d);
        assertThat(JsonValues.jsNumber(result.get("deleted"))).isEqualTo(2d);
        assertThat(session.deletedIds()).containsExactly("g:scene:F002:0", "g:scene:F004:0");
        assertThat(session.deleteCyphers())
                .allSatisfy(cypher -> assertThat(cypher)
                        .contains("MATCH (n:SceneText {graph_id:$gid, id:k}) DETACH DELETE n"));
    }

    @Test
    @DisplayName("pruneStaleNodes：标签白名单之外的直接拒绝（防止误删 FunctionNode）")
    void rejectsLabelsOutsideWhitelist() {
        RecordingSession session = new RecordingSession(List.of());

        assertThatThrownBy(() -> backend().pruneStaleNodes(session, "FunctionNode", "g", Set.of(), null))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("不支持清理的标签");
    }

    @Test
    @DisplayName("pruneStaleNodes：每批都发进度事件，done 单调递增到 total")
    void reportsProgressPerBatch() {
        List<String> existing = List.of("g:t1", "g:t2", "g:t3");
        RecordingSession session = new RecordingSession(existing);
        List<ObjectNode> events = new ArrayList<>();

        backend().pruneStaleNodes(session, "SceneText", "g", Set.of(),
                new Neo4jBackend.PruneOptions(10d, 2d, data -> events.add(data.deepCopy())));

        assertThat(events).hasSize(2);
        assertThat(JsonValues.jsNumber(events.get(0).get("done"))).isEqualTo(2d);
        assertThat(JsonValues.jsNumber(events.get(1).get("done"))).isEqualTo(3d);
        assertThat(events).allSatisfy(event -> {
            assertThat(event.path("label").asText()).isEqualTo("SceneText");
            assertThat(JsonValues.jsNumber(event.get("total"))).isEqualTo(3d);
        });
    }

    @Test
    @DisplayName("scopedEdgeDeleteCypher：按类型白名单生成删除语句，未知类型直接拒绝")
    void edgeDeleteCypherFollowsLabelWhitelist() {
        assertThat(Neo4jBackend.DEPLOYED_EDGE_LABELS)
                .containsExactly(Map.entry("has_child", "HAS_CHILD"),
                        Map.entry("same_as", "SAME_AS"),
                        Map.entry("confusable_with", "CONFUSABLE_WITH"));

        Neo4jBackend.DEPLOYED_EDGE_LABELS.forEach((type, label) -> {
            String cypher = Neo4jBackend.scopedEdgeDeleteCypher(type, "g_neo");
            assertThat(cypher).contains("-[r:" + label + "]->");
            assertThat(cypher).contains("FunctionNode:`FunctionNode_g_neo`");
            assertThat(cypher).contains("DELETE r");
            assertThat(cypher).contains("id:row.srcId").contains("id:row.dstId");
        });

        assertThatThrownBy(() -> Neo4jBackend.scopedEdgeDeleteCypher("unknown_edge", "g_neo"))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("未知边类型");
    }

    @Test
    @DisplayName("scopedSceneTextRefCypher：只校准引用字段，绝不重写 embedding")
    void sceneTextRefCypherNeverTouchesEmbedding() {
        // 未重写的 SceneText 会保留指向已删除锚点的旧 leaf_ref（节点 LEAF↔CATEGORY 移动），
        // 闭合校验报「缺失 leaf_ref」。全量重写 embedding 代价过高，因此单独做轻量校准。
        String cypher = Neo4jBackend.scopedSceneTextRefCypher("g_neo");
        assertThat(cypher).contains("SET t.leaf_ref=row.leafRef");
        assertThat(cypher).contains("t.scene_ref=row.sceneRef");
        assertThat(cypher).contains("MATCH (t:SceneText:`SceneText_g_neo` {graph_id:$gid, id:row.textId})");
        assertThat(cypher).doesNotContain("embedding");
    }

    // ── 夹具 ──────────────────────────────────────────────────────────────────

    private static Neo4jBackend backend() {
        return new Neo4jBackend(null, Map.of(), () -> 0L, millis -> {
        }, null, (uri, user, password) -> {
            throw new UnsupportedOperationException("增量清理用例不建连接");
        });
    }

    /**
     * 最小假 session：分页读 id 时按 {@code skip/limit} 切片回，删除语句只记录并回删除条数。
     * 与 Node 测试里那个内联 {@code session.run} 桩同口径。
     */
    private static final class RecordingSession implements Neo4jDriver.Session {

        private final List<String> existing;
        private final List<String> deleteCyphers = new ArrayList<>();
        private final List<String> deletedIds = new ArrayList<>();

        private RecordingSession(List<String> existing) {
            this.existing = List.copyOf(existing);
        }

        List<String> deleteCyphers() {
            return deleteCyphers;
        }

        List<String> deletedIds() {
            return deletedIds;
        }

        @Override
        public Neo4jDriver.Result run(String cypher, Map<String, Object> params) {
            if (cypher != null && cypher.contains("RETURN n.id AS id")) {
                int skip = intValue(params.get("skip"));
                int limit = intValue(params.get("limit"));
                List<Neo4jDriver.Record> records = new ArrayList<>();
                for (int at = skip; at < Math.min(skip + limit, existing.size()); at++) {
                    records.add(Neo4jDriver.Record.of("id", existing.get(at)));
                }
                return new Neo4jDriver.Result(records);
            }
            deleteCyphers.add(cypher);
            List<String> ids = new ArrayList<>();
            Object raw = params == null ? null : params.get("ids");
            if (raw instanceof List<?> list) {
                list.forEach(item -> ids.add(String.valueOf(item)));
            }
            deletedIds.addAll(ids);
            return Neo4jDriver.Result.of(Neo4jDriver.Record.of("deleted", (long) ids.size()));
        }

        @Override
        public Neo4jDriver.Transaction beginTransaction() {
            throw new UnsupportedOperationException("pruneStaleNodes 不用显式事务");
        }

        @Override
        public void close() {
        }

        private static int intValue(Object value) {
            if (value instanceof Number number) {
                return number.intValue();
            }
            if (value instanceof JsonNode node) {
                return node.asInt();
            }
            return 0;
        }
    }
}
